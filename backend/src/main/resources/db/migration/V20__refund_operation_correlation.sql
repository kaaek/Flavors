-- Existing operations remain in place. Historical transaction-only refunds stay in the ledger.
ALTER TABLE escrow_refund_operation ADD COLUMN correlation_id varchar(100);
