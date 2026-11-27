# PayShield AI

## Real-Time UPI Payment Confirmation Risk Prediction and Intelligent Reconciliation

**Document type:** Project proposal, software requirements and Java implementation blueprint  
**Implementation:** Java 21 + Spring Boot, modular monolith  
**Primary use case:** Food application wallet top-ups using UPI  
**Scope:** Independent student project; no fraud-tracing or unrelated banking modules  
**Status:** Proposed architecture and MVP plan; not a deployed or validated system

---

## 1. Executive summary

PayShield AI addresses a common digital payment problem: a customer attempts to add money to a food application's wallet using UPI, the bank account is debited, but the food application does not reflect the payment. The customer may not know whether to wait, retry, contact support or request a refund.

The proposed Java application provides a pre-payment health assessment using observable network conditions, merchant service health and recent payment-provider outcomes. It estimates the risk that a payment will not be confirmed by the merchant within a defined time window, explains the warning, and lets the customer recheck or proceed when appropriate. After payment initiation, a deterministic transaction-state and reconciliation engine verifies authoritative payment records, credits the wallet exactly once for eligible successful payments, and tracks unresolved cases until confirmation, reversal, refund or escalation.

**Core workflow:** Predict → Warn → Initiate → Monitor → Verify → Reconcile → Resolve.

The initial implementation uses a simulated food app, payment gateway and bank ledger. It does not access actual NPCI or bank infrastructure, collect UPI PINs, move real money or promise that every failure can be predicted.

## 2. Background and problem statement

### Real-world example

A customer initiates a ₹500 top-up. The payment provider processes the transfer, but a timeout, missing callback or merchant database error prevents the food app from updating its wallet balance. A user who sees an unchanged balance may make another payment or contact the accounts office. If the payment reached the merchant's collection account, the accounts team may eventually locate it and credit the wallet or initiate a refund.

An unchanged app balance does **not** prove the transaction failed. A client-side timeout also does not establish whether a payment was debited, credited or settled. These statuses must be verified separately.

### Formal problem statement

Develop a Java-based intelligent payment reliability platform that estimates the risk of delayed or missing UPI payment confirmation before a food application wallet top-up is initiated. The platform shall use observable service health and historical transaction outcomes to generate explainable risk warnings. It shall track payment attempts, verify provider status, detect discrepancies between payment records and the merchant wallet ledger, and reconcile eligible transactions while reducing duplicate payment attempts and wallet credits.

### Objectives

1. Warn customers about observable degraded payment conditions before payment.
2. Predict the probability of merchant confirmation missing a configurable time window.
3. Distinguish technical timeouts, pending payments, verified failures and successful but uncredited payments.
4. Prevent accidental duplicate payment initiation for the same unresolved top-up intent.
5. Ensure a confirmed payment cannot credit the merchant wallet twice.
6. Provide clear customer status, a reconciliation queue and an auditable support record.
7. Compare ML performance with a simple rule-based health checker.

## 3. Pain points and root causes

| WH question | Answer |
|---|---|
| What happens? | The user's account may be debited while the food app balance remains unchanged. |
| Why does it happen? | Communication disruption, provider timeout, missing callback, merchant service failure or inconsistent records. |
| Who is affected? | Customers, merchant support, merchant engineering and payment operations. |
| When does it happen? | During payment authorization, provider notification, wallet credit or later reconciliation. |
| Where does it happen? | At boundaries between the customer app, payment provider and merchant backend. |
| Which payments are at risk? | Attempts exposed to degraded services or confirmation delays; healthy services can still fail unexpectedly. |
| How can it be reduced? | Observable health checks, prediction, verified status retrieval, idempotency and automated reconciliation. |

| Failure mode | What PayShield can do |
|---|---|
| Unstable client network | Use app-to-backend timing and failed requests as observable signals; advise a recheck. |
| Slow merchant service | Detect abnormal health-probe response times and recent errors. |
| Payment-provider degradation | Use permitted status feeds or historical provider responses; otherwise mark health unknown. |
| Missing payment callback | Schedule provider status verification. |
| Wallet database write failure | Retry a verified, idempotent wallet-credit operation. |
| Duplicate callback or retry | Deduplicate provider events and enforce unique financial references. |
| Bank debit but uncertain outcome | Display pending/verification required until an authoritative status is available. |

## 4. Existing approaches and proposed differentiation

