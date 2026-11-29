package com.payshield.webhook;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * provider_events, the durable inbox: an authenticated event is persisted BEFORE it is processed, and (provider, event_id)
 * makes delivery idempotent. Every statement is its own short autocommit transaction: no row lock outlives a statement.
 */
@Repository
class ProviderEventStore {
    enum Status { RECEIVED, PROCESSED, IGNORED, QUARANTINED, FAILED }
    /** {@code inserted}: this delivery created the row (delivery_count is 1 only for the inserting statement). */
    record Stored(UUID id, boolean inserted, Status status, String payloadHash) {}

    private final JdbcClient jdbc;
    ProviderEventStore(JdbcClient jdbc) { this.jdbc = jdbc; }

    /** Insert, or count one more delivery of an existing event and return it as stored. One atomic statement. */
    Stored upsert(String provider, ProviderWebhook e, UUID attemptIdOrNull, String payloadHash, Instant now) {
        return upsert(provider, e.eventId(), e.type(), e.occurredAt(), attemptIdOrNull, payloadHash, now);
    }

    /** Field form, for providers whose events are not the simulator's DTO (e.g. Razorpay: event id from a header). */
    Stored upsert(String provider, String eventId, String type, Instant occurredAtOrNull, UUID attemptIdOrNull, String payloadHash, Instant now) {
        return jdbc.sql("""
            insert into provider_events(id, provider, event_id, attempt_id, event_type, occurred_at, received_at, payload_hash, processing_status)
            values (:id, :provider, :eventId, :attempt, :type, :occurred, :received, :hash, 'RECEIVED')
            on conflict (provider, event_id) do update set delivery_count = provider_events.delivery_count + 1
            returning id, delivery_count = 1, processing_status, payload_hash""")
            .param("id", UUID.randomUUID()).param("provider", provider).param("eventId", eventId).param("attempt", attemptIdOrNull)
            .param("type", type).param("occurred", occurredAtOrNull == null ? null : Timestamp.from(occurredAtOrNull))
            .param("received", Timestamp.from(now)).param("hash", payloadHash)
            .query((rs, i) -> new Stored(rs.getObject(1, UUID.class), rs.getBoolean(2), Status.valueOf(rs.getString(3)), rs.getString(4)))
            .single();
    }

    /**
     * Takes the processing lease when the event is unsettled (RECEIVED/FAILED) and nobody holds an unexpired lease.
     * Exactly one concurrent caller wins: the UPDATE re-checks the predicate on the row it locked.
     */
    boolean claim(UUID id, Instant now, Instant until) {
        return jdbc.sql("""
            update provider_events set claimed_until = :until
             where id = :id and processing_status in ('RECEIVED', 'FAILED') and (claimed_until is null or claimed_until <= :now)""")
            .param("until", Timestamp.from(until)).param("id", id).param("now", Timestamp.from(now)).update() == 1;
    }

    /** Settles the event and releases the lease. {@code note} is a code (≤ 64 chars), never provider text. */
    void mark(UUID id, Status status, String note) {
        jdbc.sql("update provider_events set processing_status = ?, processing_note = ?, claimed_until = null where id = ?")
            .params(status.name(), note, id).update();
    }
}
