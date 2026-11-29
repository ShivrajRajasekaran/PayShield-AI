package com.payshield.payment;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** payment_requests: which request a customer's pay Idempotency-Key is bound to. Used only inside the pay transaction. */
@Repository
class PaymentRequests {
    enum Binding { NEW, REPLAY, CONFLICT }
    private final JdbcClient jdbc;
    PaymentRequests(JdbcClient jdbc) { this.jdbc = jdbc; }

    /**
     * NEW: this call bound the key (rolled back with the pay transaction if that fails). REPLAY: already bound to this
     * request. CONFLICT: bound to a different request. A concurrent binder of the same key (necessarily on another intent:
     * the caller holds this intent's lock) makes the insert wait for its commit; the re-read then sees its row.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    Binding bind(UUID customerId, String key, String requestHash, UUID intentId, Instant now) {
        var existing = boundHash(customerId, key);
        if (existing.isEmpty()) {
            int inserted = jdbc.sql("""
                insert into payment_requests(customer_id, idempotency_key, request_hash, intent_id, created_at) values (?,?,?,?,?)
                on conflict (customer_id, idempotency_key) do nothing""")
                .params(customerId, key, requestHash, intentId, Timestamp.from(now)).update();
            if (inserted == 1) return Binding.NEW;
            existing = boundHash(customerId, key);
        }
        return existing.orElseThrow().equals(requestHash) ? Binding.REPLAY : Binding.CONFLICT;
    }

    private Optional<String> boundHash(UUID customerId, String key) {
        return jdbc.sql("select request_hash from payment_requests where customer_id = ? and idempotency_key = ?")
            .params(customerId, key).query(String.class).optional();
    }
}
