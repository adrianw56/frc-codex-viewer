# UK iXBRL Viewer Schema & Environment Reference

## Default Local Services (`dev/compose.yml`)

| Service | Default Address / Container | Notes |
|---|---|---|
| Web UI | `http://127.0.0.1:8080` | Viewer link format: `<XBRL_WEB_URL>/view/<filing_id>/viewer` |
| PostgreSQL 16 | `127.0.0.1:5432` / container `dev-postgres-1` | DB `frc_codex`, user `frc_codex` (override via `XBRL_DATABASE_URL`, `XBRL_PG_CONTAINER`, or `XBRL_PG_*`) |
| OpenSearch 2.x | `http://127.0.0.1:9200` | Index `filings_full_text` (override via `XBRL_OPENSEARCH_URL` / `XBRL_OPENSEARCH_INDEX`) |
| LocalStack S3 | `http://127.0.0.1:4566` | Bucket `frc-codex-results` (populated for `status='completed'` filings) |
| Local CH Archives | Configured in `local_archive_settings` | Read-only Companies House bulk ZIPs referenced by `local-archive://<zip>#<entry>` (override host mount with `XBRL_ARCHIVE_DIR`) |

---

## PostgreSQL Tables

### `public.filings`
Key columns:
- `filing_id` (`uuid`, PK)
- `company_number` (`varchar(20)`) — indexed with `(company_number, filing_date DESC)`
- `company_name` (`varchar(500)`) — indexed via stored generated `company_name_tsv` (`gin`)
- `registry_code` (`varchar(20)`) — `'CH'` (Companies House) or `'FCA'`
- `status` (`varchar(50)`) — lowercase: `'pending'`, `'queued'`, `'completed'`, `'failed'`, `'deleted'`
- `format` (`varchar(40)`) — e.g. `'xhtml'`, `'zip'`
- `filing_date` (`timestamp`) — date filed with registry; indexed (`filing_date DESC, filing_id WHERE status <> 'deleted'`)
- `document_date` (`timestamp`) — balance sheet / period end date; indexed
- `download_url` (`varchar(500)`) — `local-archive://<rel_zip>#<entry>` for locally ingested filings, or external URL
- `entity_dormant` (`boolean`, nullable)
- `accounting_standards_applied` (`text`, nullable) — indexed
- `accounts_status_audited_or_unaudited` (`text`, nullable) — indexed
- `accounts_type` (`text`, nullable) — indexed
- `legal_form_entity` (`text`, nullable) — indexed
- `metadata_indexed_at`, `full_text_indexed_at` (`timestamptz`)
- `oim_directory`, `stub_viewer_url`, `filename` — populated once Arelle processing completes (`status = 'completed'`)

### `public.ch_live_companies` (Companies House Free Company Data Product)
- `company_number` (`varchar(20)`, PK)
- `company_name` (`varchar(500)`)
- `company_status` (`varchar(100)`) — e.g. `Active`, `Liquidation`
- `company_category` (`varchar(100)`) — e.g. `Private Limited Company`, `Limited Liability Partnership`
- `accounts_category` (`varchar(100)`) — e.g. `MICRO ENTITY`, `TOTAL EXEMPTION FULL`, `FULL`, `DORMANT`
- `accounts_last_made_up_date` (`date`)
- `incorporation_date` (`date`)
- `snapshot_date` (`date`)

### Settings & Supporting Tables
- `local_archive_settings` (`enabled`, `directory_path`)
- `import_cutoff_settings` (`cutoff_date`, `apply_to_document_date`)
- `fca_settings` (`enabled`)
- `full_text_search_settings` (`enabled`)
- `search_field_settings` (`field_key`, `enabled`)
- `companies`, `ch_archives`, `stream_events`, `stream_receipts`

---

## Standard UK Taxonomy Facet Values

Values stored in `filings` and OpenSearch (plus `"other"` for non-standard non-empty values and `"unknown"` for `NULL`/missing):

