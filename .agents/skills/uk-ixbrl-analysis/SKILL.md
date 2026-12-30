---
name: uk-ixbrl-analysis
description: >-
  Query, search, and analyse UK Companies House / FCA iXBRL filings stored in
  a self-hosted UK iXBRL Viewer instance (PostgreSQL, OpenSearch, and local
  bulk ZIP archives) using tools/xbrl_cli.py. Use whenever the user asks to
  search companies or accounts, run full-text queries across filings, extract
  financial figures/XBRL facts or disclosures, or perform statistical analysis
  over the indexed UK accounts.
---

# UK iXBRL Data Analysis Skill

Use `tools/xbrl_cli.py` to query the self-hosted UK iXBRL Viewer dataset directly and safely. Consult [schema.md](./references/schema.md) for table columns, OpenSearch mappings, standard UK taxonomy facet values, and common UK iXBRL concept names.

## Core Rules

1. **Stay strictly read-only.** Never modify Postgres tables, OpenSearch documents, or archive files. `tools/xbrl_cli.py` enforces `TRANSACTION READ ONLY` on every SQL query and only reads configured local Companies House archive ZIPs.
2. **Never trigger external APIs or Arelle renders unless explicitly asked.** Do not call `/view/<id>/viewer` or `/download/<id>/<format>` programmatically in loops—they invoke Arelle/Lambda or external Companies House / FCA APIs. Extract facts and text straight from local archives via `tools/xbrl_cli.py`.
3. **Inspect live configuration first.** Run `python3 tools/xbrl_cli.py stats` at the start of an analysis session to see active visibility settings (`fca_settings`, `import_cutoff_settings`, `local_archive_settings`), row counts, and date coverage. Pass `--all`, `--ignore-cutoff`, or `--include-fca` only when the user wants excluded data included.
4. **Keep context small.** Never dump full iXBRL XHTML files or thousands of rows into stdout. Use `--limit`, `--around`, `--match`, or write large sets to a CSV (`--out /tmp/...csv`) and summarise with Python or SQL.
5. **Include viewer links** (generated automatically by `tools/xbrl_cli.py` using `XBRL_WEB_URL`, defaulting to `http://127.0.0.1:8080`) when highlighting notable filings so the user can inspect them in the browser.

## Environment Overrides

Defaults match `dev/compose.yml`. Override with environment variables if your deployment uses non-default ports, containers, or archive mounts:

- `XBRL_WEB_URL` — Base URL for viewer links (default: `http://127.0.0.1:8080`)
- `XBRL_ARCHIVE_DIR` — Host path to local Companies House bulk ZIPs (otherwise read from `local_archive_settings` in Postgres)
- `XBRL_DATABASE_URL` / `XBRL_PG_CONTAINER` / `XBRL_PG_HOST` / `XBRL_PG_PORT` / `XBRL_PG_USER` / `XBRL_PG_DB` / `XBRL_PG_PASSWORD`
- `XBRL_OPENSEARCH_URL` / `XBRL_OPENSEARCH_INDEX`

## Helper CLI Quick Reference

Run from the repository root with a Python 3.10+ environment that has `lxml` installed:

```bash
CLI="python3 tools/xbrl_cli.py"
```

### 1. Overview & Fast Facet Breakdowns
```bash
# Dataset counts, active settings, live company snapshot, and OpenSearch facets
$CLI stats

# Fast counts + facet breakdown across millions of filings via OpenSearch
$CLI fulltext '"going concern"' --audit Audited --count-only --aggs
```

### 2. Search & Filter Filings
```bash
# Search by company name/number + taxonomy & date filters (PostgreSQL)
$CLI search --company "Tesco" --limit 10
$CLI search --standard FRS102 --audit Audited --min-doc-date 2025-01-01 --limit 25

# Export a cohort to CSV for downstream analysis (--limit 0 streams via COPY)
$CLI search --standard Micro-entities --dormant false --min-filed 2025-01-01 --limit 0 --format csv --out /tmp/cohort.csv

# Full-text search in OpenSearch with snippets (supports phrases, +, -, OR, prefix*)
$CLI fulltext '"artificial intelligence" OR "machine learning"' --min-filed 2025-01-01 --limit 20
```

### 3. Inspect a Company or Filing
```bash
# Live Companies House profile + full filing history for one company
$CLI company 09427216

# Extract structured XBRL facts (scales & signs applied) from local archive ZIP
$CLI facts <filing_id> --numeric-only --no-dimensions
$CLI facts <filing_id> --match "Turnover|Profit|NetAssets|Employees" --format json

# Extract clean plain text or targeted keyword excerpts from a filing
$CLI text <filing_id> --around "going concern" --context-lines 4
```

### 4. Multi-Filing Financial Extraction & Custom Analysis
```bash
# 1. Export matching filings (OpenSearch or Postgres)
$CLI fulltext '"going concern"' --audit AuditExempt-NoAccountantsReport --min-filed 2025-01-01 --limit 0 --max-rows 2000 --format csv --out /tmp/gc.csv

# 2. Check concept names on 1-2 sample filings first, then batch-extract (grouped by ZIP)
$CLI batch-facts /tmp/gc.csv --concepts "NetAssetsLiabilities|AverageNumberEmployeesDuringPeriod|ProfitLoss" --numeric-only --no-dimensions --out /tmp/gc_facts.csv

# 3. Run custom read-only SQL aggregations when needed
$CLI sql "SELECT accounting_standards_applied, COUNT(*) FROM filings WHERE status <> 'deleted' AND filing_date >= '2025-01-01' GROUP BY 1 ORDER BY 2 DESC"
```

## Recommended Analysis Workflow

1. **Scope first:** Use `stats` or `fulltext --count-only --aggs` to see how big the target cohort is before pulling rows.
2. **Watch for boilerplate false positives in full-text queries:** For example, searching `"profit and loss"` across micro-entity or small-company filings matches hundreds of thousands of s.444 statements saying *"the profit and loss account has not been delivered"*. Validate full-text queries by checking sample snippets (`text --around`) and confirming actual XBRL tags via `batch-facts`.
3. **Sample before scaling:** Inspect 2–3 representative filings with `facts <filing_id> --numeric-only` to verify exact UK taxonomy concept names, units (`GBP`), and period dates.
4. **Deduplicate & filter periods when aggregating:**
   - A company may have multiple filings across years, and each filing typically contains both current-year and prior-year comparative facts—filter by `period` matching `document_date` (or group by `(company_number, period)`) to avoid double-counting.
   - Use `--no-dimensions` when you want headline totals rather than per-segment/per-class breakdowns.
5. **Analyse out-of-band:** For cohorts larger than ~50 filings, export to `/tmp/*.csv` and run a short Python script to compute medians, percentiles, distributions, and outlier checks before reporting results.
