"""Lightweight metadata-only extractor for iXBRL filings.

Extracts search/filter taxonomy fields directly from XHTML/HTML (or ZIP report
packages) without invoking Arelle, loading taxonomy packages, or making any
network requests.
"""

from __future__ import annotations

import io
import re
import zipfile
from typing import Any
from xml.etree import ElementTree as ET

DIMENSION_TO_FIELD = {
    "AccountingStandardsDimension": "accounting_standards_applied",
    "AccountsStatusDimension": "accounts_status_audited_or_unaudited",
    "AccountsTypeDimension": "accounts_type",
    "LegalFormEntityDimension": "legal_form_entity",
}

CONCEPT_TO_FIELD = {
    "AccountingStandardsApplied": "accounting_standards_applied",
    "AccountsStatusAuditedOrUnaudited": "accounts_status_audited_or_unaudited",
    "AccountsType": "accounts_type",
    "LegalFormEntity": "legal_form_entity",
}

DORMANT_CONCEPT = "EntityDormantTruefalse"

_TRUE_FORMATS = {"fixed-true", "fixedtrue", "booleantrue"}
_FALSE_FORMATS = {"fixed-false", "fixedfalse", "booleanfalse"}

_RE_EXPLICIT_MEMBER = re.compile(
    r"<(?:\w+:)?explicitMember\b[^>]*\bdimension\s*=\s*['\"]([^'\"]+)['\"][^>]*>\s*([^<\s]+)\s*</(?:\w+:)?explicitMember>",
    re.IGNORECASE,
)
_RE_NON_NUMERIC = re.compile(
    r"<(?:\w+:)?nonNumeric\b([^>]*)>(.*?)</(?:\w+:)?nonNumeric>",
    re.IGNORECASE | re.DOTALL,
)
_RE_ATTR_NAME = re.compile(r"\bname\s*=\s*['\"]([^'\"]+)['\"]", re.IGNORECASE)
_RE_ATTR_FORMAT = re.compile(r"\bformat\s*=\s*['\"]([^'\"]+)['\"]", re.IGNORECASE)
_RE_TAG = re.compile(r"<[^>]+>")


def _local_name(qname: str | None) -> str:
    if not qname:
        return ""
    if "}" in qname:
        return qname.rsplit("}", 1)[-1].strip()
    if ":" in qname:
        return qname.rsplit(":", 1)[-1].strip()
    return qname.strip()


def _parse_bool_from_format(fmt: str | None) -> bool | None:
    if not fmt:
        return None
    local = _local_name(fmt).lower()
    if local in _TRUE_FORMATS:
        return True
    if local in _FALSE_FORMATS:
        return False
    return None


def _parse_bool(raw: str | None) -> bool | None:
    if raw is None:
        return None
    text = raw.strip().lower()
    if text in ("true", "1", "yes"):
        return True
    if text in ("false", "0", "no"):
        return False
    return None


def _clean_text(raw: str | None) -> str | None:
    if raw is None:
        return None
    text = raw.strip()
    if not text or "<" in text or ">" in text or len(text) > 100:
        return None
    return text


def _empty_result() -> dict[str, Any]:
    return {
        "entity_dormant": None,
        "accounting_standards_applied": None,
        "accounts_status_audited_or_unaudited": None,
        "accounts_type": None,
        "legal_form_entity": None,
    }


def _extract_from_xhtml_regex(text: str, result: dict[str, Any]) -> None:
    """Fast regex fallback that handles mildly malformed HTML/XHTML."""
    for match in _RE_EXPLICIT_MEMBER.finditer(text):
        dim_local = _local_name(match.group(1))
        field = DIMENSION_TO_FIELD.get(dim_local)
        if field and result[field] is None:
            member_local = _clean_text(_local_name(match.group(2)))
            if member_local:
                result[field] = member_local

    for match in _RE_NON_NUMERIC.finditer(text):
        attrs = match.group(1)
        name_match = _RE_ATTR_NAME.search(attrs)
        if not name_match:
            continue
        concept = _local_name(name_match.group(1))
        inner_raw = match.group(2).strip()
        if concept == DORMANT_CONCEPT and result["entity_dormant"] is None:
            format_match = _RE_ATTR_FORMAT.search(attrs)
            parsed = _parse_bool_from_format(format_match.group(1) if format_match else None)
            if parsed is None:
                parsed = _parse_bool(_RE_TAG.sub("", inner_raw).strip())
            if parsed is not None:
                result["entity_dormant"] = parsed
        elif concept in CONCEPT_TO_FIELD:
            field = CONCEPT_TO_FIELD[concept]
            if result[field] is None:
                cleaned = _clean_text(inner_raw)
                if cleaned:
                    result[field] = cleaned


def _extract_from_xhtml_bytes(data: bytes, result: dict[str, Any]) -> None:
    """Extract metadata from a single XHTML/HTML document."""
    inline_candidates: dict[str, str] = {}
    parsed_xml = False
    non_numeric_depth = 0
    try:
        for event, elem in ET.iterparse(io.BytesIO(data), events=("start", "end")):
            tag = _local_name(elem.tag)
            if event == "start":
                if tag == "nonNumeric":
                    non_numeric_depth += 1
                continue
            if tag == "explicitMember":
                dim_local = _local_name(elem.attrib.get("dimension"))
                field = DIMENSION_TO_FIELD.get(dim_local)
                if field and result[field] is None:
                    member_local = _clean_text(_local_name(elem.text))
                    if member_local:
                        result[field] = member_local
            elif tag == "nonNumeric":
                non_numeric_depth = max(0, non_numeric_depth - 1)
                concept = _local_name(elem.attrib.get("name"))
                if concept == DORMANT_CONCEPT and result["entity_dormant"] is None:
                    parsed = _parse_bool_from_format(elem.attrib.get("format"))
                    if parsed is None:
                        parsed = _parse_bool("".join(elem.itertext()))
                    if parsed is not None:
                        result["entity_dormant"] = parsed
                elif concept in CONCEPT_TO_FIELD:
                    field = CONCEPT_TO_FIELD[concept]
                    if field not in inline_candidates and len(elem) == 0:
                        cleaned = _clean_text(elem.text)
                        if cleaned:
                            inline_candidates[field] = cleaned
            if non_numeric_depth == 0:
                elem.clear()
        parsed_xml = True
    except ET.ParseError:
        parsed_xml = False

    for field, value in inline_candidates.items():
        if result[field] is None:
            result[field] = value

    if not parsed_xml or all(v is None for v in result.values()):
        text = data.decode("utf-8", errors="ignore")
        _extract_from_xhtml_regex(text, result)


def extract_metadata_from_bytes(content: bytes, filename: str = "") -> dict[str, Any]:
    """Extract the 5 searchable taxonomy fields from an iXBRL file or ZIP package."""
    result = _empty_result()
    is_zip = filename.lower().endswith(".zip") or content[:4] == b"PK\x03\x04"
    if is_zip:
        try:
            with zipfile.ZipFile(io.BytesIO(content)) as zf:
                for name in zf.namelist():
                    if name.lower().endswith((".xhtml", ".html", ".htm")):
                        _extract_from_xhtml_bytes(zf.read(name), result)
                        if all(v is not None for v in result.values()):
                            break
        except zipfile.BadZipFile:
            pass
    else:
        _extract_from_xhtml_bytes(content, result)
    return result
