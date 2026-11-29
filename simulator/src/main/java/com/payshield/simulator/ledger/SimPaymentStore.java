package com.payshield.simulator.ledger;

import com.payshield.simulator.scenario.Scenario;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import org.springframework.stereotype.Component;

/** In-memory provider ledger (D4: the simulator is a test double; durability is the merchant's responsibility). */
@Component
public class SimPaymentStore {
    public sealed interface CreateResult {
        record Created(SimPayment p) implements CreateResult {}
        record Replayed(SimPayment p) implements CreateResult {}
        record Conflict(Reason reason) implements CreateResult {}
    }
    public enum Reason { IDEMPOTENCY_KEY_REUSED, MERCHANT_REFERENCE_IN_USE }

    private static final char[] ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    private final Map<String, SimPayment> byMerchantRef = new ConcurrentHashMap<>();
    private final Map<String, String> refByKey = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final Clock clock;

    SimPaymentStore(Clock clock) { this.clock = clock; }

    /** Serialised so check-then-insert across both maps is atomic; reads and status updates stay lock-free. */
    public synchronized CreateResult create(String key, String merchantRef, long amountPaise, String currency, String requestHash, Scenario scenario) {
        var existingRef = refByKey.get(key);
        if (existingRef != null) {
            var existing = byMerchantRef.get(existingRef);
            return existing.requestHash().equals(requestHash) ? new CreateResult.Replayed(existing) : new CreateResult.Conflict(Reason.IDEMPOTENCY_KEY_REUSED);
        }
        if (byMerchantRef.containsKey(merchantRef)) return new CreateResult.Conflict(Reason.MERCHANT_REFERENCE_IN_USE);
        var p = new SimPayment(newReference(), merchantRef, key, requestHash, amountPaise, currency, scenario,
            SimPayment.Status.PENDING, SimPayment.Recovery.NONE, clock.instant());
        byMerchantRef.put(merchantRef, p);
        refByKey.put(key, merchantRef);
        return new CreateResult.Created(p);
    }
    public Optional<SimPayment> find(String merchantRef) { return Optional.ofNullable(byMerchantRef.get(merchantRef)); }
    public Optional<SimPayment> update(String merchantRef, UnaryOperator<SimPayment> change) {
        return Optional.ofNullable(byMerchantRef.computeIfPresent(merchantRef, (k, v) -> change.apply(v)));
    }

    private String newReference() {
        var sb = new StringBuilder("SIM-");
        for (int i = 0; i < 10; i++) sb.append(ALPHABET[random.nextInt(ALPHABET.length)]);
        return sb.toString();
    }
}
