package com.payshield.payment.provider;

/** Serialised as the provider request body: {@code amountPaise} is a JSON integer, never a string or a decimal. */
public record ProviderPaymentRequest(String merchantReference, long amountPaise, String currency) {}