| Existing approach | Strength | Opportunity for this prototype |
|---|---|---|
| Payment status tracking | Shows known provider status | Add an explainable warning before initiating payment. |
| Gateway webhooks | Notify merchant of payment updates | Recover missing notifications with bounded status checks. |
| Merchant reconciliation | Matches payment and ledger records | Present verified mismatch status to customers and support teams. |
| Health monitoring | Identifies degraded services | Combine observable signals into a customer-facing health assessment. |
| Automatic reversals/refunds | Resolves applicable failures | Track pending recovery and avoid implying that a refund is already complete. |
| Idempotent payment APIs | Reduce duplicate operations | Apply idempotency across intent, provider initiation, callbacks and wallet credits. |

These approaches already exist in the industry. PayShield's **proposed differentiation** is a focused integration of pre-payment risk, customer-friendly uncertainty handling and merchant-side reconciliation in a single workflow. This is not a claim of worldwide novelty. The project must show measurable benefit over a rule-based warning system and standard reconciliation.

## 5. Scope and assumptions

### In scope (MVP)

- Food app wallet top-up UI and customer transaction history.
- Real or simulated app-to-backend health probes, simulated payment-service telemetry.
- Java-native ML training/inference and rule-based fallback.
- Simulated UPI payment provider with configurable fault scenarios.
- Payment state machine, webhook handling, status lookup, duplicate-credit protection.
- PostgreSQL ledger, reconciliation scheduler, customer status updates and admin queue.
- Synthetic dataset, model evaluation and automated failure-injection tests.

### Out of scope

- Integration into PhonePe, Google Pay or an actual bank without authorization.
- Direct access to private NPCI infrastructure or a customer's bank ledger.
- Fraud/AML detection, fund-flow tracking or account takeover detection.
- Guaranteed payment success, autonomous real refunds or formal regulatory filings.
- Production-grade real-money wallet issuance and regulatory compliance certification.

**Assumptions:** The food app is the merchant and controls its own wallet database. An authorized provider would supply payment references, status and refund capabilities in a real deployment. Synthetic data is sufficient to test mechanics, not to prove real-world predictive accuracy.

## 6. Functional requirements

| ID | Requirement |
|---|---|
| FR-01 | Create an immutable top-up intent with customer, amount, currency and unique ID. |
| FR-02 | Collect timestamped, observable health signals and mark missing or stale inputs. |
| FR-03 | Return risk score, level, explanation, expiry and model version before payment. |
| FR-04 | Allow recheck or informed continuation when policy permits; do not initiate on hard service outages. |
| FR-05 | Initiate an idempotent simulated payment attempt and store a stable provider reference. |
| FR-06 | Validate, persist and deduplicate incoming payment notifications. |
| FR-07 | Verify provider status before wallet credit; compare amount, currency and intent reference. |
| FR-08 | Credit a wallet exactly once for each eligible verified payment. |
| FR-09 | Detect unresolved payment/ledger mismatches and schedule reconciliation. |
| FR-10 | Prevent accidental new payment attempts for the same unresolved intent. |
| FR-11 | Display pending, confirmed, failed, reversed or refunded status only when supported by evidence. |
| FR-12 | Provide an admin reconciliation queue, case history and exportable support report. |
| FR-13 | Store prediction metadata, state transitions and reconciliation outcomes for evaluation and audit. |

### Non-functional requirements

- Secure authentication and role-based authorization; customers see only their own transactions.
- Use exact currency arithmetic, transactional writes, idempotency and durable event handling.
- Risk prediction must have bounded latency and a safe fallback.
- No real card data, PINs, OTPs or banking credentials in the prototype.
- Logs must avoid sensitive identifiers and secrets; use correlation IDs.
- The app must remain useful when the risk model is unavailable: report unavailable/unknown rather than claim low risk.
- Every wallet credit, refund state and admin action must be traceable.

## 7. Java technology stack

| Layer | Technology | Purpose |
|---|---|---|
| Language | Java 21 LTS | Backend, business logic and ML integration |
| Application framework | Spring Boot (compatible maintained release) | Modular application, REST services and configuration |
| API layer | Spring Web MVC + Jakarta Bean Validation | JSON endpoints and request validation |
| UI | Thymeleaf + Bootstrap + vanilla JavaScript | Food app screens and admin dashboard without a separate frontend build |
| Persistence | Spring Data JPA + PostgreSQL | Payment intents, attempts, wallet ledger, events and cases |
| Migrations | Flyway | Version-controlled schema |
| Security | Spring Security | Authentication, ownership checks, admin authorization |
| Scheduling | Spring Task / `@Scheduled` | Reconciliation jobs with database-backed work claiming |
| HTTP client | Spring RestClient | Provider adapter with bounded timeouts |
| Resilience | Resilience4j (optional) | Circuit breaker and bounded retry for safe status queries |
| Machine learning | Tribuo (Java) | Train and evaluate logistic regression; optional supported tree ensemble |
| Observability | Spring Boot Actuator + Micrometer | Health indicators, timings, counters |
| Build | Maven | Dependencies, tests, executable JAR |
| Testing | JUnit 5, Mockito, Spring Boot Test, Testcontainers, WireMock | Unit, database integration and provider fault testing |
| Deployment | Docker Compose | Repeatable application and database setup |