- **`entity_dormant`**: `true`, `false`, `unknown`
- **`accounting_standards_applied`**:
  - `FRS101`
  - `FRS102`
  - `FRS103InsuranceContractsExtendingFRS102`
  - `FullIFRS`
  - `MediumEntities`
  - `SmallEntities`
  - `Micro-entities`
  - `OtherStandards`
- **`accounts_status_audited_or_unaudited`**:
  - `Audited`
  - `AuditExempt-NoAccountantsReport`
  - `AuditExemptWithAccountantsReport`
  - `IndependentExaminationCharity`
  - `OtherReportingRegime`
- **`accounts_type`**:
  - `FullAccounts`
  - `FilletedAccounts`
  - `AbridgedAccounts`
  - `Branch`
  - `Foreign`
  - `Subsidiary`
- **`legal_form_entity`**:
  - `PrivateLimitedCompanyLtd`, `PublicLimitedCompanyPLC`, `PublicLimitedCompanyPLCNotQuotedOnAnyExchange`, `UKSocietas`, `CompanyLimitedByGuarantee`, `CharitableCompanyLimitedByGuarantee`, `UnlimitedCompany`, `LimitedLiabilityPartnershipLLP`, `CommunityInterestCompanyCIC`, `IndustrialProvidentSociety`, `FriendlySociety`, `IncorporatedByActParliament`, `IncorporatedByRoyalCharter`, `ScottishPartnership`, `OtherIncorporatedAssociation`, `BranchTradingInUK`, `OtherUK`, `OtherNon-UK`

---

## OpenSearch Index (`filings_full_text`)

Mapping properties:
- `filing_id` (`keyword`), `company_number` (`keyword`), `company_name` (`text` English + `.keyword`)
- `registry_code` (`keyword`), `status` (`keyword`)
- `filing_date` (`date`), `document_date` (`date`)
- `entity_dormant` (`boolean`)
- `accounting_standards_applied`, `accounts_status_audited_or_unaudited`, `accounts_type`, `legal_form_entity` (`keyword`)
- `content` (`text`, English analyzer, `offsets` enabled for highlighting)

**Performance tip:** For facet breakdowns or counts across millions of filings, OpenSearch aggregations (`python3 tools/xbrl_cli.py fulltext --count-only --aggs ...`) execute in milliseconds, whereas unindexed scans in Postgres take seconds. Note that OpenSearch's English analyzer strips common stopwords (e.g., `for`, `the`, `and`, `of`), so avoid relying on stopword-only distinctions in phrase queries.

---

## Common UK iXBRL Concept Patterns (FRC / UK-GAAP / IFRS)

Concept names vary across taxonomy years and software vendors, so always inspect one or two sample filings with `facts <filing_id> --numeric-only` before running a `batch-facts` extraction. Common regex patterns:

- **Revenue / Turnover:** `TurnoverRevenue|Revenue`
- **P&L / Expenses:** `ProfitLoss|OperatingProfitLoss|ProfitLossBeforeTax|ProfitLossOnOrdinaryActivitiesBeforeTax|GrossProfitLoss|CostSales|AdministrativeExpenses|RawMaterialsConsumablesUsed|StaffCostsEmployeeBenefitsExpense|DepreciationAmortisationImpairmentExpense|OtherOperatingExpensesFormat2|OtherOperatingIncomeFormat2|TaxTaxCreditOnProfitOrLossOnOrdinaryActivities`
- **Balance Sheet Totals:** `NetAssetsLiabilities|TotalAssetsLessCurrentLiabilities|FixedAssets|CurrentAssets|NetCurrentAssetsLiabilities|ShareholdersFunds|Equity`
- **Cash, Debtors, Creditors:** `CashBankOnHand|Debtors|Creditors`
- **Employees:** `AverageNumberEmployeesDuringPeriod`
- **Entity / Dates:** `EntityCurrentLegalOrRegisteredName|BalanceSheetDate|StartDateForPeriodCoveredByReport|EndDateForPeriodCoveredByReport|EntityDormantTruefalse`
