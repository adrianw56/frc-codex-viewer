# UK iXBRL Viewer

## Applications

### Server
The server hosts the filing index and admin area and runs the indexing service.

To build and test:
```bash
./gradlew build
```

### Processor
As standalone application: Receives jobs from an SQS queue, processes them,
publishes the result assets to S3, and pushes a notification to another SQS queue.

As AWS Lambda function: Supports three invocation modes:
- **Full processing (`"metadata_only": false`, default):** Runs Arelle to generate the
  iXBRL viewer and OIM (xBRL-CSV / xBRL-JSON) packages, uploads assets to S3, and returns
  extracted filing metadata in the invocation response.
- **Metadata-only indexing (`"metadata_only": true`):** Downloads the filing and extracts
  the five searchable UK taxonomy fields (`EntityDormantTruefalse`,
  `AccountingStandardsApplied`, `AccountsStatusAuditedOrUnaudited`, `AccountsType`, and
  `LegalFormEntity`) directly from the XHTML/ZIP package without invoking Arelle or
  uploading to S3. When `"include_full_text": true` is also passed (while Free Text Search
  is enabled), plain text is extracted from the same download in a single pass.
- **Full-text-only extraction (`"full_text_only": true`):** Downloads an already
  metadata-indexed filing and strips HTML/XBRL markup (excluding scripts, styles, and
  `ix:header`/`ix:hidden` metadata blocks) to return normalized plain text for OpenSearch
  backfill indexing.

> [!NOTE]
> The Lambda Docker image pre-seeds Arelle's bundled XBRL schemas into
> `/tmp/_HTTP_CACHE` and `${LAMBDA_TASK_ROOT}/_http_cache_seed` (copied into
> `/tmp/_HTTP_CACHE` on AWS Lambda cold starts) to avoid repeated requests to `www.xbrl.org`.
> When running locally (`AWS=false`), the server automatically serializes Lambda calls
> because the local Lambda Runtime Interface Emulator handles one request at a time.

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
If desired, copy the example override file to `./dev/compose-local.yml` (gitignored) to customize Docker Compose configuration:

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
> and OIM files in S3 are wiped, resulting in 404 errors when opening viewers.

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

### Search, Advanced Search & Pagination
- **Empty text searches:** Searching with a blank company name/number input is supported
  to browse or filter solely by dates, registry, or taxonomy fields.
- **Pagination defaults:** Results default to **25 per page** with **no page cap**
  (`SEARCH_PAGE_SIZE=25`, `SEARCH_MAXIMUM_PAGES=0`). Set `SEARCH_MAXIMUM_PAGES` to a
  positive integer to enforce a page limit.
- **Advanced search:** Includes a **Document Date** range filter and five indexed UK
  taxonomy facet filters:
  - Entity Dormant
  - Accounting Standards Applied
  - Accounts Status (Audited or Unaudited)
  - Accounts Type
  - Legal Form Entity

  Each facet supports standard taxonomy values along with **Other** (non-standard populated
  values) and **Unknown** (missing/blank values). Individual fields can be toggled on or
  off from the Admin dashboard.

### Free Text Search (OpenSearch)
An optional, self-contained OpenSearch module (`com.frc.codex.fulltext`) enables full-text
searching across the contents of indexed iXBRL filings:
- **Frontend UI:** Appears in its own collapsible **Free text search** block above
  **Advanced search** when enabled in `/admin` (disabled by default until `OPENSEARCH_URL`
  is configured and turned on). Includes an info tooltip documenting query syntax
  (`simple_query_string`: `"exact phrase"`, `prefix*` wildcards, `+require`, `-exclude`,
  `term1 | term2`, `(grouping)`, and English stemming) and a **Sort results by** selector
  (**Relevance** by default, or **Date Filed (newest first)**).
- **Combined filtering & highlighting:** OpenSearch stores extracted plain text alongside
  the filterable filing metadata (`company_name`, `company_number`, `registry_code`,
  dates, and the five taxonomy facets) with `best_compression` and `offsets`, enabling
  fast combined filtering, exact total hit counts, pagination, CSV export (`/export`), and
  sanitized `<mark>`-highlighted matching text excerpts under each result.
- **Background indexing & rate-limit protection:** Newly discovered API/stream filings
  extract metadata and plain text in a single Lambda download; direct local archive
  ingestion extracts plain text in-process and writes to OpenSearch via the `_bulk` API;
  and an independent scheduled backfill worker (`FullTextIndexerImpl`) indexes previously
  metadata-indexed filings (`full_text_indexed_at IS NULL`) while pacing Companies House
  downloads and entering a 15-minute cooldown immediately if an upstream `403`/`429`
  rate-limit response occurs.
