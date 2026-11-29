-- =====================================================================================================
-- PayShield AI — V1 core schema (spec §13 + docs/decisions.md)
--
-- Conventions
--   * Money      : BIGINT paise (never float/numeric-in-domain); BigDecimal only at API edges.
--   * Time       : TIMESTAMPTZ (UTC). Business "now" is passed in by the app Clock; DEFAULT now() is only
--                  a convenience for created_at-style audit columns.
--   * Strings    : TEXT + CHECK (no VARCHAR/CHAR: avoids Hibernate validate mismatches on CHAR(n)).
--   * Enums      : TEXT + CHECK (status sets evolve; ALTER TYPE ... ADD VALUE is awkward in migrations).
--   * IDs        : UUID for entities exposed in URLs/APIs (opaque, non-enumerable); BIGINT identity for audit log.
--   * FKs        : ON DELETE RESTRICT (financial records are never cascaded away) and every FK is indexed.
--   * Lock order : topup_intents -> payment_attempts -> reconciliation_cases -> wallets (application rule).
--
-- Rollback: this is the baseline. In dev/test, rollback = drop and recreate the database
-- (`docker compose down -v`). Forward-only from here: never edit V1 after it is committed; add V2+.
-- =====================================================================================================

-- ---------------------------------------------------------------------------------------- customers
CREATE TABLE customers (
    id            UUID        PRIMARY KEY,
    email         TEXT        NOT NULL,
    password_hash TEXT        NOT NULL,
    role          TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_customers_email         CHECK (length(email) BETWEEN 3 AND 254 AND position('@' IN email) > 1),
    CONSTRAINT ck_customers_password_hash CHECK (length(password_hash) BETWEEN 8 AND 200),
    CONSTRAINT ck_customers_role          CHECK (role IN ('CUSTOMER', 'ADMIN'))
);
CREATE UNIQUE INDEX uq_customers_email_lower ON customers (lower(email));

-- ------------------------------------------------------------------------------------------ wallets
-- balance_paise is a cache of the ledger, updated in the same transaction as each wallet_entries row.
CREATE TABLE wallets (
    id            UUID        PRIMARY KEY,
    customer_id   UUID        NOT NULL REFERENCES customers (id) ON DELETE RESTRICT,
    balance_paise BIGINT      NOT NULL DEFAULT 0,
    version       BIGINT      NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_wallets_customer          UNIQUE (customer_id),
    CONSTRAINT ck_wallets_balance_non_negative CHECK (balance_paise >= 0)
);

-- ------------------------------------------------------------------------------------ topup_intents
CREATE TABLE topup_intents (
    id              UUID        PRIMARY KEY,
    customer_id     UUID        NOT NULL REFERENCES customers (id) ON DELETE RESTRICT,
    wallet_id       UUID        NOT NULL REFERENCES wallets (id) ON DELETE RESTRICT,
    amount_paise    BIGINT      NOT NULL,
    currency        TEXT        NOT NULL,
    idempotency_key TEXT        NOT NULL,
    request_hash    TEXT        NOT NULL,
    status          TEXT        NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ NOT NULL,
    version         BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT uq_topup_intents_customer_idem UNIQUE (customer_id, idempotency_key),
    CONSTRAINT ck_topup_intents_amount        CHECK (amount_paise > 0),
    CONSTRAINT ck_topup_intents_currency      CHECK (currency = 'INR'),
    CONSTRAINT ck_topup_intents_idem_key      CHECK (idempotency_key ~ '^[A-Za-z0-9-]{8,64}$'),
    CONSTRAINT ck_topup_intents_request_hash  CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_topup_intents_status        CHECK (status IN ('OPEN', 'PAYING', 'CLOSED', 'EXPIRED')),
    CONSTRAINT ck_topup_intents_expiry        CHECK (expires_at > created_at)
);
-- (customer_id, ...) leading column also serves the customer FK.
CREATE INDEX ix_topup_intents_customer_created ON topup_intents (customer_id, created_at DESC);
CREATE INDEX ix_topup_intents_wallet           ON topup_intents (wallet_id);
-- Due-job: expiry sweeper (status = 'OPEN' AND expires_at <= :now).
CREATE INDEX ix_topup_intents_open_expiry      ON topup_intents (expires_at) WHERE status = 'OPEN';

