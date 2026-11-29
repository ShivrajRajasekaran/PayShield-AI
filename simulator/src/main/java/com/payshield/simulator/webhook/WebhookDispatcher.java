package com.payshield.simulator.webhook;

import com.payshield.simulator.config.SimProperties;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** Delivers signed webhooks. Logs event id, type and status only: never the body, the signature or the secret. */
@Component
public class WebhookDispatcher {
    static final int MAX_RETRIES = 3;
    /** Outbound HTTP requests in flight at once, across all payments (backoff sleeps hold no permit). */
    static final int MAX_CONCURRENT = 16;
    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);
    private final RestClient client; private final JsonMapper json; private final SimProperties props; private final Clock clock;
    private final Semaphore permits;

    @Autowired
    WebhookDispatcher(RestClient.Builder builder, JsonMapper json, SimProperties props, Clock clock) { this(builder, json, props, clock, MAX_CONCURRENT); }

    WebhookDispatcher(RestClient.Builder builder, JsonMapper json, SimProperties props, Clock clock, int maxConcurrent) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.client = builder.requestFactory(factory).build(); this.json = json; this.props = props; this.clock = clock;
        this.permits = new Semaphore(maxConcurrent, true);
    }

    /**
     * Sends once, then retries up to {@value #MAX_RETRIES} times on 5xx/IO (never on 4xx) with scaled linear backoff,
     * jittered ±20 %. The body bytes are serialised once and every attempt is signed over exactly those bytes.
     * `secret` is a parameter so the BAD_SIGNATURE scenario can sign with a wrong key.
     */
    public void send(WebhookEvent event, String secret) {
        byte[] body;
        try { body = json.writeValueAsBytes(event); }
        catch (RuntimeException e) {
            // exception class only: a serialisation message may quote payload values
            log.error("webhook event={} type={} not serialisable error={}", event.eventId(), event.type(), e.getClass().getSimpleName());
            return;
        }
        for (int attempt = 1; attempt <= 1 + MAX_RETRIES; attempt++) {
            if (attempt > 1 && !sleep(jittered(props.scaled(Duration.ofSeconds(2L * (attempt - 1))), ThreadLocalRandom.current().nextDouble()))) {
                log.warn("webhook abandoned (interrupted) event={} type={} attempts={}", event.eventId(), event.type(), attempt - 1);
                return;
            }
            try {
                permits.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("webhook abandoned (interrupted) event={} type={} attempts={}", event.eventId(), event.type(), attempt - 1);
                return;
            }
            try {
                var status = client.post().uri(props.webhookUrl()).contentType(MediaType.APPLICATION_JSON)
                    .header("PayShield-Signature", WebhookSigner.header(secret, clock.instant().getEpochSecond(), body))
                    .headers(h -> { String cid = MDC.get("correlationId"); if (cid != null && cid.matches("[A-Za-z0-9-]{8,64}")) h.set("X-Correlation-Id", cid); })
                    .body(body).retrieve().onStatus(s -> true, (req, res) -> {}).toBodilessEntity().getStatusCode();
                log.info("webhook event={} type={} attempt={} status={}", event.eventId(), event.type(), attempt, status.value());
                if (!status.is5xxServerError()) return;
            } catch (RuntimeException e) {
                log.warn("webhook event={} type={} attempt={} failed error={}", event.eventId(), event.type(), attempt, e.getClass().getSimpleName());
            } finally {
                permits.release();
            }
        }
        log.warn("webhook event={} type={} abandoned after {} attempts", event.eventId(), event.type(), 1 + MAX_RETRIES);
    }

    /** base × [0.8, 1.2) for unit in [0, 1). */
    static Duration jittered(Duration base, double unit) { return Duration.ofNanos(Math.round(base.toNanos() * (0.8 + 0.4 * unit))); }

    /** False when interrupted; the interrupt flag stays set for the caller's executor. */
    private static boolean sleep(Duration d) {
        try { Thread.sleep(d); return true; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }
}
