# §17 scenario coverage — traceability

Every row of spec §17 maps to automated tests that run in `./mvnw.cmd verify`.

**Test layers:**

| Layer | What it means |
|---|---|
| **Unit** | JUnit 5 / Mockito. No Spring and no database. |
| **IT** | Spring Boot Test + **Testcontainers PostgreSQL 17** (real constraints and locks) + **WireMock** as the provider. |
| **E2E** | `SimulatorE2EIT`: the **real simulator jar**, as a child process on a real port, sending real HMAC-signed webhooks to the app on a real port, against Testcontainers PostgreSQL. The simulator's magic amounts (D4) select each fault. |

| §17 scenario | Expected result | Tests |
|---|---|---|
| Normal payment | One confirmed payment and one wallet credit | E2E `normalPaymentIsConfirmedBySignedWebhookAndCreditedOnce` (also proves correlation id app → simulator → webhook → app) · IT `PaymentFlowIT.normalTopUpCreditsExactlyOnce` · IT `WebhookIT.aSignedSuccessIsStoredThenCreditsOnceWithoutSessionOrCsrf` |
| Degraded conditions before payment | Risk warning; customer can recheck according to policy | IT `RiskApiIT.aWarningCanBeRecheckedAfterTheCooldownAndReflectsRecoveredConditions` (warning → 429 within the cooldown → allowed recheck reflecting recovery) · IT `RiskApiIT.noTelemetryIsUnknownWithoutAScore`, `consecutiveMerchantFailuresBlockPayment` · IT `PaymentGateIT` (a HIGH/UNKNOWN warning cannot be skipped by calling the API) · Unit `RiskPolicyTest` |
| Healthy conditions then sudden provider fault | Prediction may miss it; reconciliation still resolves the case | IT `HealthyThenSuddenFaultIT` (real risk path says PAY → initiation 503 → VERIFYING → the reconciliation worker looks it up, credits once, case `RESOLVED:INITIATION_UNKNOWN`, no blind re-initiation) |
| Client disconnect after initiation | Existing intent remains queryable; no blind retry | E2E `timeoutAfterProviderAcceptanceWithAClientDisconnectNeverPaysTwice`. A real HTTP client gives up after 1 s while the server carries on. The intent is queryable through the customer's own session. A same-key retry is a replay (`Idempotent-Replayed: true`) and a new-key click joins the attempt: one initiation, one credit. · IT `PaymentIdempotencyIT.aRetriedRequestAfterAVerifiedFailureNeverChargesAgain` |
| Provider success but callback lost | Status polling discovers success and credits the wallet | E2E `aLostCallbackIsDiscoveredByPollingAndCredited` (₹x.01) · IT `ReconciliationIT.aLostCallbackIsRecoveredByPollingAndCreditedOnce` |
| Callback repeated concurrently | One credit only; duplicate events harmless | E2E `concurrentDuplicateCallbacksCreditOnce` (₹x.02: the simulator fires 3 copies concurrently; `delivery_count` 3, 1 credit) · IT `WebhookIT.concurrentDuplicateDeliveriesAreStoredOnceAndCreditOnce` (8 parallel) · IT `MonotonicStateIT.concurrentWebhookAndLookupSettlementsCreditOnce` |
| Callback arrives out of order | Valid state transitions prevent regression | E2E `anOutOfOrderCallbackCannotRegressASuccess` (₹x.03: stale pending `IGNORED`) · IT `WebhookIT.anOutOfOrderPendingCannotDowngradeAVerifiedSuccess` · IT `MonotonicStateIT` (17-row evidence-order matrix) · Unit `ProviderStatusTransitionsTest`, `WalletStatusTransitionsTest`, `PaymentAttemptTest` |
| Wallet DB failure after verified provider success | Credit remains pending; reconciliation retries safely | E2E `aWalletDbFailureAfterVerifiedSuccessIsRetriedSafely` (₹x.12) · IT `PaymentCreditFailureIT.aWalletDbFailureAfterAVerifiedSuccessIsRepairedByReconciliationExactlyOnce` (worker path, no provider call) and `failedCreditIsRetriedOnTheNextStatusCheckWithoutAProviderCall` · IT `MonotonicStateIT.theLedgerConstraintIsTheFinalBackstopAgainstADoubleCredit` · IT `WalletCreditConcurrencyIT` |
| Provider final failure | No wallet credit; retry only when appropriate | E2E `aFinalFailureCreditsNothingAndAllowsARetry` (₹x.07) · IT `PaymentFlowIT.rejectedInitiationAllowsANewAttempt`, `indeterminateInitiationLaterVerifiedFailedAllowsANewAttempt` · IT `PaymentRecoveryEvidenceIT.aFailedPaymentWithARefundPendingKeepsTheTopupBlocked` (not appropriate while a refund is under way) |
| Verified refund or reversal | Correct recovery state; no unbacked wallet credit | E2E `aVerifiedReversalCompensatesTheCreditOnce` (₹x.08), `aVerifiedRefundLeavesNoUnbackedCredit` (₹x.09) · IT `PaymentRecoveryEvidenceIT` (8 cases: compensating entry once, refund pending → refunded, stale evidence ignored, reversal exceeding balance escalates, escalated attempts move no money) · IT `ReconciliationIT` (refund-pending attempts stay due) |
| Invalid signature or mismatched amount | Reject/quarantine event; do not credit | E2E `anInvalidSignatureIsRejectedAndPollingStillSettles` (₹x.11), `aMismatchedAmountIsQuarantinedAndNeverCredited` (₹x.10) · IT `WebhookIT` (bad/missing/stale signature, replay window, amount mismatch, unknown reference, event-id reuse) · IT `PaymentFlowIT.lookupWithWrongAmountIsQuarantinedNotCredited` · Unit `WebhookSignatureVerifierTest` (cross-module vector) |
| Concurrent clicks on Pay | Same intent/attempt returned; no accidental duplicate initiation | E2E `concurrentPayClicksInitiateOncePerIntent` (8 parallel, real provider) · IT `PaymentFlowIT.concurrentPayClicksInitiateOnce` · IT `PaymentIdempotencyIT.concurrentRequestsWithOneKeyMakeOneAttemptAndOneProviderCall`, `concurrentReuseOfOneKeyAcrossTwoIntentsLetsExactlyOneWin` |
| Stale/unavailable risk model | Explicit unknown or safe fallback; no fabricated prediction | Unit `BudgetedRiskPredictorTest` (no model → labelled `rules-v1`; slow model → rules within budget; crashing model → rules) · Unit `RiskPolicyTest` · IT `HealthFeatureCollectorIT.staleTelemetryIsReportedNotScored` · IT `RiskApiIT.noTelemetryIsUnknownWithoutAScore` · risk-model `TribuoRiskPredictorTest` (integrity-checked artifact refuses a tampered model) |
| Worker restarts during reconciliation | Durable case is recovered after lease expiry | IT `ReconciliationIT.aWorkerThatDiesAfterClaimingIsReplacedOnceItsLeaseExpires` and `aWorkerThatDiesAfterCreditingButBeforeCompletingNeverCausesASecondCredit`. A new job instance stands in for a restarted process: it hands off while the dead lease runs, takes over after expiry, and the dead worker's late result is refused. · IT `anExpiredLeaseIsReclaimedAndTheStaleOwnerCannotComplete`, `concurrentWorkersClaimDisjointBatches`, `noRowLockIsHeldDuringTheProviderCall` |
| *(§17 note)* Timeout **after** provider acceptance | Not just before acceptance | E2E `timeoutAfterProviderAcceptanceWithAClientDisconnectNeverPaysTwice` (₹x.05: the simulator holds the reply 5 s against the app's 3 s read timeout; its success webhook lands while the initiation is still in flight, and the late timeout must not regress it) · IT `PaymentFlowIT.timeoutAfterAcceptanceIsSettledByLookupWithOneCredit` |

## Free-tier deployment brief — the 16 required scenarios

Every scenario asserts the API response **and** the database state (ledger entries, balances, attempt and case rows).

| # | Scenario | Tests |
|---|---|---|
| 1 | Successful payment | E2E `normalPaymentIsConfirmedBySignedWebhookAndCreditedOnce` · IT `PaymentFlowIT.normalTopUpCreditsExactlyOnce` |
| 2 | Bank debited but merchant balance not updated | E2E `aWalletDbFailureAfterVerifiedSuccessIsRetriedSafely`, `aLostCallbackIsDiscoveredByPollingAndCredited` · IT `PaymentCreditFailureIT` |
| 3 | Payment gateway timeout | E2E `timeoutAfterProviderAcceptanceWithAClientDisconnectNeverPaysTwice` · IT `PaymentFlowIT.timeoutAfterAcceptanceIsSettledByLookupWithOneCredit` |
| 4 | Network interruption | IT `HealthyThenSuddenFaultIT` (initiation 503 → verified by lookup) · IT `SimUpiPaymentProviderIT.lookupMapsFoundNotFoundAndUnavailable` · E2E client disconnect (#3) |
| 5 | Duplicate webhook | E2E `concurrentDuplicateCallbacksCreditOnce` · IT `WebhookIT.concurrentDuplicateDeliveriesAreStoredOnceAndCreditOnce` |
| 6 | Multiple payment button clicks | E2E `concurrentPayClicksInitiateOncePerIntent` · IT `PaymentIdempotencyIT` |
| 7 | Merchant server failure | IT **`DatabaseOutageIT`** (the merchant's database freezes mid-webhook: 503 + retry → exactly one credit) · IT `PaymentCreditFailureIT` |
| 8 | Application restart during payment | IT `ReconciliationIT.aWorkerThatDiesAfterClaimingIsReplacedOnceItsLeaseExpires`, `aWorkerThatDiesAfterCreditingButBeforeCompletingNeverCausesASecondCredit` |
| 9 | Delayed payment confirmation | E2E `aLostCallbackIsDiscoveredByPollingAndCredited` (confirmation only reaches the app 60 s later, by polling) · IT `ReconciliationIT.aLostCallbackIsRecoveredByPollingAndCreditedOnce` · the simulator's 90 s `PENDING_LONG` scenario is covered by benchmark D (10/10 correct), not by a `verify` test |
| 10 | Reconciliation after application suspension | IT **`ReconciliationIT.afterAnHourAsleepTheFirstRunOfTheWokenProcessSettlesWhatWasInFlightExactlyOnce`** · IT `PaymentFlowIT.providerNotFoundAfterTimeoutReinitiatesWithSameKey` (provider forgot an unconfirmed payment) |
| 11 | Verified refund | E2E `aVerifiedRefundLeavesNoUnbackedCredit` · IT `PaymentRecoveryEvidenceIT` |
| 12 | Concurrent reconciliation requests | IT `ReconciliationIT.concurrentWorkersClaimDisjointBatches`, `anExpiredLeaseIsReclaimedAndTheStaleOwnerCannotComplete` · IT `PaymentSafetyIT.overlappingVerificationsResendOnce` |
| 13 | Duplicate wallet credit prevention | IT `WalletCreditConcurrencyIT` · IT `MonotonicStateIT.theLedgerConstraintIsTheFinalBackstopAgainstADoubleCredit` |
| 14 | ML risk prediction under degraded conditions | IT `RiskApiIT` (warning, UNKNOWN without telemetry, hard outage) · Unit `BudgetedRiskPredictorTest` (slow or crashing model → labelled rules fallback) |
| 15 | Database connection interruption | IT **`DatabaseOutageIT`** · Unit `ApiExceptionHandlerTest.databaseUnavailableIs503WithRetryAfterAndIsAWarningNotAnError` |
| 16 | Invalid and unauthorized API requests | IT `SecurityIT`, `SecurityHardeningIT`, `WebhookIT` (bad/stale signatures) · IT **`ApiRateLimitIT`**, **`GuestAccessIT`** (isolation between guests, CSRF) |

## Security hardening (pre-release audit)

| Threat | Expected behaviour | Tests |
|---|---|---|
| Password guessing | 5 free failures, then a 30 s cooldown doubling to 15 min; the right password is refused while it lasts; unknown emails throttled identically; bounded memory | Unit `LoginThrottleTest` · IT `LoginFlowIT.repeatedFailuresLockTheAccountTemporarily`, `unknownEmailIsThrottledLikeARealOne` |
| Unauthenticated webhook spam | Refused deliveries are purged after the retention window (7 days) | IT `WebhookIT.refusedDeliveriesArePurgedAfterTheRetentionWindow` |

## Razorpay provider

Razorpay's API is played by WireMock; the same rules as the simulator apply (one credit, monotonic state, no lock across HTTP).

| Behaviour | Tests |
|---|---|
| Pay creates an order (Basic auth, amount and receipt echoed); Checkout gets only the public key id and that order, owner-only | IT `RazorpayFlowIT.payCreatesAnOrderAndCheckoutGetsOnlyThePublicKeyAndThatOrder`, `checkoutIsOwnerOnly` |
| The browser callback is a trigger: credit only after Razorpay reports **captured**; an authorization alone stays pending | IT `RazorpayFlowIT.validCheckoutCallbackCreditsOnlyAfterRazorpaySaysCaptured`, `aValidSignatureIsNotEnoughWhileRazorpayOnlyHasAnAuthorization` |
| Forged signatures, another order's id, the key secret used as webhook secret, a body changed after signing: refused, Razorpay not asked | IT `RazorpayFlowIT.forgedOrMismatchedCheckoutCallbacksAreRefusedWithoutAskingRazorpay`, `unsignedOrWronglySignedWebhooksAreRefusedAndChangeNothing` · Unit `RazorpaySignaturesTest` |
| Signed webhooks: redelivery and a second event type for the same order credit once; an unknown order is quarantined | IT `RazorpayFlowIT.signedWebhookCreditsOnceAndDuplicatesAreHarmless`, `webhookForAnOrderWeNeverMadeIsQuarantinedNotCredited` |
| An unpaid order fails only after the 20-minute window; a Razorpay outage never fails a payment | IT `RazorpayFlowIT.anOrderNobodyPaysFailsOnlyAfterTheAbandonWindowAndNoMoneyMoves`, `razorpayOutageLeavesThePaymentPendingNeverFailed` · Unit `RazorpayStatusMappingTest` |
| Top-up pages alone allow Razorpay's script and frame (still no inline script) and name the real method ("Test mode") | IT `RazorpayFlowIT.topupPageAllowsRazorpayCheckoutAndSaysWhatTheCustomerIsUsing` |

## Mutation check

Several of these tests passed on their first run because the behaviour already existed. To prove they can fail, two mutations were applied and then reverted (2026-11-28):

| Mutation | Test that caught it |
|---|---|
| Claimer ignores leases | `aWorkerThatDiesAfterClaimingIsReplacedOnceItsLeaseExpires` |
| Case opener skips CREDIT_EXCEPTION | `aWalletDbFailureAfterAVerifiedSuccessIsRepairedByReconciliationExactlyOnce` |

## Running

- `./mvnw.cmd verify` runs everything. The reactor builds the simulator before the app, so the E2E always uses the freshly built simulator.
- A lone `-pl app` run without that jar **skips** `SimulatorE2EIT` with a message; it never fails it.
- Simulator log of the E2E run: `app/target/simulator-e2e.log`.
