"""Safe reader for local-archive:// URIs pointing into mounted Companies House bulk ZIPs."""

from __future__ import annotations

import os
import zipfile
from pathlib import Path

LOCAL_ARCHIVE_SCHEME = "local-archive://"
DEFAULT_LOCAL_ARCHIVE_DIR = "/home/server/sata1/AccountsData"


def is_local_archive_url(url: str | None) -> bool:
    return bool(url and url.startswith(LOCAL_ARCHIVE_SCHEME))


def parse_local_archive_url(url: str) -> tuple[str, str]:
    if not is_local_archive_url(url):
        raise ValueError(f"Not a local-archive URI: {url}")
    remainder = url[len(LOCAL_ARCHIVE_SCHEME):]
    if "#" not in remainder:
        raise ValueError(f"Missing '#' entry separator in local-archive URI: {url}")
    rel_zip, entry_name = remainder.split("#", 1)
    if not rel_zip or not entry_name:
        raise ValueError(f"Invalid local-archive URI: {url}")
    return rel_zip, entry_name


def resolve_local_archive_zip(rel_zip: str, base_dir: str | None = None) -> Path:
    root_str = base_dir or os.environ.get("LOCAL_ARCHIVE_DIRECTORY") or DEFAULT_LOCAL_ARCHIVE_DIR
    root = Path(root_str).resolve()
    resolved = (root / rel_zip).resolve()
    try:
        resolved.relative_to(root)
    except ValueError as exc:
        raise ValueError(f"Local archive path escapes root directory: {rel_zip}") from exc
    if not resolved.is_file():
        raise FileNotFoundError(f"Local archive ZIP not found: {resolved}")
    return resolved


def read_local_archive_entry(url: str, base_dir: str | None = None) -> tuple[bytes, str]:
    rel_zip, entry_name = parse_local_archive_url(url)
    zip_path = resolve_local_archive_zip(rel_zip, base_dir=base_dir)
    with zipfile.ZipFile(zip_path, "r") as zf:
        data = zf.read(entry_name)
    basename = os.path.basename(entry_name.replace("\\", "/")) or "filing.html"
    return data, basename
