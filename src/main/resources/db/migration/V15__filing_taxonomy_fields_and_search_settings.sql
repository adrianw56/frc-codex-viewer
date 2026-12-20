ALTER TABLE filings
    ADD COLUMN IF NOT EXISTS entity_dormant BOOLEAN,
    ADD COLUMN IF NOT EXISTS entity_trading_status TEXT,
    ADD COLUMN IF NOT EXISTS accounting_standards_applied TEXT,
    ADD COLUMN IF NOT EXISTS accounts_status_audited_or_unaudited TEXT,
    ADD COLUMN IF NOT EXISTS accounts_type TEXT,
    ADD COLUMN IF NOT EXISTS legal_form_entity TEXT;

CREATE INDEX IF NOT EXISTS filings_entity_dormant_idx ON filings (entity_dormant);
CREATE INDEX IF NOT EXISTS filings_entity_trading_status_idx ON filings (entity_trading_status);
CREATE INDEX IF NOT EXISTS filings_accounting_standards_applied_idx ON filings (accounting_standards_applied);
CREATE INDEX IF NOT EXISTS filings_accounts_status_audited_or_unaudited_idx ON filings (accounts_status_audited_or_unaudited);
CREATE INDEX IF NOT EXISTS filings_accounts_type_idx ON filings (accounts_type);
CREATE INDEX IF NOT EXISTS filings_legal_form_entity_idx ON filings (legal_form_entity);

CREATE TABLE IF NOT EXISTS search_field_settings (
    field_key VARCHAR(64) PRIMARY KEY,
    enabled BOOLEAN NOT NULL DEFAULT TRUE
);

INSERT INTO search_field_settings (field_key, enabled) VALUES
    ('documentDate', TRUE),
    ('entityDormant', TRUE),
    ('entityTradingStatus', TRUE),
    ('accountingStandardsApplied', TRUE),
    ('accountsStatusAuditedOrUnaudited', TRUE),
    ('accountsType', TRUE),
    ('legalFormEntity', TRUE)
ON CONFLICT (field_key) DO NOTHING;
