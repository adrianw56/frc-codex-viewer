ALTER TABLE filings
    ADD COLUMN IF NOT EXISTS metadata_indexed_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS filings_metadata_indexed_at_idx
    ON filings (metadata_indexed_at)
    WHERE metadata_indexed_at IS NULL;

UPDATE filings
SET metadata_indexed_at = COALESCE(result_timestamp, CURRENT_TIMESTAMP)
WHERE status = 'completed' AND metadata_indexed_at IS NULL;
