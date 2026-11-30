-- Copy the agreed campaign creator into payment's ownership record before exposing creator payment reads.
ALTER TABLE escrow_payment ADD COLUMN creator_id bigint;

UPDATE escrow_payment e
SET creator_id = c.creator_id
FROM campaign c
WHERE c.id = e.campaign_id;

ALTER TABLE escrow_payment ALTER COLUMN creator_id SET NOT NULL;
