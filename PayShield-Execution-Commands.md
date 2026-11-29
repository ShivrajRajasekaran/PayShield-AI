# PayShield AI — Claude Code Start-to-End Execution Commands

> **Project root:** `C:\Users\shivraj\Desktop\PayShield`  
> **Blueprint:** `PayShield-AI-Java-Project.md`  
> **Claude Code config:** `CLAUDE.md` + **41 project-local skills** already installed in `.claude\skills\` (plus global `playwright-cli` in `~/.claude/skills/`)

---

## Already Added for You in This Workspace

- `CLAUDE.md` — Stack rules, fintech UI/UX standards, financial/concurrency invariants, and skill mappings
- `.claude\skills\` (**41 verified skills**):
  - **Planning & Execution:** `ask-questions-if-underspecified`, `anti-sycophancy`, `grill-me`, `grilling`, `writing-plans`, `executing-plans`, `subagent-driven-development`, `using-git-worktrees`, `finishing-a-development-branch`
  - **Code Quality & Testing:** `super-code` (incl. `java/SKILL.md`), `tdd`, `systematic-debugging`, `verification-before-completion`, `test-fixing`, `windows-shell-reliability`
  - **Java, DB, Payments & Docs:** `java-pro`, `postgresql`, `postgres-best-practices`, `database-migrations-sql-migrations`, `payment-integration`, `api-design-principles`, `api-patterns`, `api-documenter`, `docker-expert`, `observability-engineer`
  - **Professional Product UI/UX & Visual QA:** `frontend-design`, `ui-ux-pro-max`, `ui-ux-designer`, `modern-javascript-patterns`, `ui-visual-validator`
  - **Security & Production-Grade Hardening:** `backend-security-coder`, `api-security-best-practices`, `threat-modeling-expert`, `api-testing-observability-api-mock`, `code-reviewer`, `code-review-excellence`, `vibe-code-auditor`, `production-code-audit`, `codebase-audit-pre-push`, `requesting-code-review`, `receiving-code-review`

---

## Step 0 — Terminal Prerequisites (Run Once in PowerShell)

> [!IMPORTANT]
> Machine check results:
> - `claude`, `docker`, and `git` are installed.
> - `java` is **JDK 25** (`jdk-25.0.2.10-hotspot`), while `PayShield-AI-Java-Project.md` targets **Java 21 LTS**. Installing JDK 21 is recommended for Tribuo/Spring compatibility (or enforce `<maven.compiler.release>21</maven.compiler.release>` in Maven).
> - `mvn` is **not in `PATH`** — install Maven below OR let Step 2.1 generate Maven Wrapper (`mvnw.cmd`).

```powershell
cd C:\Users\shivraj\Desktop\PayShield

# 1. Initialize git repo (needed for worktrees, diffs, and safe commits)
git init
git add PayShield-AI-Java-Project.md CLAUDE.md .claude
git commit -m "chore: add PayShield blueprint, CLAUDE.md, and 41 curated Claude skills"

# 2. Verify Docker Desktop is running (required for PostgreSQL + Testcontainers)
docker info | Select-Object -First 10

