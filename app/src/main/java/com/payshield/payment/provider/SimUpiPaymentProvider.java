package com.payshield.payment.provider;

import static com.payshield.payment.provider.ProviderReason.*;

import com.payshield.common.error.CauseChain;
import com.payshield.payment.state.ProviderStatus;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse;
import org.springframework.web.client.UnknownContentTypeException;
import tools.jackson.core.JacksonException;

/**
 * SimUPI HTTP adapter. Every call is bounded by the connect/read timeouts and every failure is folded into an honest
 * result: anything short of a readable, self-consistent 2xx is Indeterminate/Unavailable, never success or refusal.
 * Pure HTTP — holds no DB transaction or lock (see {@link PaymentProvider} for the caller contract).
 * Logs carry operation, outcome, reason, HTTP status, field names and exception classes only: never the key, headers,
 * bodies or field values.
 */
@Component
public class SimUpiPaymentProvider implements PaymentProvider {
    private static final Logger log = LoggerFactory.getLogger(SimUpiPaymentProvider.class);
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9-]{8,64}");
    private static final long AUTH_ERROR_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();
    private static final String API_KEY_HINT = "check payshield.provider.simupi.api-key (SIM_API_KEY)";

    /** Wire shape; boxed so a missing field is detectable instead of silently defaulting to 0. */
    record SimPaymentDto(String providerReference, String merchantReference, Long amountPaise, String currency, String status, String recovery) {}
    record SimHealthDto(String status) {}

    /** A mapped result plus its log detail (field names / provider codes, never values). */
    private record Verdict<T>(T result, String detail) {}

    @FunctionalInterface
    private interface ResponseMapper<T> { Verdict<T> map(int http, ConvertibleClientHttpResponse res) throws IOException; }

    private final RestClient client; private final MeterRegistry meters;
    /** nanoTime from which the next 401/403 may be logged at ERROR; repeats within a minute go to WARN. */
    private final AtomicLong nextAuthErrorAt = new AtomicLong(System.nanoTime());

    SimUpiPaymentProvider(RestClient.Builder builder, SimUpiProperties props, MeterRegistry meters) {
        this.meters = meters;
        // One virtual-thread executor for the client's async plumbing and for streaming request bodies; without it the
        // factory falls back to a SimpleAsyncTaskExecutor (a new platform thread per POST).
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)          // plaintext http:// would otherwise attempt an h2c Upgrade per request
            .followRedirects(HttpClient.Redirect.NEVER)    // a redirect must never carry the bearer key elsewhere
            .connectTimeout(props.connectTimeout()).executor(executor).build();
        var factory = new JdkClientHttpRequestFactory(http, executor);
        factory.setReadTimeout(props.readTimeout());       // TOTAL deadline from send to fully-read body, not per socket read
        this.client = builder.baseUrl(props.baseUrl().toString()).requestFactory(factory)
            .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + props.apiKey())
            .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE).build();
    }

    @Override public String name() { return "simupi"; }

    @Override
    public InitiationResult initiate(ProviderPaymentRequest request, String idempotencyKey) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(request.merchantReference(), "merchantReference");
        Objects.requireNonNull(request.currency(), "currency");
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches())
            throw new IllegalArgumentException("idempotencyKey must match " + IDEMPOTENCY_KEY.pattern());
        return call("initiate", client.post().uri("/sim/v1/payments").header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON).body(request),
            (http, res) -> switch (http) {
                case 200, 201 -> accepted(request, res.bodyTo(SimPaymentDto.class));
                case 400, 422 -> new Verdict<>(new InitiationResult.Rejected(HTTP_4XX.name()), null);
                default -> byStatus(http, InitiationResult.Indeterminate::new);
            },
            InitiationResult.Indeterminate::new);
    }

    @Override
    public LookupResult lookup(String merchantReference) {
        Objects.requireNonNull(merchantReference, "merchantReference");
        return call("lookup", client.get().uri("/sim/v1/payments/{ref}", merchantReference),
            (http, res) -> switch (http) {
                case 200 -> found(merchantReference, res.bodyTo(SimPaymentDto.class));
                case 404 -> new Verdict<>(new LookupResult.NotFound(), null);
                default -> byStatus(http, LookupResult.Unavailable::new);
            },
            LookupResult.Unavailable::new);
    }

    @Override public ProbeResult probeHealth() { return probe("/sim/v1/health"); }
    @Override public ProbeResult probeMerchant() { return probe("/sim/v1/merchant/ping"); }

    private <T> T call(String op, RestClient.RequestHeadersSpec<?> spec, ResponseMapper<T> mapper, Function<String, T> failure) {
        Assert.state(!TransactionSynchronizationManager.isActualTransactionActive(), "provider calls must not run inside a transaction");
        var status = new AtomicInteger();   // HTTP status once headers arrived, for failure logs
        var sample = Timer.start(meters);
        T result;
        try {
            result = spec.exchange((req, res) -> {
                int http = res.getStatusCode().value();
                status.set(http);
                var verdict = mapper.map(http, res);
                logOutcome(op, verdict.result(), http, verdict.detail());
                return verdict.result();
            });
        } catch (RuntimeException e) {
            result = failure.apply(classify(e).name());
            logOutcome(op, result, status.get(), "cause=" + CauseChain.of(e));
        }
        // outcome = the result TYPE (Accepted, Rejected, Indeterminate, Found, NotFound, Unavailable): bounded cardinality
        sample.stop(meters.timer("payshield.provider.calls", "provider", name(), "op", op, "outcome", result.getClass().getSimpleName()));
        return result;
    }

    private ProbeResult probe(String path) {
        long start = System.nanoTime();
        boolean ok;
        try {
            ok = Boolean.TRUE.equals(client.get().uri(path).exchange((req, res) -> res.getStatusCode().is2xxSuccessful()
                && res.bodyTo(SimHealthDto.class) instanceof SimHealthDto(var status) && "UP".equals(status)));
        } catch (RuntimeException e) {
            log.debug("provider probe failed path={} cause={}", path, CauseChain.of(e));
            ok = false;
        }
        return new ProbeResult(ok, (System.nanoTime() - start) / 1_000_000);
    }

    private static <T> Verdict<T> byStatus(int http, Function<String, T> failure) {
        ProviderReason reason = http == 401 || http == 403 ? AUTH_REJECTED : http == 409 ? HTTP_409
            : http >= 500 ? HTTP_5XX : http >= 400 ? HTTP_4XX : UNEXPECTED_STATUS;
        return new Verdict<>(failure.apply(reason.name()), reason == AUTH_REJECTED ? API_KEY_HINT : null);
    }

    /** A 2xx only counts as acceptance when it echoes exactly what we asked for; otherwise the provider state is unknown. */
    private static Verdict<InitiationResult> accepted(ProviderPaymentRequest req, SimPaymentDto d) {
        Function<String, InitiationResult> indeterminate = InitiationResult.Indeterminate::new;
        if (d == null) return new Verdict<>(indeterminate.apply(UNREADABLE_BODY.name()), null);
        var problem = missingField(d).map(f -> new Verdict<>(indeterminate.apply(MISSING_FIELD.name()), "field=" + f))
            .or(() -> echoMismatch(d, req.merchantReference(), req.amountPaise(), req.currency())
                .map(f -> new Verdict<>(indeterminate.apply(ECHO_MISMATCH.name()), "field=" + f)))
            .or(() -> RecoveryEvidence.NONE.name().equals(d.recovery()) ? Optional.empty()
                : Optional.of(new Verdict<>(indeterminate.apply(RECOVERY_ON_INITIATION.name()), "recovery=" + sanitize(d.recovery()))));
        return problem.orElseGet(() -> new Verdict<>(new InitiationResult.Accepted(d.providerReference(), mapStatus(d.status())), null));
    }

    private static Verdict<LookupResult> found(String merchantReference, SimPaymentDto d) {
        Function<String, LookupResult> unavailable = LookupResult.Unavailable::new;
        if (d == null) return new Verdict<>(unavailable.apply(UNREADABLE_BODY.name()), null);
        var missing = missingField(d);
        if (missing.isPresent()) return new Verdict<>(unavailable.apply(MISSING_FIELD.name()), "field=" + missing.get());
        if (!merchantReference.equals(d.merchantReference()))
            return new Verdict<>(unavailable.apply(ECHO_MISMATCH.name()), "field=merchantReference");
        Optional<RecoveryEvidence> recovery = Arrays.stream(RecoveryEvidence.values()).filter(r -> r.name().equals(d.recovery())).findFirst();
        return recovery.<Verdict<LookupResult>>map(r -> new Verdict<>(new LookupResult.Found(new ProviderPaymentSnapshot(d.providerReference(),
                d.merchantReference(), d.amountPaise(), d.currency(), mapStatus(d.status()), r)), null))
            .orElseGet(() -> new Verdict<>(unavailable.apply(UNKNOWN_RECOVERY.name()), "recovery=" + sanitize(d.recovery())));
    }

    private static Optional<String> missingField(SimPaymentDto d) {
        Predicate<String> blank = s -> s == null || s.isBlank();
        if (blank.test(d.providerReference())) return Optional.of("providerReference");
        if (blank.test(d.merchantReference())) return Optional.of("merchantReference");
        if (d.amountPaise() == null) return Optional.of("amountPaise");
        if (blank.test(d.currency())) return Optional.of("currency");
        if (blank.test(d.status())) return Optional.of("status");
        if (blank.test(d.recovery())) return Optional.of("recovery");
        return Optional.empty();
    }

    private static Optional<String> echoMismatch(SimPaymentDto d, String merchantReference, long amountPaise, String currency) {
        if (!merchantReference.equals(d.merchantReference())) return Optional.of("merchantReference");
        if (d.amountPaise() != amountPaise) return Optional.of("amountPaise");
        if (!currency.equals(d.currency())) return Optional.of("currency");
        return Optional.empty();
    }

    /** Shared with the webhook inbox: one mapping of the provider's documented statuses. */
    public static ProviderStatus mapStatus(String s) {
        return switch (s) {
            case "PENDING" -> ProviderStatus.PENDING;
            case "SUCCEEDED" -> ProviderStatus.SUCCEEDED;
            case "FAILED" -> ProviderStatus.FAILED;
            default -> {
                log.warn("provider unknownStatus={} mapped to UNKNOWN", sanitize(s));
                yield ProviderStatus.UNKNOWN;     // never guess success
            }
        };
    }

    /** Timeout and transport failures win over parse failures: a body cut off mid-read is IO, not a bad payload. */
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

    private void logOutcome(String op, Object result, int http, String detail) {
        String reason = switch (result) {
            case InitiationResult.Rejected r -> r.reason();
            case InitiationResult.Indeterminate r -> r.reason();
            case LookupResult.Unavailable r -> r.reason();
            default -> null;
        };
        Level level = reason == null ? Level.DEBUG
            : reason.equals(ECHO_MISMATCH.name()) || (reason.equals(AUTH_REJECTED.name()) && authErrorDue()) ? Level.ERROR : Level.WARN;
        log.atLevel(level).log("provider op={} outcome={} reason={} http={}{}", op, result.getClass().getSimpleName(),
            reason == null ? "-" : reason, http == 0 ? "-" : http, detail == null ? "" : " " + detail);
    }

    private boolean authErrorDue() {
        long now = System.nanoTime(), next = nextAuthErrorAt.get();
        return now - next >= 0 && nextAuthErrorAt.compareAndSet(next, now + AUTH_ERROR_INTERVAL_NANOS);
    }

    private static String sanitize(String providerValue) {
        String s = providerValue.replaceAll("[^A-Za-z0-9_-]", "?");
        return s.length() > 32 ? s.substring(0, 32) : s;
    }
}