**Why a modular monolith?** A student team can ship one deployable service, share a transactional database and avoid premature microservices. Keep the simulated gateway as a separate test service or process to model network failures. Kafka, Redis and a separate ML service are not required for the MVP.

Choose mutually compatible dependency versions using Spring Initializr and verify the Tribuo, Java and Spring compatibility matrix before implementation. No dependency versions are asserted as the latest in this proposal.

## 8. Architecture

```mermaid
flowchart TD
    U[Food app customer] --> UI[Thymeleaf payment UI]
    UI --> API[Spring MVC controllers]
    API --> R[Pre-payment Risk Service]
    H[Observable health probes and recent outcomes] --> R
    R --> ML[Java ML model or rule fallback]
    ML --> R
    R --> UI
    API --> P[Payment Orchestrator]
    P --> G[Simulated Payment Provider]
    G --> W[Verified Webhook Inbox]
    W --> S[Payment State Service]
    P --> DB[(PostgreSQL)]
    S --> DB
    S --> L[Wallet Ledger Service]
    L --> DB
    J[Reconciliation Scheduler] --> G
    J --> S
    J --> DB
    DB --> A[Customer Status and Admin Queue]
    A --> UI
```

The payment provider is a separate trust boundary. Its simulator owns an independent simulated bank ledger and provider status store. The merchant application owns the wallet ledger. A provider debit, provider confirmation, merchant wallet credit and settlement are distinct facts.

### Modules

| Module | Responsibility |
|---|---|
| `identity` | Customer/admin authentication and authorization |
| `wallet` | Wallet balance, immutable ledger entries and idempotent credits |
| `risk` | Feature collection, ML inference, rules, explanations and risk snapshots |
| `payment` | Top-up intent, provider adapter, initiation and transaction state |
| `webhook` | Signature checks, replay protection, durable callback inbox |
| `reconciliation` | Status polling, mismatch detection, work leasing and escalation |
| `support` | Case dashboard, audit timeline and evidence export |
| `simulator` | Separate mock provider with deterministic failure scenarios |

## 9. End-to-end workflow

### Phase A — Pre-payment assessment

1. Customer signs in and enters ₹500 for a wallet top-up.
2. Backend creates a top-up intent and collects fresh health features.
3. Risk model returns score, reason codes and model version. Hard outages and stale inputs are handled by separate rules.
4. UI shows low, medium, high or unknown risk. Low risk means conditions appear favourable; it is not a success guarantee.
5. Customer rechecks or proceeds. Backend revalidates expired assessments and hard availability rules before initiation.

### Phase B — Payment initiation

1. Lock the intent briefly and persist the payment attempt with a stable idempotency key.
2. Initiate the provider request outside the database transaction, using the same reference on safe retries.
3. Persist the provider response. A request timeout produces an unknown/pending state, not a verified failure.
4. Never retry a non-idempotent initiation blindly; query the provider by reference before deciding whether another attempt is safe.

### Phase C — Confirmation and wallet credit

1. Provider sends a signed notification or a status lookup yields an authoritative response.
2. Verify signature where applicable, identity, reference, amount and currency. Persist the incoming event before processing it.
3. Apply allowed state transitions; duplicated/out-of-order events cannot downgrade a verified success to pending.
4. For verified eligible success, post the wallet ledger credit and update wallet-credit state in the same database transaction.
5. Send the user an updated status. A successful payment with a missing wallet credit remains a reconciliation mismatch.

### Phase D — Reconciliation and recovery

1. Scheduled job claims unresolved attempts from the database.
2. Fetch provider status with bounded timeouts and backoff; use the last verified state if a query fails.
3. If success is confirmed, retry the missing wallet credit idempotently.
4. If failure, reversal or refund is verified, update the corresponding state and advise the appropriate next action.
5. If status remains unknown, keep the intent unresolved and escalate after the configured operational SLA.
6. Support staff see the full timeline and may initiate an authorized resolution; never manually mark a payment paid without verified evidence.

```mermaid
flowchart TD
    A[Create wallet top-up] --> B[Collect observable signals]
    B --> C[Predict and explain risk]
    C --> D{Hard outage or expired data?}
    D -->|Yes| E[Recheck / unavailable]
    E --> B
    D -->|No| F[Customer chooses to proceed]
    F --> G[Idempotent payment initiation]
    G --> H[Webhook or provider lookup]
    H --> I{Verified provider outcome}
    I -->|Success| J[Post wallet credit exactly once]
    J --> K[Confirmed]
    I -->|Pending or unknown| L[Do not retry same unresolved intent]
    L --> M[Scheduled reconciliation]
    M --> H
    I -->|Final failure| N[Show verified failure and retry eligibility]
    I -->|Reversal or refund| O[Show verified return status]
```