- **Local Docker setup:** `dev/compose.yml` includes a single-node local `opensearch`
  container (`127.0.0.1:9200`). See `dev/compose-local.yml.example` for persisting the
  OpenSearch index across restarts.

### CSV Export
Search results can be downloaded as a CSV file via `GET /export` (using the **Export
results as CSV** link on the results page). Exports stream up to 50,000 matching filings
including company details, dates, taxonomy fields, and direct viewer URLs, with formula
injection sanitization applied to exported cells. PostgreSQL exports stream via a single
server-side cursor (`setFetchSize(500)`), and OpenSearch free-text exports page via
`search_after` without highlighting or total-hit tracking.

### HTML User Guide, Accessibility & Branding Configuration
- **HTML User Guide (`GET /user-guide`):** Replaces `User_Guide.pdf` (with `GET /User_Guide.pdf`
  redirecting to `/user-guide`) with a mobile-friendly HTML guide featuring responsive
  `<picture>` mobile/desktop screenshots, dark-mode support, and documentation of search,
  free-text search, taxonomy filters, viewing, CSV export, and administration features.
- **HTML Accessibility Statement (`GET /accessibility-statement`) & WCAG 2.2 AA polish:**
  Replaces the PDF accessibility statement (with a redirect from the legacy PDF path),
  converts the dark-mode toggle and all info tooltips to keyboard- and touch-accessible
  `<button>` controls with `Escape` dismissal, fixes search heading hierarchy and dark-mode
  contrast, adds `prefers-reduced-motion` support, and enables content-hash cache busting
  (`/style-<hash>.css`) for `style.css`.
- **Configurable site links & Beta banner:** `SUPPORT_EMAIL` sets the Contact Us and
  Accessibility Statement email, `PRIVACY_NOTICE_URL` overrides or hides (`""`) the footer
  Privacy Notice link, and `SHOW_BETA_BANNER` toggles the Beta phase banner (default `true`).

### Performance & Efficiency
- **HTTP compression & browser caching:** Gzip compression is enabled for HTML, CSS, JS,
  JSON, SVG, and CSV responses, and static assets are served with 7-day public
  `Cache-Control` headers. Completed viewer assets proxied from S3 (`/view/{jobId}/{assetKey}`)
  include `Cache-Control`, `ETag`, and `304 Not Modified` support.
- **Lazy i18n & lightweight search DOM:** Translations are served per language at
  `/i18n/{lang}.json` (with `ETag` and 24-hour caching) and fetched on demand only when a
  non-English language is active, eliminating inline multi-language JSON from HTML pages.
  Search result cards share a single delegated tooltip popover instead of duplicating
  tooltip DOM trees per row.
- **Cached local ZIP readers & streaming:** Both the server (`LocalArchiveUri`) and Python
  Lambda (`local_archive_reader`) maintain thread-safe LRU caches of open `ZipFile` handles
  (validated by path, mtime, and size) and stream local archive previews/downloads directly
  rather than re-parsing multi-GB ZIP central directories on every request.
- **PostgreSQL & ingestion optimizations:** Flyway migration `V24` adds a stored generated
  `company_name_tsv` column with a GIN index, adds composite partial indexes on
  `(filing_date DESC, filing_id ASC)` and `(registry_code, filing_date DESC, filing_id ASC)`
  for active filings, and drops redundant/unused indexes. Admin settings are cached in memory
  (5s TTL with write-through invalidation), `/admin` stats run in a single aggregate scan,
  HikariCP enables `reWriteBatchedInserts=true`, Companies House stream events are
  pre-filtered and batched (inserts and deletes), and `LocalArchiveIngester` pipelines
  single-pass plain-text extraction with asynchronous PostgreSQL + OpenSearch `_bulk` writes.
- **Server & Lambda runtime efficiency:** `/view/{filingId}/wait` returns a non-blocking
  `CompletableFuture<ModelAndView>`, outbound `RestTemplate` clients use pooled
  `java.net.http.HttpClient` connections with explicit timeouts, the server container sets
  `-XX:MaxRAMPercentage=75.0`, and warm Lambda containers reuse `Processor`/S3/HTTP clients
  while uploading output artifacts to S3 concurrently.

