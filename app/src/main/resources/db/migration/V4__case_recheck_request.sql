-- =====================================================================================================
-- V4: an admin's "recheck" request on a reconciliation case (Task 3.9 / §14 POST .../recheck).
--   recheck_requested_by : audit actor id ('admin:<uuid>') of a pending recheck; cleared when the next check completes.
-- A case whose attempt is ESCALATED (contradicted provider evidence) is never looked up automatically; a pending request
-- allows exactly ONE evidence lookup (status applied monotonically, never credited) per request.
-- Rollback (dev/test): ALTER TABLE reconciliation_cases DROP COLUMN recheck_requested_by;
-- =====================================================================================================
ALTER TABLE reconciliation_cases
    ADD COLUMN recheck_requested_by TEXT,
    ADD CONSTRAINT ck_recon_cases_recheck_by CHECK (recheck_requested_by IS NULL OR recheck_requested_by ~ '^admin:[A-Za-z0-9-]{1,40}$');
