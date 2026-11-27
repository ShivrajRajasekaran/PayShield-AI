# PayShield AI — Claude Code Project Instructions

Read `PayShield-AI-Java-Project.md` before planning or modifying any code. It is the source of truth for requirements, architecture, database schema, API design, ML pipeline, and testing scenarios.

## Tech Stack & Hard Boundaries
- **Locked decisions:** `docs/decisions.md` pins versions (Spring Boot 4.1.3, JDK 21 via Maven toolchains, Tribuo 4.3.2 + protobuf 3.25.6 pin), risk gating/thresholds, simulator auth/faults, and the "Ledger Indigo" design tokens. Follow it unless the user changes a decision.
- **Language & Runtime:** Java 21 LTS (enforce `<maven.compiler.release>21</maven.compiler.release>` in Maven; note local machine currently has JDK 25 installed—verify Spring Boot + Tribuo compatibility first).
- **Build & Infra:** Maven multi-module (`pom.xml`, `mvnw.cmd`, `app/`, `simulator/`, `ml-training/`) + Docker Compose (`compose.yaml` with PostgreSQL). Do not require Kafka, Redis, or external ML services for MVP.
- **Backend:** Spring Boot modular monolith (`identity`, `wallet`, `risk`, `payment`, `webhook`, `reconciliation`, `support`, `simulator`), Spring Web MVC + Jakarta Bean Validation, Spring Data JPA + PostgreSQL, Flyway (`db/migration/`), Spring Security, `@Scheduled`, `RestClient`, Resilience4j (optional), Actuator + Micrometer.
- **UI:** Thymeleaf + Bootstrap 5 + custom CSS design tokens + vanilla JavaScript only. **Do NOT** introduce React, Next.js, TypeScript, Tailwind, or Node.js—make the Bootstrap/Thymeleaf templates look like a clean, high-trust fintech product (Razorpay/Stripe-grade clarity, WCAG AA contrast, responsive mobile + desktop, crisp status pills, loading/empty/error states, zero raw-HTML look).
- **ML:** Java-native Tribuo (`ml-training` + `risk` module). Freeze model + preprocessing as versioned artifact; return `UNKNOWN` / rule-based fallback if telemetry is stale or model fails to load.
- **Testing:** JUnit 5, Mockito, Spring Boot Test, Testcontainers (PostgreSQL), WireMock.
- **OS:** Windows PowerShell — apply `.claude/skills/windows-shell-reliability/SKILL.md` for paths, quoting, and encoding.

## Financial & Concurrency Invariants (Never Violate)
1. **Money & Time:** Store INR in `BIGINT` (`amount_paise`, `balance_paise`), use `BigDecimal` at API boundaries, never use `double`/`float` for money. Store timestamps in `TIMESTAMPTZ` (UTC).
2. **Double-Credit Protection:** Enforce DB unique constraints (`(attempt_id, entry_type)` on `wallet_entries`, `(provider, event_id)` on `provider_events`, `idempotency_key` on `payment_attempts`, partial unique index for one active unresolved attempt per intent) AND acquire `PESSIMISTIC_WRITE` locks in consistent lock order inside `@Transactional`.
3. **No Locks Across Network Calls:** Claim due reconciliation rows using a DB lease or `FOR UPDATE SKIP LOCKED` in a short transaction, **release the lock before calling the provider HTTP API**, then persist results with concurrency checks.
4. **Monotonic State & Truthfulness:** Never let duplicate/out-of-order webhooks downgrade a verified `SUCCEEDED` payment to `PENDING`. Never display "money returned" or "paid" without verified provider evidence.
5. **Webhook Security:** Verify provider signatures against the **raw request body** and enforce replay protection; exempt only the webhook route from browser CSRF while keeping independent provider auth.
6. **Clean Logs & No Real Credentials:** Never log secrets, tokens, or PII; use correlation IDs. No real NPCI, bank, PIN, OTP, or card data. Provide `.env.example` with placeholders only.

## Project Skills (`.claude/skills/` — 41 Skills)
All PayShield skills are installed in `.claude/skills/` (plus global `playwright-cli` in `~/.claude/skills/`). If a skill references `superpowers:<name>`, use the matching local skill in `.claude/skills/<name>/` (e.g., `code-reviewer`, `tdd`, `finishing-a-development-branch`).

### Always-Apply / Behavioral
- `super-code` (including `super-code/java/SKILL.md`) — dense, idiomatic Java with minimal boilerplate
- `ask-questions-if-underspecified` — clarify ambiguities before writing code
- `anti-sycophancy` — technical evidence first; push back on flawed assumptions
- `windows-shell-reliability` — reliable PowerShell/Windows command execution
- `verification-before-completion` — never claim done without running fresh build/test commands

### Workflow & Phase Triggers
- **Planning & Execution:** `/grilling` (or `/grill-me`), `/writing-plans`, `/executing-plans`, `/subagent-driven-development`, `/using-git-worktrees`, `/finishing-a-development-branch`
- **Java, Spring & API Docs:** `/java-pro`, `/api-design-principles`, `/api-patterns`, `/api-documenter`
- **Fintech UI/UX & Visual Verification:** `/frontend-design`, `/ui-ux-pro-max`, `/ui-ux-designer`, `/modern-javascript-patterns`, `/ui-visual-validator` (plus global `/playwright-cli` for live browser checks)
- **PostgreSQL & Flyway:** `/postgresql`, `/postgres-best-practices`, `/database-migrations-sql-migrations`
- **Payments, Webhooks & Simulator:** `/payment-integration`, `/api-testing-observability-api-mock`, `/observability-engineer`, `/docker-expert`
- **Testing & Debugging:** `/tdd`, `/systematic-debugging`, `/test-fixing`
- **Security, Production Hardening & Review:** `/backend-security-coder`, `/api-security-best-practices`, `/threat-modeling-expert`, `/code-reviewer`, `/code-review-excellence`, `/vibe-code-auditor`, `/production-code-audit`, `/codebase-audit-pre-push`, `/requesting-code-review`, `/receiving-code-review`