### Lightweight Metadata Indexing
A scheduled server task (`LAMBDA_PREPROCESSING_CONCURRENCY`, default `1`; set to `0` to
disable) invokes the Lambda function in `metadata_only` mode for non-deleted,
non-completed filings whose `metadata_indexed_at` is `NULL`. Newly discovered Companies
House filings are prioritized ahead of FCA filings.

### Admin
An admin area exists at `/admin` for managing the filing index.
This area is not intended to be used in a production environment.
Instead, it is meant to be enabled in development and staging environments for testing and debugging purposes.

This feature is disabled by default and can be enabled with `ADMIN_ENABLED`.
Rudimentary "authentication" for the admin area can be enabled by setting `ADMIN_KEY`.
This will require a user to first navigate to `/admin/login/{ADMIN_KEY}` to gain access to the admin features.

> [!WARNING]
> This authentication is not secure and should not be used in a production environment.

Admin dashboard capabilities include:
- **Indexed Fields Coverage:** Displays populated/blank counts and coverage percentages
  across all active non-deleted filings (excluding FCA filings while disabled).
- **Frontend Search Fields:** Toggles which fields appear in the frontend Advanced search
  section (persisted in `search_field_settings`; disables the section entirely if all
  fields are unchecked).
- **Free Text Search (OpenSearch)** (`POST /admin/full-text-search`): Toggles free text
  search on or off (disabled by default; persisted in `full_text_search_settings`) and
  displays OpenSearch connection status, indexed document count, and database full-text
  coverage. Turning it off hides the frontend block and pauses background full-text
  indexing while preserving existing OpenSearch data.
- **FCA Filings** (`POST /admin/fca-settings`): Toggles FCA filings on or off (enabled by
  default; persisted in `fca_settings`). When turned off:
  - No FCA filings are returned in search results or CSV exports, and the Registry
    dropdown on the search page is fixed to **Companies House** only.
  - All FCA filing viewer, loading, public preview, direct S3 asset, and OIM download
    routes return `404 Not Found`.
  - No FCA API calls are made (scheduled FCA indexing, Lambda metadata preprocessing,
    SQS job queueing, CSV upload indexing, and `/admin/smoketest/fca` all skip or block
    FCA).
  - Existing preprocessed FCA filings and their S3 assets are kept intact in place (and
    excluded from **Reimport All Filings**) so turning FCA filings back on restores them
    immediately.
- **Import Date Cutoff** (`POST /admin/import-cutoff`): Configures an optional past cutoff
  date (persisted in `import_cutoff_settings`) applying either to **filing date only** or
  to **both filing date and document date** (filings without a document date are evaluated
  by filing date only). When set:
  - Filings before the cutoff date are skipped across all import paths (Companies House
    filing history, Companies House stream, FCA indexing, and CSV uploads) and blocked at
    `createFiling`.
  - Already imported filings before the cutoff date are preserved in the database but
    hidden across search, free text search, CSV exports, admin coverage stats, background
    metadata/full-text indexing, and all viewer/download routes (`404 Not Found`), and
    restored automatically if the cutoff is cleared or moved earlier.
  - A notice banner is displayed on the frontend search page explaining the active cutoff
    date and scope to users.
- **Local Monthly & Archive ZIPs** (`POST /admin/local-archives`): Enables direct
  in-process ingestion of Companies House monthly and historic bulk archive ZIP files
  (`Accounts_Monthly_Data-*.zip`) from a configured server directory (persisted in
  `local_archive_settings`). Scans the directory (including `monthly/` and `archive/`
  subdirectories) and processes local ZIPs directly from disk before checking Companies
  House:
  - Extracts `company_name`, the five searchable taxonomy metadata fields, and (when Free
    Text Search is enabled) plain text in parallel across CPU cores, writing batched rows
    to PostgreSQL (`metadata_indexed_at` populated) and OpenSearch (`POST /_bulk`,
    `full_text_indexed_at` populated) with **zero Companies House API calls**.
  - Respects `import_cutoff_settings` (skipping pre-cutoff entries by filename date
    without decompressing), deduplicates by `(company_number, document_date)`, upgrades
    existing unambiguous API-sourced filings in place to `local-archive://` (preserving
    `filing_id`, `external_filing_id`, `filing_date`, and any completed S3 assets while
    backfilling missing metadata/full text in-process), and respects
    `FILING_LIMIT_COMPANIES_HOUSE` (pausing mid-archive without marking it completed in
    `ch_archives` so ingestion resumes cleanly if the limit is raised).
  - Stores a `local-archive://<relativeZipPath>#<entryName>` reference so previews
    (`/view/{filingId}/public`), raw iXBRL downloads (`/download/{filingId}/ixbrl`), and
    on-demand Arelle viewer / OIM generation in Lambda read straight from the mounted ZIPs
    without duplicating files or calling Companies House.
  - When running in Docker, bind-mount the host folder read-only into **both**
    `frc-codex-server` and `frc-codex-lambda` (setting `LOCAL_ARCHIVE_DIRECTORY` on
    `frc-codex-lambda`; see `dev/compose-local.yml.example`) and enter the in-container
    path in `/admin`.
