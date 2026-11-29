package com.payshield.payment.provider;

import com.payshield.payment.state.ProviderStatus;

/** Provider-reported facts. Internal domain types only; provider DTOs stay inside the adapter. */
public record ProviderPaymentSnapshot(String providerReference, String merchantReference, long amountPaise, String currency,
                                      ProviderStatus status, RecoveryEvidence recovery) {}
