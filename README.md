# UK iXBRL Viewer

## Fork description

### Motivation
This repository is a fork of [FRC-CODEX/frc-codex-viewer](https://github.com/FRC-CODEX/frc-codex-viewer).

My interest is in bulk identification of filings that have specific characteristics (for example, that apply specific accounting standards) and of entities that carry out specific activities or have specific types of transactions (and therefore describe those activities or transactions in their annual report). In particular, I aim to make it practical to:
- **Search and filter across all filings, not just by company**, using document dates, UK taxonomy metadata facets, and full-text search, and export result sets for offline analysis.
- **Ingest and index the large volume of filing data I am interested in as efficiently as possible**, without hitting Companies House API rate limits or running full Arelle rendering on every filing up front. The intent is to be able to run the system locally and serve results as quickly as possible, using import date cutoffs and sourcing filings from pre-downloaded local archives.

I have created this fork rather than committing upstream because many of these features are unlikely to be suitable for incorporating into the [UK iXBRL Viewer website](https://ukixbrlviewer.org.uk). For example, they do not work well with FCA filings, could be expensive to offer on a public website, and are designed for users with a deep understanding of iXBRL functionality and accounting requirements. However, I have tried to remain close enough to upstream to potentially allow some or all of these changes to be merged.

I have also made other changes along the way to the user interface and underlying performance which I intend to try to merge upstream (or others are welcome to do so).

### Added features (compared to upstream as of December 2026)
- **Expanded search, advanced search & pagination:**
  - Supports empty company name/number queries to browse or filter solely by dates, registry, or taxonomy fields.
  - Adds a **Document Date** range filter alongside Date Filed.
  - Indexes and filters five UK taxonomy metadata fields (`EntityDormantTruefalse`, `AccountingStandardsApplied`, `AccountsStatusAuditedOrUnaudited`, `AccountsType`, and `LegalFormEntity`), each supporting standard values plus *Other* and *Unknown*.
  - Defaults pagination to 25 results per page with no page cap (`SEARCH_PAGE_SIZE=25`, `SEARCH_MAXIMUM_PAGES=0`).
- **Free text search (OpenSearch):**
  - Self-contained OpenSearch module (`com.frc.codex.fulltext`, enabled via `OPENSEARCH_URL` and toggled in `/admin`) adding **Free text search** across all filings.
  - Supports `simple_query_string` syntax (phrases, prefix wildcards, `+`/`-`, OR, grouping, English stemming), sorting by relevance or Date Filed, combined filtering with metadata/date facets, exact total hit counts, and sanitized `<mark>`-highlighted result snippets.
  - Includes a background backfill worker (`FullTextIndexerImpl`) with automatic rate-limit cooldown and a local single-node `opensearch` service in `dev/compose.yml`.
- **CSV export:**
  - Adds `GET /export` (**Export results as CSV**) streaming up to 50,000 matching filings with company details, dates, taxonomy fields, and direct viewer URLs, with formula-injection sanitization.
- **Read-only query & iXBRL analysis CLI (`tools/xbrl_cli.py`) & Agent Skill:**
  - Adds a standalone Python CLI for self-hosted deployments to inspect dataset stats, search PostgreSQL and OpenSearch (with instant facet aggregations and bulk CSV exports), look up company histories, run read-only SQL queries, and extract structured iXBRL facts (`facts`, `batch-facts`) or plain-text keyword excerpts (`text`) directly from local Companies House bulk ZIP archives—without invoking Arelle or external APIs.
  - Includes a portable Agent Skill at `.agents/skills/uk-ixbrl-analysis/` (`SKILL.md` and `references/schema.md`) for AI coding/analysis assistants (such as Antigravity, Claude Code, Codex, and Cursor) documenting the database schema, OpenSearch mapping, UK taxonomy facets, and recommended analysis workflows.
- **Lightweight metadata-only & full-text Lambda modes:**
  - Extends `frc-codex-lambda` with `metadata_only` (with optional `include_full_text`) and `full_text_only` modes to extract taxonomy metadata and plain text directly from XHTML/ZIP filings without invoking Arelle or uploading to S3.
  - Adds scheduled background metadata indexing (`LAMBDA_PREPROCESSING_CONCURRENCY`), prioritizing newly discovered Companies House filings and pacing Companies House API downloads.
- **Direct local Companies House bulk archive ingestion:**
  - Configures a server directory in `/admin` to ingest Companies House monthly and historic bulk ZIPs (`Accounts_Monthly_Data-*.zip`) directly with **zero Companies House API calls**.
  - Extracts company names, taxonomy metadata, and optional plain text; writes batched rows to PostgreSQL and OpenSearch (`_bulk`); deduplicates and upgrades existing API-sourced filings in place to `local-archive://` URIs; and serves previews, raw iXBRL downloads, and on-demand Arelle viewer/OIM generation directly from mounted ZIPs (`LOCAL_ARCHIVE_DIRECTORY` on `frc-codex-lambda`).
- **Companies House Free Company Data Product & live XBRL coverage stats:**
  - Ingestion of Companies House Free Company Data Product (`BasicCompanyData-*.zip`) snapshots (`ENABLE_INDEXING_COMPANY_DATA`) for live-company discovery and Admin dashboard statistics measuring XBRL filing coverage across live UK companies. Companies House no longer host historic `Accounts_Monthly_Data-*.zip` files, so this is a necessary replacement feature to identify company numbers.
- **Expanded Admin dashboard & operational controls:**
  - Indexed taxonomy field coverage stats.
  - Toggles to enable/disable **Free Text Search** (with full-text reindex trigger), **FCA filings** (hiding FCA routes/results and halting FCA API calls while preserving existing FCA data and S3 assets), and Advanced Search visibility on a per-field basis.
  - Configurable **Import Date Cutoff** (filing date only, or both filing and document date) that skips older imports, non-destructively hides pre-cutoff filings, and displays a frontend notice banner.
  - Tools to queue a company number, reset individual filings, reimport all active filings, inspect active configuration, and view bounded database smoketest samples with total counts.

### Other general improvements (compared to upstream as of December 2026)
- **Performance, caching & scalability:**
  - Enables HTTP gzip compression, 7-day public `Cache-Control` for static assets with content-hash versioning (`/style-<hash>.css`), and `Cache-Control`/`ETag`/`304 Not Modified` for proxied S3 viewer assets.
  - Serves per-language i18n bundles lazily at `/i18n/{lang}.json` (with `ETag`) instead of inlining all translations in every HTML page, and replaces per-row search result tooltip DOM trees with a single shared delegated popover.
  - Adds thread-safe LRU `ZipFile` handle caches (Java and Python) and streams local archive previews/downloads directly.
  - Optimizes PostgreSQL (`V24` stored generated `company_name_tsv` + GIN index, composite partial indexes for active filing ordering, removal of redundant indexes, `reWriteBatchedInserts=true`, local Postgres memory tuning), adds short-TTL write-through caching for admin settings, combines `/admin` stats into a single aggregate scan, and streams CSV exports via a PostgreSQL server-side cursor or OpenSearch `search_after`.
  - Converts `/view/{filingId}/wait` to non-blocking `CompletableFuture`, uses pooled `java.net.http.HttpClient` with explicit timeouts, sets `-XX:MaxRAMPercentage=75.0` on the server container, pipelines parallel local archive parsing with async DB/OpenSearch writes, and reuses warm Lambda `Processor`/S3/HTTP clients with concurrent S3 uploads.
- **Companies House API & indexing reliability:**
  - Splits Companies House rate limiters independently for the Information API and Document API (separate 600 req / 5 min quotas), fixes per-request pacing calculation, and synchronizes rate-limiter health checks.
  - Deduplicates `stream_events` (`V23` unique index on `timepoint`), fixes `getLatestStreamTimepoint()`, pre-filters and batches stream event inserts/deletes, and eliminates redundant `/filing-history` and company-name API lookups.
  - Fixes Companies House filing-history pagination, hardens metadata/HTML/iXBRL extraction and deterministic Arelle fact selection, prevents duplicate concurrent metadata submissions and infinite retry loops, fixes a HikariCP nested-connection deadlock risk, preserves taxonomy metadata on failed full runs, and fixes `preprocessFcaViaLambda` skipping pending filings when the limit is reached.
- **Accessibility (WCAG 2.2 AA), responsive UI & internationalization:**
  - Converts the dark-mode toggle and info tooltips to semantic keyboard- and touch-accessible `<button>` controls with ARIA attributes and `Escape` dismissal; improves heading hierarchy, `aria-current="page"`, dark-mode contrast, `prefers-reduced-motion` support, and tap-target sizes; and fixes broken Contact Us links on error pages.
  - Fixes medium- and small-screen layout gutters (`.govuk-width-container` and header), mobile pagination spacing, tooltip clipping on mobile/right-aligned actions, checkbox grid alignment, and Date Filed / Document Date layout.
  - Restores and completes Welsh (`cy`) and Spanish (`es`) translations (using online translation tools, not a professional translator) and removes unused i18n keys.
- **Responsive HTML User Guide, HTML Accessibility Statement & configurable branding:**
  - Replaces legacy PDF user guide and accessibility statement with mobile-friendly, dark-mode-aware HTML pages at `/user-guide` and `/accessibility-statement` (with redirects from the legacy PDF URLs).
  - Adds `PRIVACY_NOTICE_URL` (set to `""` to hide the footer link), and `SHOW_BETA_BANNER` environment variables. Reused existing `SUPPORT_EMAIL` in the new HTML accessibility statement.
- **Local development & Docker experience:**
  - Scopes `dev/env-compose.sh` health-wait polling to the Compose project and forwards override arguments; adds `dev/compose-local.yml.example`.
  - Serializes local Lambda invocations (`AWS=false`) for compatibility with the single-request local Lambda Runtime Interface Emulator, and pre-seeds Arelle's bundled XBRL schemas into the Lambda image (`_http_cache_seed`) to avoid repeated `www.xbrl.org` requests on cold starts.

## Applications

### Server
The server hosts the filing index and admin area and runs the indexing service.

To build and test:
```bash
./gradlew build
```

### Processor
As standalone application: Receives jobs from an SQS queue, processes them, 
published the result assets to S3, and pushes notification to another SQS queue.

As AWS Lambda function: Can be invoked for full Arelle viewer/OIM generation (publishing
result assets to S3 and returning result details in the invocation response), as well as
lightweight `metadata_only` (optionally with `include_full_text`) and `full_text_only`
extraction modes. When running locally (`AWS=false`), the server automatically serializes
Lambda invocations because the local Lambda Runtime Interface Emulator handles one request
at a time.

To install dependencies:
```bash
pip install -r requirements-dev.txt
```

To run unit tests:
```bash
pytest processor_tests
```

To run code style tests:
```bash
ruff check
```

To run typing tests:
```bash
mypy .
```

To prepare taxonomy packages:
1. Create `./dev/taxonomy_packages` directory.
2. Place taxonomy packages in the directory.


### Support
To avoid the need to maintain an authenticated application or area of the filing index,
support operations can be performed within the AWS console by invoking the `frc-codex-support`
Lambda function.

### Query & Analysis CLI (`tools/xbrl_cli.py`)
A standalone, strictly read-only CLI for querying a self-hosted PostgreSQL + OpenSearch +
local-archive deployment directly from the terminal (or from automated scripts / AI tools).
Requires Python 3.10+ with `lxml` (already included in `requirements.txt`) and either a local
`psql` binary or Docker access to the Postgres container.

```bash
# Dataset overview, active settings, and OpenSearch facet counts
python3 tools/xbrl_cli.py stats

# Filter filings in PostgreSQL or stream a cohort to CSV
python3 tools/xbrl_cli.py search --standard FRS102 --audit Audited --min-doc-date 2025-01-01 --limit 25

# Full-text search in OpenSearch with snippets and instant facet aggregations
python3 tools/xbrl_cli.py fulltext '"going concern"' --min-filed 2025-01-01 --aggs --limit 10

# Live company record + filing history
python3 tools/xbrl_cli.py company 09427216

# Extract structured iXBRL facts or keyword excerpts directly from local archive ZIPs
python3 tools/xbrl_cli.py facts <filing_id> --numeric-only --no-dimensions
python3 tools/xbrl_cli.py text <filing_id> --around "going concern" --context-lines 3

# Batch-extract XBRL concepts across a CSV of filings (grouped by archive ZIP)
python3 tools/xbrl_cli.py batch-facts /tmp/cohort.csv --concepts "Turnover|NetAssets|Employees" --numeric-only --out /tmp/facts.csv

# Run a custom read-only SQL SELECT query
python3 tools/xbrl_cli.py sql "SELECT accounting_standards_applied, COUNT(*) FROM filings WHERE status <> 'deleted' GROUP BY 1 ORDER BY 2 DESC"
```

Defaults match `dev/compose.yml` (`127.0.0.1:5432` / container `dev-postgres-1`, OpenSearch at
`http://127.0.0.1:9200`, web links at `http://127.0.0.1:8080`, and the archive directory from
`local_archive_settings`). Override with `XBRL_DATABASE_URL`, `XBRL_PG_CONTAINER`,
`XBRL_OPENSEARCH_URL`, `XBRL_ARCHIVE_DIR`, or `XBRL_WEB_URL`.

A portable Agent Skill documenting the CLI, PostgreSQL schema, OpenSearch mapping, and UK
taxonomy concepts is also included at `.agents/skills/uk-ixbrl-analysis/SKILL.md` for AI
assistants that support the `.agents/skills/` convention.

> [!NOTE]
> `facts` and `batch-facts` parse inline XBRL directly with `lxml` (resolving contexts,
> periods, units, dimensions, scales, and signs) for high-throughput analysis without Arelle
> cold starts; they do not perform full taxonomy schema validation or calculation linkbase
> resolution.


## Docker
The preferred method to run any part of the UK iXBRL Viewer is using Docker Compose.

### Setup

#### Secrets
To configure secrets for the server and processor, add them in a `frc-codex-server.secrets` file in the root directory. Example:
```properties
COMPANIES_HOUSE_REST_API_KEY=XXXXXXXX-XXXX-XXXX-XXXX-XXXXXXXXXXXX
COMPANIES_HOUSE_STREAM_API_KEY=XXXXXXXX-XXXX-XXXX-XXXX-XXXXXXXXXXXX
```

#### Local Configuration
If desired, copy `./dev/compose-local.yml.example` to `./dev/compose-local.yml` (untracked)
to customize Docker Compose configuration (including persistence for PostgreSQL, LocalStack,
and the bundled single-node `opensearch` service, optional branding variables, and local
Companies House archive directory mounts):

```bash
cp dev/compose-local.yml.example dev/compose-local.yml
```

Example `./dev/compose-local.yml`:
```yaml
services:
  postgres:
    volumes:
      # Persists the database data in the tmp directory between startups
      - ./tmp/postgres:/var/lib/postgresql/data
  localstack:
    volumes:
      # Persists the S3 buckets and their contents in the tmp directory between startups
      - ./tmp/localstack:/var/lib/localstack
```

> [!IMPORTANT]
> Postgres and LocalStack should either **both** persist or **both** reset. Persisting
> Postgres without LocalStack leaves filings marked `completed` while their rendered viewer
> and OIM files in S3 are wiped, resulting in 404 errors when opening viewers. Similarly,
> if Free Text Search is enabled, persist the `opensearch` volume too (see
> `dev/compose-local.yml.example`); otherwise restarting wipes the OpenSearch index while
> Postgres still records filings as full-text indexed, causing free-text searches to return
> incomplete or empty results until **Reindex Full Text** is triggered in `/admin`.

### Compose
To build images and compose services:
```bash
    ./dev/env-setup.sh
```
Or, to build images and compose services separately, use `./dev/env-build.sh` and `./dev/env-compose.sh` respectively.

## Remote Debugging
You can attach to the composed Docker container within IntelliJ for debugging:
1. Create a "Remote JVM Debug" run configuration in IntelliJ.
2. Select "Attach to remote JVM" for debugger mode.
3. Enter "localhost" for host.
4. Enter "8180" for port (should match the port configured in JAVA_TOOL_OPTIONS).
5. Compose your docker environment
6. Run the "Remote JVM Debug" configuration in IntelliJ.
7. A successful attachment will show "Connected to the target VM (...)" or similar.

## Running Playwright Tests
All commands should be run from repository root.
1. Install npm. Instructions can be found here: <https://www.npmjs.com/get-npm>
2. Install the npm dependencies by running: `npm ci`.
3. Install Chromium and its system dependencies by running: `npm run test:install`.
4. Start the docker containers by running: `SEEDED=true ./dev/env-setup.sh`
5. Run the tests by running: `npm run test`.

Tests run headlessly by default. To watch the browser, run `npm run test -- --headed`.
To debug interactively, run `npm run test -- --ui`.

Reports and test results are written to `playwright/artifacts/`. Failed tests retain
screenshots, videos, and traces. Browser logs are attached to each test in the report.
Open the report with:

```shell
npx playwright show-report playwright/artifacts/report
```

## Features

### Admin
An admin area exists at `/admin` for managing the filing index.
This area is not intended to be used in a production environment.
Instead, it is meant to be enabled in development and staging environments for testing and debugging purposes.

This feature is disabled by default and can be enabled with `ADMIN_ENABLED`.
Rudimentary "authentication" for the admin area can be enabled by setting `ADMIN_KEY`.
This will require a user to first navigate to `/admin/login/{ADMIN_KEY}` to gain access to the admin features.

> [!WARNING]
> This authentication is not secure and should not be used in a production environment.

In this fork, `/admin` also exposes the additional feature toggles, ingestion controls,
coverage dashboards, and filing management tools listed under [Fork description](#fork-description).

### Linting with Ruff

frc-codex-viewer uses [Ruff][ruff] to lint the codebase. Make sure you've installed the
development dependencies (`pip install -r requirements-dev.txt`), then run the
following from the root of the repository to check your changes:

```
ruff check
```

Many issues that Ruff detects can be fixed automatically. To have Ruff apply
those fixes for you, run:

```
ruff check --fix
```

Review any automatic fixes before committing, since not every change is safe
to apply blindly.

[ruff]: https://docs.astral.sh/ruff/
