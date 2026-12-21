DROP INDEX IF EXISTS filings_metadata_indexed_at_idx;

CREATE INDEX IF NOT EXISTS filings_metadata_needed_idx
    ON filings (registry_code, filing_date DESC)
    WHERE metadata_indexed_at IS NULL
      AND status NOT IN ('deleted', 'completed');