## 10. Payment state design

Use independent fields rather than collapsing all payment facts into one status.

| Dimension | States (illustrative) |
|---|---|
| Provider payment | `NOT_STARTED`, `INITIATED`, `PENDING`, `UNKNOWN`, `SUCCEEDED`, `FAILED` |
| Wallet credit | `NOT_CREDITED`, `CREDITED`, `CREDIT_EXCEPTION`, `REVERSED` |
| Recovery | `NONE`, `RECONCILIATION_PENDING`, `REFUND_PENDING`, `REFUNDED`, `REVERSED`, `ESCALATED` |
| Customer-facing | Derived from verified provider/ledger/recovery facts |

| Example | Provider | Wallet | User message |
|---|---|---|---|
| Checkout timeout | UNKNOWN | NOT_CREDITED | Payment status is being verified. Do not retry this top-up yet. |
| Provider pending | PENDING | NOT_CREDITED | Payment confirmation pending. |
| Paid but missing wallet entry | SUCCEEDED | NOT_CREDITED | Payment confirmed; wallet credit is being resolved. |
| Successful top-up | SUCCEEDED | CREDITED | Wallet credited successfully. |
| Final failure verified | FAILED | NOT_CREDITED | Payment failed; check reversal status if money was deducted. |
| Refund confirmed | SUCCEEDED | NOT_CREDITED or REVERSED | Refund confirmed by the provider. |

A failed provider response does not by itself prove that a bank debit has been reversed. Do not display “money returned” until verified. Real-world provider statuses must be mapped according to its documented semantics, including late confirmations and reversals. For the MVP, refund scenarios are simulated and a credited wallet must not also receive a refund without an explicit compensating ledger adjustment.

## 11. ML design — Java native

### Prediction target

Define the binary training label at the time of payment initiation:

- `1`: the merchant has not received a verified payment confirmation by a configurable deadline (e.g., 60 seconds after initiation).
- `0`: the merchant receives verified payment confirmation within that deadline.

This is a **confirmation-delay/non-confirmation prediction**, not necessarily a bank failure prediction. Track final provider outcome and wallet-credit outcome as separate post-payment labels. A 60-second demo deadline is a product experiment, not an RBI refund deadline.

### Feature schema

| Feature | Source | Available before payment? |
|---|---|---|
| `client_rtt_p95_ms` | Recent app-to-backend request timings | Yes |
| `client_request_error_rate` | Recent client request failures | Yes |
| `merchant_latency_p95_ms` | Merchant service probes | Yes |
| `merchant_error_rate_5m` | Recent merchant metrics | Yes |
| `provider_latency_p95_ms` | Recent permitted provider observations | If available |
| `provider_timeout_rate_5m` | Prior provider attempts only | If available |
| `provider_confirmation_delay_rate_15m` | Completed historical observations | If available |
| `telemetry_age_ms` | Timestamp of health sample | Yes |
| `amount_paise` | Intent amount | Yes |
| `hour_of_day` | Intent creation time | Yes |
| `provider_metrics_missing` | Availability indicator | Yes |
| `confirmation_delayed` | Observed outcome after initiation | **No — label only** |

Client HTTP failures are not a direct measurement of network packet loss. Use packet-loss features only in controlled simulation or where a legitimate measurement is actually available. Do not infer private bank server status from public network latency.

### Model approach

1. Rule-based baseline: clear outage, stale-data and degraded-latency rules.
2. Java-native logistic regression with Tribuo: simple interpretable baseline.
3. Optional tree ensemble using a supported Tribuo implementation if evaluation justifies it.
4. Calibrate probabilities and tune warning thresholds using validation data. If not calibrated, label the output a risk index rather than a probability.
5. Freeze model and preprocessing together as a versioned artifact; record feature order, training metadata and calibration method.
6. Load the trusted artifact at Spring startup; check feature compatibility and use rule/unknown fallback if loading fails.

For explainability, logistic regression can provide local feature contributions relative to a defined reference, with plain-language reason codes. A tree model may use a verified compatible explainer; do not present general feature importance as the exact explanation for a single prediction. LLMs are not necessary.

### Synthetic data and evaluation

Generate normal traffic and faults through the independent simulator. Vary duration, severity, workload, timing and overlapping failures. Create examples where the network is unstable but the payment still succeeds, and where healthy conditions precede an unexpected failure. Derive labels from observed simulation events, not directly from the risk-scoring rule.

