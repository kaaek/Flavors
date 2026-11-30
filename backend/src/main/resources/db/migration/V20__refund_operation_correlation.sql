-- Existing operations remain in place. Historical transaction-only refunds stay in the ledger.
ALTER TABLE escrow_refund_operation ADD COLUMN correlation_id varchar(100);
-- When the last "stuck refund" alert was logged (StuckOperationAlert: repeated at most once a day).
ALTER TABLE escrow_refund_operation ADD COLUMN stuck_alerted_at timestamptz;
