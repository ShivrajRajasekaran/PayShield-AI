package com.payshield.webhook;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;

/**
 * Deliveries that were refused (unauthenticated, malformed, event id reused). Kept out of provider_events so a forged
 * event id can never occupy (provider, event_id). Body hash + reason code only: never the body or the signature.
 * Anyone can produce these rows, so they are kept for {@code payshield.webhook.rejection-retention} only.
 */
@Repository
class WebhookRejections {
    static final int PURGE_BATCH = 10_000;
    private static final Logger log = LoggerFactory.getLogger(WebhookRejections.class);
    private final JdbcClient jdbc; private final WebhookProperties props; private final Clock clock;

    WebhookRejections(JdbcClient jdbc, WebhookProperties props, Clock clock) { this.jdbc = jdbc; this.props = props; this.clock = clock; }

    void record(String provider, String reason, String payloadHash, Instant now) {
        jdbc.sql("insert into webhook_rejections(id, provider, received_at, reason, payload_hash) values (?,?,?,?,?)")
            .params(UUID.randomUUID(), provider, Timestamp.from(now), reason, payloadHash).update();
    }

    /** Deletes refusals older than the retention window, in bounded batches (short transactions, no long table lock). */
    @Scheduled(fixedDelayString = "${payshield.webhook.rejection-purge-interval:1h}", initialDelayString = "${payshield.webhook.rejection-purge-interval:1h}")
    void purgeExpired() {
        var cutoff = Timestamp.from(clock.instant().minus(props.rejectionRetention()));
        int total = 0, deleted;
        do {
            deleted = jdbc.sql("""
                delete from webhook_rejections where id in
                  (select id from webhook_rejections where received_at < ? order by received_at limit ?)""")
                .params(cutoff, PURGE_BATCH).update();
            total += deleted;
        } while (deleted == PURGE_BATCH);
        if (total > 0) log.info("webhook rejections purged count={}", total);
    }
}
