package com.payshield.payment.provider.razorpay;

import static com.payshield.payment.provider.ProviderReason.*;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.payshield.common.error.CauseChain;
import com.payshield.payment.provider.InitiationResult;
import com.payshield.payment.provider.LookupResult;
import com.payshield.payment.provider.PaymentProvider;
import com.payshield.payment.provider.ProviderPaymentRequest;
import com.payshield.payment.provider.ProviderPaymentSnapshot;
import com.payshield.payment.provider.ProviderReason;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.UnknownContentTypeException;
import tools.jackson.core.JacksonException;

/**
 * Razorpay (Orders API) adapter. {@code initiate} creates an ORDER (receipt = our attempt id); the customer then pays it in
 * Razorpay Checkout. {@code lookup} reads the order and its payments and maps them with {@link RazorpayStatusMapping}: only
 * captured money is success. Like every adapter, it never throws for provider or network failures, never runs inside a DB
 * transaction, follows no redirects, and logs codes only (never the key, the secret, bodies or field values).
 */
@Component
@ConditionalOnProperty(name = "payshield.provider.razorpay.enabled", havingValue = "true")
public class RazorpayPaymentProvider implements PaymentProvider {
    public static final String NAME = "razorpay";
    private static final Logger log = LoggerFactory.getLogger(RazorpayPaymentProvider.class);

    @JsonIgnoreProperties(ignoreUnknown = true)
    record OrderDto(String id, Long amount, String currency, String receipt, String status, @JsonProperty("created_at") Long createdAt) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record PaymentDto(String id, String status, Long amount, String currency, @JsonProperty("refund_status") String refundStatus,
                      @JsonProperty("order_id") String orderId) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record OrderPage(Integer count, List<OrderDto> items) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record PaymentPage(Integer count, List<PaymentDto> items) {}

    private final RestClient client; private final RazorpayProperties props; private final MeterRegistry meters; private final Clock clock;

