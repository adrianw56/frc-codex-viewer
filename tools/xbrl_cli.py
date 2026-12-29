#!/usr/bin/env python3
"""Read-only CLI for querying and analysing a self-hosted UK iXBRL Viewer dataset.

Connects directly to PostgreSQL, OpenSearch, and read-only Companies House bulk
ZIP archives without invoking Arelle or external Companies House / FCA APIs.

Note on iXBRL fact extraction:
    The ``facts`` and ``batch-facts`` subcommands parse inline XBRL tags
    directly with ``lxml`` (resolving contexts, periods, units, dimensions,
    scales, and signs) for high-throughput analysis without Arelle cold starts.
    They do not perform full taxonomy schema validation or calculation linkbase
    resolution.

Environment variables (all optional; defaults match dev/compose.yml):
    XBRL_DATABASE_URL     PostgreSQL connection URI (used with local psql if set)
    XBRL_PG_CONTAINER     Docker container running Postgres (default: dev-postgres-1)
    XBRL_PG_HOST          Postgres host when using local psql (default: 127.0.0.1)
    XBRL_PG_PORT          Postgres port when using local psql (default: 5432)
    XBRL_PG_USER          Postgres user (default: frc_codex)
    XBRL_PG_DB            Postgres database (default: frc_codex)
    XBRL_PG_PASSWORD      Postgres password when using local psql (default: frc_codex)
    XBRL_OPENSEARCH_URL   OpenSearch base URL (default: http://127.0.0.1:9200)
    XBRL_OPENSEARCH_INDEX OpenSearch index name (default: filings_full_text)
    XBRL_ARCHIVE_DIR      Override host path to local Companies House bulk ZIPs
                          (otherwise read from local_archive_settings in Postgres)
    XBRL_WEB_URL          Base URL for viewer links (default: http://127.0.0.1:8080)
"""

from __future__ import annotations

import argparse
import csv
import datetime as dt
import html
import io
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from collections import defaultdict
from decimal import Decimal, InvalidOperation
from pathlib import Path
from typing import Any, Iterable, TextIO
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

from lxml import etree

DATABASE_URL = os.environ.get("XBRL_DATABASE_URL") or os.environ.get("DATABASE_URL") or ""
PG_CONTAINER_ENV = os.environ.get("XBRL_PG_CONTAINER", "")
PG_CONTAINER_DEFAULT = "dev-postgres-1"
PG_HOST = os.environ.get("XBRL_PG_HOST") or os.environ.get("PGHOST") or "127.0.0.1"
PG_PORT = os.environ.get("XBRL_PG_PORT") or os.environ.get("PGPORT") or "5432"
PG_USER = os.environ.get("XBRL_PG_USER") or os.environ.get("PGUSER") or "frc_codex"
PG_DB = os.environ.get("XBRL_PG_DB") or os.environ.get("PGDATABASE") or "frc_codex"
PG_PASSWORD = os.environ.get("XBRL_PG_PASSWORD") or os.environ.get("PGPASSWORD") or "frc_codex"

OPENSEARCH_URL = os.environ.get("XBRL_OPENSEARCH_URL", "http://127.0.0.1:9200").rstrip("/")
OPENSEARCH_INDEX = os.environ.get("XBRL_OPENSEARCH_INDEX", "filings_full_text")
ARCHIVE_DIR_ENV = os.environ.get("XBRL_ARCHIVE_DIR", "").strip()
WEB_BASE_URL = os.environ.get("XBRL_WEB_URL", "http://127.0.0.1:8080").rstrip("/")

