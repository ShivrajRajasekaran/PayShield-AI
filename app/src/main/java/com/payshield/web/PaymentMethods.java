package com.payshield.web;

import com.payshield.payment.provider.PaymentProviders;
import com.payshield.payment.provider.razorpay.RazorpayPaymentProvider;
import com.payshield.payment.provider.razorpay.RazorpayProperties;
import org.springframework.stereotype.Component;

/**
 * What the pages call a payment method ({@code ${@payMethod...}} in templates): the provider an attempt actually used, or
 * the one new payments go to. A customer is never told "Simulation" for a real gateway payment, or vice versa.
 */
@Component("payMethod")
public class PaymentMethods {
    private final String defaultProvider; private final boolean razorpayTest;
    PaymentMethods(PaymentProviders providers, RazorpayProperties razorpay) {
        this.defaultProvider = providers.forNewPayments().name(); this.razorpayTest = razorpay.testMode();
    }

    /** @param provider an attempt's provider, or null for "where a new payment would go" */
    public String label(String provider) {
        return RazorpayPaymentProvider.NAME.equals(resolve(provider)) ? "UPI, card or netbanking · Razorpay" : "UPI · Simulation";
    }
    /** A short honesty badge (no real money moves), or null when the payment is real. */
    public String badge(String provider) {
        if (!RazorpayPaymentProvider.NAME.equals(resolve(provider))) return "Simulation";
        return razorpayTest ? "Test mode" : null;
    }
    /** One sentence for the sign-in page: what kind of money moves, and what PayShield never asks for. */
    public String notice() {
        String never = " PayShield never asks for a UPI PIN, OTP or bank password.";
        if (!RazorpayPaymentProvider.NAME.equals(defaultProvider))
            return "Demonstration only: payments are simulated. No real money moves, and PayShield never asks for a UPI PIN, OTP or bank password.";
        if (razorpayTest) return "Demonstration only: payments run in Razorpay test mode. No real money moves." + never;
        return "Payments are processed securely by Razorpay; your card and bank details go to Razorpay, not to us." + never;
    }
    /** The sign-in subtitle. */
    public String tagline() {
        return RazorpayPaymentProvider.NAME.equals(defaultProvider) ? "Top up your food app wallet with UPI, card or netbanking."
                                                                    : "Top up your food app wallet with a simulated UPI payment.";
    }
    private String resolve(String provider) { return provider == null ? defaultProvider : provider; }
}