Use time-ordered train/validation/test splits; group shared outage episodes so the same incident does not leak across splits. Exclude post-initiation fields from training features. Report separately on unseen fault combinations and normal traffic. The simulated dataset is not a substitute for real authorized transaction history.

### Risk API output example (illustrative)

```json
{
  "intentId": "4e6d5cbf-369b-4fda-aac7-77aa0bdd2ee3",
  "riskIndex": 82,
  "level": "HIGH",
  "reasons": ["MERCHANT_RESPONSE_DEGRADED", "RECENT_PROVIDER_TIMEOUTS"],
  "recommendation": "RECHECK_BEFORE_PAYING",
  "modelVersion": "demo-v1",
  "telemetryComplete": true,
  "expiresInSeconds": 30
}
```

The numeric example is not an achieved prediction. Thresholds are a product decision chosen on validation data; unavailable provider telemetry must not be represented as healthy.

## 12. Java project structure

```text
payshield-ai/
├── pom.xml
├── compose.yaml
├── README.md
├── app/
│   ├── pom.xml
│   └── src/
│       ├── main/
│       │   ├── java/com/payshield/
│       │   │   ├── PayShieldApplication.java
│       │   │   ├── config/
│       │   │   ├── identity/
│       │   │   ├── wallet/
│       │   │   ├── risk/
│       │   │   │   ├── RiskController.java
│       │   │   │   ├── RiskService.java
│       │   │   │   ├── HealthFeatureCollector.java
│       │   │   │   ├── RiskPredictor.java
│       │   │   │   └── RuleBasedRiskPredictor.java
│       │   │   ├── payment/
│       │   │   │   ├── PaymentController.java
│       │   │   │   ├── PaymentOrchestrator.java
│       │   │   │   ├── PaymentProvider.java
│       │   │   │   └── PaymentStateService.java
│       │   │   ├── webhook/
│       │   │   ├── reconciliation/
│       │   │   │   ├── ReconciliationJob.java
│       │   │   │   └── ReconciliationService.java
│       │   │   └── support/
│       │   └── resources/
│       │       ├── application.yml
│       │       ├── db/migration/
│       │       ├── templates/
│       │       └── static/
│       └── test/java/com/payshield/
├── simulator/               # Independent mock payment-provider service
│   ├── pom.xml
│   └── src/
└── ml-training/             # Java CLI/module: dataset, model training, evaluation
    ├── pom.xml
    └── src/
```

Each domain module can internally use `api`, `application`, `domain` and `infrastructure` packages as complexity grows. Use dependency injection and keep external provider DTOs separate from internal domain types.

## 13. Database design

Use PostgreSQL with foreign keys, UTC timestamps (`TIMESTAMPTZ`), immutable audit rows and integer paise (`BIGINT`) for INR amounts. At API boundaries, use `BigDecimal` with exact conversion, or accept integer paise directly; avoid `double` for money.

| Table | Important columns and constraints |
|---|---|
| `customers` | `id`, `email`, `password_hash`, `role` |
| `wallets` | `id`, `customer_id UNIQUE`, `balance_paise`, `version` |
| `topup_intents` | `id`, `customer_id`, `wallet_id`, `amount_paise`, `currency`, `created_at`, `status` |
| `risk_assessments` | `id`, `intent_id`, `features_json`, `score`, `level`, `reason_codes`, `model_version`, `expires_at` |
| `payment_attempts` | `id`, `intent_id`, `provider`, `provider_reference`, `idempotency_key UNIQUE`, `provider_status`, `wallet_status`, `recovery_status`, `next_check_at`, `version` |
| `provider_events` | `id`, `provider`, `event_id`, `attempt_id`, `received_at`, `payload_hash`, `processing_status`; unique `(provider,event_id)` |
| `wallet_entries` | `id`, `wallet_id`, `attempt_id`, `entry_type`, `amount_paise`, `created_at`; unique `(attempt_id,entry_type)` |
| `reconciliation_cases` | `id`, `attempt_id`, `reason`, `status`, `retry_count`, `next_check_at`, `lease_until` |
| `audit_events` | `id`, `entity_type`, `entity_id`, `actor`, `action`, `timestamp`, `details_json` |

Additional constraints: unique `(provider, provider_reference)` when the reference is known; positive top-up amount; one active unresolved attempt per intent (database partial unique index or locked state transition); at most one open reconciliation case per attempt. Add indexes on due jobs, customer history and provider references. For the MVP, support a single full credit and single full compensating reversal per attempt; partial refunds require a richer ledger schema.

