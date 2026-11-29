-- =====================================================================================================
-- V3: idempotent payment initiation (§14). One row per (customer, Idempotency-Key) sent to POST /topups/{id}/pay that
-- created or joined an attempt. Same key + same request_hash replays the current state; a different hash is a 409.
-- The row is written in the pay transaction, under the intent lock and BEFORE any attempt is created, so a request the
-- risk gate refuses rolls back and leaves the key unused.
-- Lock order becomes: topup_intents -> payment_requests -> payment_attempts -> reconciliation_cases -> wallets.
-- Retention: kept with the intent for the MVP (no expiry); a production key TTL would be a sweeper on created_at.
-- Rollback (dev/test): DROP TABLE payment_requests;
-- =====================================================================================================
CREATE TABLE payment_requests (
    customer_id     UUID        NOT NULL REFERENCES customers (id) ON DELETE RESTRICT,
    idempotency_key TEXT        NOT NULL,
    request_hash    TEXT        NOT NULL,
    intent_id       UUID        NOT NULL REFERENCES topup_intents (id) ON DELETE RESTRICT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT pk_payment_requests              PRIMARY KEY (customer_id, idempotency_key),
    CONSTRAINT ck_payment_requests_idem_key     CHECK (idempotency_key ~ '^[A-Za-z0-9-]{8,64}$'),
    CONSTRAINT ck_payment_requests_request_hash CHECK (request_hash ~ '^[0-9a-f]{64}$')
);
-- FK index (the PK's leading column already covers customer_id).
CREATE INDEX ix_payment_requests_intent ON payment_requests (intent_id);