-- --------------------------------------------------------------------------------- risk_assessments
-- Accessed via JdbcClient (JSONB column; see plan §0.1). score is NULL when level is UNKNOWN or hard outage.
CREATE TABLE risk_assessments (
    id                 UUID        PRIMARY KEY,
    intent_id          UUID        NOT NULL REFERENCES topup_intents (id) ON DELETE RESTRICT,
    features_json      JSONB       NOT NULL,
    score              INTEGER,
    level              TEXT        NOT NULL,
    hard_outage        BOOLEAN     NOT NULL,
    reason_codes       TEXT        NOT NULL DEFAULT '',
    model_version      TEXT        NOT NULL,
    telemetry_complete BOOLEAN     NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at         TIMESTAMPTZ NOT NULL,
    acknowledged_at    TIMESTAMPTZ,
    CONSTRAINT ck_risk_features_object CHECK (jsonb_typeof(features_json) = 'object'),
    CONSTRAINT ck_risk_score_range     CHECK (score BETWEEN 0 AND 100),
    CONSTRAINT ck_risk_level           CHECK (level IN ('LOW', 'MEDIUM', 'HIGH', 'UNKNOWN')),
    CONSTRAINT ck_risk_unknown_no_score CHECK (level <> 'UNKNOWN' OR score IS NULL),
    CONSTRAINT ck_risk_reason_codes    CHECK (length(reason_codes) <= 512 AND reason_codes ~ '^[A-Z_,]*$'),
    CONSTRAINT ck_risk_model_version   CHECK (length(model_version) BETWEEN 1 AND 32),
    CONSTRAINT ck_risk_expiry          CHECK (expires_at > created_at)
);
CREATE INDEX ix_risk_assessments_intent ON risk_assessments (intent_id, created_at DESC);

