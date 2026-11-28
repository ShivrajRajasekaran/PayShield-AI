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
| API docs | `springdoc-openapi-starter-webmvc-ui` 3.x (confirm Boot 4.1 compatibility at Week 4) |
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
| Bands | LOW 0–29 · MEDIUM 30–59 · HIGH 60–100 |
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
  - Before the Week-2 chaos work:
    - Seed determinism must be per payment (a `SplittableRandom` derived from the seed and the merchant reference), not in arrival order, and needs a test.
    - Webhook delivery needs bounded concurrency (semaphore) and ±20 % backoff jitter.
    - Each payment needs an explicit delivery-order policy, so a SUCCEEDED retry still in backoff can't arrive after a later REVERSED event.
- **Escalated-but-credited display (decided 2026-11-27, revisit in Week 3).** `CustomerView.derive(SUCCEEDED, CREDITED, ESCALATED)` shows **Completed**. The common path is benign: an attempt stays UNKNOWN for 30 min, gets escalated, and is later verified and credited. Limitation: `derive` cannot tell that case from a *contradicted* success (provider reports FAILED after the credit, or a verified reversal exceeds the wallet balance). Reconciliation (Tasks 3.4/3.5) must record an escalation reason, so disputed cases render **Under review** and benign ones clear the escalation once credited.
  - **Week 1 rule (Task 1.11 review, 2026-11-28):** escalation is a **hard stop** for automatic processing. A customer status-check on an ESCALATED attempt does nothing, and no automatic credit is applied to an ESCALATED attempt. In Week 1 every escalation is contradicted evidence: a data mismatch, a status conflict, or a provider-reference conflict. When Week 3 adds escalation reasons, benign escalations (an aged UNKNOWN later verified) may be credited automatically again.
  - **Recovery evidence, interim rule (final Week-1 review, 2026-11-28):** until Task 3.4 handles reversals and refunds, any provider snapshot whose `recovery` is not `NONE` escalates the attempt, writes the audit action `PROVIDER_RECOVERY_UNHANDLED`, and never credits the wallet. An attempt that was already credited stays credited. Compensating reversals arrive in Week 3. Known gap: a credited attempt that then gets `REVERSED` evidence becomes `SUCCEEDED + CREDITED + ESCALATED`, which `CustomerView.derive` still renders as **Completed** (see the entry above). This must be rendered as **Under review**, using the escalation reason, before or together with **Task 3.2** (webhook inbox). Task 3.2 is the first point at which the app can *observe* `REVERSED` for a credited attempt: credited attempts are never looked up again, and the Week-2 simulator emits `REVERSED` only on webhooks. The audit row is written once, when the evidence escalates the attempt, so duplicate webhook deliveries do not pile up rows. Initiation answers that carry recovery evidence are mapped to `Indeterminate(RECOVERY_ON_INITIATION)`, so they go through lookup and this rule instead of being credited.

- **Week-2/3 trip-wires (final Week-1 review, 2026-11-28).** Each item below is a known gap that a later task must close explicitly:
  - **Escalated attempts stay due.** They keep a non-null `next_check_at` (now if no check was scheduled, otherwise the existing safety-net instant) until the Week-3 case opener moves or clears it. The Week-3 sweeper must not spin on them: open a case and push `next_check_at` out.
  - **Risk gate insertion point.** Put it in `PaymentOrchestrator.prepare`, *after* the live-attempt short-circuit, so a re-pay of an in-flight attempt is never re-scored. Pass `acknowledgeRisk` through from `POST /topups/{id}/pay`.
  - **New 409 codes in the UI.** `topup.js` must handle the 409 codes from the plan's error table: `RISK_ASSESSMENT_REQUIRED`, `RISK_ASSESSMENT_EXPIRED`, `ACKNOWLEDGEMENT_REQUIRED` and `HARD_OUTAGE`. Render explicit copy for each, never a generic error toast. `RISK_ASSESSMENT_EXPIRED` should re-assess and re-prompt.
  - **Simulator `TIMEOUT_BEFORE_ACCEPT`** needs a path that stores nothing: no payment is created, so a later lookup is a genuine 404. Recovery is lookup → 404 → a re-send with the **same idempotency key** once `not-found-grace` (10 s) has passed, so the simulator must **accept that re-send**. One way is to time out only on the first request per merchant reference. If the fault is derived from the amount alone, every re-send times out again and the app re-sends every 10 s forever.
  - **Simulator `AMOUNT_MISMATCH`** must report a different *integer* paise amount. Never send a fractional value: the adapter rejects those as malformed, so the mismatch quarantine path would never be exercised.
  - **Contract test.** Add a simulator ↔ `SimUpiPaymentProvider` contract test that runs against the real simulator app instead of WireMock stubs, covering the create, replay and lookup shapes and the webhook signature vector.
  - **Config key names.** `payshield.scheduling.enabled` (gates every `@Scheduled` job; tests set it to `false`) and `payshield.webhook.secrets` (`${PAYSHIELD_WEBHOOK_SECRET:},${PAYSHIELD_WEBHOOK_SECRET_NEXT:}`, current and next secret for rotation) are not bound yet. When they are, use exactly these names, because the plan's Week-2/3 tasks and `.env.example`'s variables refer to them.

- Re-tune D3 band cut-offs from the Week-2 validation PR curve; record the final values here.
- Confirm the springdoc 3.x ↔ Boot 4.1.3 pairing when OpenAPI is added (Week 4).
