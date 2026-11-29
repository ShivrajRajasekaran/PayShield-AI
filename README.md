# PayShield AI

**Wallet top-ups over UPI that never lie about money.** PayShield warns customers *before* they pay when payment conditions look degraded, and *after* they pay keeps an uncertain payment honest — "verifying", never "paid" — until verified provider evidence settles it, without ever crediting a wallet twice.

A Spring Boot modular monolith with a Java-native ML risk model (Tribuo), a fault-injecting UPI provider simulator, durable reconciliation and an operator console. Everything runs locally with one command against the simulator. Payment providers are plug-ins: switch one setting and customers pay through **Razorpay Checkout** instead ([DEPLOYMENT.md §5](DEPLOYMENT.md#5-real-payments-with-razorpay-optional)). PayShield itself never handles bank, PIN, OTP or card data.

<p align="center">
  <img src="docs/screens/week4/06-health-check-medium-phone.png" width="230" alt="Payment health check before paying, showing a medium-risk warning">
  &nbsp;
  <img src="docs/screens/week4/09-verifying-provider-down-phone.png" width="230" alt="A payment the provider has not confirmed, shown as Verifying with do-not-pay-again guidance">
  &nbsp;
  <img src="docs/screens/week4/10-under-review-phone.png" width="230" alt="A disputed payment under review, with support reference and activity timeline">
</p>

---

## Contents
[Quick start](#quick-start) · [Free public deployment](#free-public-deployment) · [Demo walkthrough](#demo-walkthrough) · [Architecture](#architecture) · [Guarantees](#guarantees) · [API](#api) · [Benchmarks](#benchmarks) · [Security](#security) · [Development](#development) · [Configuration](#configuration) · [Documentation](#documentation)

## Quick start

Requirements: Docker Desktop (Compose v2). For development without Docker: JDK 21 and Docker for Testcontainers.

```bash
cp .env.example .env          # then replace every placeholder (32+ random chars for the keys and the webhook secret)
docker compose up --build     # postgres + simulator + app; waits for health checks
```

| URL | What |
|---|---|
| http://localhost:8080 | PayShield. Sign in as `customer@payshield.test` or `admin@payshield.test` with the passwords from your `.env` |
| http://localhost:8080/swagger-ui/index.html | OpenAPI 3.1 docs (admin sign-in) |
| http://localhost:8090/sim/panel | Simulator chaos panel (paste `SIM_ADMIN_TOKEN`) |

All ports bind to `127.0.0.1` only. `docker compose down` stops the stack; add `-v` to also delete the database.

## Free public deployment

PayShield runs on **Render Free** with a **Neon Free** PostgreSQL database for **₹0 a month**: one Docker web service on a public HTTPS URL, usable from any phone or laptop. Step-by-step instructions are in **[DEPLOYMENT.md](DEPLOYMENT.md)**, the Blueprint is [`render.yaml`](render.yaml), and measured performance under the free tier's 512 MB / 0.1 CPU is in **[PERFORMANCE_REPORT.md](PERFORMANCE_REPORT.md)**.

- **One container, one free service.** The Dockerfile's default `render` target runs the app on `$PORT` and the simulated provider on loopback inside the same container. That keeps a busy month within Render's 750 free instance-hours, and the provider is never exposed.
- **Public demo access.** *Try the demo* gives every visitor a private, throwaway wallet with one click. No sign-up and no personal data are needed, and creation is rate-limited.
- **Built for a sleeping host.** Every in-flight payment is a database row, and reconciliation runs as soon as the app wakes. Database cold starts get a retryable `503`. There are no keep-alive pings.
- **Free-tier limits.** After 15 idle minutes the first visitor waits about 2–3 minutes for a cold start. The single 0.1-CPU instance is sized for a demo, not for production traffic.

## Demo walkthrough

1. **Top up (Screen 1).** Sign in as the customer, enter an amount, press *Check payment health*.
2. **Health check (Screen 2).** The risk card scores live telemetry (provider latency and timeouts, merchant response time, your connection) with the `risk-lr-v1` model. LOW pays directly; MEDIUM warns; HIGH requires an explicit acknowledgement; a hard outage blocks payment. The result expires after 30 s.
3. **Pay and follow (Screen 3).** The page shows only verified states, a "don't pay again" hold while money may be in flight, a support reference and an activity timeline.
4. **Operate (Screen 4).** Sign in as the admin: the reconciliation queue, SLA clocks, a per-case drawer with the audit timeline, provider events and ledger, *Recheck*, *Escalate* and a downloadable evidence report. There is deliberately **no "mark paid" button**.

**Pick a fault with the amount.** The paise part selects a simulator scenario (whole rupees are healthy):

| Amount | Scenario | What you will see |
|---|---|---|
| ₹100.00 | healthy | Completed within ~3 s |
| ₹100.01 | callback lost | Pending, then recovered by reconciliation after the 60 s deadline |
| ₹100.02 / .03 | duplicate / out-of-order callbacks | Completed, credited exactly once |
| ₹100.04 | long pending | Pending ~90 s, then completed |
| ₹100.05 / .06 | timeout after / before provider acceptance | Verifying ("do not pay again"), then settled by webhook or reconciliation |
| ₹100.07 | final failure | Failed, with debit guidance; retry allowed |
| ₹100.08 / .09 | success then reversal / refund | Credited, then reversed or refunded from provider evidence |
| ₹100.10 | amount mismatch | Under review: escalated to a person, never auto-credited |
| ₹100.11 | bad webhook signature | Rejected with 401; recovered by reconciliation |

Use the chaos panel to inject provider latency, timeout bursts or outages and watch Screen 2 change.

<details>
<summary><b>More screenshots</b></summary>

| | |
|---|---|
| ![Wallet with recent top-ups](docs/screens/week4/04-wallet-history-phone.png) | ![Pending payment on desktop](docs/screens/week4/08-pending-desktop.png) |
| ![Admin reconciliation console](docs/screens/week4/12-admin-console-desktop.png) | ![Admin case drawer with facts and audit timeline](docs/screens/week4/13-admin-case-drawer-desktop.png) |
| ![Escalate dialog](docs/screens/week4/14-admin-escalate-dialog-desktop.png) | ![API documentation](docs/screens/week4/01-swagger-ui-admin.png) |

</details>

## Architecture

```mermaid
flowchart LR
    subgraph Browser
        UI["Thymeleaf pages + vanilla JS<br/>(strict CSP, no inline script)"]
    end

    subgraph App["app — Spring Boot modular monolith :8080"]
        direction TB
        WEB["web / identity<br/>pages, session auth, RBAC, CSRF,<br/>login throttle"]
        RISK["risk<br/>telemetry → features → risk-lr-v1<br/>(budgeted, rules-v1 fallback)"]
        PAY["payment<br/>intents, idempotent pay,<br/>monotonic state machine"]
        WAL["wallet<br/>append-only ledger,<br/>exactly-once credit"]
        WH["webhook<br/>raw-body HMAC, replay window,<br/>durable inbox"]
        REC["reconciliation<br/>SKIP LOCKED leases, backoff,<br/>SLA escalation"]
        SUP["support<br/>admin console, audit,<br/>evidence report"]
    end

    DB[("PostgreSQL 17<br/>Flyway schema,<br/>unique-constraint backstops")]
    SIM["simulator :8090<br/>simulated UPI provider<br/>+ seeded fault scenarios"]

    UI -- "session cookie + CSRF" --> WEB
    WEB --> RISK & PAY & SUP
    PAY -- "initiate / status lookup<br/>(API key, timeouts, no DB lock held)" --> SIM
    SIM -- "signed webhooks" --> WH
    WH --> PAY
    REC -- "lookup when overdue" --> SIM
    REC --> PAY
    PAY --> WAL
    RISK -. "probes" .-> SIM
    WEB & RISK & PAY & WAL & WH & REC & SUP --- DB
```

| Module | Purpose |
|---|---|
| `app` | The product: customer and admin UI, JSON API, payments, wallet, webhooks, reconciliation, risk serving |
| `risk-model` | Plain Java (no Spring): feature schema, encoding, calibration, Tribuo predictor, integrity-checked model artifact. Shared by training and serving, so they cannot drift |
| `ml-training` | CLI: generates simulator telemetry, trains and evaluates `risk-lr-v1`, runs the benchmarks |
| `simulator` | Stand-in UPI provider: payment API, HMAC-signed webhooks, 12 deterministic fault scenarios, chaos episodes |

Stack: Java 21, Spring Boot 4.1 (Web MVC, Security, Data JPA, Actuator), PostgreSQL 17 + Flyway, Tribuo 4.3, Thymeleaf + Bootstrap 5 + vanilla ES modules, Micrometer, springdoc-openapi. Locked versions and design decisions: [`docs/decisions.md`](docs/decisions.md).

## Guarantees

These are enforced in code and the database, and each has a test (see [`docs/test-scenarios.md`](docs/test-scenarios.md)).

- **No double credit.** A credit needs the attempt row lock (global lock order intent → attempt → case → wallet). `UNIQUE (attempt_id, entry_type)` on the ledger is the final backstop. Concurrent Pay clicks, concurrent duplicate webhooks and a worker racing a webhook all produce exactly one credit.
- **Idempotent initiation.** The same `Idempotency-Key` returns the original result. A different body under the same key is `409`, and a partial unique index allows only one unresolved attempt per top-up.
- **Monotonic, truthful state.** Provider, wallet and recovery are separate state dimensions with whitelisted transitions. A late or duplicate `PENDING` can never downgrade `SUCCEEDED`. The UI never says "paid" or "money returned" without verified provider evidence.
- **No locks across the network.** Reconciliation claims due cases with `FOR UPDATE SKIP LOCKED` and a lease, commits, calls the provider with no lock held, then re-locks and checks the lease before writing. A crashed worker loses nothing.
- **Money is integers.** Paise are stored as `BIGINT`, `BigDecimal` is used at the API edge, and timestamps are `TIMESTAMPTZ` UTC.

## API

Interactive docs at **`/swagger-ui/index.html`** and the spec at **`/v3/api-docs`** (OpenAPI 3.1, admin only, "Try it out" restricted to `GET`). Errors are RFC 9457 `ProblemDetail` with a stable `code`.

| Method & path | Role | Purpose |
|---|---|---|
| `GET /api/v1/wallet`, `GET /api/v1/wallet/entries` | customer | Balance and ledger |
| `POST /api/v1/topups` | customer | Create a top-up intent (`Idempotency-Key`) |
| `GET /api/v1/topups/{id}` | customer (owner) | Top-up with customer view, attempt and controls |
| `POST /api/v1/topups/{id}/risk` | customer (owner) | Pre-payment health check |
| `POST /api/v1/topups/{id}/pay` | customer (owner) | Initiate payment (`Idempotency-Key`; gated by a fresh health check) |
| `POST /api/v1/topups/{id}/status-check` | customer (owner) | Ask the provider now (rate-limited) |
| `GET /api/v1/admin/reconciliation` | admin | Queue with filters and counts |
| `GET /api/v1/admin/reconciliation/{id}` | admin | Case facts, audit timeline, provider events, ledger |
| `POST /api/v1/admin/reconciliation/{id}/recheck` · `/escalate` | admin | Queue a provider check · hand to a person |
| `GET /api/v1/admin/reconciliation/{id}/report` | admin | Evidence report (JSON download, `no-store`) |
| `POST /api/v1/webhooks/simupi` | provider (HMAC) | Signed provider events |

## Benchmarks

Full methodology and tables: [`docs/evaluation-results.md`](docs/evaluation-results.md). The data is synthetic simulator data, so these numbers describe the prototype, not real-world UPI.

**Reconciliation on vs off** (real app and simulator, 12 fault scenarios × 10 runs, same fault schedule):

| Measure | Reconciliation ON | OFF |
|---|---:|---:|
| Payments in their correct state within 240 s | **120 / 120** | 90 / 120 |
| Injected mismatches detected (target ≥ 95 %) | **100 %** | 40 % |
| Duplicate wallet credits (target 0) | **0** | 0 |
| Provider payments recorded per top-up, max | 1 | 1 |

**Risk model on held-out data** (12,675 test attempts, 6.6 % delayed):

| Predictor | PR-AUC | Brier | At the HIGH band (≥ 30): precision / recall |
|---|---:|---:|---:|
| `risk-lr-v1` (calibrated logistic regression) | **0.222** | **0.057** | 0.344 / 0.162 |
| `rules-v1` (baseline) | 0.159 | 0.116 | 0.139 / 0.767 |

At that band the model warns **2.2 %** of healthy payments, against **33.7 %** for the rules (false-positive rate), but its F1 is lower: 0.220 against 0.236. Its probabilities are well calibrated below 0.30, and overconfident in the small bin above 0.50. Confusion matrices, F1, FPR and the calibration table are in the evaluation report. The model's warnings are far more precise (407 vs 4,632 HIGH warnings on the same schedule) but catch fewer incidents. Neither policy prevents an incident; a warning only moves it from "completed late" to "deferred". Reconciliation is what makes late payments end correctly. Inference costs p50 3 µs and p99 20 µs, under a 250 ms budget with a rules fallback.

## Security

| Threat | Control |
|---|---|
| Forged or replayed webhooks | HMAC-SHA256 over the **raw body** plus a signed timestamp (±300 s) and constant-time compare. A 64 KiB cap applies before reading. `(provider, event_id)` deduplication with a payload-hash check. Secret rotation via `_NEXT` |
| Webhook spam filling storage | Refused deliveries keep only a hash and a reason, and are purged after 7 days in bounded batches |
| Credential guessing | Per-account login throttle: 5 free failures, then a cooldown from 30 s doubling to 15 min. Unknown emails are throttled identically (no enumeration). Delegating password encoder (bcrypt) |
| Abuse of the public demo | Per-client API budgets in production (120 requests and 30 writes per minute; `429` + `Retry-After`). Guest-account creation is limited per client and in total. Each guest wallet is isolated by owner like any customer's |
| Database outages | A cold or unreachable database answers `503` + `Retry-After` (logged as a warning, never a stack trace to the client). A webhook that gets a `503` is re-delivered by the provider and applied exactly once |
| Transport | Render terminates HTTPS. In production the session cookie is `Secure`, forwarded headers are trusted only from private-range proxies, and Neon is reached over verified TLS |
| CSRF / clickjacking / XSS | Session CSRF tokens everywhere except the HMAC webhook route. `SameSite=Lax` HttpOnly cookie. Strict CSP with no inline script. `frame-ancestors 'none'`. All DOM writes via `textContent` |
| Broken access control | Every customer query is scoped by owner (`404`, never `403`, for foreign ids). `/admin/**`, the admin API, actuator metrics and the API docs require `ADMIN` |
| Data leaks | No secrets, emails, request bodies or row values in logs: exceptions are logged by class, Postgres error detail is disabled, a correlation ID is carried app → simulator → webhook. No stack traces in responses. `.env` is git-ignored and containers run as non-root |
| Supply chain | Pinned versions, Maven wrapper with SHA-256-verified distribution, integrity-checked model artifact (refuses a tampered model) |

Residual risks for a real deployment:
- The `prod` profile already sets the `Secure` cookie. For any other HTTPS deployment, set `PAYSHIELD_COOKIE_SECURE=true`.
- The login throttle and API budgets are per instance (in memory). A multi-instance deployment needs an edge rate limit.
- Keep provider secrets in a secrets manager rather than `.env`.

## Development

```powershell
# Windows PowerShell (bash: ./mvnw and `set -a; . ./.env; set +a`)
. .\scripts\dev-env.ps1                  # loads .env into this shell (values are never printed)
docker compose up -d postgres            # database only
.\mvnw.cmd clean verify                  # all modules: unit tests + Testcontainers/WireMock integration tests
java -jar simulator\target\simulator-0.1.0-SNAPSHOT-exec.jar
java -jar app\target\app-0.1.0-SNAPSHOT.jar --spring.profiles.active=demo
```

The test suite covers every failure scenario in the spec (§17), including:
- concurrent Pay clicks, and concurrent or out-of-order callbacks;
- a timeout after provider acceptance;
- a wallet database failure mid-credit;
- a worker restart after lease expiry;
- reversals and refunds;
- an end-to-end run against the real simulator jar;
- a database that freezes mid-webhook, and reconciliation after the app was asleep.

Each of the 16 deployment-brief scenarios is mapped to its tests in [`docs/test-scenarios.md`](docs/test-scenarios.md). CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) runs the same `verify` and builds the Render image on every push.

Load-test the real customer journey with Apache JMeter. The plan is [`load-test/payshield-load.jmx`](load-test/payshield-load.jmx), and JMeter is fetched from Maven Central:

```powershell
.\mvnw.cmd -f load-test\pom.xml verify -Dusers=10 -Dduration=120 -Dport=58080   # HTML report: load-test\target\jmeter\reports
```

Rebuild the model and reports with the training CLI:

```powershell
java -jar ml-training\target\ml-training-0.1.0-SNAPSHOT.jar train      # writes app/src/main/resources/models/risk-lr-v1
java -jar ml-training\target\ml-training-0.1.0-SNAPSHOT.jar evaluate   # updates docs/evaluation-results.md
.\scripts\benchmark-d.ps1                                               # comparison D: reconciliation on vs off
```

## Configuration

Every secret comes from the environment; see [`.env.example`](.env.example). Startup fails fast when one is missing or too short.

| Variable | Required | Purpose |
|---|---|---|
| `POSTGRES_USER`, `POSTGRES_PASSWORD` | yes | Database credentials |
| `SIM_API_KEY` | yes | App → simulator API key (32+ chars) |
| `SIM_ADMIN_TOKEN` | yes | Simulator chaos/admin token (32+ chars) |
| `PAYSHIELD_WEBHOOK_SECRET` (`_NEXT`) | yes | Webhook HMAC secret (32+ chars); `_NEXT` enables rotation |
| `PAYSHIELD_DEMO_CUSTOMER_PASSWORD`, `PAYSHIELD_DEMO_ADMIN_PASSWORD` | `demo` profile | Seeded demo users |
| `PAYSHIELD_COOKIE_SECURE` | no (`false`) | `true` behind HTTPS |
| `PAYSHIELD_RECONCILIATION_ENABLED` | no (`true`) | Background recovery loop |
| `PAYSHIELD_API_DOCS_ENABLED` | no (`true`; `false` under `prod`) | OpenAPI and Swagger UI (admin only) |
| `DATABASE_URL`, `DATABASE_USERNAME`, `DATABASE_PASSWORD` | `prod` profile | Neon JDBC URL (verified TLS) and credentials |
| `PAYSHIELD_GUEST_ACCESS_ENABLED` | no (`true` under `prod`) | The public *Try the demo* button |
| `PAYSHIELD_RAZORPAY_ENABLED` | no (`false`) | Load the Razorpay provider (needs the two keys below) |
| `PAYSHIELD_PROVIDER_DEFAULT` | no (`simupi`) | Where new payments go: `razorpay` or `simupi`. Each payment keeps its own provider for status checks |
| `RAZORPAY_KEY_ID`, `RAZORPAY_KEY_SECRET` | with Razorpay | API key (`rzp_test_…` or `rzp_live_…`) and secret |
| `RAZORPAY_WEBHOOK_SECRET` | no | Webhook signing secret; blank refuses Razorpay webhooks (payments still settle by lookup) |
| `PORT` | set by Render | The HTTP port (default 8080 locally) |

Health: `/actuator/health`, `/actuator/health/liveness` and `/actuator/health/readiness` are public and report status only. Metrics are under `/actuator/metrics` (admin only). They include `http.server.requests` with p50/p95/p99, `payshield.risk.inference`, `payshield.payment.settlement`, `payshield.reconciliation.*`, `payshield.wallet.credits`, `hikaricp.connections.*`, `container.memory.used`/`limit`, and the JVM memory, GC, thread and CPU meters.

## Documentation

| Document | Contents |
|---|---|
| [`PayShield-AI-Java-Project.md`](PayShield-AI-Java-Project.md) | Product and system specification (requirements, schema, state model, §17 scenarios, §18 evaluation) |
| [`DEPLOYMENT.md`](DEPLOYMENT.md) | Free public deployment on Render + Neon, step by step, and how to verify it |
| [`PERFORMANCE_REPORT.md`](PERFORMANCE_REPORT.md) | Startup, memory and load-test results under Render Free's 512 MB / 0.1 CPU, with before/after |
| [`docs/decisions.md`](docs/decisions.md) | Locked decisions: versions, risk gating and thresholds, simulator auth and faults, design tokens |
| [`docs/test-scenarios.md`](docs/test-scenarios.md) | Each §17 scenario mapped to the tests that prove it |
| [`docs/evaluation-results.md`](docs/evaluation-results.md) | Model evaluation and §18 benchmarks |
| [`docs/implementation-plan.md`](docs/implementation-plan.md) | Task-by-task build plan |

```
app/            Spring Boot application (src/main/java/com/payshield/{identity,wallet,risk,payment,webhook,reconciliation,support,web})
risk-model/     feature schema, calibration, Tribuo predictor, model artifact format
ml-training/    dataset generation, training, evaluation and benchmark CLI
simulator/      simulated UPI provider with fault scenarios and chaos panel
docs/           decisions, evaluation, test map, screenshots
```
