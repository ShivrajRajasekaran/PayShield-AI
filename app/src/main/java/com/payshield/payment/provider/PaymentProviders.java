package com.payshield.payment.provider;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Every configured provider by name. New attempts go to {@code payshield.provider.default}; an existing attempt is always
 * looked up, re-sent and probed through the provider it was made with (its {@code provider} column), so switching the default
 * never strands an in-flight payment.
 */
@Component
public class PaymentProviders {
    private final Map<String, PaymentProvider> byName;
    private final PaymentProvider forNewPayments;

    PaymentProviders(List<PaymentProvider> providers, @Value("${payshield.provider.default:simupi}") String defaultName) {
        this.byName = providers.stream().collect(Collectors.toUnmodifiableMap(PaymentProvider::name, Function.identity()));
        this.forNewPayments = byName.get(defaultName);
        if (forNewPayments == null)
            throw new IllegalStateException("payshield.provider.default=" + defaultName + " is not a configured provider; configured: " + byName.keySet()
                + " (Razorpay needs payshield.provider.razorpay.enabled=true and its keys)");
    }

    /** The provider a new payment attempt is sent to. */
    public PaymentProvider forNewPayments() { return forNewPayments; }

    /** The provider an existing attempt was made with. */
    public PaymentProvider of(String name) {
        var p = byName.get(name);
        if (p == null) throw new IllegalStateException("no configured provider named " + name);
        return p;
    }

    public boolean has(String name) { return byName.containsKey(name); }
}
