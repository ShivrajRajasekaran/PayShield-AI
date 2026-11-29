package com.payshield.payment;

import com.payshield.payment.provider.SimUpiProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Fails startup on inconsistent timing: the re-send lease ({@code not-found-grace}) must outlast the provider call it
 * guards with margin, or a second verifier could re-send while the first is still waiting for its answer.
 */
@Configuration(proxyBeanMethods = false)
class PaymentTimingCheck {
    PaymentTimingCheck(PaymentProperties payment, SimUpiProperties provider) {
        var callDeadline = provider.connectTimeout().plus(provider.readTimeout());
        if (payment.notFoundGrace().compareTo(callDeadline.multipliedBy(2)) < 0)
            throw new IllegalStateException("payshield.payment.not-found-grace (" + payment.notFoundGrace() + ") must be at least 2 x "
                + "(payshield.provider.simupi.connect-timeout + payshield.provider.simupi.read-timeout) = " + callDeadline.multipliedBy(2));
    }
}