The wallet ledger is the auditable source of truth. If a cached balance is maintained, update it atomically with the ledger entry. Do not conflate the merchant wallet ledger with the external bank ledger.

## 14. REST API design

| Method | Endpoint | Purpose |
|---|---|---|
| POST | `/api/v1/topups` | Create an intent; authenticated customer and idempotency key |
| POST | `/api/v1/topups/{id}/risk` | Create fresh risk assessment |
| POST | `/api/v1/topups/{id}/pay` | Initiate attempt using idempotency key |
| GET | `/api/v1/topups/{id}` | Retrieve verified customer-facing status |
| GET | `/api/v1/wallet` | Retrieve authenticated customer's balance |
| GET | `/api/v1/wallet/entries` | Paginated ledger history |
| POST | `/api/v1/webhooks/{provider}` | Receive provider callback; provider authentication |
| GET | `/api/v1/admin/reconciliation` | List unresolved cases; admin only |
| POST | `/api/v1/admin/reconciliation/{id}/recheck` | Queue an authorized status recheck |
| GET | `/api/v1/admin/reconciliation/{id}/report` | Export verified case facts and audit timeline |

Example create intent request:

```http
POST /api/v1/topups
Content-Type: application/json
Idempotency-Key: 6d596bf8-4ee9-4d35-a24f-83a942315566

{"amountPaise": 50000, "currency": "INR"}
```

Validate ownership, amount, currency and request identity. An idempotency key reused with a different request body should return a conflict. A pending payment returns its existing reference/status instead of creating a second charge. Use Spring `ProblemDetail` for consistent error responses, and avoid exposing provider secrets or internal stack traces.

## 15. Java implementation sketches

These excerpts illustrate design boundaries. They are **not a complete compilable application**; repositories, DTOs, entity mappings, model loading, authentication, signatures and error handling must be implemented and tested.

### Risk model abstraction

```java
public enum RiskLevel { LOW, MEDIUM, HIGH, UNKNOWN }

public record RiskResult(
    Integer riskIndex, RiskLevel level,
    List<String> reasons, String modelVersion,
    Instant expiresAt
) {}

public interface RiskPredictor {
    RiskResult predict(PaymentFeatures features);
}
```

Implement `TribuoRiskPredictor` for the trained model and `RuleBasedRiskPredictor` for explicit baseline/fallback rules. Use a `RiskService` to validate freshness and required signals, persist the assessment and select the appropriate predictor. Never map missing data to zero risk.

### Payment provider abstraction

```java
public interface PaymentProvider {
    ProviderResponse initiate(ProviderPaymentRequest request,
                              String idempotencyKey);
    ProviderStatusResponse lookup(String merchantReference);
}
```

The simulated implementation can inject timeouts, delayed callbacks and inconsistent merchant-side records without using real financial credentials. The real-provider adapter, if ever added, must follow its documented status and idempotency contracts.

### Transactional wallet credit

```java
@Service
public class WalletCreditService {
    private final PaymentAttemptRepository attempts;
    private final WalletRepository wallets;
    private final WalletEntryRepository entries;

    public WalletCreditService(PaymentAttemptRepository attempts,
                               WalletRepository wallets,
                               WalletEntryRepository entries) {
        this.attempts = attempts;
        this.wallets = wallets;
        this.entries = entries;
    }

    @Transactional
    public void creditVerifiedAttempt(UUID attemptId) {
        // Repository methods acquire PESSIMISTIC_WRITE locks.
        var attempt = attempts.findByIdForUpdate(attemptId).orElseThrow();
        if (!attempt.isVerifiedSuccess() || !attempt.isCreditEligible()) {
            throw new IllegalStateException("Payment is not credit eligible");
        }
        if (entries.existsByAttemptIdAndEntryType(attemptId, EntryType.CREDIT)) {
            return;
        }
        var wallet = wallets.findByIdForUpdate(attempt.getWalletId()).orElseThrow();
        entries.save(WalletEntry.credit(wallet, attempt));
        wallet.credit(attempt.getAmountPaise());
        attempt.markWalletCredited();
    }
}
```

The database unique constraint remains the final protection. Use consistent lock ordering throughout payment and wallet code. Verify amount/currency/reference and refund eligibility before a success is accepted. Commit the verified provider state independently of a retriable wallet credit so a credit failure remains visible for reconciliation. Publish customer notifications only after commit, optionally through a durable outbox.

### Reconciliation scheduler

```java
@Component
public class ReconciliationJob {
    private final ReconciliationService service;

    public ReconciliationJob(ReconciliationService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${payshield.reconciliation.interval-ms:5000}")
    public void reconcileDuePayments() {
        service.processDueBatch();
    }
}
```

