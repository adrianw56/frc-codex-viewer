CREATE TABLE IF NOT EXISTS full_text_search_settings (
    id INT PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    enabled BOOLEAN NOT NULL DEFAULT FALSE
);

INSERT INTO full_text_search_settings (id, enabled)
VALUES (1, FALSE)
ON CONFLICT (id) DO NOTHING;

ALTER TABLE filings
    ADD COLUMN IF NOT EXISTS full_text_indexed_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS filings_full_text_indexed_at_pending_idx
    ON filings (registry_code, filing_date DESC, filing_id DESC)
    WHERE full_text_indexed_at IS NULL AND status != 'deleted';