LOCAL_ARCHIVE_SCHEME = "local-archive://"
UUID_RE = re.compile(r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
COMPANY_NUMBER_RE = re.compile(r"^(?:[A-Z]{2}\d{6}|\d{6,8}|[A-Z]\d{7})$", re.IGNORECASE)

STANDARD_TAXONOMY_VALUES: dict[str, list[str]] = {
    "accounting_standards_applied": [
        "FRS101",
        "FRS102",
        "FRS103InsuranceContractsExtendingFRS102",
        "FullIFRS",
        "MediumEntities",
        "SmallEntities",
        "Micro-entities",
        "OtherStandards",
    ],
    "accounts_status_audited_or_unaudited": [
        "Audited",
        "AuditExempt-NoAccountantsReport",
        "AuditExemptWithAccountantsReport",
        "IndependentExaminationCharity",
        "OtherReportingRegime",
    ],
    "accounts_type": [
        "FullAccounts",
        "FilletedAccounts",
        "AbridgedAccounts",
        "Branch",
        "Foreign",
        "Subsidiary",
    ],
    "legal_form_entity": [
        "PrivateLimitedCompanyLtd",
        "PublicLimitedCompanyPLC",
        "PublicLimitedCompanyPLCNotQuotedOnAnyExchange",
        "UKSocietas",
        "CompanyLimitedByGuarantee",
        "CharitableCompanyLimitedByGuarantee",
        "UnlimitedCompany",
        "LimitedLiabilityPartnershipLLP",
        "CommunityInterestCompanyCIC",
        "IndustrialProvidentSociety",
        "FriendlySociety",
        "IncorporatedByActParliament",
        "IncorporatedByRoyalCharter",
        "ScottishPartnership",
        "OtherIncorporatedAssociation",
        "BranchTradingInUK",
        "OtherUK",
        "OtherNon-UK",
    ],
}

_RE_REMOVED_BLOCKS = re.compile(
    r"<!--.*?-->"
    r"|<script\b[^>]*>.*?</script>"
    r"|<style\b[^>]*>.*?</style>"
    r"|<head\b[^>]*>.*?</head>"
    r"|<[a-zA-Z0-9_-]+:(?:header|hidden|resources|references|context|unit)\b[^>]*>"
    r".*?</[a-zA-Z0-9_-]+:(?:header|hidden|resources|references|context|unit)>",
    re.IGNORECASE | re.DOTALL,
)
_RE_BLOCK_TAGS = re.compile(
    r"</?(?:p|div|tr|td|th|li|ul|ol|h[1-6]|br|hr|table|thead|tbody|tfoot|"
    r"section|article|header|footer|aside|nav|main|blockquote|pre|dt|dd|caption)\b[^>]*>",
    re.IGNORECASE,
)
_RE_ANY_TAG = re.compile(r"<[^>]+>")
_RE_HORIZONTAL_WS = re.compile(r"[ \t\r\f\v\u00a0\u200b]+")
_RE_MULTI_NEWLINE = re.compile(r"\n{3,}")
_RE_MARK_TAGS = re.compile(r"</?mark>", re.IGNORECASE)

_TRUE_FORMATS = {"fixed-true", "fixedtrue", "booleantrue"}
_FALSE_FORMATS = {"fixed-false", "fixedfalse", "booleanfalse"}
_ZERO_FORMATS = {"zerodash", "fixed-zero", "fixedzero", "numdash"}
_COMMA_DEC_FORMATS = {"numcommadecimal", "num-comma-decimal", "numdotcomma", "numspacecomma"}
_NO_TRUNCATE_COLS = {"filing_id", "viewer_url", "company_number", "period", "filing_date", "document_date"}


# ---------------------------------------------------------------------------
# Database & OpenSearch helpers (strictly read-only)
# ---------------------------------------------------------------------------


def sql_quote(value: str) -> str:
    return "'" + value.replace("'", "''") + "'"


def _validate_date(value: str, label: str) -> str:
    try:
        dt.date.fromisoformat(value)
    except ValueError as exc:
        raise SystemExit(f"Invalid {label} date '{value}': expected YYYY-MM-DD") from exc
    return value


def _build_psql_cmd(*, csv_mode: bool = False) -> tuple[list[str], dict[str, str]]:
    """Build a psql command using local psql if available, else docker exec."""
    env = os.environ.copy()
    local_psql = shutil.which("psql")
    use_docker = bool(PG_CONTAINER_ENV) or local_psql is None

    if DATABASE_URL and local_psql is not None and not PG_CONTAINER_ENV:
        cmd = [local_psql, DATABASE_URL, "-X", "-q", "-v", "ON_ERROR_STOP=1"]
    elif not use_docker and local_psql is not None:
        env.setdefault("PGPASSWORD", PG_PASSWORD)
        cmd = [
            local_psql,
            "-h",
            PG_HOST,
            "-p",
            PG_PORT,
            "-U",
            PG_USER,
            "-d",
            PG_DB,
            "-X",
            "-q",
            "-v",
            "ON_ERROR_STOP=1",
        ]
    else:
        container = PG_CONTAINER_ENV or PG_CONTAINER_DEFAULT
        cmd = [
            "docker",
            "exec",
            "-i",
            container,
            "psql",
            "-U",
            PG_USER,
            "-d",
            PG_DB,
            "-X",
            "-q",
            "-v",
            "ON_ERROR_STOP=1",
        ]

    if csv_mode:
        cmd.append("--csv")
    else:
        cmd.extend(["-t", "-A"])
    return cmd, env


def run_psql(sql: str, *, csv_mode: bool = False) -> str:
    """Execute a strictly read-only SQL query via psql."""
    wrapped = "SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY;\n" + sql.strip().rstrip(";") + ";\n"
    cmd, env = _build_psql_cmd(csv_mode=csv_mode)
    proc = subprocess.run(cmd, input=wrapped, text=True, capture_output=True, env=env)
    if proc.returncode != 0:
        err = proc.stderr.strip() or proc.stdout.strip()
        raise RuntimeError(f"PostgreSQL query failed: {err}")
    return proc.stdout


def query_rows(select_sql: str) -> list[dict[str, Any]]:
    """Run a SELECT statement and return rows as Python dicts via row_to_json."""
    clean_sql = select_sql.strip().rstrip(";")
    wrapped = f"SELECT row_to_json(_q) FROM ({clean_sql}) AS _q"
    out = run_psql(wrapped, csv_mode=False)
    rows: list[dict[str, Any]] = []
    for line in out.splitlines():
        line = line.strip()
        if line:
            rows.append(json.loads(line))
    return rows


def export_query_csv(select_sql: str, out_path: Path) -> int:
    """Stream a SELECT query directly to CSV via psql COPY TO STDOUT."""
    clean_sql = select_sql.strip().rstrip(";")
    copy_sql = (
        "SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY;\n"
        f"COPY ({clean_sql}) TO STDOUT WITH (FORMAT csv, HEADER true);\n"
    )
    cmd, env = _build_psql_cmd(csv_mode=False)
    # Remove -t/-A flags for raw COPY output
    cmd = [part for part in cmd if part not in ("-t", "-A")]
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with out_path.open("w", encoding="utf-8", newline="") as fh:
        proc = subprocess.run(cmd, input=copy_sql, stdout=fh, stderr=subprocess.PIPE, text=True, env=env)
    if proc.returncode != 0:
        raise RuntimeError(f"PostgreSQL CSV export failed: {proc.stderr.strip()}")
    with out_path.open("r", encoding="utf-8", newline="") as fh:
        reader = csv.reader(fh)
        count = sum(1 for _ in reader)
    return max(0, count - 1)


def get_app_settings() -> dict[str, Any]:
    """Read active admin/visibility settings from Postgres."""
    rows = query_rows(
        """
        SELECT
            (SELECT enabled FROM fca_settings LIMIT 1) AS fca_enabled,
            (SELECT enabled FROM full_text_search_settings LIMIT 1) AS full_text_enabled,
            (SELECT enabled FROM local_archive_settings LIMIT 1) AS local_archive_enabled,
            (SELECT directory_path FROM local_archive_settings LIMIT 1) AS local_archive_dir,
            (SELECT cutoff_date::text FROM import_cutoff_settings LIMIT 1) AS cutoff_date,
            (SELECT apply_to_document_date FROM import_cutoff_settings LIMIT 1) AS cutoff_apply_to_document_date
        """
    )
    if not rows:
        return {
            "fca_enabled": False,
            "full_text_enabled": True,
            "local_archive_enabled": False,
            "local_archive_dir": ARCHIVE_DIR_ENV or None,
            "cutoff_date": None,
            "cutoff_apply_to_document_date": False,
        }
    return rows[0]


def resolve_archive_dir(settings: dict[str, Any]) -> str:
    """Resolve the host path to local Companies House bulk ZIP archives."""
    archive_dir = ARCHIVE_DIR_ENV or (settings.get("local_archive_dir") or "").strip()
    if not archive_dir:
        raise SystemExit(
            "Local archive directory is not configured. Configure it in /admin/local-archives "
            "or set XBRL_ARCHIVE_DIR to the host directory containing the Companies House ZIPs."
        )
    return archive_dir


def opensearch_request(method: str, path: str, body: dict[str, Any] | None = None) -> dict[str, Any]:
    url = f"{OPENSEARCH_URL}/{path.lstrip('/')}"
    data = json.dumps(body).encode("utf-8") if body is not None else None
    headers = {"Content-Type": "application/json"} if data is not None else {}
    req = Request(url, data=data, headers=headers, method=method)
    try:
        with urlopen(req, timeout=60) as resp:
            parsed: dict[str, Any] = json.loads(resp.read().decode("utf-8"))
            return parsed
    except HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"OpenSearch HTTP {exc.code} on {path}: {detail}") from exc
    except URLError as exc:
        raise RuntimeError(f"Unable to reach OpenSearch at {OPENSEARCH_URL}: {exc}") from exc


# ---------------------------------------------------------------------------
# Filter builders (shared between Postgres and OpenSearch)
# ---------------------------------------------------------------------------


def _split_multi(values: list[str] | None) -> list[str]:
    if not values:
        return []
    out: list[str] = []
    for item in values:
        for part in item.split(","):
            cleaned = part.strip()
            if cleaned:
                out.append(cleaned)
    return out


def build_pg_where(args: argparse.Namespace, settings: dict[str, Any]) -> list[str]:
    clauses = ["status <> 'deleted'"]

    if not getattr(args, "all_filings", False):
        if (
            not getattr(args, "include_fca", False)
            and not settings.get("fca_enabled")
            and not getattr(args, "registry", None)
        ):
            clauses.append("registry_code = 'CH'")
        if not getattr(args, "ignore_cutoff", False) and settings.get("cutoff_date"):
            cutoff = sql_quote(settings["cutoff_date"])
            clauses.append(f"(filing_date IS NULL OR filing_date >= {cutoff}::timestamp)")
            if settings.get("cutoff_apply_to_document_date"):
                clauses.append(f"(document_date IS NULL OR document_date >= {cutoff}::timestamp)")

    if getattr(args, "registry", None):
        clauses.append(f"registry_code = {sql_quote(args.registry.upper())}")

    if getattr(args, "local_only", False):
        clauses.append("download_url LIKE 'local-archive://%'")

    company_numbers = _split_multi(getattr(args, "company_number", None))
    if company_numbers:
        quoted = ", ".join(sql_quote(c.upper()) for c in company_numbers)
        clauses.append(f"company_number IN ({quoted})")

    company_query = getattr(args, "company", None)
    if company_query:
        q = company_query.strip()
        if COMPANY_NUMBER_RE.match(q):
            clauses.append(f"company_number = {sql_quote(q.upper())}")
        else:
            clauses.append(f"company_name_tsv @@ plainto_tsquery('english', {sql_quote(q)})")

    if getattr(args, "min_filed", None):
        d = _validate_date(args.min_filed, "min-filed")
        clauses.append(f"filing_date >= {sql_quote(d)}::timestamp")
    if getattr(args, "max_filed", None):
        d = _validate_date(args.max_filed, "max-filed")
        clauses.append(f"filing_date < ({sql_quote(d)}::date + INTERVAL '1 day')")
    if getattr(args, "min_doc_date", None):
        d = _validate_date(args.min_doc_date, "min-doc-date")
        clauses.append(f"document_date >= {sql_quote(d)}::timestamp")
    if getattr(args, "max_doc_date", None):
        d = _validate_date(args.max_doc_date, "max-doc-date")
        clauses.append(f"document_date < ({sql_quote(d)}::date + INTERVAL '1 day')")

    dormant = getattr(args, "dormant", None)
    if dormant:
        d_low = dormant.lower()
        if d_low == "true":
            clauses.append("entity_dormant IS TRUE")
        elif d_low == "false":
            clauses.append("entity_dormant IS FALSE")
        elif d_low == "unknown":
            clauses.append("entity_dormant IS NULL")
        else:
            raise SystemExit("--dormant must be true, false, or unknown")

    facet_map = [
        ("standard", "accounting_standards_applied"),
        ("audit", "accounts_status_audited_or_unaudited"),
        ("accounts_type", "accounts_type"),
        ("legal_form", "legal_form_entity"),
    ]
    for arg_name, col in facet_map:
        vals = _split_multi(getattr(args, arg_name, None))
        if not vals:
            continue
        sub: list[str] = []
        exact_vals: list[str] = []
        for v in vals:
            if v.lower() == "unknown":
                sub.append(f"({col} IS NULL OR {col} = '')")
            elif v.lower() == "other":
                std = ", ".join(sql_quote(s) for s in STANDARD_TAXONOMY_VALUES[col])
                sub.append(f"({col} IS NOT NULL AND {col} <> '' AND {col} NOT IN ({std}))")
            else:
                exact_vals.append(v)
        if exact_vals:
            sub.append(f"{col} IN ({', '.join(sql_quote(v) for v in exact_vals)})")
        clauses.append("(" + " OR ".join(sub) + ")")

    return clauses


