package com.payshield.payment.provider;

import com.payshield.payment.state.ProviderStatus;
import java.net.http.HttpClient;
import java.util.Arrays;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;

/**
 * SimUPI HTTP adapter. Every call is bounded by the connect/read timeouts and every failure is folded into an honest
 * result: anything short of a readable, self-consistent 2xx is Indeterminate/Unavailable, never success or refusal.
 * Pure HTTP — holds no DB transaction or lock, and refuses to run inside one (no locks across network calls).
 * Logs carry operation, outcome, HTTP status and exception class only: never the key, headers or bodies.
 */
@Component
public class SimUpiPaymentProvider implements PaymentProvider {
    private static final Logger log = LoggerFactory.getLogger(SimUpiPaymentProvider.class);

    /** Wire shape; boxed so a missing field is detectable instead of silently defaulting to 0. */
    record SimPaymentDto(String providerReference, String merchantReference, Long amountPaise, String currency, String status, String recovery) {}
    record SimHealthDto(String status) {}

    private final RestClient client;

    SimUpiPaymentProvider(RestClient.Builder builder, SimUpiProperties props) {
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(props.connectTimeout()).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(props.readTimeout());
        this.client = builder.baseUrl(props.baseUrl().toString()).requestFactory(factory)
            .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + props.apiKey())
            .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE).build();
    }

    @Override public String name() { return "simupi"; }

    @Override
    public InitiationResult initiate(ProviderPaymentRequest request, String idempotencyKey) {
        assertNoTransaction();
        try {
            return client.post().uri("/sim/v1/payments").header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON).body(request)
                .exchange((req, res) -> {
                    int code = res.getStatusCode().value();
                    InitiationResult result = switch (code) {
                        case 200, 201 -> accepted(request, res.bodyTo(SimPaymentDto.class));
                        case 400, 422 -> new InitiationResult.Rejected("HTTP_" + code);
                        default -> new InitiationResult.Indeterminate("HTTP_" + code);
                    };
                    logOutcome("initiate", result, code);
                    return result;
                });
        } catch (RuntimeException e) {
            logFailure("initiate", "Indeterminate", e);
            return new InitiationResult.Indeterminate(causeOf(e));
        }
    }

    @Override
    public LookupResult lookup(String merchantReference) {
        assertNoTransaction();
        try {
            return client.get().uri("/sim/v1/payments/{ref}", merchantReference).exchange((req, res) -> {
                int code = res.getStatusCode().value();
                LookupResult result = switch (code) {
                    case 200 -> found(merchantReference, res.bodyTo(SimPaymentDto.class));
                    case 404 -> new LookupResult.NotFound();
                    default -> new LookupResult.Unavailable("HTTP_" + code);
                };
                logOutcome("lookup", result, code);
                return result;
            });
        } catch (RuntimeException e) {
            logFailure("lookup", "Unavailable", e);
            return new LookupResult.Unavailable(causeOf(e));
        }
    }

    @Override public ProbeResult probeHealth() { return probe("/sim/v1/health"); }
    @Override public ProbeResult probeMerchant() { return probe("/sim/v1/merchant/ping"); }

    private ProbeResult probe(String path) {
        long start = System.nanoTime();
        boolean ok;
        try {
            ok = Boolean.TRUE.equals(client.get().uri(path).exchange((req, res) -> res.getStatusCode().is2xxSuccessful()
                && res.bodyTo(SimHealthDto.class) instanceof SimHealthDto(var status) && "UP".equals(status)));
        } catch (RuntimeException e) {
            log.debug("provider probe failed path={} cause={}", path, causeOf(e));
            ok = false;
        }
        return new ProbeResult(ok, (System.nanoTime() - start) / 1_000_000);
    }

    /** A 2xx only counts as acceptance when it echoes exactly what we asked for; otherwise the provider state is unknown. */
    private static InitiationResult accepted(ProviderPaymentRequest req, SimPaymentDto d) {
        if (d == null || isBlank(d.providerReference()) || d.status() == null || !req.merchantReference().equals(d.merchantReference())
                || !Long.valueOf(req.amountPaise()).equals(d.amountPaise()) || !req.currency().equals(d.currency()))
            return new InitiationResult.Indeterminate("UNEXPECTED_BODY");
        return new InitiationResult.Accepted(d.providerReference(), mapStatus(d.status()));
    }

    private static LookupResult found(String merchantReference, SimPaymentDto d) {
        if (d == null || isBlank(d.providerReference()) || !merchantReference.equals(d.merchantReference()) || d.amountPaise() == null
                || d.currency() == null || d.status() == null || d.recovery() == null)
            return new LookupResult.Unavailable("UNEXPECTED_BODY");
        Optional<RecoveryEvidence> recovery = Arrays.stream(RecoveryEvidence.values()).filter(r -> r.name().equals(d.recovery())).findFirst();
        if (recovery.isEmpty()) {
            // Unrecognised money-movement evidence (e.g. a new CHARGEBACK) must not be read as NONE.
            log.warn("provider op=lookup outcome=Unavailable unknownRecovery={}", sanitize(d.recovery()));
            return new LookupResult.Unavailable("UNKNOWN_RECOVERY");
        }
        return new LookupResult.Found(new ProviderPaymentSnapshot(d.providerReference(), d.merchantReference(), d.amountPaise(),
            d.currency(), mapStatus(d.status()), recovery.get()));
    }

    static ProviderStatus mapStatus(String s) {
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

    private static void logOutcome(String op, Object result, int http) {
        String outcome = result.getClass().getSimpleName();
        if (http == 401 || http == 403)
            log.error("provider op={} outcome={} http={}: credentials rejected, check payshield.provider.simupi.api-key (SIM_API_KEY)", op, outcome, http);
        else if (result instanceof InitiationResult.Accepted || result instanceof LookupResult.Found || result instanceof LookupResult.NotFound)
            log.debug("provider op={} outcome={} http={}", op, outcome, http);
        else log.warn("provider op={} outcome={} http={}", op, outcome, http);
    }

    private static void logFailure(String op, String outcome, RuntimeException e) {
        log.warn("provider op={} outcome={} cause={}", op, outcome, causeOf(e));
    }

    /** Class names only: exception messages can quote response bodies (Jackson) or URLs. */
    private static String causeOf(Throwable e) { return NestedExceptionUtils.getMostSpecificCause(e).getClass().getSimpleName(); }

    private static String sanitize(String providerValue) {
        String s = providerValue.replaceAll("[^A-Za-z0-9_-]", "?");
        return s.length() > 32 ? s.substring(0, 32) : s;
    }

    private static boolean isBlank(String s) { return s == null || s.isBlank(); }

    private static void assertNoTransaction() {
        Assert.state(!TransactionSynchronizationManager.isActualTransactionActive(), "provider calls must not run inside a transaction");
    }
}