Enable scheduling in application configuration. Claim due work with a database lease or `FOR UPDATE SKIP LOCKED` in a short transaction. Release locks before network calls, then persist results with concurrency checks. Apply bounded exponential backoff and escalate aged cases. The five-second interval is for the simulator only; real provider rate limits and policies govern production polling.

## 16. Customer UI and admin dashboard

### Screen 1 — Add wallet balance

```text
PAYSHIELD AI | FOOD APP WALLET
Wallet balance: ₹120
Top-up amount: ₹500
Payment method: UPI (simulation)
[Check payment health]
```

### Screen 2 — Pre-payment warning

```text
Payment health: HIGH RISK (illustrative 82/100)
Merchant response time: Degraded
Recent provider timeout rate: Elevated
Observed client connection: Stable

Payment confirmation may be delayed.
[Recheck]  [Continue if permitted]
```

### Screen 3 — Unresolved payment

```text
Top-up: ₹500
Provider status: Pending verification
Wallet credit: Not yet recorded
Reference: DEMO-TXN-1042

Do not pay again for this top-up until the status is verified.
[Check status]  [Get support]
```

### Screen 4 — Admin reconciliation

Display intent/reference, amount, age, last verified provider state, wallet ledger state, retry count, reason, next action and timeline. Admin may queue verification or escalate; no arbitrary “mark successful” action.

## 17. Testing and demonstration scenarios

| Scenario | Expected result |
|---|---|
| Normal payment | One confirmed payment and one wallet credit. |
| Degraded conditions before payment | Risk warning; customer can recheck according to policy. |
| Healthy conditions then sudden provider fault | Prediction may miss it; reconciliation still resolves the case. |
| Client disconnect after initiation | Existing intent remains queryable; no blind retry. |
| Provider success but callback lost | Status polling discovers success and credits wallet. |
| Callback repeated concurrently | One credit only; duplicate events harmless. |
| Callback arrives out of order | Valid state transitions prevent regression. |
| Wallet DB failure after verified provider success | Credit remains pending; reconciliation retries safely. |
| Provider final failure | No wallet credit; retry only when appropriate. |
| Verified refund or reversal | Correct recovery state; no unbacked wallet credit. |
| Invalid signature or mismatched amount | Reject/quarantine event; do not credit. |
| Concurrent clicks on Pay | Same intent/attempt returned, no accidental duplicate initiation. |
| Stale/unavailable risk model | Explicit unknown or safe fallback, no fabricated prediction. |
| Worker restarts during reconciliation | Durable case is recovered after lease expiry. |

Use JUnit for state transition and model contract tests, Testcontainers for actual PostgreSQL constraints/locking, WireMock or the simulator for provider failures, and integration tests for race conditions. Include a test for timeout after provider acceptance, not just timeout before acceptance.

## 18. Success metrics and experiment plan

The following are **proposed acceptance targets, not measured results**. Evaluate on held-out simulated data and disclose the scenario distribution.

| Metric | Initial target / measurement |
|---|---|
| Prediction precision and recall | Aim for ≥85% each on held-out simulator data; revise based on baseline and trade-offs |
| PR-AUC | Report and compare with class prevalence and rule/ML baselines |
| Probability calibration | Report Brier score or reliability plot if displaying probabilities |
| False warnings | Compare at equal recall or explicit warning-cost budget |
| Risk endpoint p95 latency | Target <500 ms with cached fresh features; report actual hardware/load |
| Duplicate wallet credit prevention | Zero duplicate credits across controlled retry/concurrency tests |
| Reconciliation detection | Target ≥95% of injected mismatches within configured observation window |
| Reconciliation recovery time | Measure median/p95 elapsed time from verified outcome to correct merchant state |
| Duplicate initiation | Count accidental extra provider requests/charges per unresolved intent |
| User experience | Measure warning frequency and time to resolution; avoid claiming real customer impact without a study |

Run four comparisons: (A) no pre-payment warning, (B) rule-based warning, (C) ML warning with the same reconciliation engine, (D) reconciliation enabled vs disabled on identical fault schedules. Do not manufacture successful payment-rate improvements by counting deferred high-risk attempts as successful. Report deferred attempts, completed attempts, missed incidents and false warnings separately.

## 19. Security, reliability and operational controls