    RazorpayPaymentProvider(RestClient.Builder builder, RazorpayProperties props, MeterRegistry meters, Clock clock) {
        this.props = props; this.meters = meters; this.clock = clock;
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)    // a redirect must never carry our credentials elsewhere
            .connectTimeout(props.connectTimeout()).executor(executor).build();
        var factory = new JdkClientHttpRequestFactory(http, executor);
        factory.setReadTimeout(props.readTimeout());
        String basic = Base64.getEncoder().encodeToString((props.keyId() + ":" + props.keySecret()).getBytes(StandardCharsets.UTF_8));
        this.client = builder.clone().baseUrl(props.baseUrl().toString()).requestFactory(factory)
            .defaultHeader(HttpHeaders.AUTHORIZATION, "Basic " + basic)
            .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE).build();
    }

    @Override public String name() { return NAME; }

    /** Creates the order the customer will pay in Checkout. Razorpay orders are not idempotent: a re-send creates a new order. */
    @Override
    public InitiationResult initiate(ProviderPaymentRequest request, String idempotencyKey) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(request.merchantReference(), "merchantReference");
        Objects.requireNonNull(request.currency(), "currency");
        var body = Map.of("amount", request.amountPaise(), "currency", request.currency(), "receipt", request.merchantReference(),
                          "notes", Map.of("merchantReference", request.merchantReference()));
        return call("initiate", InitiationResult.Indeterminate::new, () -> client.post().uri("/v1/orders").contentType(MediaType.APPLICATION_JSON)
            .body(body).exchange((req, res) -> {
                int http = res.getStatusCode().value();
                if (http == 200) {
                    var o = res.bodyTo(OrderDto.class);
                    if (o == null || blank(o.id()) || o.amount() == null || blank(o.currency())) return new InitiationResult.Indeterminate(MISSING_FIELD.name());
                    if (o.amount() != request.amountPaise() || !request.currency().equals(o.currency()) || !request.merchantReference().equals(o.receipt()))
                        return new InitiationResult.Indeterminate(ECHO_MISMATCH.name());
                    return new InitiationResult.Accepted(o.id(), com.payshield.payment.state.ProviderStatus.PENDING);
                }
                if (http == 400) return new InitiationResult.Rejected(HTTP_4XX.name());
                return new InitiationResult.Indeterminate(byStatus(http).name());
            }));
    }

    @Override public LookupResult lookup(String merchantReference) { return lookup(merchantReference, null); }

    /** By the order id recorded at initiation; without one (an initiation whose answer was lost), by receipt. */
    @Override
    public LookupResult lookup(String merchantReference, String providerReference) {
        Objects.requireNonNull(merchantReference, "merchantReference");
        return call("lookup", LookupResult.Unavailable::new, () -> {
            OrderDto order;
            if (providerReference != null) {
                order = client.get().uri("/v1/orders/{id}", providerReference).exchange((req, res) -> {
                    int http = res.getStatusCode().value();
                    if (http == 404 || http == 400) return null;          // unknown order id
                    if (http != 200) throw new StatusException(http);
                    return res.bodyTo(OrderDto.class);
                });
            } else {
                var page = client.get().uri(u -> u.path("/v1/orders").queryParam("receipt", merchantReference).build()).exchange((req, res) -> {
                    int http = res.getStatusCode().value();
                    if (http != 200) throw new StatusException(http);
                    return res.bodyTo(OrderPage.class);
                });
                order = page == null || page.items() == null || page.items().isEmpty() ? null : page.items().getFirst();
            }
            if (order == null) return new LookupResult.NotFound();
            if (blank(order.id()) || order.amount() == null || blank(order.currency()) || order.createdAt() == null)
                return new LookupResult.Unavailable(MISSING_FIELD.name());
            if (!merchantReference.equals(order.receipt())) return new LookupResult.Unavailable(ECHO_MISMATCH.name());
            var payments = client.get().uri("/v1/orders/{id}/payments", order.id()).exchange((req, res) -> {
                int http = res.getStatusCode().value();
                if (http != 200) throw new StatusException(http);
                return res.bodyTo(PaymentPage.class);
            });
            if (payments == null || payments.items() == null) return new LookupResult.Unavailable(UNREADABLE_BODY.name());
            var mapped = RazorpayStatusMapping.map(
                new RazorpayStatusMapping.Order(order.id(), order.amount(), order.currency(), Instant.ofEpochSecond(order.createdAt())),
                payments.items().stream().filter(p -> p.status() != null && p.amount() != null && p.currency() != null)
                    .map(p -> new RazorpayStatusMapping.Payment(p.status(), p.amount(), p.currency(), p.refundStatus())).toList(),
                clock.instant(), props.abandonAfter());
            return new LookupResult.Found(new ProviderPaymentSnapshot(order.id(), merchantReference, mapped.amountPaise(), mapped.currency(),
                mapped.status(), mapped.recovery()));
        });
    }

    @Override public ProbeResult probeHealth() { return probe(); }
    @Override public ProbeResult probeMerchant() { return probe(); }

    /** Reachability and auth of the Orders API: the cheapest authenticated read. */
    private ProbeResult probe() {
        long start = System.nanoTime();
        boolean ok;
        try {
            ok = Boolean.TRUE.equals(client.get().uri("/v1/orders?count=1").exchange((req, res) -> res.getStatusCode().value() == 200));
        } catch (RuntimeException e) {
            log.debug("razorpay probe failed cause={}", CauseChain.of(e));
            ok = false;
        }
        return new ProbeResult(ok, (System.nanoTime() - start) / 1_000_000);
    }

    /** A non-200 inside a lookup sequence: carries the status out of the exchange callback. */
    private static final class StatusException extends RuntimeException {
        final int status;
        StatusException(int status) { super(null, null, false, false); this.status = status; }
    }

    private <T> T call(String op, Function<String, T> failure, java.util.function.Supplier<T> action) {
        Assert.state(!TransactionSynchronizationManager.isActualTransactionActive(), "provider calls must not run inside a transaction");
        var sample = Timer.start(meters);
        T result;
        try {
            result = action.get();
        } catch (StatusException e) {
            result = failure.apply(byStatus(e.status).name());
        } catch (RuntimeException e) {
            result = failure.apply(classify(e).name());
            log.warn("provider razorpay op={} outcome={} cause={}", op, result.getClass().getSimpleName(), CauseChain.of(e));
        }
        String outcome = result.getClass().getSimpleName();
        if (!outcome.equals("Accepted") && !outcome.equals("Found")) log.info("provider razorpay op={} outcome={} reason={}", op, outcome, reason(result));
        sample.stop(meters.timer("payshield.provider.calls", "provider", NAME, "op", op, "outcome", outcome));
        return result;
    }

    private static String reason(Object result) {
        return switch (result) {
            case InitiationResult.Rejected r -> r.reason();
            case InitiationResult.Indeterminate r -> r.reason();
            case LookupResult.Unavailable r -> r.reason();
            default -> "-";
        };
    }

    private static ProviderReason byStatus(int http) {
        return http == 401 || http == 403 ? AUTH_REJECTED : http == 409 ? HTTP_409 : http >= 500 ? HTTP_5XX : http >= 400 ? HTTP_4XX : UNEXPECTED_STATUS;
    }

    private static ProviderReason classify(Throwable e) {
        if (inChain(e, HttpTimeoutException.class)) return TIMEOUT;
        if (inChain(e, IOException.class)) return IO;
        if (inChain(e, HttpMessageNotReadableException.class) || inChain(e, UnknownContentTypeException.class) || inChain(e, JacksonException.class))
            return UNREADABLE_BODY;
        return UNEXPECTED_ERROR;
    }

    private static boolean inChain(Throwable e, Class<? extends Throwable> type) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) if (type.isInstance(t)) return true;
        return false;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