-- --------------------------------------------------------------------------------- payment_attempts
CREATE TABLE payment_attempts (
    id                   UUID        PRIMARY KEY,
    intent_id            UUID        NOT NULL REFERENCES topup_intents (id) ON DELETE RESTRICT,
    wallet_id            UUID        NOT NULL REFERENCES wallets (id) ON DELETE RESTRICT,
    risk_assessment_id   UUID        REFERENCES risk_assessments (id) ON DELETE RESTRICT,
    amount_paise         BIGINT      NOT NULL,
    currency             TEXT        NOT NULL,
    provider             TEXT        NOT NULL,
    provider_reference   TEXT,
    idempotency_key      TEXT        NOT NULL,
    provider_status      TEXT        NOT NULL,
    wallet_status        TEXT        NOT NULL,
    recovery_status      TEXT        NOT NULL,
    initiation_outcome   TEXT,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    initiated_at         TIMESTAMPTZ,
    provider_verified_at TIMESTAMPTZ,
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    next_check_at        TIMESTAMPTZ,
    version              BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT uq_payment_attempts_idem_key  UNIQUE (idempotency_key),
    CONSTRAINT ck_payment_attempts_amount    CHECK (amount_paise > 0),
    CONSTRAINT ck_payment_attempts_currency  CHECK (currency = 'INR'),
    CONSTRAINT ck_payment_attempts_provider  CHECK (provider ~ '^[a-z0-9]{2,16}$'),
    CONSTRAINT ck_payment_attempts_reference CHECK (provider_reference IS NULL OR length(provider_reference) BETWEEN 1 AND 64),
    CONSTRAINT ck_payment_attempts_idem_key  CHECK (idempotency_key ~ '^[A-Za-z0-9-]{8,64}$'),
    CONSTRAINT ck_payment_attempts_provider_status
        CHECK (provider_status IN ('NOT_STARTED', 'INITIATED', 'PENDING', 'UNKNOWN', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT ck_payment_attempts_wallet_status
        CHECK (wallet_status IN ('NOT_CREDITED', 'CREDITED', 'CREDIT_EXCEPTION', 'REVERSED')),
    CONSTRAINT ck_payment_attempts_recovery_status
        CHECK (recovery_status IN ('NONE', 'RECONCILIATION_PENDING', 'REFUND_PENDING', 'REFUNDED', 'REVERSED', 'ESCALATED')),
    CONSTRAINT ck_payment_attempts_initiation_outcome
        CHECK (initiation_outcome IS NULL OR initiation_outcome IN ('ACCEPTED', 'REJECTED', 'INDETERMINATE')),
    -- Truthfulness backstop (CLAUDE.md invariant 4): any wallet credit state implies VERIFIED provider success.
    CONSTRAINT ck_payment_attempts_credit_requires_success
        CHECK (wallet_status = 'NOT_CREDITED' OR provider_status = 'SUCCEEDED')
);
-- Provider references are unique per provider once known.
CREATE UNIQUE INDEX uq_payment_attempts_provider_ref
    ON payment_attempts (provider, provider_reference) WHERE provider_reference IS NOT NULL;
-- ONE ACTIVE UNRESOLVED ATTEMPT PER INTENT (FR-10). At most one non-FAILED attempt may exist per intent:
-- blocks a 2nd attempt while one is NOT_STARTED/INITIATED/PENDING/UNKNOWN, and also after SUCCEEDED (no paying twice).
-- Only a verified FAILED attempt frees the intent for a retry.
CREATE UNIQUE INDEX uq_payment_attempts_one_live_per_intent
    ON payment_attempts (intent_id) WHERE provider_status <> 'FAILED';
CREATE INDEX ix_payment_attempts_intent     ON payment_attempts (intent_id, created_at DESC);
CREATE INDEX ix_payment_attempts_wallet     ON payment_attempts (wallet_id);
CREATE INDEX ix_payment_attempts_assessment ON payment_attempts (risk_assessment_id) WHERE risk_assessment_id IS NOT NULL;
-- Due-job: case opener sweeps attempts whose check is due (next_check_at <= :now).
CREATE INDEX ix_payment_attempts_due        ON payment_attempts (next_check_at) WHERE next_check_at IS NOT NULL;
-- Risk features: provider timeout / confirmation-delay rates over recent initiation windows.
CREATE INDEX ix_payment_attempts_initiated  ON payment_attempts (initiated_at) WHERE initiated_at IS NOT NULL;

-- ---------------------------------------------------------------------------------- provider_events
-- Durable webhook inbox: persisted BEFORE processing; (provider, event_id) makes delivery idempotent.
-- attempt_id is NULL for quarantined events whose merchant reference matched no attempt.
CREATE TABLE provider_events (
    id                UUID        PRIMARY KEY,
    provider          TEXT        NOT NULL,
    event_id          TEXT        NOT NULL,
    attempt_id        UUID        REFERENCES payment_attempts (id) ON DELETE RESTRICT,
    event_type        TEXT        NOT NULL,
    occurred_at       TIMESTAMPTZ,
    received_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    payload_hash      TEXT        NOT NULL,
    processing_status TEXT        NOT NULL,
    processing_note   TEXT,
    CONSTRAINT uq_provider_events_provider_event UNIQUE (provider, event_id),
    CONSTRAINT ck_provider_events_provider   CHECK (provider ~ '^[a-z0-9]{2,16}$'),
    CONSTRAINT ck_provider_events_event_id   CHECK (event_id ~ '^[A-Za-z0-9_-]{1,64}$'),
    CONSTRAINT ck_provider_events_event_type CHECK (length(event_type) BETWEEN 1 AND 32),
    CONSTRAINT ck_provider_events_hash       CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_provider_events_status
        CHECK (processing_status IN ('RECEIVED', 'PROCESSED', 'IGNORED', 'QUARANTINED', 'FAILED')),
    CONSTRAINT ck_provider_events_note       CHECK (processing_note IS NULL OR length(processing_note) <= 64)
);
CREATE INDEX ix_provider_events_attempt ON provider_events (attempt_id, received_at) WHERE attempt_id IS NOT NULL;

-- ------------------------------------------------------------------------------- webhook_rejections
-- Unauthenticated deliveries (bad/stale signature, unparseable). Kept OUT of provider_events so a forged
-- event_id can never pre-occupy (provider, event_id) and block the genuine event. Hash + reason only.
CREATE TABLE webhook_rejections (
    id           UUID        PRIMARY KEY,
    provider     TEXT        NOT NULL,
    received_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    reason       TEXT        NOT NULL,
    payload_hash TEXT        NOT NULL,
    CONSTRAINT ck_webhook_rejections_provider CHECK (length(provider) BETWEEN 1 AND 32),
    CONSTRAINT ck_webhook_rejections_reason   CHECK (length(reason) BETWEEN 1 AND 32),
    CONSTRAINT ck_webhook_rejections_hash     CHECK (payload_hash ~ '^[0-9a-f]{64}$')
);
CREATE INDEX ix_webhook_rejections_received ON webhook_rejections (received_at);

-- ----------------------------------------------------------------------------------- wallet_entries
-- Immutable ledger (source of truth). One CREDIT and at most one compensating REVERSAL per attempt (MVP).
CREATE TABLE wallet_entries (
    id                  UUID        PRIMARY KEY,
    wallet_id           UUID        NOT NULL REFERENCES wallets (id) ON DELETE RESTRICT,
    attempt_id          UUID        NOT NULL REFERENCES payment_attempts (id) ON DELETE RESTRICT,
    entry_type          TEXT        NOT NULL,
    amount_paise        BIGINT      NOT NULL,
    balance_after_paise BIGINT      NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- DOUBLE-CREDIT PROTECTION: the final backstop behind the attempt row lock.
    CONSTRAINT uq_wallet_entries_attempt_type UNIQUE (attempt_id, entry_type),
    CONSTRAINT ck_wallet_entries_type          CHECK (entry_type IN ('CREDIT', 'REVERSAL')),
    CONSTRAINT ck_wallet_entries_amount        CHECK (amount_paise > 0),
    CONSTRAINT ck_wallet_entries_balance_after CHECK (balance_after_paise >= 0)
);
CREATE INDEX ix_wallet_entries_wallet_created ON wallet_entries (wallet_id, created_at DESC, id);

-- ----------------------------------------------------------------------------- reconciliation_cases
CREATE TABLE reconciliation_cases (
    id            UUID        PRIMARY KEY,
    attempt_id    UUID        NOT NULL REFERENCES payment_attempts (id) ON DELETE RESTRICT,
    reason        TEXT        NOT NULL,
    status        TEXT        NOT NULL,
    retry_count   INTEGER     NOT NULL DEFAULT 0,
    next_check_at TIMESTAMPTZ NOT NULL,
    lease_owner   TEXT,
    lease_until   TIMESTAMPTZ,
    last_error    TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at   TIMESTAMPTZ,
    version       BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT ck_recon_cases_reason      CHECK (length(reason) BETWEEN 1 AND 32),
    CONSTRAINT ck_recon_cases_status      CHECK (status IN ('OPEN', 'ESCALATED', 'RESOLVED')),
    CONSTRAINT ck_recon_cases_retry_count CHECK (retry_count >= 0),
    CONSTRAINT ck_recon_cases_lease_pair  CHECK ((lease_owner IS NULL) = (lease_until IS NULL)),
    CONSTRAINT ck_recon_cases_lease_owner CHECK (lease_owner IS NULL OR length(lease_owner) <= 64),
    CONSTRAINT ck_recon_cases_last_error  CHECK (last_error IS NULL OR length(last_error) <= 128),
    CONSTRAINT ck_recon_cases_resolved_at CHECK (status <> 'RESOLVED' OR resolved_at IS NOT NULL)
);
-- At most one unresolved case per attempt (spec §13).
CREATE UNIQUE INDEX uq_recon_cases_one_open_per_attempt ON reconciliation_cases (attempt_id) WHERE status <> 'RESOLVED';
-- FK index covering resolved history too (the partial unique index above does not).
CREATE INDEX ix_recon_cases_attempt ON reconciliation_cases (attempt_id, created_at DESC);
-- Due-job: claim query (status <> 'RESOLVED' AND next_check_at <= :now ... ORDER BY next_check_at FOR UPDATE SKIP LOCKED).
CREATE INDEX ix_recon_cases_due ON reconciliation_cases (next_check_at) WHERE status <> 'RESOLVED';

-- ------------------------------------------------------------------------------------- audit_events
-- Append-only audit trail. actor is an id, never an email: 'system' | 'customer:<uuid>' | 'admin:<uuid>' | 'provider:<name>'.
CREATE TABLE audit_events (
    id             BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entity_type    TEXT        NOT NULL,
    entity_id      UUID        NOT NULL,
    actor          TEXT        NOT NULL,
    action         TEXT        NOT NULL,
    occurred_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    correlation_id TEXT,
    details_json   JSONB       NOT NULL DEFAULT '{}'::jsonb,
    CONSTRAINT ck_audit_entity_type CHECK (length(entity_type) BETWEEN 1 AND 32),
    CONSTRAINT ck_audit_actor       CHECK (actor ~ '^(system|(customer|admin|provider):[A-Za-z0-9-]{1,40})$'),
    CONSTRAINT ck_audit_action      CHECK (length(action) BETWEEN 1 AND 48),
    CONSTRAINT ck_audit_correlation CHECK (correlation_id IS NULL OR correlation_id ~ '^[A-Za-z0-9-]{8,64}$'),
    CONSTRAINT ck_audit_details     CHECK (jsonb_typeof(details_json) = 'object')
);
CREATE INDEX ix_audit_events_entity ON audit_events (entity_type, entity_id, id);

-- ------------------------------------------------------------------------------- immutability guards
CREATE FUNCTION forbid_mutation() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME USING ERRCODE = 'restrict_violation';
END
$$;

CREATE TRIGGER trg_audit_events_append_only BEFORE UPDATE OR DELETE ON audit_events
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER trg_audit_events_no_truncate BEFORE TRUNCATE ON audit_events
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER trg_wallet_entries_append_only BEFORE UPDATE OR DELETE ON wallet_entries
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER trg_wallet_entries_no_truncate BEFORE TRUNCATE ON wallet_entries
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_mutation();