# 3. Optional (recommended): install JDK 21 LTS via winget, and Maven via Chocolatey (Admin PowerShell), then open a fresh terminal
winget install EclipseAdoptium.Temurin.21.JDK
choco install maven -y   # Run in Administrator PowerShell (or skip & use ./mvnw.cmd generated in Step 2.1)
```

---

## Step 1 — Sharpen Product Design & Create Master Plan (Plan Mode)

Start Claude Code in **Plan Mode** so it grills open questions and writes a production-grade plan before touching code.

```powershell
cd C:\Users\shivraj\Desktop\PayShield
claude --permission-mode plan "Read PayShield-AI-Java-Project.md and CLAUDE.md. Invoke /grilling and /ask-questions-if-underspecified to lock down: (1) Spring Boot + Tribuo + Java 21/25 compatible versions, (2) Maven Wrapper setup, (3) risk thresholds & expiry window, (4) simulated provider auth & fault defaults, and (5) a cohesive fintech visual design system (palette, typography, layout tokens) for Thymeleaf + Bootstrap 5."
```

Once `/grilling` finishes in that session, generate the master plan:

```text
/writing-plans Turn our agreed decisions and PayShield-AI-Java-Project.md (Weeks 1-4) into docs/implementation-plan.md with bite-sized TDD tasks, exact Maven module file paths, UI design tokens, and verification commands.
```

```powershell
git add docs/implementation-plan.md
git commit -m "docs: add 4-week production implementation plan"
```

---

## Step 2 — Week 1: Maven Multi-Module, PostgreSQL/Flyway, Normal Top-Up & Fintech UI Foundation

### 2.1 Scaffold Maven project + Docker Compose + `.env.example` + verify Tribuo compatibility

```powershell
claude "Invoke /java-pro and /docker-expert. Follow docs/implementation-plan.md Week 1 to scaffold the multi-module Maven build (pom.xml, mvnw.cmd, app/, simulator/, ml-training/), compose.yaml (PostgreSQL + healthcheck), .gitignore, and .env.example. Verify Spring Boot + Tribuo + Java compatibility and prove ./mvnw.cmd test-compile succeeds. Invoke /verification-before-completion before reporting done."
```

### 2.2 PostgreSQL schema & Flyway migrations (§13)

```powershell
claude "Invoke /postgresql, /postgres-best-practices, and /database-migrations-sql-migrations. Write Flyway migrations under app/src/main/resources/db/migration/ for all 9 tables in §13 (customers, wallets, topup_intents, risk_assessments, payment_attempts, provider_events, wallet_entries, reconciliation_cases, audit_events) with TIMESTAMPTZ, BIGINT paise, partial unique index for one active unresolved attempt per intent, unique (provider, event_id), unique (attempt_id, entry_type), and due-job indexes. Start PostgreSQL via compose.yaml and verify Flyway migration runs cleanly."
```

### 2.3 Normal top-up flow, simulator service & Fintech Design System + Screen 1 UI

```powershell
claude "Invoke /subagent-driven-development with /tdd, /java-pro, /super-code, /api-design-principles, /api-testing-observability-api-mock, /frontend-design, /ui-ux-pro-max, and /ui-ux-designer. Implement Week 1: identity (seeded customer/admin + clean login screen), wallet, payment (create intent + normal top-up), standalone simulator module (normal flow + health probes), shared Thymeleaf layout + CSS design tokens (high-trust fintech palette, WCAG AA contrast, responsive cards, crisp INR formatting), and Screen 1 (Add wallet balance + transaction history). Verify with JUnit 5 + Testcontainers and run /verification-before-completion."
```

**Checkpoint (PowerShell):**
```powershell
docker compose up -d
./mvnw.cmd test
git add -A && git commit -m "feat: week 1 multi-module setup, flyway schema, simulator, and fintech UI foundation"
```

---

## Step 3 — Week 2: Fault Injection, Synthetic Dataset, Tribuo ML & Risk Warning Screen

### 3.1 Fault injection in `simulator` + synthetic dataset generator in `ml-training`

```powershell
claude "Invoke /tdd, /java-pro, /super-code, and /api-testing-observability-api-mock. Add deterministic fault-injection scenarios to simulator (client/merchant latency, provider timeouts, dropped callbacks, out-of-order callbacks, delayed confirmations, reversals) plus an optional simulator control panel, and build the ml-training dataset generator creating time-ordered train/validation/test splits grouped by incident episode with zero label leakage (§11). Run /verification-before-completion."
```

### 3.2 `RuleBasedRiskPredictor`, `TribuoRiskPredictor`, Risk API & Screen 2 UI

```powershell
claude "Invoke /tdd, /java-pro, /super-code, /frontend-design, /ui-ux-pro-max, and /modern-javascript-patterns. Implement RuleBasedRiskPredictor, TribuoRiskPredictor (logistic regression + calibration + versioned artifact loading + explicit UNKNOWN fallback), POST /api/v1/topups/{id}/risk, and Thymeleaf Screen 2 (Pre-payment health risk card with clear LOW/MEDIUM/HIGH/UNKNOWN visual indicators, plain-language reason badges, live recheck state, and loading spinners). Report precision, recall, PR-AUC, Brier score, and endpoint latency on held-out simulator data, then run /verification-before-completion."
```

**Checkpoint (PowerShell):**
```powershell
./mvnw.cmd test
git add -A && git commit -m "feat: week 2 fault injection, tribuo ML pipeline, and risk warning UI"
```

---

## Step 4 — Week 3: Webhook Inbox, Idempotency, Reconciliation, Security & Admin Console

### 4.1 Webhook inbox, signature verification, monotonic state & `WalletCreditService`

```powershell
claude "Invoke /tdd, /payment-integration, /backend-security-coder, /postgres-best-practices, and /super-code. Implement: (1) raw-body HMAC webhook signature verification + replay protection + durable provider_events inbox, (2) §10 monotonic multi-dimensional state transitions (provider/wallet/recovery), (3) idempotent payment initiation (HTTP 409 on idempotency-key body mismatch using ProblemDetail), and (4) transactional WalletCreditService using PESSIMISTIC_WRITE and consistent lock order (§15). Run /verification-before-completion."
```

### 4.2 Reconciliation scheduler, Spring Security, Observability & Screens 3–4

```powershell
claude "Invoke /tdd, /java-pro, /backend-security-coder, /api-security-best-practices, /observability-engineer, /frontend-design, and /ui-ux-pro-max. Implement: (1) ReconciliationJob + ReconciliationService (FOR UPDATE SKIP LOCKED / DB lease, release lock before provider HTTP call, bounded exponential backoff, SLA escalation), (2) Spring Security ownership checks + admin RBAC + CSRF with webhook route exemption, (3) Actuator + Micrometer metrics/correlation IDs without PII/secrets in logs, and (4) polished Thymeleaf Screens 3 (Unresolved payment status + timeline + safe no-double-pay guidance) & 4 (Admin reconciliation console with filters, audit timeline drawer/modal, and downloadable evidence report). Run /verification-before-completion."
```

**Checkpoint (PowerShell):**
```powershell
./mvnw.cmd test
git add -A && git commit -m "feat: week 3 webhook inbox, idempotent credit, reconciliation, security, and admin UI"
```

---

## Step 5 — Week 4: 14 Scenarios, §18 Benchmarks, Live Visual QA, Production Hardening & Polish

### 5.1 Implement & pass all 14 testing scenarios (§17)

```powershell
claude "Invoke /tdd, /test-fixing, and /systematic-debugging. Implement automated JUnit 5, Mockito, Testcontainers (PostgreSQL), and WireMock/simulator tests covering every scenario in §17 of PayShield-AI-Java-Project.md—including concurrent Pay clicks, concurrent duplicate callbacks, out-of-order callbacks, timeout after provider acceptance, wallet DB failure recovery, and worker restart after lease expiry. Fix any failures until ./mvnw.cmd verify passes 100%."
```

### 5.2 Run the 4 controlled comparisons (§18) & add OpenAPI interactive API docs

```powershell
claude "Invoke /java-pro, /api-documenter, and /verification-before-completion. (1) Run the 4 §18 benchmark comparisons on identical fault schedules—(A) no warning, (B) rule-based warning, (C) ML + reconciliation, (D) reconciliation enabled vs disabled—and write reproducible metrics (reporting deferred, completed, missed incidents, and false warnings separately) to docs/evaluation-results.md. (2) Add OpenAPI 3.1 / Swagger UI documentation for the §14 REST API (secured/documented cleanly without leaking secrets)."
```

### 5.3 Live browser UI/UX visual inspection (Customer + Admin screens)

> Uses your **41 project skills** + global `playwright-cli` to actually open the running app and verify layout, contrast, responsiveness, and error/empty/loading states.

```powershell
claude "Start the app + simulator + postgres, then invoke /ui-visual-validator, /ui-ux-pro-max, and /playwright-cli to inspect all customer and admin screens on desktop and mobile viewports (login, Screen 1 top-up & history, Screen 2 risk warning, Screen 3 unresolved payment, Screen 4 admin reconciliation queue + report export). Fix any layout clipping, contrast failures, awkward copy, broken mobile responsiveness, or missing loading/empty/error states."
```

### 5.4 Corporate production audit, security hardening & pre-push polish

```powershell
claude "Invoke /threat-modeling-expert, /production-code-audit, /vibe-code-auditor, /code-reviewer, /code-review-excellence, /codebase-audit-pre-push, and /verification-before-completion across the entire PayShield repo. Transform any rough prototype code into clean production-grade quality, fix all critical/high security or locking findings, ensure zero secrets/PII in logs, remove any dead/junk files, verify .gitignore and .env.example, verify docker compose up --build works cleanly from scratch, and write a crisp professional README.md (architecture diagram, screenshots/demo walkthrough, API docs link, and benchmark summary)."
```

### 5.5 Final verification & demo commands (PowerShell)

```powershell
# Run full Maven verification (unit + Testcontainers integration tests)
./mvnw.cmd clean verify

# Build and start full stack (app + simulator + postgres)
docker compose up --build -d
docker compose ps

# Check Actuator health endpoint
Invoke-RestMethod http://localhost:8080/actuator/health

# Final commit when ready
git add -A && git commit -m "chore: production polish, visual QA, §18 benchmarks, and README"

# Stop containers after testing
docker compose down
```

---

## Quick Rescue Commands (Whenever You Hit an Issue in Claude Code)

| Situation | Run Inside `claude` |
|---|---|
| Test or concurrency bug | `/systematic-debugging` followed by `/test-fixing` |
| UI looks plain or misaligned | `/frontend-design` + `/ui-ux-pro-max` + `/ui-visual-validator` |
| Code feels messy / prototype-like | `/production-code-audit` + `/code-reviewer` |
| Ambiguous requirement | `/ask-questions-if-underspecified` |
| Need parallel isolated feature work | `claude -w <branch-name>` (uses `using-git-worktrees`) |
| Resume previous Claude session | `claude -c` (last session) or `claude -r` (pick session) |
| Final gate before pushing/submitting | `/codebase-audit-pre-push` + `/verification-before-completion` |
