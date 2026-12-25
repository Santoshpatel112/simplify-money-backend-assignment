-- Adds provenance, natural deduplication key, and bank-stated balance metadata
-- without modifying V1__initial.sql or the legacy V2__seed.sql rows.
ALTER TABLE ledger ADD COLUMN IF NOT EXISTS balance_after DECIMAL(14, 2);
ALTER TABLE ledger ADD COLUMN IF NOT EXISTS balance_kind VARCHAR(20) NOT NULL DEFAULT 'NONE';
ALTER TABLE ledger ADD COLUMN IF NOT EXISTS txn_key VARCHAR(160);
ALTER TABLE ledger ADD COLUMN IF NOT EXISTS origin VARCHAR(16) NOT NULL DEFAULT 'legacy';

CREATE INDEX IF NOT EXISTS idx_ledger_txn_key ON ledger (txn_key);
CREATE INDEX IF NOT EXISTS idx_ledger_origin ON ledger (origin);
