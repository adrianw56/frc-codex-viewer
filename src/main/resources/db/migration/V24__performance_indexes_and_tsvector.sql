-- Precompute company_name tsvector as a stored generated column so full-text searches
-- and ts_rank() do not re-tokenize every matching row on CPU.
ALTER TABLE filings
    ADD COLUMN IF NOT EXISTS company_name_tsv tsvector
    GENERATED ALWAYS AS (to_tsvector('english', coalesce(company_name, ''))) STORED;

CREATE INDEX IF NOT EXISTS filings_company_name_tsv_stored_idx
    ON filings USING GIN (company_name_tsv);

DROP INDEX IF EXISTS company_name_tsv_idx;

-- Composite partial indexes matching default ordering (filing_date DESC, filing_id ASC)
-- for active filings, avoiding Incremental Sort and temp-disk spills on deep pagination
-- and ties from bulk monthly archives.
CREATE INDEX IF NOT EXISTS filings_active_filing_date_id_idx
    ON filings (filing_date DESC, filing_id ASC)
    WHERE status != 'deleted';

CREATE INDEX IF NOT EXISTS filings_active_registry_filing_date_id_idx
    ON filings (registry_code, filing_date DESC, filing_id ASC)
    WHERE status != 'deleted';

-- Drop redundant and unused indexes to reduce write amplification and index footprint.
-- company_number_idx is a leftmost prefix duplicate of filings_company_number_filing_date_idx.
DROP INDEX IF EXISTS company_number_idx;
DROP INDEX IF EXISTS company_name_idx;
DROP INDEX IF EXISTS filings_entity_dormant_idx;
DROP INDEX IF EXISTS generation_arelle_version_idx;
DROP INDEX IF EXISTS generation_ixbrl_viewer_version_idx;
DROP INDEX IF EXISTS generation_service_version_idx;
