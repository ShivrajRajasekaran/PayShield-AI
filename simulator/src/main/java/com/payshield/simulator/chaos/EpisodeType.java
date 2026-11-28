package com.payshield.simulator.chaos;

/** Incident kinds (D4 layer 3). Each degrades one observable signal; overlapping episodes compound. */
public enum EpisodeType { MERCHANT_LATENCY, MERCHANT_ERRORS, PROVIDER_LATENCY, PROVIDER_TIMEOUT_BURST, CALLBACK_LOSS, CLIENT_NETWORK }