- Use Spring Security, hashed passwords and explicit customer/admin access control. Protect session-based browser forms against CSRF; scope provider webhook exceptions to the webhook route and authenticate the provider independently.
- Verify provider signatures against the raw request body and provider-specific replay rules; never trust frontend success claims.
- Store secrets in environment variables or a secrets manager, not source code; restrict simulator fault-control endpoints to local/admin access.
- Use bounded HTTP calls, safe status-query retries and circuit breakers if needed. Do not retry initiation without provider-supported idempotency.
- Keep audit logs append-only at the application level. Record who initiated an action, when, previous/new state and correlation reference.
- Use database-backed reconciliation work; do not depend only on an in-memory scheduled task or queue.
- Use HTTPS outside local development, minimal retained telemetry and access-controlled reports. No real banking credentials or personal transaction data are needed in the MVP.
- A successful refund request is not a completed refund. Update customer status only from verified provider evidence.

## 20. Feasibility, viability and limitations

| Factor | Assessment |
|---|---|
| Technical feasibility | High for a Java simulator-based MVP. |
| ML feasibility | High for controlled experiments; real-world accuracy unproven. |
| One-month delivery | Feasible for a focused student team familiar with Java and SQL; integration complexity may require scope cuts. |
| Business viability | Potential merchant/payment-platform integration if a measurable reduction in support issues and unnecessary retries is demonstrated. |
| Novelty | Moderate as a proposed workflow; competitor overlap exists. |
| Production viability | Requires authorized provider access, real data, security review, operational SLAs and applicable regulatory compliance. |

The model cannot observe all upstream failures, guarantee payment success or verify a bank debit from customer network health alone. Without authorized provider access, a student project cannot reliably determine the final status of real transactions. Synthetic results establish prototype behaviour, not actual UPI network performance.

For regulatory context, RBI's September 20, 2019 framework addresses turnaround times and compensation for specified failed payment transactions. The applicable UPI merchant-payment failure category prescribes auto-reversal within T+5 days and ₹100 per day beyond the prescribed timeline; this does not automatically apply to every successful payment that a merchant has not recorded. The demo is not a regulatory compliance engine, and applicable current rules should be checked before production use.

## 21. Four-week Java implementation roadmap

| Week | Tasks | Deliverable |
|---|---|---|
| 1 | Spring Boot setup, PostgreSQL/Flyway, top-up and wallet APIs, separate provider simulator, health probes | Normal simulated payment with auditable ledger |
| 2 | Fault injection, dataset generation, Java ML training, rule baseline, time-based evaluation, risk endpoint | Reproducible model and risk warning screen |
| 3 | Webhook inbox, status mapping, idempotency, scheduled reconciliation, admin queue, security | Debit-without-confirmation recovery and duplicate prevention |
| 4 | Integration/concurrency tests, benchmark, dashboard polish, Docker Compose, documentation and demo recording | Tested MVP and results report |

**Suggested team split (assuming four developers):** Java payment/backend; Java ML/data; database/reconciliation/testing; UI/security/deployment. With fewer developers, prioritize rule baseline + one ML model + correct reconciliation, and defer advanced charts, ensembles and messaging systems.

**Definition of done:** demonstrable normal top-up, high-risk warning, lost callback, wallet-credit failure, duplicate callback, verified reversal/refund and a reproducible evaluation. A working ledger and state machine take priority over additional AI models.

## 22. Documentation and reference points

These are starting points for implementation and regulatory reading, rather than evidence of an existing deployed PayShield product. Check the documentation for the exact versions selected.

- RBI, Harmonisation of Turn Around Time (TAT) and customer compensation for failed transactions using authorised Payment Systems, September 20, 2019: https://www.rbi.org.in/scripts/FS_Notification.aspx?Id=11693&Mode=0&fn=9
- Spring Boot reference: https://docs.spring.io/spring-boot/reference/
- Spring Security reference: https://docs.spring.io/spring-security/reference/
- Spring Data JPA reference: https://docs.spring.io/spring-data/jpa/reference/
- Tribuo Java ML documentation: https://tribuo.org/
- PostgreSQL documentation: https://www.postgresql.org/docs/
- Testcontainers for Java: https://java.testcontainers.org/
- WireMock documentation: https://wiremock.org/docs/

## 23. Final project abstract

PayShield AI is a Java-based intelligent payment reliability platform designed to address UPI food-app wallet transactions where payment may be debited from a customer's bank account without a corresponding merchant balance update. Built with Spring Boot, PostgreSQL and Java-native machine learning, the system analyses observable payment conditions before initiation and presents explainable payment confirmation risk warnings. A deterministic payment orchestration and reconciliation engine then verifies payment-provider outcomes, detects inconsistencies, safely credits eligible wallet transactions and prevents duplicate processing. The proposed prototype uses controlled failure simulation to evaluate predictive performance, reconciliation reliability and customer-facing transparency. It does not claim access to private UPI infrastructure or guaranteed transaction success.

**One-line pitch:** PayShield AI warns customers before a risky payment and helps the merchant safely resolve missing confirmations after payment.
