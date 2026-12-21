"""Lightweight plain-text extractor for iXBRL filings.

Extracts human-readable text directly from XHTML/HTML (or ZIP report packages)
without invoking Arelle, loading taxonomy packages, or making network requests.
"""

from __future__ import annotations

import html
import io
import re
import zipfile

# Cap extracted text at ~2 MB so synchronous Lambda responses remain well below
# AWS Lambda's 6 MB payload limit while preserving full annual report text.
DEFAULT_MAX_CHARS = 2_000_000

# Remove comments, scripts, styles, document head, and namespaced XBRL metadata blocks
# (e.g. <ix:header>, <ix:hidden>, <ix:resources>, <ix:references>, <xbrli:context>).
_RE_REMOVED_BLOCKS = re.compile(
    r"<!--.*?-->"
    r"|<script\b[^>]*>.*?</script>"
    r"|<style\b[^>]*>.*?</style>"
    r"|<head\b[^>]*>.*?</head>"
    r"|<[a-zA-Z0-9_-]+:(?:header|hidden|resources|references|context|unit)\b[^>]*>"
    r".*?</[a-zA-Z0-9_-]+:(?:header|hidden|resources|references|context|unit)>",
    re.IGNORECASE | re.DOTALL,
)

# Block and table tags where a space/newline boundary prevents adjacent words
# or table cells from fusing together.
_RE_BLOCK_TAGS = re.compile(
    r"</?(?:p|div|tr|td|th|li|ul|ol|h[1-6]|br|hr|table|thead|tbody|tfoot|"
    r"section|article|header|footer|aside|nav|main|blockquote|pre|dt|dd|caption)\b[^>]*>",
    re.IGNORECASE,
)

_RE_ANY_TAG = re.compile(r"<[^>]+>")
_RE_HORIZONTAL_WS = re.compile(r"[ \t\r\f\v\u00a0\u200b]+")
_RE_MULTI_NEWLINE = re.compile(r"\n{3,}")


def _decode_bytes(data: bytes) -> str:
    if data.startswith((b"\xff\xfe", b"\xfe\xff")):
        return data.decode("utf-16", errors="replace")
    if data.startswith(b"\xef\xbb\xbf"):
        return data.decode("utf-8-sig", errors="replace")
    return data.decode("utf-8", errors="replace")


def _extract_from_xhtml_bytes(data: bytes) -> str:
    raw = _decode_bytes(data)
    cleaned = _RE_REMOVED_BLOCKS.sub(" ", raw)
    cleaned = _RE_BLOCK_TAGS.sub("\n", cleaned)
    cleaned = _RE_ANY_TAG.sub("", cleaned)
    cleaned = html.unescape(cleaned)
    cleaned = cleaned.replace("\r\n", "\n").replace("\r", "\n")
    lines = [_RE_HORIZONTAL_WS.sub(" ", line).strip() for line in cleaned.split("\n")]
    joined = "\n".join(line for line in lines if line)
    return _RE_MULTI_NEWLINE.sub("\n\n", joined).strip()


def extract_plain_text_from_bytes(
    content: bytes,
    filename: str = "",
    max_chars: int = DEFAULT_MAX_CHARS,
) -> str:
    """Extract normalized plain text from an iXBRL file or ZIP report package."""
    if not content:
        return ""
    is_zip = filename.lower().endswith(".zip") or content[:4] == b"PK\x03\x04"
    parts: list[str] = []
    if is_zip:
        try:
            with zipfile.ZipFile(io.BytesIO(content)) as zf:
                html_names = sorted(
                    name
                    for name in zf.namelist()
                    if name.lower().endswith((".xhtml", ".html", ".htm"))
                    and not name.endswith("/")
                )
                total_len = 0
                for name in html_names:
                    text = _extract_from_xhtml_bytes(zf.read(name))
                    if text:
                        parts.append(text)
                        total_len += len(text) + 2
                        if max_chars > 0 and total_len >= max_chars:
                            break
        except zipfile.BadZipFile:
            return ""
    else:
        text = _extract_from_xhtml_bytes(content)
        if text:
            parts.append(text)

    combined = "\n\n".join(parts).strip()
    if max_chars > 0 and len(combined) > max_chars:
        return combined[:max_chars].rstrip()
    return combined
