# PayShield AI — Locked Decisions (pre-implementation)

**Locked:** 2026-11-27 via `/grilling` + `/ask-questions-if-underspecified`.
**Scope:** Inputs for `/writing-plans`. `PayShield-AI-Java-Project.md` stays the source of truth for requirements; this file pins the choices it left open.
Versions were read from Maven Central on 2026-11-27.

---

## D1 — Runtime & dependency baseline

| Item | Decision |
|---|---|
| JDK | **Temurin 21.0.13** (`C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot`), `maven.compiler.release=21` |
| Spring Boot | **4.1.3** (parent BOM). Not 4.2.0 (GA 2026-11-19, too fresh for plugin ecosystem); not 3.5.x (OSS support ended) |
| Managed by Boot 4.1.3 | Spring Framework 7.0.11, Hibernate 7.4.15, Flyway 12.4.0, PostgreSQL JDBC 42.7.14, Jackson **3.1.8** (`tools.jackson`), JUnit **6.0.3**, Mockito 5.23.0, Testcontainers **2.0.5**, Thymeleaf 3.1.7 + layout dialect 4.0.1 |
| Tribuo | **4.3.2** (latest; `tribuo-classification-sgd` for logistic regression, `tribuo-classification-core`; ensembles optional) |
| **protobuf pin** | Boot 4.1.3 manages `protobuf-java` **4.36.2**; Tribuo 4.3.2 is built against **3.25.6**. The parent POM overrides `<protobuf-java.version>3.25.6</protobuf-java.version>`, so it applies to every module. Nothing else uses protobuf. **Evidence (2026-11-27):** `TribuoSpikeTest` (train → `serializeToFile` → `deserializeFromFile` → identical prediction) passes with 3.25.6 **and also with 4.36.2** (`-Dprotobuf-java.version=4.36.2`). The pin is therefore a precaution (Tribuo's compile-time protobuf), not a fix for an observed failure. It can be dropped if a future dependency needs protobuf 4.x, after rerunning the spike test. |
| Resilience | Default: Spring Framework 7 built-in `@Retryable` / `@ConcurrencyLimit` (enable with `@EnableResilientMethods`). Add `resilience4j-spring-boot4` 2.4.0 only if a circuit breaker is actually needed. |
| API docs | `springdoc-openapi-starter-webmvc-ui` **3.2.1** (swagger-core 3.0.0, Swagger UI 5.35.1). **Confirmed with Boot 4.1.3 (2026-11-28):** the context starts and `OpenApiIT` passes, producing OpenAPI 3.1.0. |
| WireMock | `org.wiremock.integrations:wiremock-spring-boot` 4.4.3 |
| Runtime image | `eclipse-temurin:21-jre` |

**Testcontainers 2.0 note:** module artifacts are renamed (e.g. `org.testcontainers:testcontainers-postgresql`); use `@ServiceConnection`.
**Jackson 3 note:** use `tools.jackson.databind.*` in app code; `jackson-annotations` is still `com.fasterxml.jackson.annotation`.

**Week-1 verification gate (must pass before any ML work):**
1. `TribuoSpikeTest` in `app`: train a 2-feature LR model, serialize it (protobuf), reload it on the app classpath, predict → identical output. **PASSED 2026-11-27.**
2. `./mvnw.cmd -v` reports Maven 3.9.16; `./mvnw.cmd test-compile` compiles with the JDK 21 toolchain (log line `Toolchain in maven-compiler-plugin: JDK[...jdk-21...]`). **PASSED 2026-11-27.**
3. A Testcontainers PostgreSQL smoke test passes against Docker Desktop (`PostgresSmokeIT`). **PASSED 2026-11-27.** Confirmed Boot 4 / Testcontainers 2 imports: `org.testcontainers.postgresql.PostgreSQLContainer` and `org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc`.

## D2 — Maven Wrapper & JDK pinning

- Maven **3.9.16** via Maven Wrapper **3.3.4**, `distributionType=only-script` (no `maven-wrapper.jar` committed), `distributionSha256Sum` set.
- Bootstrap once: download Maven 3.9.16 to the scratch dir, verify SHA-512 against Apache, run `mvn -N wrapper:wrapper -Dmaven=3.9.16 -Dtype=only-script`. Afterwards use **only** `./mvnw.cmd`.
- **JDK pinning: Maven toolchains.** Leave the global `JAVA_HOME` at JDK 25.
  - `~/.m2/toolchains.xml` declares `jdk` version `21` → `jdk-21.0.13.10002-hotspot`.
  - Parent POM: `maven-toolchains-plugin` `toolchain` goal with `<jdk><version>21</version></jdk>`. Compiler, Surefire, Failsafe and `spring-boot:run` all use the toolchain JDK.
  - `maven-enforcer-plugin`: `requireMavenVersion [3.9.16,4)`, `requireJavaVersion [21,)` (checks the JVM running Maven; the toolchain guarantees JDK 21 for compile/test).
- Modules: `app`, `simulator`, `ml-training` (per spec §12).

## D3 — Risk gating, thresholds & expiry

### Gating policy (graduated consent)

| Level | Customer may | Notes |
|---|---|---|
| LOW | Pay | "Conditions look favourable", never "guaranteed" |
| MEDIUM | Pay | Inline caution |
| HIGH | Recheck (primary) or Continue anyway | Continue requires an acknowledgement checkbox; the ack is written to `audit_events` |
| UNKNOWN | Same as HIGH | Labelled "Health unknown"; never styled as safe |
| HARD_OUTAGE | Recheck only | `/pay` → 409 ProblemDetail `HARD_OUTAGE` |

### Starting parameters (`payshield.risk.*`, `payshield.topup.*`); band cut-offs re-tuned on validation data in Week 2

| Parameter | Value |
|---|---|
| Risk index | 0–100. UI says "risk index", not "%", until calibration passes a Brier/reliability check |
| Bands | **Re-tuned on validation (Week 2):** LOW 0–9 · MEDIUM 10–29 · HIGH 30–100 (was 0–29 / 30–59 / 60–100). The model's index is the calibrated delay probability × 100. On the validation split, HIGH ≥ 30 gives precision 0.36 (about 4× the 9 % base rate), recall 0.24 and a 5.8 % warn rate. MEDIUM ≥ 10 gives precision 0.27 and a 21 % caution rate. At ≥ 60 the model would warn on only 0.8 % of payments, with recall 0.05. Source: `docs/evaluation-results.md`; the test split was not used. The `rules-v1` fallback shares these bands, so it is more cautious than the model (HIGH on about 37 % of test payments), which is acceptable for a fallback. |
| Assessment TTL | **30 s**. `/pay` revalidates; expired → 409 `RISK_ASSESSMENT_EXPIRED`, UI auto-rechecks |
| Telemetry stale | sample age > **15 s** → UNKNOWN |
| Merchant/client telemetry missing | UNKNOWN |
| Provider metrics missing | level floor **MEDIUM**, `telemetryComplete=false`, reason `PROVIDER_METRICS_MISSING` |
| Hard outage | merchant probe 3 consecutive failures **or** error rate ≥ 50 % over 60 s; provider health endpoint unreachable |
| Inference budget | 250 ms, then `RuleBasedRiskPredictor` (`modelVersion=rules-v1`); endpoint p95 target < 500 ms |
| Recheck cooldown | 5 s per intent (429 otherwise) |
| Probe interval / windows | 5 s; 5 min and 15 min windows (feature names per spec §11) |
| ML label deadline | 60 s after initiation |
| Intent TTL | 15 min unpaid with no attempt → `EXPIRED` |

## D4 — Simulated provider (`simupi`): auth & faults

### Auth (Stripe-style HMAC)

- **Simulator → app webhooks** `POST /api/v1/webhooks/simupi`
  - Header `PayShield-Signature: t=<unix>,v1=<hex>`; `v1 = HMAC_SHA256(secret, t + "." + rawBody)`.
  - Verify against the raw body bytes, compare in constant time, ±300 s timestamp tolerance.
  - Secrets `PAYSHIELD_WEBHOOK_SECRET` + optional `PAYSHIELD_WEBHOOK_SECRET_NEXT` (rotation).
  - Bad or stale signature → 401 + quarantined `provider_events` row. Duplicate `(provider,event_id)` → 200 no-op.
  - Exempt only this route from CSRF.
- **App → simulator:** `Authorization: Bearer ${SIM_API_KEY}` + `Idempotency-Key`.
- **Fault control** `/sim/admin/**`: `X-Sim-Admin-Token: ${SIM_ADMIN_TOKEN}`, only registered when profile `chaos` is active.
- `.env.example` contains placeholders only.

### Fault selection (3 layered modes)

1. **Default `HEALTHY`:** accept < 200 ms, callback after 1–3 s, `SUCCEEDED`.
2. **Demo magic amounts.** The paise part selects the scenario; whole-rupee amounts are healthy:

| Paise | Scenario | Expected app outcome |
|---|---|---|
| .01 | CALLBACK_LOST | Reconciliation poll finds SUCCEEDED → single credit |
| .02 | CALLBACK_DUPLICATE (3 concurrent copies) | One credit |
| .03 | CALLBACK_OUT_OF_ORDER (SUCCEEDED then PENDING) | No downgrade |
| .04 | PENDING_LONG (90 s) | Label = delayed; eventually credited |
| .05 | TIMEOUT_AFTER_ACCEPT (sleep > app read timeout) | UNKNOWN → poll → SUCCEEDED, no blind retry |
| .06 | TIMEOUT_BEFORE_ACCEPT | Lookup says not found → safe to retry same key |
| .07 | FINAL_FAILURE | No credit; retry eligibility shown |
| .08 | SUCCESS_THEN_REVERSAL | Recovery REVERSED + compensating ledger entry |
| .09 | REFUND_AFTER_SUCCESS | Recovery REFUNDED only after verified provider evidence |
| .10 | AMOUNT_MISMATCH | Quarantine, no credit |
| .11 | BAD_SIGNATURE | 401, quarantine |
| .12 | WALLET_DB_FAIL (app-side hook, `test` profile only) | Credit pending → reconciliation retries |

3. **Chaos schedule** (`chaos` profile, `SIM_SEED=42`): seeded overlapping episodes of merchant/provider latency, timeout bursts and callback loss with varied severity/duration. Must include degraded-but-succeeds and healthy-but-fails cases. Used for dataset generation and the §18 benchmarks.

Tests may force a scenario with `X-Sim-Scenario`, honoured only under the `chaos`/`test` profiles.

### Timeouts & reconciliation defaults

App `RestClient`: connect 1 s, read 3 s. Status-poll backoff 5 s → 10 s → 20 s … capped at 5 min. Escalate after 30 min unresolved. Scheduler interval 5 s (simulator only).

## D5 — Design system: "Ledger Indigo"

**Delivery:** Bootstrap 5 via WebJars (no CDN). Inter and JetBrains Mono self-hosted as woff2 in `static/fonts/`. Tokens live in `static/css/tokens.css`, mapped onto Bootstrap CSS variables in `static/css/app.css`. Light theme only for MVP, but all colours go through tokens so a dark theme can be added later.

```css
:root {
  /* brand */
  --ps-primary: #4338CA; --ps-primary-hover: #3730A3; --ps-primary-tint: #EEF2FF;
  /* ink */
  --ps-ink: #0F172A; --ps-ink-secondary: #475569; --ps-ink-muted: #64748B;
  /* surfaces */
  --ps-surface: #FFFFFF; --ps-canvas: #F8FAFC;
  --ps-divider: #E2E8F0;        /* decorative only */
  --ps-border-input: #7C8AA0;   /* form controls: 3.5:1 non-text contrast */
  --ps-focus-ring: 0 0 0 3px rgb(67 56 202 / .35);
  /* status (fg / bg) */
  --ps-success: #047857; --ps-success-bg: #ECFDF5;
  --ps-warning: #B45309; --ps-warning-bg: #FFFBEB;
  --ps-danger:  #B91C1C; --ps-danger-bg:  #FEF2F2;
  --ps-pending: #0369A1; --ps-pending-bg: #F0F9FF;
  --ps-unknown: #475569; --ps-unknown-bg: #F1F5F9; /* dashed border + "?" icon */
  /* type */
  --ps-font-sans: "Inter", system-ui, -apple-system, "Segoe UI", sans-serif;
  --ps-font-mono: "JetBrains Mono", ui-monospace, Consolas, monospace;
  --ps-text-sm: 14px; --ps-text-md: 16px; --ps-text-lg: 20px; --ps-text-xl: 24px; --ps-text-2xl: 32px;
  --ps-text-3xl: 40px;          /* wallet balance figure only (added Task 1.12 review) */
  --ps-leading: 1.5;
  /* space (4 px base) */
  --ps-space-1: 4px; --ps-space-2: 8px; --ps-space-3: 12px; --ps-space-4: 16px;
  --ps-space-6: 24px; --ps-space-8: 32px; --ps-space-12: 48px;
  /* shape & motion */
  --ps-radius-input: 8px; --ps-radius-card: 12px; --ps-radius-pill: 999px;
  --ps-shadow-sm: 0 1px 2px rgb(15 23 42 / .06), 0 1px 3px rgb(15 23 42 / .08);
  --ps-duration: 150ms; --ps-ease: cubic-bezier(.2, 0, 0, 1);
  /* layout */
  --ps-customer-col: 480px; --ps-admin-sidebar: 240px; --ps-admin-container: 1200px;
}
@media (prefers-reduced-motion: reduce) { :root { --ps-duration: 0ms; } }
```

**Verified contrast (WCAG 2.x, computed 2026-11-27):** primary/white 7.90 · primary/tint 7.07 · ink/canvas 17.06 · secondary/white 7.58 · muted/white 4.76 · muted/canvas 4.55 · success 5.21 · warning 4.84 · danger 5.91 · pending 5.57 · unknown 6.92 · input border 3.50 (non-text). Every text pair is ≥ 4.5:1.

**Rules**
- Risk → status mapping: LOW = success, MEDIUM = warning, HIGH = danger, UNKNOWN = unknown (dashed), HARD_OUTAGE = danger + blocking banner.
- Payment states: pending/unknown provider = pending (blue). "Paid"/"Money returned" copy only from verified facts (CLAUDE.md invariant 4).
- Amounts: weight 600, `font-variant-numeric: tabular-nums`, Indian grouping `₹1,20,000.00` (formatted server-side from paise; never via JS floats).
- References/IDs: mono 13 px with a copy button.
- Layout: customer flow is a single 480 px mobile-first column. Admin at ≥ 992 px uses a 240 px sidebar plus a 1200 px container; below that, an offcanvas nav. Bootstrap breakpoints unchanged.
- Every data view ships loading (skeleton), empty and error states.

## Open items (not blocking the plan)

- **Simulator contract details (Task 1.9 review, 2026-11-28).**
  - A 409 carries `{"error":"IDEMPOTENCY_KEY_REUSED"}` (same key, different body) or `{"error":"MERCHANT_REFERENCE_IN_USE"}` (same merchant reference under another key).
  - A 200 replay returns the payment's **current** state (it may already be SUCCEEDED or FAILED), not the original 201 body.
  - `merchantReference` must match `[A-Za-z0-9-]{8,64}`.
  - Before the Week-2 chaos work — **all closed (2026-11-28, Tasks 2.1/2.2):**
    - Seed determinism is per payment: `ScenarioEngine.randomFor` derives a `SplittableRandom` from (seed, merchantReference) (`ScenarioEngineTest.randomnessIsPerPaymentNotPerArrivalOrder`).
    - Webhook delivery is bounded by a fair semaphore (16 requests in flight; backoff sleeps hold no permit) with ±20 % backoff jitter.
    - Delivery-order policy: one payment's webhooks go out strictly one after another, each delivery including its retries finishing before the next starts. Only CALLBACK_OUT_OF_ORDER sends events out of order, on purpose.
- ~~**Escalated-but-credited display**~~ **Closed with Task 3.2 (2026-11-28): every ESCALATED attempt renders Under review**, credited or not. Reason: every escalation that exists is contradicted provider evidence and blocks automatic credit, so a credited escalated attempt was disputed *after* its credit (a FAILED or REVERSED webhook, seen live). The "benign aged UNKNOWN" path below does not exist yet; when Task 3.5 adds it, it must carry an escalation reason to render anything other than Under review. Original note: `CustomerView.derive(SUCCEEDED, CREDITED, ESCALATED)` shows **Completed**. The common path is benign: an attempt stays UNKNOWN for 30 min, gets escalated, and is later verified and credited. Limitation: `derive` cannot tell that case from a *contradicted* success (provider reports FAILED after the credit, or a verified reversal exceeds the wallet balance). Reconciliation (Tasks 3.4/3.5) must record an escalation reason, so disputed cases render **Under review** and benign ones clear the escalation once credited.
  - **Week 1 rule (Task 1.11 review, 2026-11-28):** escalation is a **hard stop** for automatic processing. A customer status-check on an ESCALATED attempt does nothing, and no automatic credit is applied to an ESCALATED attempt. In Week 1 every escalation is contradicted evidence: a data mismatch, a status conflict, or a provider-reference conflict. When Week 3 adds escalation reasons, benign escalations (an aged UNKNOWN later verified) may be credited automatically again.
  - **Recovery evidence, interim rule (final Week-1 review, 2026-11-28):** until Task 3.4 handles reversals and refunds, any provider snapshot whose `recovery` is not `NONE` escalates the attempt, writes the audit action `PROVIDER_RECOVERY_UNHANDLED`, and never credits the wallet. An attempt that was already credited stays credited. Compensating reversals arrive in Week 3. Known gap: a credited attempt that then gets `REVERSED` evidence becomes `SUCCEEDED + CREDITED + ESCALATED`, which `CustomerView.derive` still renders as **Completed** (see the entry above). This must be rendered as **Under review**, using the escalation reason, before or together with **Task 3.2** (webhook inbox). Task 3.2 is the first point at which the app can *observe* `REVERSED` for a credited attempt: credited attempts are never looked up again, and the Week-2 simulator emits `REVERSED` only on webhooks. The audit row is written once, when the evidence escalates the attempt, so duplicate webhook deliveries do not pile up rows. Initiation answers that carry recovery evidence are mapped to `Indeterminate(RECOVERY_ON_INITIATION)`, so they go through lookup and this rule instead of being credited.

- **Week-2/3 trip-wires (final Week-1 review, 2026-11-28).** Each item below is a known gap that a later task must close explicitly:
  - **Escalated attempts stay due.** They keep a non-null `next_check_at` (now if no check was scheduled, otherwise the existing safety-net instant) until the Week-3 case opener moves or clears it. The Week-3 sweeper must not spin on them: open a case and push `next_check_at` out.
  - **Risk gate insertion point.** Put it in `PaymentOrchestrator.prepare`, *after* the live-attempt short-circuit, so a re-pay of an in-flight attempt is never re-scored. Pass `acknowledgeRisk` through from `POST /topups/{id}/pay`.
  - **New 409 codes in the UI.** `topup.js` must handle the 409 codes from the plan's error table: `RISK_ASSESSMENT_REQUIRED`, `RISK_ASSESSMENT_EXPIRED`, `ACKNOWLEDGEMENT_REQUIRED` and `HARD_OUTAGE`. Render explicit copy for each, never a generic error toast. `RISK_ASSESSMENT_EXPIRED` should re-assess and re-prompt.
  - ~~**Simulator `TIMEOUT_BEFORE_ACCEPT`**~~ **Closed (Task 2.1):** the fault fires once per idempotency key, so the same-key re-send is accepted (`ScenarioFlowTest.timeoutBeforeAcceptStoresNothingThenAcceptsTheSameKeyResend`). Original note: it needs a path that stores nothing: no payment is created, so a later lookup is a genuine 404. Recovery is lookup → 404 → a re-send with the **same idempotency key** once `not-found-grace` (10 s) has passed, so the simulator must **accept that re-send**. One way is to time out only on the first request per merchant reference. If the fault is derived from the amount alone, every re-send times out again and the app re-sends every 10 s forever.
  - ~~**Simulator `AMOUNT_MISMATCH`**~~ **Closed (Task 2.1):** the provider records and reports `amountPaise + 100` everywhere: create reply, lookup and webhook. Original note: it must report a different *integer* paise amount. Never send a fractional value: the adapter rejects those as malformed, so the mismatch quarantine path would never be exercised.
  - ~~**Confirmation-delay feature needs Week-3 confirmations**~~ **Closed by Task 3.2 (2026-11-28):** an applied webhook SUCCEEDED/FAILED sets `provider_verified_at` (asserted in `WebhookIT`). Live re-check after 7 webhook-confirmed payments: a fresh assessment was MEDIUM/10 with reasons `PROVIDER_METRICS_MISSING, RECENT_PROVIDER_TIMEOUTS`, and no confirmation-delay reason. Original note (found in the Week-2 live run, 2026-11-28): `provider_confirmation_delay_rate_15m` counts an attempt as on time only if `provider_verified_at` lands within 60 s. Until webhook ingestion (Task 3.2) or the reconciliation sweeper (Task 3.5) sets it, only a customer's "Check status" verifies a payment. Live risk therefore drifts to HIGH ("Recent confirmations are taking longer than usual") after a few payments. That is truthful about the merchant's own view, but it is not the steady state. Re-check the live LOW/MEDIUM mix once 3.2 lands.
  - **Contract test.** Add a simulator ↔ `SimUpiPaymentProvider` contract test that runs against the real simulator app instead of WireMock stubs, covering the create, replay and lookup shapes and the webhook signature vector.
  - **Config key names.** `payshield.webhook.secrets` is **bound since Task 3.1** (`WebhookProperties`: startup fails without a ≥ 32-char current secret; a blank `_NEXT` is dropped). `payshield.scheduling.enabled` (gates every `@Scheduled` job; tests set it to `false`) and `payshield.webhook.secrets` (`${PAYSHIELD_WEBHOOK_SECRET:},${PAYSHIELD_WEBHOOK_SECRET_NEXT:}`, current and next secret for rotation) were not bound in Week 1. When they are, use exactly these names, because the plan's Week-2/3 tasks and `.env.example`'s variables refer to them.

- **Week-2 simulator and dataset decisions (Tasks 2.1, 2.2, 2.4, 2026-11-28).**
  - **Default mode stays fully deterministic.** Outside the `chaos` profile, probes answer UP at once and only magic amounts select faults. The stochastic outcome model and probe degradation run only under `chaos` (`ConditionsSource.live()`), so the baseline failure rates in `Conditions.HEALTHY` never make Week-1 flows flaky.
  - **Client path.** The app measures browser→app RTT itself (Task 2.7), which the simulator cannot degrade. The simulator therefore adds `GET /sim/v1/client/ping` (API key required), degraded by `CLIENT_NETWORK` episodes, so chaos has a client-path signal it can actually move. Wiring it into the app's client feature is Task 2.7's call.
  - **Chaos runtime.** The seeded schedule is anchored at boot, so a seed replays the same timeline relative to startup. `sim.chaos-horizon` (`SIM_CHAOS_HORIZON`, default 7 d; `0s` = injected episodes only, which tests use) sets its length. Seeded episode ids are `typeOrdinal × 100000 + n`, so a longer horizon only appends episodes. Injected ids are negative. Injected episodes last 1 s–6 h with severity in [0, 1]; anything outside that is a 400.
  - **A HEALTHY payment under chaos** samples `OutcomeModel` at initiation:
    - never confirmed → stays PENDING;
    - callback lost → settles silently;
    - provider timed out → the create reply is held for `sim.timeout-sleep` (unscaled, 5 s), so the app sees an indeterminate initiation.
  - **New simulator keys:** `sim.timeout-sleep` (5 s, never scaled), `sim.long-pending` (90 s), `sim.recovery-delay` (20 s). The last two are scaled by `sim.delay-scale`. A reversal or refund is scheduled after the success it follows, not from creation.
  - **Control panel:** `/sim/panel`, `chaos` profile only. It is static and secret-free under a strict CSP. The operator types `SIM_ADMIN_TOKEN`, which the page keeps in memory and sends as `X-Sim-Admin-Token`. Both auth filters share `SecretHeaderFilter`: a decoded servlet path and a constant-time digest compare.
  - **Dataset (`ml-training generate`).**
    - **Splits:** the horizon splits 9 : 2 : 3 (default days 1–9 / 10–11 / 12–14), with a 1 h purge at each boundary. The purge must be at least `MAX_LOOKBACK` (15 min + the 60 s deadline), or the splitter refuses. An incident belongs to the split where it is first observed, and its examples in a later split are dropped.
    - **Output:** CSVs keep raw features, and missing provider metrics are empty cells. `episode_ids` is grouping metadata, not a feature. `manifest.json` records the seed, boundaries, counts and prevalence.
    - **Seed 42, 14 days:** 60,535 payments. Train 38,851 (5.8 % delayed), validation 8,248 (9.0 %), test 12,675 (6.6 %). 761 rows fell in the purge gaps and none spanned an incident.
  - **Leakage proof:**
    - Flipping one payment's label changes no feature observable before its deadline, including its own (`LeakageTest`).
    - Extending the horizon changes no earlier example.
    - Mutation check: widening the delay window to include unresolved payments turns both `LeakageTest` and `TelemetryObserverTest` red.
  - `PaymentFeatures` (Task 2.3's record) landed early because the dataset needs it. `FeatureEncoder`, `Standardizer` and the rule baseline remain Task 2.3.
- **Week-2 risk results (Tasks 2.3–2.10, 2026-11-28).**
  - **Held-out test** (seed 42, 12,675 rows, prevalence 6.64 %), through the serving path:
    - `risk-lr-v1`: PR-AUC 0.222, Brier 0.0572 (a constant guess scores 0.0620); at HIGH ≥ 30, precision 0.344 and recall 0.162.
    - `rules-v1`: PR-AUC 0.159; at ≥ 30, precision 0.139 and recall 0.767.
    - The model is at chance on normal traffic (PR-AUC 0.012 vs 0.011), by design: unexpected failures are unpredictable.
    - The UI still says "risk index", not "%": Brier beats the constant baseline, but no reliability check has been done yet (D3).
  - **Live endpoint latency:** `POST /api/v1/topups/{id}/risk` on the real jars with Compose PostgreSQL. 200 calls after 10 warm-up, client-side on localhost, including the DB insert and audit row: p50 14.4 ms, p95 22.7 ms, p99 42.6 ms, max 83.2 ms. Target p95 < 500 ms. Model `predict` alone: p50 1 µs, p95 3 µs.
  - **Merchant latency is not predictive in this simulator.** In the live run, an injected MERCHANT_LATENCY episode turned the "Merchant response time" signal to Degraded while the model stayed LOW (4/100). In `OutcomeModel`, merchant latency only slows probes and never delays a confirmation, so the model correctly learned it carries no risk; the rule baseline would have flagged it. If a real merchant's callbacks do slow down with its own latency, change the simulator's outcome model and retrain; don't hand-tune the policy.

- **Week-3 webhook inbox, state and idempotency decisions (Tasks 3.1–3.3, 2026-11-28).**
  - **Signature.** `PayShield-Signature: t=<unix>,v1=<hex>`, where v1 = HMAC-SHA256(secret, `t + "." + rawBody`). It is verified over the exact request bytes, read bounded (64 KiB) before any parsing, with a constant-time compare. Any configured secret may match (rotation). Multiple `v1` values are allowed, unknown schemes are ignored, and a duplicate `t` is malformed. The replay window is ±300 s on the signed timestamp. Inside the window a byte-identical replay is absorbed by the `(provider, event_id)` inbox. Every authentication failure gets the same 401 ProblemDetail, and the attempt is recorded in `webhook_rejections` as a hash and reason code only. A forged event therefore never occupies an event id.
  - **Inbox order:** authenticate → parse → upsert `provider_events` (counting `delivery_count`) → claim → settle → mark.
    - **Claim:** `claimed_until`, 30 s, added by V2. It is a timestamp lease, never a held row lock. A duplicate delivery that arrives while the event is being processed gets 2xx without reprocessing. A FAILED event, or a claim left behind by a crash, is reprocessed on the provider's next retry. Processing errors return 5xx, so the simulator retries; 4xx is never retried.
    - **Same event id with a different payload:** recorded as rejection `EVENT_ID_REUSED`, not applied, and answered 2xx (a retry cannot fix it).
    - **Quarantined, not applied:** an unknown merchant reference (`attempt_id` NULL, no FK error), an unrecognised `recovery` value, and an identity/amount/currency/reference mismatch (which also escalates the attempt). A provider status it doesn't recognise maps to UNKNOWN.
    - **Shared processing:** webhooks go through `PaymentSettlement`, the same path as lookups, so monotonic state, the escalation hard stop and exactly-once credit apply unchanged.
  - **Monotonic dimensions (§10).** Provider status keeps its evidence classifier (`ProviderStatusTransitions`). Wallet and recovery now have explicit forward-only tables (`WalletStatusTransitions`, `RecoveryStatusTransitions`), enforced in `PaymentAttempt`; a refused move throws, because it is an internal bug, not evidence. Two holes are closed:
    - `ESCALATED → NONE / RECONCILIATION_PENDING` is now refused. Only an authorised resolution (Task 3.9) may clear an escalation, through its own explicit path.
    - `markCreditException` now refuses CREDITED or REVERSED (it would downgrade a credit) and anything that isn't a verified success.
    - **Regression matrix:** `MonotonicStateIT`, 11 evidence orders plus a webhook-vs-lookup race and the ledger-constraint backstop.
  - **Idempotent pay (§14).** `POST /topups/{id}/pay` is idempotent per (customer, Idempotency-Key) through `payment_requests` (V3).
    - **Request hash:** `sha256("pay-v1|" + intentId + "|" + acknowledgeRisk)`.
    - **Same key and hash:** 200 with the current view and `Idempotent-Replayed: true`. There is no gate and no provider call, even after a verified failure has made the intent payable again. One live attempt per intent could not catch that case.
    - **Same key, different request:** a different intent or a different acknowledgement gives 409 `IDEMPOTENCY_KEY_REUSED`, as a ProblemDetail that never echoes the key.
    - **Binding:** the key row is written under the intent lock, before an attempt exists. A gate refusal therefore rolls it back and leaves the key unused. Keys are scoped per customer, and a stranger still gets 404 before any key logic runs.
    - **Joining:** a different key on a live attempt joins that attempt and is bound too.
    - **Lock order:** intent → payment_requests → attempt → case → wallet.
    - **UI:** `topup.js` keeps one key per page load (a successful Pay reloads the page and so gets a fresh key) and reloads on `IDEMPOTENCY_KEY_REUSED`.
    - **Retention:** keys never expire in the MVP.
  - **Live check (2026-11-28, real simulator and app jars, Compose PostgreSQL, no customer status checks):** every magic-amount scenario reached its expected state from webhooks alone.

    | Scenario | Result |
    |---|---|
    | HEALTHY | Completed, 1 credit |
    | CALLBACK_DUPLICATE | Completed, event `x3`, 1 credit |
    | CALLBACK_OUT_OF_ORDER | Completed, late PENDING `IGNORED` |
    | FINAL_FAILURE | Failed |
    | SUCCESS_THEN_REVERSAL | Under review, credit kept, no automatic debit before Task 3.4 |
    | AMOUNT_MISMATCH | Under review, event `QUARANTINED` |
    | BAD_SIGNATURE | Still Pending, 1 `SIGNATURE_MISMATCH` rejection |

    - **Balance delta:** exactly +200,013 paise.
    - **Pay retries:** every same-key retry was answered `Idempotent-Replayed: true`.
    - **Logs:** no secret, signature, password or email in either log. The single ERROR line is the adapter's existing echo-mismatch log for AMOUNT_MISMATCH.
    - **Contract trip-wire:** this run partly covers it (real webhook shape and signature), but it is not yet an automated test.

- **Week-3 reconciliation, security, observability and Screens 3–4 (Tasks 3.5–3.9, 2026-11-28).**
  - **Reconciliation loop**, in `ReconciliationJob`, every 5 s:
    1. `CaseOpener` opens at most one case per due, unresolved attempt (partial unique index + `ON CONFLICT`), with the case row and its `CASE_OPENED` audit in one transaction. The case keeps the attempt's due time, so the oldest problem goes first.
    2. `CaseClaimer` leases a batch with `FOR UPDATE SKIP LOCKED` in a short committed transaction; `lease_until` is 30 s. Workers never wait on each other.
    3. The provider call happens with **no lock held** (tested: another transaction locks both rows mid-call within 200 ms).
    4. `ReconciliationService.complete` re-locks intent → attempt → case and **re-checks the lease**, so a reclaimed worker's late result is discarded.
    5. **Backoff:** 5 s × 2ⁿ, capped at 5 min, no jitter, so it is deterministic and testable. Add jitter before running many workers against a real provider.
    - Each check runs under its own correlation id (`recon-<uuid>`).
  - **The SLA escalates the case, not the attempt.** After 30 min the case becomes ESCALATED, a `CASE_ESCALATED` audit row is written with reason `SLA_BREACHED`, and the console flags it. The attempt is **not** frozen, so a provider confirmation that finally arrives is still credited and closes the case on its own.
    - This deliberately departs from plan Task 3.5, which escalated the attempt. Doing that would apply the contradicted-evidence hard stop to a payment that is merely slow, and the customer's money would sit uncredited.
    - Contradicted evidence (attempt ESCALATED) opens straight into an ESCALATED case. It is never looked up automatically and never auto-resolves.
  - **Admin recheck = one evidence lookup** (`recheck_requested_by`, V4). Recheck queues a check for now. On a disputed attempt it allows exactly one provider lookup (`verifyRequested`): the status is applied monotonically and audited, escalation still blocks credit, and a "not found" never triggers a re-send.
    - **Admin escalate:** freezes the attempt (the customer sees Under review). It takes a note of at most 200 characters, and the UI warns against including personal details.
    - There is **no "mark paid" or "resolve" endpoint** (tested).
  - **Intent expiry:** OPEN and past the TTL with no live attempt becomes EXPIRED, audited as `INTENT_EXPIRED`. A concurrent pay holds the intent lock; the UPDATE waits for it and re-checks `status = 'OPEN'`.
  - **Security findings fixed.** `SecurityHardeningIT` covers object-level 404s on every customer route, RBAC both ways, CSRF scope, actuator exposure, error hygiene, mass assignment and headers. It found:
    - (a) `POST /pay` with `{}` gave a 400, because Jackson 3 refuses a missing primitive. `acknowledgeRisk` is now nullable and defaults to false.
    - (b) Anonymous `/actuator/**` was redirected (302) to the HTML sign-in page. It now gets the API's 401/403 ProblemDetail.
    - **Session cookie:** `PSSESSION`, HttpOnly, SameSite=Lax, 30-minute timeout. `Secure` belongs to the Week-4 HTTPS profile.
    - **Method security:** URL-level RBAC is the enforcement point. Method-level `@PreAuthorize` was not added, because `ApiExceptionHandler`'s catch-all would turn its `AccessDeniedException` into a 500. Revisit if a second layer is wanted.
  - **Observability.** `CorrelationIdFilter` runs first, before Security, so a 401 is correlated too. It keeps a well-formed incoming `X-Correlation-Id` (`[A-Za-z0-9-]{8,64}`); anything else is replaced and never reflected. The id goes to the MDC (`[cid=…]` in every log line), to `audit_events.correlation_id`, to the provider call (`RestClientCustomizer`) and to the simulator's logs (its own filter).
    - **Metrics, low-cardinality tags only:**
      - `payshield.provider.calls{provider,op,outcome}`, a timer whose outcome is the result type;
      - `payshield.webhook.received{outcome}`;
      - `payshield.wallet.credits{outcome}`, counted after the credit transaction committed;
      - `payshield.risk.assessments{level,model,hardOutage}`;
      - `payshield.reconciliation.checks{outcome}` and the `payshield.reconciliation.run` timer;
      - a `payshield.reconciliation.cases{status}` gauge, cached for 10 s. Alert on ESCALATED > 0.
    - **Access:** metrics are admin-only, and anonymous users see `/actuator/health` (status only).
    - **Log hygiene:** `LogHygieneIT` drives a full journey at DEBUG and asserts that no password, email, webhook secret, signature, body fragment, bearer key, session cookie or CSRF token appears in the logs.
  - **Screen 3** (customer):
    - **Facts:** separate provider-status, wallet-credit and support-reference rows (the first 8 characters of the intent id; this is what support searches for).
    - **Timeline:** an allow-list. Unmapped codes are hidden, and contradicted evidence reads as "Escalated to our support team". Consecutive repeats collapse.
    - **"What to do now" guidance:** the "don't pay again" step appears exactly where `TopupControls.hold` does, a bank-debit explanation never promises money moved, and every page says never to share the UPI PIN or OTP.
  - **Screen 4** (admin):
    - A server-rendered list that works without JavaScript.
    - Status/reason filters plus an exact-match search on support reference, provider reference or case id. Inputs are an enum and an allow-listed token, and the SQL is built from constant fragments with bound parameters.
    - Escalated cases are listed first, then the oldest, with an SLA clock meter per row.
    - A case drawer (admin.js, textContent only) with facts, a newest-first raw audit timeline with actor kinds, provider events and the ledger.
    - Recheck, Escalate (with a confirmation modal) and the evidence report.
    - **Evidence report:** a JSON attachment (`payshield-case-evidence/1`) with `generatedBy`, a statement of what PayShield can and cannot know, and no email or payload. The export itself is audited (`REPORT_EXPORTED`).
    - Console CSS is in `admin.css`, which only the admin shell loads.
  - **Simulator correlation:** the simulator keeps the app's id for its request logs (one line per create or lookup) and restores it on the payment's scheduled webhooks, which carry it back as `X-Correlation-Id`. The app's inbox log lines and audit rows for that payment then share the pay request's id.
  - **Live check (2026-11-28, real jars, Compose PostgreSQL, no customer status checks):** each top-up had a fixed correlation id.

    | Scenario | Result |
    |---|---|
    | Lost callback | Case opened at the 60 s deadline, provider lookup, credited once, case RESOLVED |
    | Forged webhook | 401, then recovered the same way |
    | Amount mismatch | ESCALATED case `PROVIDER_DATA_CONFLICT`, never credited or polled; the customer sees Under review |
    | Healthy | Webhook, no case |

    - **Cookies and access:** the session cookie is `PSSESSION; HttpOnly; SameSite=Lax`, and anonymous `/actuator/metrics` gets a 401.
    - **Logs:** no password, key, webhook secret, signature or email. The one ERROR line (the existing echo-mismatch log) now carries `cid=e2e-amount-mismatch-0001`.
    - **Screenshots** are in `docs/screens/week3/`:

      | File | Shows |
      |---|---|
      | 01, 02 | Pending, desktop and phone |
      | 03 | Under review, phone |
      | 04 | Console, desktop |
      | 05 | Case drawer |
      | 06 | Escalate dialog |
      | 07 | Console, phone |
      | 08 | Recovered by reconciliation, phone |

    - **Screenshot findings, all fixed with a test:**
      - (a) the console's empty state rendered alongside results: `th:replace` runs before `th:if` on the same element;
      - (b) escalated cases showed an SLA countdown and an "auto-check" time that no provider check backs;
      - (c) the PIN/OTP warning was duplicated, and "status check started" appeared on a conflict case that is never polled.
    - **Operational lesson:** running Maven while the live app runs from `app/target/*.jar` rewrites that jar under the JVM, and its static resources then hang. Stop the app before building.
  - **Test clock:** `MutableClock` is truncated to microseconds, like TIMESTAMPTZ.

- **Verified reversals and refunds, Task 3.4 (2026-11-28, done to make §17 "verified refund or reversal" pass).** This replaces the interim "recovery evidence escalates" rule.
  - **Where it runs:** verified evidence is applied in `PaymentStateService.applySnapshot`, in the same transaction and before the provider status, so a refund still under way keeps a FAILED attempt's intent blocked.
  - **REVERSED or REFUNDED on a credited wallet:** posts **one** compensating `REVERSAL` entry through `WalletReversalService`. Lock order is intent → attempt → wallet, with `uq(attempt_id, entry_type)` as the backstop. The result is wallet REVERSED plus the matching recovery state.
    - If the money was already spent, the attempt escalates (`REVERSAL_EXCEEDS_BALANCE`). The balance never goes negative.
  - **On an uncredited attempt:** only the recovery state is recorded, and it is never credited, not even alongside SUCCEEDED.
  - **REFUND_PENDING:** recorded only, and the attempt stays due. The case opener now opens `REFUND_PENDING` cases, and verification and reconciliation treat a pending refund as unresolved until the provider confirms it.
  - **Edge cases:** duplicates are silent; a stale step backwards is ignored and audited (`STALE_RECOVERY_IGNORED`); an ESCALATED attempt moves no money in either direction (`RECOVERY_EVIDENCE_WHILE_ESCALATED`).
  - **Customer view:** shows Reversed, Refund pending or Refunded only from this evidence, with plain timeline entries.
  - **Tests updated** from the interim expectations: `PaymentRecoveryEvidenceIT`, `MonotonicStateIT` (now with reversal counts and net balance) and `WebhookIT`.
  - **Coverage:** every §17 row maps to tests in `docs/test-scenarios.md`, including the real-simulator `SimulatorE2EIT`, which closes the "contract test" trip-wire. This removes the class of sub-µs rounding flakes seen in Week 2.

- **§18 comparisons and API docs (Tasks 4.2 to 4.4 partial, 2026-11-28).**
  - **A/B/C** (`ml-training benchmark`, deterministic):
    - **Same data for every arm:** the same 12,675 held-out test attempts from one seeded fault schedule, so the warning policy is the only difference. A warning is the app's HIGH band (index ≥ 30).
    - **Deferral:** a seeded draw per attempt, shared by all arms and never based on the label. Reported at 100 % and at 50 %.
    - **Separate columns:** deferred (split into incidents avoided and unnecessary), completed, completed on time (the only successes), completed delayed, missed incidents and false warnings.
    - **C= cut-off:** chosen on **validation** to match B's recall.
    - **Finding, stated honestly in the report:** at near-equal recall the model raises **more** false warnings than the rules (5,699 vs 3,986). Its higher PR-AUC (0.222 vs 0.159) comes from the high-precision end; in the production band it warns 407 times at precision 0.346 but misses 701 of 842 incidents.
  - **D** (`scripts/benchmark-d.ps1` → `docs/eval/comparison-d.json` → `ml-training comparison-d`):
    - **Setup:** real app and simulator jars, each mode on a **freshly created database** (`payshield_bench_d`), the simulator's 12 scenarios × 10 repetitions, no customer status checks.
    - **Timing:** server-side, from the attempt's creation to the audited event that produced the expected state. Client polling was dropped as the timer after the smoke run showed it inflated times by several seconds.

    | Measure | Recon ON | Recon OFF |
    |---|---|---|
    | Correct within 240 s | 120/120 | 90/120 |
    | Injected mismatches detected (target ≥ 95 %) | 100 % | 40 % |
    | Duplicate credits | 0 | 0 |

    - **What OFF loses:** lost callback, timeout before acceptance and bad signature (10/10 each).
    - **Re-sends:** at most one per top-up, and it reuses the same idempotency key. The simulator recorded at most one payment per top-up.
  - **Reports:** `docs/evaluation-results.md` now has three generator-owned sections (`<!-- evaluation | benchmark | comparison-d :start/end -->`). Each generator replaces only its own section, and output is LF-normalised so it is identical on every OS. Not built yet: the plan's Docker images (Task 4.2); the D script runs the jars directly.
  - **OpenAPI 3.1** (springdoc 3.2.1) at `/v3/api-docs` and `/swagger-ui/index.html`, **ADMIN only**. The JSON spec returns 401/403 ProblemDetail like the API; the UI redirects to sign-in.
    - **Scope:** `/api/v1/**` only (no pages, no actuator).
    - **Security schemes match SecurityConfig per operation:** reads need the session; unsafe methods need the session and CSRF; the webhook needs only its HMAC (`webhookSignature`, described with no example secret).
    - **Errors:** every 4xx/5xx is `application/problem+json` ProblemDetail with a stable `code`. This overrides springdoc's default, which documented pay's 409 with the success body.
    - **Idempotency-Key** is required, with its pattern.
    - **CSP:** relaxed for **styles only** on the Swagger UI paths (one CSP header per response); scripts stay `'self'`. A real-browser check shows 0 console errors.
    - **"Try it out"** is limited to GET (`supported-submit-methods`), so no money can move from a docs page.
    - **Secrets:** `OpenApiIT` asserts that no secret, key, email or internal hash appears in the document.

- Re-tune D3 band cut-offs from the Week-2 validation PR curve; record the final values here. **Done (Week 2): see D3 Bands.**
- ~~Confirm the springdoc 3.x ↔ Boot 4.1.3 pairing when OpenAPI is added (Week 4).~~ **Done:** 3.2.1, see D1.
