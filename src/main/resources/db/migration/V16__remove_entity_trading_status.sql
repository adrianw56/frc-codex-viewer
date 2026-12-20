DROP INDEX IF EXISTS filings_entity_trading_status_idx;

ALTER TABLE filings
    DROP COLUMN IF EXISTS entity_trading_status;

DELETE FROM search_field_settings
WHERE field_key = 'entityTradingStatus';
