ALTER TABLE ch_archives ALTER COLUMN archive_type TYPE VARCHAR(30);

CREATE TABLE IF NOT EXISTS ch_live_companies (
    company_number VARCHAR(20) NOT NULL PRIMARY KEY,
    company_name VARCHAR(500),
    company_status VARCHAR(100),
    company_category VARCHAR(100),
    accounts_category VARCHAR(100),
    accounts_last_made_up_date DATE,
    incorporation_date DATE,
    snapshot_date DATE NOT NULL
);

CREATE INDEX IF NOT EXISTS ch_live_companies_snapshot_made_up_idx
    ON ch_live_companies (snapshot_date, accounts_last_made_up_date);
