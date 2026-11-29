-- =====================================================================================================
-- V2: webhook inbox processing claims (Task 3.2).
--   claimed_until  : short processing lease. A duplicate delivery that arrives while another request is processing the
--                    same event answers 2xx without reprocessing; a claim left by a crash lapses and the provider's next
--                    retry reprocesses the event. The lease is a timestamp, never a held row lock (no lock spans processing).
--   delivery_count : how many authenticated deliveries carried this (provider, event_id): evidence for duplicate callbacks.
-- Rollback (dev/test): ALTER TABLE provider_events DROP COLUMN claimed_until, DROP COLUMN delivery_count;
-- Both are additive with constant defaults: no table rewrite, safe on a populated table.
-- =====================================================================================================
ALTER TABLE provider_events
    ADD COLUMN claimed_until  TIMESTAMPTZ,
    ADD COLUMN delivery_count INTEGER NOT NULL DEFAULT 1,
    ADD CONSTRAINT ck_provider_events_delivery_count CHECK (delivery_count >= 1),
    -- a settled event holds no claim
    ADD CONSTRAINT ck_provider_events_claim_open CHECK (claimed_until IS NULL OR processing_status IN ('RECEIVED', 'FAILED'));