def build_os_filters(
    args: argparse.Namespace,
    settings: dict[str, Any],
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    filters: list[dict[str, Any]] = []
    must_not: list[dict[str, Any]] = [{"term": {"status": "deleted"}}]

    if not getattr(args, "all_filings", False):
        if (
            not getattr(args, "include_fca", False)
            and not settings.get("fca_enabled")
            and not getattr(args, "registry", None)
        ):
            filters.append({"term": {"registry_code": "CH"}})
        if not getattr(args, "ignore_cutoff", False) and settings.get("cutoff_date"):
            cutoff = settings["cutoff_date"]
            filters.append(
                {
                    "bool": {
                        "should": [
                            {"range": {"filing_date": {"gte": cutoff}}},
                            {"bool": {"must_not": [{"exists": {"field": "filing_date"}}]}},
                        ],
                        "minimum_should_match": 1,
                    }
                }
            )
            if settings.get("cutoff_apply_to_document_date"):
                filters.append(
                    {
                        "bool": {
                            "should": [
                                {"range": {"document_date": {"gte": cutoff}}},
                                {"bool": {"must_not": [{"exists": {"field": "document_date"}}]}},
                            ],
                            "minimum_should_match": 1,
                        }
                    }
                )

    if getattr(args, "registry", None):
        filters.append({"term": {"registry_code": args.registry.upper()}})

    company_numbers = _split_multi(getattr(args, "company_number", None))
    if company_numbers:
        filters.append({"terms": {"company_number": [c.upper() for c in company_numbers]}})

    company_query = getattr(args, "company", None)
    if company_query:
        q = company_query.strip()
        if COMPANY_NUMBER_RE.match(q):
            filters.append({"term": {"company_number": q.upper()}})
        else:
            filters.append({"match": {"company_name": {"query": q, "operator": "and"}}})

    filing_range: dict[str, str] = {}
    if getattr(args, "min_filed", None):
        filing_range["gte"] = _validate_date(args.min_filed, "min-filed")
    if getattr(args, "max_filed", None):
        filing_range["lte"] = _validate_date(args.max_filed, "max-filed")
    if filing_range:
        filters.append({"range": {"filing_date": filing_range}})

    doc_range: dict[str, str] = {}
    if getattr(args, "min_doc_date", None):
        doc_range["gte"] = _validate_date(args.min_doc_date, "min-doc-date")
    if getattr(args, "max_doc_date", None):
        doc_range["lte"] = _validate_date(args.max_doc_date, "max-doc-date")
    if doc_range:
        filters.append({"range": {"document_date": doc_range}})

    dormant = getattr(args, "dormant", None)
    if dormant:
        d_low = dormant.lower()
        if d_low == "true":
            filters.append({"term": {"entity_dormant": True}})
        elif d_low == "false":
            filters.append({"term": {"entity_dormant": False}})
        elif d_low == "unknown":
            must_not.append({"exists": {"field": "entity_dormant"}})
        else:
            raise SystemExit("--dormant must be true, false, or unknown")

    facet_map = [
        ("standard", "accounting_standards_applied"),
        ("audit", "accounts_status_audited_or_unaudited"),
        ("accounts_type", "accounts_type"),
        ("legal_form", "legal_form_entity"),
    ]
    for arg_name, field in facet_map:
        vals = _split_multi(getattr(args, arg_name, None))
        if not vals:
            continue
        should: list[dict[str, Any]] = []
        exact_vals: list[str] = []
        for v in vals:
            if v.lower() == "unknown":
                should.append({"bool": {"must_not": [{"exists": {"field": field}}]}})
            elif v.lower() == "other":
                should.append(
                    {
                        "bool": {
                            "must": [{"exists": {"field": field}}],
                            "must_not": [{"terms": {field: STANDARD_TAXONOMY_VALUES[field]}}],
                        }
                    }
                )
            else:
                exact_vals.append(v)
        if exact_vals:
            should.append({"terms": {field: exact_vals}})
        filters.append({"bool": {"should": should, "minimum_should_match": 1}})

    return filters, must_not


# ---------------------------------------------------------------------------
# Local archive reading & iXBRL parsing
# ---------------------------------------------------------------------------


def parse_local_archive_uri(uri: str) -> tuple[str, str]:
    if not uri.startswith(LOCAL_ARCHIVE_SCHEME):
        raise ValueError(f"Not a local-archive URI: {uri}")
    remainder = uri[len(LOCAL_ARCHIVE_SCHEME) :]
    if "#" not in remainder:
        raise ValueError(f"Missing '#' in local-archive URI: {uri}")
    rel_zip, entry_name = remainder.split("#", 1)
    return rel_zip, entry_name


def resolve_archive_zip(rel_zip: str, base_dir: str) -> Path:
    root = Path(base_dir).resolve()
    resolved = (root / rel_zip).resolve()
    resolved.relative_to(root)
    if not resolved.is_file():
        raise FileNotFoundError(f"Archive ZIP not found: {resolved}")
    return resolved


def read_filing_bytes(
    download_url: str,
    base_dir: str,
    zip_cache: dict[Path, zipfile.ZipFile] | None = None,
) -> tuple[bytes, str]:
    if not download_url or not download_url.startswith(LOCAL_ARCHIVE_SCHEME):
        raise ValueError(
            f"Filing is not stored in local archives ({download_url}). "
            "This CLI is read-only and will not fetch from external Companies House/FCA APIs."
        )
    rel_zip, entry_name = parse_local_archive_uri(download_url)
    zip_path = resolve_archive_zip(rel_zip, base_dir)
    if zip_cache is not None:
        zf = zip_cache.get(zip_path)
        if zf is None:
            zf = zipfile.ZipFile(zip_path, "r")
            zip_cache[zip_path] = zf
        data = zf.read(entry_name)
    else:
        with zipfile.ZipFile(zip_path, "r") as zf:
            data = zf.read(entry_name)
    basename = os.path.basename(entry_name.replace("\\", "/")) or "filing.html"
    return data, basename


def _decode_bytes(data: bytes) -> str:
    if data.startswith((b"\xff\xfe", b"\xfe\xff")):
        return data.decode("utf-16", errors="replace")
    if data.startswith(b"\xef\xbb\xbf"):
        return data.decode("utf-8-sig", errors="replace")
    return data.decode("utf-8", errors="replace")


def _iter_html_docs(content: bytes, filename: str) -> list[tuple[str, bytes]]:
    is_zip = filename.lower().endswith(".zip") or content[:4] == b"PK\x03\x04"
    if not is_zip:
        return [(filename or "filing.html", content)]
    docs: list[tuple[str, bytes]] = []
    with zipfile.ZipFile(io.BytesIO(content)) as zf:
        for name in sorted(zf.namelist()):
            if name.lower().endswith((".xhtml", ".html", ".htm")) and not name.endswith("/"):
                docs.append((name, zf.read(name)))
    return docs


def extract_plain_text(content: bytes, filename: str = "") -> str:
    parts: list[str] = []
    for _, doc_bytes in _iter_html_docs(content, filename):
        raw = _decode_bytes(doc_bytes)
        cleaned = _RE_REMOVED_BLOCKS.sub(" ", raw)
        cleaned = _RE_BLOCK_TAGS.sub("\n", cleaned)
        cleaned = _RE_ANY_TAG.sub("", cleaned)
        cleaned = html.unescape(cleaned).replace("\r\n", "\n").replace("\r", "\n")
        lines = [_RE_HORIZONTAL_WS.sub(" ", line).strip() for line in cleaned.split("\n")]
        joined = "\n".join(line for line in lines if line)
        joined = _RE_MULTI_NEWLINE.sub("\n\n", joined).strip()
        if joined:
            parts.append(joined)
    return "\n\n".join(parts).strip()


def _local_name(name: str | None) -> str:
    if not name:
        return ""
    if "}" in name:
        return name.rsplit("}", 1)[-1].strip()
    if ":" in name:
        return name.rsplit(":", 1)[-1].strip()
    return name.strip()


def _parse_numeric_value(raw_text: str, fmt: str | None, scale: str | None, sign: str | None) -> str | None:
    fmt_local = _local_name(fmt).lower() if fmt else ""
    cleaned = _RE_HORIZONTAL_WS.sub("", raw_text.replace("\n", "")).strip()
    if fmt_local in _ZERO_FORMATS or cleaned in ("-", "—", "–", "nil", "NIL", ""):
        if fmt_local in _ZERO_FORMATS or cleaned in ("-", "—", "–"):
            return "0"
        if not cleaned:
            return None

    paren_neg = False
    if cleaned.startswith("(") and cleaned.endswith(")"):
        paren_neg = True
        cleaned = cleaned[1:-1]
    cleaned = re.sub(r"^[£$€¥]+", "", cleaned)

    if fmt_local in _COMMA_DEC_FORMATS:
        cleaned = cleaned.replace(".", "").replace(",", ".")
    else:
        cleaned = cleaned.replace(",", "")

    try:
        dec = Decimal(cleaned)
    except InvalidOperation:
        return None

    if scale:
        try:
            scale_int = int(scale.strip())
            if scale_int != 0:
                dec = dec * (Decimal(10) ** scale_int)
        except ValueError:
            pass

    if (sign and sign.strip() == "-") or paren_neg:
        if dec > 0:
            dec = -dec

    if dec == dec.to_integral_value():
        return str(dec.to_integral_value())
    return format(dec.normalize(), "f")


def _parse_ixbrl_doc_facts(doc_bytes: bytes) -> list[dict[str, Any]]:
    parser = etree.XMLParser(recover=True, huge_tree=True, resolve_entities=False, no_network=True)
    root = etree.fromstring(doc_bytes, parser=parser)
    if root is None:
        return []

    contexts: dict[str, dict[str, Any]] = {}
    units: dict[str, str] = {}
    continuations: dict[str, Any] = {}

    for elem in root.iter():
        if not isinstance(elem.tag, str):
            continue
        tag = _local_name(elem.tag)
        if tag == "context":
            ctx_id = elem.attrib.get("id")
            if not ctx_id:
                continue
            period_start = None
            period_end = None
            period_instant = None
            dims: dict[str, str] = {}
            for sub in elem.iter():
                if not isinstance(sub.tag, str):
                    continue
                stag = _local_name(sub.tag)
                if stag == "startDate" and sub.text:
                    period_start = sub.text.strip()
                elif stag == "endDate" and sub.text:
                    period_end = sub.text.strip()
                elif stag == "instant" and sub.text:
                    period_instant = sub.text.strip()
                elif stag == "explicitMember":
                    dim = _local_name(sub.attrib.get("dimension"))
                    val = _local_name(sub.text)
                    if dim and val:
                        dims[dim] = val
                elif stag == "typedMember":
                    dim = _local_name(sub.attrib.get("dimension"))
                    val = " ".join("".join(sub.itertext()).split())
                    if dim and val:
                        dims[dim] = val
            if period_instant:
                period_str = period_instant
            elif period_start and period_end:
                period_str = f"{period_start}..{period_end}"
            else:
                period_str = period_end or period_start or ""
            contexts[ctx_id] = {
                "period": period_str,
                "start": period_start,
                "end": period_end,
                "instant": period_instant,
                "dimensions": dims,
            }
        elif tag == "unit":
            unit_id = elem.attrib.get("id")
            if not unit_id:
                continue
            measures = [
                _local_name(sub.text)
                for sub in elem.iter()
                if isinstance(sub.tag, str) and _local_name(sub.tag) == "measure" and sub.text
            ]
            if measures:
                units[unit_id] = "/".join(measures)
        elif tag == "continuation":
            cid = elem.attrib.get("id")
            if cid:
                continuations[cid] = elem

    def collect_text(el: Any) -> str:
        chunks = ["".join(el.itertext())]
        seen: set[str] = set()
        next_id = el.attrib.get("continuedAt")
        while next_id and next_id not in seen and next_id in continuations:
            seen.add(next_id)
            cont = continuations[next_id]
            chunks.append("".join(cont.itertext()))
            next_id = cont.attrib.get("continuedAt")
        return _RE_HORIZONTAL_WS.sub(" ", " ".join(chunks)).strip()

    facts: list[dict[str, Any]] = []
    for elem in root.iter():
        if not isinstance(elem.tag, str):
            continue
        tag = _local_name(elem.tag)
        if tag not in ("nonFraction", "nonNumeric"):
            continue
        qname = elem.attrib.get("name", "")
        if not qname:
            continue
        concept = _local_name(qname)
        ctx_id = elem.attrib.get("contextRef", "")
        ctx = contexts.get(ctx_id, {})
        fmt = elem.attrib.get("format")
        raw_text = collect_text(elem)

        if tag == "nonFraction":
            scale = elem.attrib.get("scale")
            sign = elem.attrib.get("sign")
            unit_ref = elem.attrib.get("unitRef", "")
            unit = units.get(unit_ref, unit_ref)
            num_val = _parse_numeric_value(raw_text, fmt, scale, sign)
            facts.append(
                {
                    "type": "numeric",
                    "concept": concept,
                    "qname": qname,
                    "value": num_val if num_val is not None else raw_text,
                    "raw_value": raw_text,
                    "unit": unit,
                    "decimals": elem.attrib.get("decimals"),
                    "scale": scale,
                    "sign": sign,
                    "period": ctx.get("period", ""),
                    "period_start": ctx.get("start"),
                    "period_end": ctx.get("end"),
                    "period_instant": ctx.get("instant"),
                    "dimensions": ctx.get("dimensions", {}),
                    "context_ref": ctx_id,
                }
            )
        else:
            fmt_local = _local_name(fmt).lower() if fmt else ""
            if fmt_local in _TRUE_FORMATS:
                val = "true"
            elif fmt_local in _FALSE_FORMATS:
                val = "false"
            else:
                val = raw_text
            facts.append(
                {
                    "type": "nonNumeric",
                    "concept": concept,
                    "qname": qname,
                    "value": val,
                    "raw_value": raw_text,
                    "unit": "",
                    "decimals": None,
                    "scale": None,
                    "sign": None,
                    "period": ctx.get("period", ""),
                    "period_start": ctx.get("start"),
                    "period_end": ctx.get("end"),
                    "period_instant": ctx.get("instant"),
                    "dimensions": ctx.get("dimensions", {}),
                    "context_ref": ctx_id,
                }
            )
    return facts


def extract_facts(content: bytes, filename: str = "") -> list[dict[str, Any]]:
    all_facts: list[dict[str, Any]] = []
    for _, doc_bytes in _iter_html_docs(content, filename):
        all_facts.extend(_parse_ixbrl_doc_facts(doc_bytes))
    return all_facts


# ---------------------------------------------------------------------------
# Output formatting helpers
# ---------------------------------------------------------------------------


def viewer_url(filing_id: str) -> str:
    return f"{WEB_BASE_URL}/view/{filing_id}/viewer"


def format_dimensions(dims: dict[str, str] | None) -> str:
    if not dims:
        return ""
    return "; ".join(f"{k}={v}" for k, v in sorted(dims.items()))


def write_csv_rows(rows: list[dict[str, Any]], out_path: Path | None, fieldnames: list[str] | None = None) -> None:
    if not fieldnames:
        fieldnames = list(rows[0].keys()) if rows else []
    fh: TextIO
    if out_path is not None:
        out_path.parent.mkdir(parents=True, exist_ok=True)
        fh = out_path.open("w", encoding="utf-8", newline="")
    else:
        fh = sys.stdout
    try:
        writer = csv.DictWriter(fh, fieldnames=fieldnames, extrasaction="ignore")
        writer.writeheader()
        for row in rows:
            flat: dict[str, Any] = {}
            for k in fieldnames:
                v = row.get(k)
                if isinstance(v, dict):
                    flat[k] = format_dimensions(v)
                elif isinstance(v, list):
                    flat[k] = "; ".join(str(x) for x in v)
                elif v is None:
                    flat[k] = ""
                else:
                    flat[k] = v
            writer.writerow(flat)
    finally:
        if out_path is not None:
            fh.close()


def print_table(rows: list[dict[str, Any]], columns: list[str], max_col_width: int = 60) -> None:
    if not rows:
        print("(no rows)")
        return
    str_rows: list[list[str]] = []
    for row in rows:
        line: list[str] = []
        for c in columns:
            val = row.get(c)
            if isinstance(val, dict):
                s = format_dimensions(val)
            elif val is None:
                s = ""
            else:
                s = str(val).replace("\n", " ")
            if c not in _NO_TRUNCATE_COLS and len(s) > max_col_width:
                s = s[: max_col_width - 1] + "…"
            line.append(s)
        str_rows.append(line)

    widths = [len(c) for c in columns]
    for line in str_rows:
        for i, cell in enumerate(line):
            widths[i] = max(widths[i], len(cell))

    header = " | ".join(c.ljust(widths[i]) for i, c in enumerate(columns))
    sep = "-+-".join("-" * widths[i] for i in range(len(columns)))
    print(header)
    print(sep)
    for line in str_rows:
        print(" | ".join(line[i].ljust(widths[i]) for i in range(len(columns))))


def emit_rows(
    rows: list[dict[str, Any]],
    fmt: str,
    columns: list[str],
    out_path: str | None = None,
    *,
    meta: dict[str, Any] | None = None,
) -> None:
    if out_path:
        path = Path(out_path)
        if fmt == "json" or path.suffix.lower() == ".json":
            path.parent.mkdir(parents=True, exist_ok=True)
            payload: Any = {"meta": meta, "rows": rows} if meta is not None else rows
            path.write_text(json.dumps(payload, indent=2, default=str), encoding="utf-8")
        else:
            write_csv_rows(rows, path, fieldnames=columns)
        print(f"Wrote {len(rows)} rows to {path}", file=sys.stderr)
        return

    if fmt == "json":
        payload = {"meta": meta, "rows": rows} if meta is not None else rows
        print(json.dumps(payload, indent=2, default=str))
    elif fmt == "csv":
        write_csv_rows(rows, None, fieldnames=columns)
    else:
        if meta:
            summary_parts = [f"{k}={v}" for k, v in meta.items()]
            print("# " + ", ".join(summary_parts))
        print_table(rows, columns)


# ---------------------------------------------------------------------------
# Subcommand handlers
# ---------------------------------------------------------------------------


def cmd_stats(args: argparse.Namespace) -> None:
    del args
    settings = get_app_settings()
    pg_summary = query_rows(
        """
        SELECT
            registry_code,
            status,
            COUNT(*) AS filings,
            COUNT(*) FILTER (WHERE download_url LIKE 'local-archive://%') AS local_archive_filings,
            MIN(filing_date)::date::text AS min_filing_date,
            MAX(filing_date)::date::text AS max_filing_date,
            MIN(document_date)::date::text AS min_document_date,
            MAX(document_date)::date::text AS max_document_date
        FROM filings
        GROUP BY registry_code, status
        ORDER BY filings DESC
        """
    )
    live_co = query_rows(
        """
        SELECT
            COUNT(*) AS live_companies,
            MAX(snapshot_date)::text AS latest_snapshot_date
        FROM ch_live_companies
        """
    )
    os_info: dict[str, Any] = {}
    try:
        os_resp = opensearch_request(
            "POST",
            f"{OPENSEARCH_INDEX}/_search",
            {
                "size": 0,
                "track_total_hits": True,
                "aggs": {
                    "accounting_standards": {"terms": {"field": "accounting_standards_applied", "size": 20}},
                    "audit_status": {"terms": {"field": "accounts_status_audited_or_unaudited", "size": 20}},
                    "accounts_type": {"terms": {"field": "accounts_type", "size": 20}},
                    "entity_dormant": {"terms": {"field": "entity_dormant", "size": 5}},
                    "legal_form": {"terms": {"field": "legal_form_entity", "size": 20}},
                },
            },
        )
        os_info["indexed_docs"] = os_resp["hits"]["total"]["value"]
        os_info["facets"] = {
            name: {str(b.get("key_as_string", b["key"])): b["doc_count"] for b in agg["buckets"]}
            for name, agg in os_resp.get("aggregations", {}).items()
        }
    except Exception as exc:
        os_info["error"] = str(exc)

    result = {
        "settings": settings,
        "postgres_filings": pg_summary,
        "ch_live_companies": live_co[0] if live_co else {},
        "opensearch": os_info,
    }
    print(json.dumps(result, indent=2, default=str))


def cmd_search(args: argparse.Namespace) -> None:
    settings = get_app_settings()
    where_sql = " AND ".join(build_pg_where(args, settings))

    if args.count_only:
        rows = query_rows(f"SELECT COUNT(*) AS total FROM filings WHERE {where_sql}")
        print(json.dumps(rows[0] if rows else {"total": 0}, indent=2))
        return

    sort_col = (
        "document_date DESC NULLS LAST, filing_id"
        if args.sort == "document_date"
        else "filing_date DESC NULLS LAST, filing_id"
    )
    select_cols = """
        filing_id::text AS filing_id,
        company_number,
        company_name,
        registry_code,
        status,
        format,
        filing_date::date::text AS filing_date,
        document_date::date::text AS document_date,
        entity_dormant,
        accounting_standards_applied,
        accounts_status_audited_or_unaudited,
        accounts_type,
        legal_form_entity,
        download_url
    """

    if args.out and args.format == "csv" and args.limit == 0:
        sql = f"SELECT {select_cols} FROM filings WHERE {where_sql} ORDER BY {sort_col}"
        count = export_query_csv(sql, Path(args.out))
        print(f"Exported {count} rows to {args.out}", file=sys.stderr)
        return

    limit_clause = f"LIMIT {int(args.limit)}" if args.limit > 0 else ""
    offset_clause = f"OFFSET {int(args.offset)}" if args.offset > 0 else ""
    sql = f"SELECT {select_cols} FROM filings WHERE {where_sql} ORDER BY {sort_col} {limit_clause} {offset_clause}"
    rows = query_rows(sql)
    for r in rows:
        r["viewer_url"] = viewer_url(r["filing_id"])

    columns = [
        "filing_id",
        "company_number",
        "company_name",
        "filing_date",
        "document_date",
        "entity_dormant",
        "accounting_standards_applied",
        "accounts_status_audited_or_unaudited",
        "accounts_type",
        "legal_form_entity",
        "viewer_url",
    ]
    emit_rows(rows, args.format, columns, args.out)


def cmd_fulltext(args: argparse.Namespace) -> None:
    settings = get_app_settings()
    filters, must_not = build_os_filters(args, settings)
    must: list[dict[str, Any]] = []
    if args.query:
        must.append(
            {
                "simple_query_string": {
                    "query": args.query,
                    "fields": ["content", "company_name^2"],
                    "default_operator": "and",
                }
            }
        )

    sort_clause: list[Any]
    if args.sort == "filing_date":
        sort_clause = [{"filing_date": {"order": "desc", "missing": "_last"}}, {"filing_id": "asc"}]
    elif args.sort == "document_date":
        sort_clause = [{"document_date": {"order": "desc", "missing": "_last"}}, {"filing_id": "asc"}]
    else:
        sort_clause = ["_score", {"filing_date": {"order": "desc", "missing": "_last"}}, {"filing_id": "asc"}]

    source_fields = [
        "filing_id",
        "company_number",
        "company_name",
        "registry_code",
        "filing_date",
        "document_date",
        "entity_dormant",
        "accounting_standards_applied",
        "accounts_status_audited_or_unaudited",
        "accounts_type",
        "legal_form_entity",
    ]

    aggs_spec: dict[str, Any] = {}
    if args.aggs:
        aggs_spec = {
            "accounting_standards": {"terms": {"field": "accounting_standards_applied", "size": 20}},
            "audit_status": {"terms": {"field": "accounts_status_audited_or_unaudited", "size": 20}},
            "accounts_type": {"terms": {"field": "accounts_type", "size": 20}},
            "entity_dormant": {"terms": {"field": "entity_dormant", "size": 5}},
            "legal_form": {"terms": {"field": "legal_form_entity", "size": 20}},
        }

    target_rows = args.max_rows if (args.out and args.limit == 0) else args.limit
    page_size = min(500, max(1, target_rows)) if target_rows > 0 else 500

    rows: list[dict[str, Any]] = []
    search_after: list[Any] | None = None
    total_hits = 0
    facets: dict[str, Any] = {}

    while True:
        batch_size = page_size if target_rows <= 0 else min(page_size, target_rows - len(rows))
        if batch_size <= 0:
            break
        body: dict[str, Any] = {
            "size": 0 if args.count_only else batch_size,
            "track_total_hits": True,
            "_source": source_fields,
            "query": {"bool": {"must": must, "filter": filters, "must_not": must_not}},
            "sort": sort_clause,
        }
        if not args.count_only and args.query and not args.no_snippets:
            body["highlight"] = {
                "fields": {"content": {"fragment_size": 220, "number_of_fragments": 2}},
                "pre_tags": ["<mark>"],
                "post_tags": ["</mark>"],
            }
        if aggs_spec and search_after is None:
            body["aggs"] = aggs_spec
        if search_after is not None:
            body["search_after"] = search_after

        resp = opensearch_request("POST", f"{OPENSEARCH_INDEX}/_search", body)
        total_hits = resp["hits"]["total"]["value"]
        if aggs_spec and not facets:
            facets = {
                name: {str(b.get("key_as_string", b["key"])): b["doc_count"] for b in agg["buckets"]}
                for name, agg in resp.get("aggregations", {}).items()
            }
        if args.count_only:
            out_payload: dict[str, Any] = {"total_hits": total_hits}
            if facets:
                out_payload["facets"] = facets
            print(json.dumps(out_payload, indent=2))
            return

        hits = resp["hits"]["hits"]
        if not hits:
            break
        for hit in hits:
            src = hit.get("_source", {})
            fid = src.get("filing_id") or hit.get("_id")
            frags = hit.get("highlight", {}).get("content", [])
            snippet = " … ".join(frags)
            if not args.keep_marks:
                snippet = _RE_MARK_TAGS.sub("", snippet)
            rows.append(
                {
                    "filing_id": fid,
                    "score": round(hit["_score"], 3) if hit.get("_score") is not None else None,
                    "company_number": src.get("company_number"),
                    "company_name": src.get("company_name"),
                    "filing_date": (src.get("filing_date") or "")[:10],
                    "document_date": (src.get("document_date") or "")[:10],
                    "entity_dormant": src.get("entity_dormant"),
                    "accounting_standards_applied": src.get("accounting_standards_applied"),
                    "accounts_status_audited_or_unaudited": src.get("accounts_status_audited_or_unaudited"),
                    "accounts_type": src.get("accounts_type"),
                    "legal_form_entity": src.get("legal_form_entity"),
                    "snippet": snippet,
                    "viewer_url": viewer_url(fid),
                }
            )
        search_after = hits[-1].get("sort")
        if len(hits) < batch_size or not search_after:
            break
        if target_rows > 0 and len(rows) >= target_rows:
            break

    meta: dict[str, Any] = {"total_hits": total_hits, "returned": len(rows)}
    if facets:
        meta["facets"] = facets

    columns = [
        "filing_id",
        "company_number",
        "company_name",
        "filing_date",
        "document_date",
        "accounting_standards_applied",
        "accounts_status_audited_or_unaudited",
        "snippet",
        "viewer_url",
    ]
    emit_rows(rows, args.format, columns, args.out, meta=meta)


def cmd_company(args: argparse.Namespace) -> None:
    co_num = args.company_number.strip().upper()
    live = query_rows(
        f"""
        SELECT
            company_number, company_name, company_status, company_category,
            accounts_category, accounts_last_made_up_date::text,
            incorporation_date::text, snapshot_date::text
        FROM ch_live_companies
        WHERE company_number = {sql_quote(co_num)}
        """
    )
    filings = query_rows(
        f"""
        SELECT
            filing_id::text AS filing_id,
            company_name,
            registry_code,
            status,
            format,
            filing_date::date::text AS filing_date,
            document_date::date::text AS document_date,
            entity_dormant,
            accounting_standards_applied,
            accounts_status_audited_or_unaudited,
            accounts_type,
            legal_form_entity,
            download_url
        FROM filings
        WHERE company_number = {sql_quote(co_num)} AND status <> 'deleted'
        ORDER BY document_date DESC NULLS LAST, filing_date DESC NULLS LAST
        """
    )
    for f in filings:
        f["viewer_url"] = viewer_url(f["filing_id"])
    payload = {
        "company_number": co_num,
        "live_company_record": live[0] if live else None,
        "filings_count": len(filings),
        "filings": filings,
    }
    print(json.dumps(payload, indent=2, default=str))


def _fetch_filing_record(filing_id: str) -> dict[str, Any]:
    fid = filing_id.strip()
    if not UUID_RE.match(fid):
        raise SystemExit(f"Invalid filing_id UUID: {fid}")
    rows = query_rows(
        f"""
        SELECT
            filing_id::text AS filing_id,
            company_number,
            company_name,
            registry_code,
            status,
            format,
            filing_date::date::text AS filing_date,
            document_date::date::text AS document_date,
            entity_dormant,
            accounting_standards_applied,
            accounts_status_audited_or_unaudited,
            accounts_type,
            legal_form_entity,
            download_url
        FROM filings
        WHERE filing_id = {sql_quote(fid)}::uuid
        """
    )
    if not rows:
        raise SystemExit(f"Filing not found: {fid}")
    return rows[0]


def _filter_facts(
    facts: list[dict[str, Any]],
    *,
    match_re: re.Pattern[str] | None = None,
    numeric_only: bool = False,
    non_numeric_only: bool = False,
    period_substr: str | None = None,
    no_dimensions: bool = False,
) -> list[dict[str, Any]]:
    out: list[dict[str, Any]] = []
    for f in facts:
        if numeric_only and f["type"] != "numeric":
            continue
        if non_numeric_only and f["type"] != "nonNumeric":
            continue
        if no_dimensions and f.get("dimensions"):
            continue
        if match_re and not (match_re.search(f["concept"]) or match_re.search(f["qname"])):
            continue
        if period_substr and period_substr not in (f.get("period") or ""):
            continue
        out.append(f)
    return out


def cmd_facts(args: argparse.Namespace) -> None:
    settings = get_app_settings()
    archive_dir = resolve_archive_dir(settings)
    filing = _fetch_filing_record(args.filing_id)
    content, filename = read_filing_bytes(filing["download_url"], archive_dir)
    facts = extract_facts(content, filename)

    match_re = re.compile(args.match, re.IGNORECASE) if args.match else None
    filtered = _filter_facts(
        facts,
        match_re=match_re,
        numeric_only=args.numeric_only,
        non_numeric_only=args.non_numeric_only,
        period_substr=args.period,
        no_dimensions=args.no_dimensions,
    )
    total_matched = len(filtered)
    if args.limit > 0:
        filtered = filtered[: args.limit]

    meta = {
        "filing_id": filing["filing_id"],
        "company_number": filing["company_number"],
        "company_name": filing["company_name"],
        "document_date": filing["document_date"],
        "filing_date": filing["filing_date"],
        "total_facts_in_doc": len(facts),
        "matched_facts": total_matched,
        "viewer_url": viewer_url(filing["filing_id"]),
    }
    columns = ["type", "concept", "value", "unit", "period", "dimensions"]
    emit_rows(filtered, args.format, columns, args.out, meta=meta)


def cmd_text(args: argparse.Namespace) -> None:
    settings = get_app_settings()
    archive_dir = resolve_archive_dir(settings)
    filing = _fetch_filing_record(args.filing_id)
    content, filename = read_filing_bytes(filing["download_url"], archive_dir)
    text = extract_plain_text(content, filename)

    if args.around:
        pattern = re.compile(args.around, re.IGNORECASE)
        lines = text.splitlines()
        matches_idx = [i for i, line in enumerate(lines) if pattern.search(line)]
        if not matches_idx:
            output = f"(no lines matching /{args.around}/i in filing {filing['filing_id']})"
        else:
            ranges: list[tuple[int, int]] = []
            ctx = max(0, args.context_lines)
            for idx in matches_idx:
                start = max(0, idx - ctx)
                end = min(len(lines), idx + ctx + 1)
                if ranges and start <= ranges[-1][1]:
                    ranges[-1] = (ranges[-1][0], max(ranges[-1][1], end))
                else:
                    ranges.append((start, end))
            blocks = [f"--- lines {s + 1}-{e} ---\n" + "\n".join(lines[s:e]) for s, e in ranges]
            output = "\n\n".join(blocks)
    else:
        output = text

    if args.max_chars > 0 and len(output) > args.max_chars:
        output = output[: args.max_chars] + f"\n\n... [truncated at {args.max_chars} chars; total {len(text)} chars]"

    if args.out:
        path = Path(args.out)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(output, encoding="utf-8")
        print(f"Wrote {len(output)} chars to {path}", file=sys.stderr)
    else:
        print(
            f"# {filing['company_name']} ({filing['company_number']}) | "
            f"doc={filing['document_date']} filed={filing['filing_date']} | {viewer_url(filing['filing_id'])}\n"
        )
        print(output)


def _load_filing_ids(source: str) -> list[str]:
    path = Path(source)
    if path.is_file():
        ids: list[str] = []
        if path.suffix.lower() == ".json":
            raw = json.loads(path.read_text(encoding="utf-8"))
            items = raw.get("rows", raw) if isinstance(raw, dict) else raw
            for item in items:
                fid = item.get("filing_id") if isinstance(item, dict) else str(item)
                if fid and UUID_RE.match(fid.strip()):
                    ids.append(fid.strip())
        else:
            with path.open("r", encoding="utf-8", newline="") as fh:
                sample = fh.read(2048)
                fh.seek(0)
                first_line = sample.splitlines()[0] if sample else ""
                if "filing_id" in first_line:
                    reader = csv.DictReader(fh)
                    for row in reader:
                        fid = (row.get("filing_id") or "").strip()
                        if UUID_RE.match(fid):
                            ids.append(fid)
                else:
                    for line in fh:
                        fid = line.strip()
                        if UUID_RE.match(fid):
                            ids.append(fid)
        return list(dict.fromkeys(ids))

    ids = [part.strip() for part in re.split(r"[\s,]+", source) if UUID_RE.match(part.strip())]
    return list(dict.fromkeys(ids))


def cmd_batch_facts(args: argparse.Namespace) -> None:
    filing_ids = _load_filing_ids(args.input)
    if not filing_ids:
        raise SystemExit(f"No valid filing_id UUIDs found in: {args.input}")
    if args.max_filings > 0:
        filing_ids = filing_ids[: args.max_filings]

    settings = get_app_settings()
    archive_dir = resolve_archive_dir(settings)

    filing_records: list[dict[str, Any]] = []
    for i in range(0, len(filing_ids), 500):
        chunk = filing_ids[i : i + 500]
        quoted = ", ".join(f"{sql_quote(fid)}::uuid" for fid in chunk)
        filing_records.extend(
            query_rows(
                f"""
                SELECT
                    filing_id::text AS filing_id,
                    company_number,
                    company_name,
                    filing_date::date::text AS filing_date,
                    document_date::date::text AS document_date,
                    entity_dormant,
                    accounting_standards_applied,
                    accounts_status_audited_or_unaudited,
                    accounts_type,
                    legal_form_entity,
                    download_url
                FROM filings
                WHERE filing_id IN ({quoted})
                """
            )
        )

    by_zip: dict[str, list[tuple[dict[str, Any], str]]] = defaultdict(list)
    skipped_remote = 0
    for rec in filing_records:
        url = rec.get("download_url") or ""
        if not url.startswith(LOCAL_ARCHIVE_SCHEME):
            skipped_remote += 1
            continue
        rel_zip, entry_name = parse_local_archive_uri(url)
        by_zip[rel_zip].append((rec, entry_name))

    match_re = re.compile(args.concepts, re.IGNORECASE) if args.concepts else None
    columns = [
        "filing_id",
        "company_number",
        "company_name",
        "document_date",
        "filing_date",
        "accounting_standards_applied",
        "accounts_status_audited_or_unaudited",
        "accounts_type",
        "type",
        "concept",
        "value",
        "unit",
        "period",
        "dimensions",
    ]

    out_path = Path(args.out) if args.out else None
    out_fh: TextIO
    if out_path:
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_fh = out_path.open("w", encoding="utf-8", newline="")
    else:
        out_fh = sys.stdout

    processed = 0
    errors = 0
    facts_written = 0
    try:
        writer = csv.DictWriter(out_fh, fieldnames=columns)
        writer.writeheader()
        for rel_zip, items in sorted(by_zip.items()):
            try:
                zip_path = resolve_archive_zip(rel_zip, archive_dir)
            except Exception as exc:
                print(f"Skipping archive {rel_zip}: {exc}", file=sys.stderr)
                errors += len(items)
                continue
            with zipfile.ZipFile(zip_path, "r") as zf:
                for rec, entry_name in items:
                    try:
                        data = zf.read(entry_name)
                        basename = os.path.basename(entry_name.replace("\\", "/")) or "filing.html"
                        facts = extract_facts(data, basename)
                        filtered = _filter_facts(
                            facts,
                            match_re=match_re,
                            numeric_only=args.numeric_only,
                            non_numeric_only=args.non_numeric_only,
                            period_substr=args.period,
                            no_dimensions=args.no_dimensions,
                        )
                        for f in filtered:
                            writer.writerow(
                                {
                                    "filing_id": rec["filing_id"],
                                    "company_number": rec["company_number"],
                                    "company_name": rec["company_name"],
                                    "document_date": rec["document_date"],
                                    "filing_date": rec["filing_date"],
                                    "accounting_standards_applied": rec["accounting_standards_applied"],
                                    "accounts_status_audited_or_unaudited": rec["accounts_status_audited_or_unaudited"],
                                    "accounts_type": rec["accounts_type"],
                                    "type": f["type"],
                                    "concept": f["concept"],
                                    "value": f["value"],
                                    "unit": f["unit"],
                                    "period": f["period"],
                                    "dimensions": format_dimensions(f["dimensions"]),
                                }
                            )
                            facts_written += 1
                        processed += 1
                    except Exception as exc:
                        errors += 1
                        print(f"Error parsing {rec['filing_id']}: {exc}", file=sys.stderr)
    finally:
        if out_path:
            out_fh.close()

    print(
        f"Processed {processed} filings ({facts_written} facts written, {skipped_remote} remote skipped, {errors} errors)"
        + (f" -> {out_path}" if out_path else ""),
        file=sys.stderr,
    )


def cmd_sql(args: argparse.Namespace) -> None:
    sql = args.query.strip()
    if args.out and args.format == "csv":
        count = export_query_csv(sql, Path(args.out))
        print(f"Exported {count} rows to {args.out}", file=sys.stderr)
        return
    rows = query_rows(sql)
    columns = list(rows[0].keys()) if rows else []
    emit_rows(rows, args.format, columns, args.out)


# ---------------------------------------------------------------------------
# CLI argument parser
# ---------------------------------------------------------------------------


def _add_common_filter_args(p: argparse.ArgumentParser) -> None:
    p.add_argument("--company", help="Company number (exact) or company name (English full-text search)")
    p.add_argument("--company-number", action="append", help="Exact company number(s), repeatable or comma-separated")
    p.add_argument("--min-filed", help="Minimum filing_date (YYYY-MM-DD)")
    p.add_argument("--max-filed", help="Maximum filing_date (YYYY-MM-DD)")
    p.add_argument("--min-doc-date", help="Minimum document_date (YYYY-MM-DD)")
    p.add_argument("--max-doc-date", help="Maximum document_date (YYYY-MM-DD)")
    p.add_argument("--dormant", choices=["true", "false", "unknown"], help="Filter by entity_dormant")
    p.add_argument("--standard", action="append", help="accounting_standards_applied value(s), 'other', or 'unknown'")
    p.add_argument("--audit", action="append", help="accounts_status_audited_or_unaudited value(s), 'other', or 'unknown'")
    p.add_argument("--accounts-type", action="append", help="accounts_type value(s), 'other', or 'unknown'")
    p.add_argument("--legal-form", action="append", help="legal_form_entity value(s), 'other', or 'unknown'")
    p.add_argument("--registry", choices=["CH", "FCA"], help="Registry code (CH or FCA)")
    p.add_argument("--include-fca", action="store_true", help="Include FCA filings even when disabled in admin settings")
    p.add_argument("--ignore-cutoff", action="store_true", help="Ignore active import_cutoff_settings date")
    p.add_argument("--all", dest="all_filings", action="store_true", help="Ignore both FCA and cutoff visibility filters")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="xbrl_cli.py",
        description="Read-only query and iXBRL extraction CLI for a self-hosted UK iXBRL Viewer.",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_stats = sub.add_parser("stats", help="Show dataset counts, active settings, and OpenSearch facet breakdown")
    p_stats.set_defaults(func=cmd_stats)

    p_search = sub.add_parser("search", help="Search/filter filings in PostgreSQL")
    _add_common_filter_args(p_search)
    p_search.add_argument("--local-only", action="store_true", help="Only return filings backed by local-archive://")
    p_search.add_argument("--sort", choices=["filing_date", "document_date"], default="filing_date")
    p_search.add_argument("--limit", type=int, default=25, help="Max rows (0 = unlimited when streaming --out CSV)")
    p_search.add_argument("--offset", type=int, default=0)
    p_search.add_argument("--count-only", action="store_true", help="Return only the matching row count")
    p_search.add_argument("--format", choices=["table", "json", "csv"], default="table")
    p_search.add_argument("--out", help="Write results to file (.csv or .json)")
    p_search.set_defaults(func=cmd_search)

    p_ft = sub.add_parser("fulltext", help="Full-text search and fast aggregations in OpenSearch")
    p_ft.add_argument("query", nargs="?", default="", help="OpenSearch simple_query_string (optional if using --aggs)")
    _add_common_filter_args(p_ft)
    p_ft.add_argument("--sort", choices=["relevance", "filing_date", "document_date"], default="relevance")
    p_ft.add_argument("--limit", type=int, default=20, help="Max hits to return (0 with --out exports up to --max-rows)")
    p_ft.add_argument("--max-rows", type=int, default=10000, help="Safety cap for bulk --out export")
    p_ft.add_argument("--count-only", action="store_true", help="Return only total_hits (and --aggs if set)")
    p_ft.add_argument("--aggs", action="store_true", help="Include taxonomy facet aggregations across all matching docs")
    p_ft.add_argument("--no-snippets", action="store_true", help="Omit text highlight snippets for faster queries")
    p_ft.add_argument("--keep-marks", action="store_true", help="Keep <mark> tags in snippets")
    p_ft.add_argument("--format", choices=["table", "json", "csv"], default="table")
    p_ft.add_argument("--out", help="Write results to file (.csv or .json)")
    p_ft.set_defaults(func=cmd_fulltext)

    p_co = sub.add_parser("company", help="Show live company profile and all indexed filings for a company number")
    p_co.add_argument("company_number", help="UK Companies House number (e.g. 09427216)")
    p_co.set_defaults(func=cmd_company)

    p_facts = sub.add_parser("facts", help="Extract structured XBRL facts from a single local-archive filing")
    p_facts.add_argument("filing_id", help="Filing UUID")
    p_facts.add_argument("--match", help="Case-insensitive regex on concept or qname")
    p_facts.add_argument("--numeric-only", action="store_true", help="Only ix:nonFraction numeric facts")
    p_facts.add_argument("--non-numeric-only", action="store_true", help="Only ix:nonNumeric text/boolean facts")
    p_facts.add_argument("--period", help="Substring filter on period (e.g. 2025 or 2025-12-31)")
    p_facts.add_argument("--no-dimensions", action="store_true", help="Exclude facts with dimensional breakdowns")
    p_facts.add_argument("--limit", type=int, default=100, help="Max facts to display (0 = unlimited)")
    p_facts.add_argument("--format", choices=["table", "json", "csv"], default="table")
    p_facts.add_argument("--out", help="Write facts to file (.csv or .json)")
    p_facts.set_defaults(func=cmd_facts)

    p_text = sub.add_parser("text", help="Extract readable plain text or keyword excerpts from a filing")
    p_text.add_argument("filing_id", help="Filing UUID")
    p_text.add_argument("--around", help="Case-insensitive regex; print matching lines with context")
    p_text.add_argument("--context-lines", type=int, default=3, help="Lines of context around --around matches")
    p_text.add_argument("--max-chars", type=int, default=15000, help="Truncate output (0 = unlimited)")
    p_text.add_argument("--out", help="Write extracted text to file")
    p_text.set_defaults(func=cmd_text)

    p_batch = sub.add_parser("batch-facts", help="Extract XBRL facts across many filings grouped by archive ZIP")
    p_batch.add_argument("input", help="Path to CSV/JSON/text file with filing_id column, or comma-separated UUIDs")
    p_batch.add_argument("--concepts", help="Case-insensitive regex on concept/qname (recommended)")
    p_batch.add_argument("--numeric-only", action="store_true", help="Only ix:nonFraction numeric facts")
    p_batch.add_argument("--non-numeric-only", action="store_true", help="Only ix:nonNumeric facts")
    p_batch.add_argument("--period", help="Substring filter on period")
    p_batch.add_argument("--no-dimensions", action="store_true", help="Exclude dimensional facts")
    p_batch.add_argument("--max-filings", type=int, default=0, help="Optional cap on number of filings processed")
    p_batch.add_argument("--out", help="Write extracted facts CSV to file (defaults to stdout)")
    p_batch.set_defaults(func=cmd_batch_facts)

    p_sql = sub.add_parser("sql", help="Run a custom read-only PostgreSQL SELECT query")
    p_sql.add_argument("query", help="SQL SELECT statement")
    p_sql.add_argument("--format", choices=["table", "json", "csv"], default="table")
    p_sql.add_argument("--out", help="Write output to file (.csv or .json)")
    p_sql.set_defaults(func=cmd_sql)

    return parser


def main(argv: Iterable[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(list(argv) if argv is not None else None)
    args.func(args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