- **Configuration:** Displays active Companies House (including Daily, Monthly, Historic,
  and Local archive settings), FCA settings (including whether FCA filings are enabled),
  and OpenSearch full-text search settings.
- **Admin Tools:**
  - **Queue Company Number** (`POST /admin/company/queue`): Queues or re-queues a Companies
    House company number so the indexer fetches its full accounts filing history.
  - **Reset Filing** (`POST /admin/filing/reset`): Resets a single filing to `pending` and
    clears its extracted metadata.
  - **Reimport All Filings** (`POST /admin/filing/reset-all`): Resets all active
    non-deleted filings to `pending` and clears extracted taxonomy metadata so they are
    re-indexed (preserves kept-aside FCA filings when FCA filings are disabled).
  - **Reindex Full Text** (`POST /admin/full-text-search/reindex`): Clears
    `full_text_indexed_at` on all non-deleted filings so they are re-extracted and
    reindexed into OpenSearch when free text search is enabled.

## Key Configuration Environment Variables

| Variable | Default | Description |
| --- | --- | --- |
| `SEARCH_PAGE_SIZE` | `25` | Number of search results returned per page. |
| `SEARCH_MAXIMUM_PAGES` | `0` | Maximum searchable pages (`0` disables the cap). |
| `LAMBDA_PREPROCESSING_CONCURRENCY` | `1` | Concurrent metadata-only Lambda invocations (`0` disables background metadata indexing). |
| `ENABLE_INDEXING_DAILY_ARCHIVES` | `false` | Enables Companies House daily archive discovery. |
| `ENABLE_INDEXING_MONTHLY_ARCHIVES` | `false` | Enables Companies House monthly archive discovery. |
| `ENABLE_INDEXING_ARCHIVE_ARCHIVES` | `false` | Enables Companies House historic archive discovery. |
| `ENABLE_INDEXING_COMPANY_DATA` | `false` | Enables Companies House Free Company Data Product (`BasicCompanyData-*.zip`) snapshot ingestion, live-company discovery, and Admin XBRL coverage stats. |
| `FILING_LIMIT_COMPANIES_HOUSE` | `5` | Maximum number of Companies House filings to index (`-1` for unlimited). Applies to stream, company, and direct local archive ingestion. |
| `COMPANIES_HOUSE_RAPID_RATE_LIMIT` | `20` | Requests allowed per `COMPANIES_HOUSE_RAPID_RATE_WINDOW` (applied independently to the Information API and Document API). |
| `COMPANIES_HOUSE_RAPID_RATE_WINDOW` | `10000` | Rate-limit window in milliseconds (`20` per `10000` ms = 2 req/s per API = 600 req / 5 min). |
| `LOCAL_ARCHIVE_DIRECTORY` | `/home/server/sata1/AccountsData` | In-container root directory used by `frc-codex-lambda` to resolve `local-archive://` URIs when generating Arelle viewers or OIM packages from local bulk ZIPs. |
| `OPENSEARCH_URL` | `""` | Base URL for OpenSearch (e.g. `http://opensearch.localhost:9200`). Leave blank to disable OpenSearch integration. |
| `OPENSEARCH_INDEX_NAME` | `filings_full_text` | OpenSearch index name used for full-text filing documents. |
| `OPENSEARCH_USERNAME` | `""` | Optional Basic Auth username for OpenSearch. |
| `OPENSEARCH_PASSWORD` | `""` | Optional Basic Auth password for OpenSearch. |
| `SUPPORT_EMAIL` | *(unset)* | Email address displayed on the Contact Us (`/help`) page. |
| `PRIVACY_NOTICE_URL` | `https://www.frc.org.uk/Stakeholder_Engagement_Privacy_Notice` | URL for the footer Privacy Notice link (set to `""` to hide the link). |
| `SHOW_BETA_BANNER` | `true` | Displays the Beta phase banner at the top of pages (`false` hides it). |

## Linting with Ruff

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
