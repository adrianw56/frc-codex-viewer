"""Safe reader for local-archive:// URIs pointing into mounted Companies House bulk ZIPs."""

from __future__ import annotations

import atexit
import os
import threading
import zipfile
from collections import OrderedDict
from dataclasses import dataclass
from pathlib import Path

LOCAL_ARCHIVE_SCHEME = "local-archive://"
DEFAULT_LOCAL_ARCHIVE_DIR = "/home/server/sata1/AccountsData"
MAX_CACHED_ZIPS = 4


@dataclass
class _CachedZip:
    zip_file: zipfile.ZipFile
    mtime_ns: int
    size: int
    lock: threading.Lock


_ZIP_CACHE: OrderedDict[Path, _CachedZip] = OrderedDict()
_ZIP_CACHE_LOCK = threading.Lock()


def clear_zip_cache() -> None:
    """Close and discard all cached ZipFile handles."""
    with _ZIP_CACHE_LOCK:
        entries = list(_ZIP_CACHE.values())
        _ZIP_CACHE.clear()
    for cached in entries:
        with cached.lock:
            cached.zip_file.close()


atexit.register(clear_zip_cache)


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


def _get_cached_zip(zip_path: Path) -> _CachedZip:
    stat = zip_path.stat()
    mtime_ns = stat.st_mtime_ns
    size = stat.st_size
    evicted: list[_CachedZip] = []

    with _ZIP_CACHE_LOCK:
        cached = _ZIP_CACHE.get(zip_path)
        if cached is not None and cached.mtime_ns == mtime_ns and cached.size == size:
            _ZIP_CACHE.move_to_end(zip_path)
            return cached
        if cached is not None:
            evicted.append(_ZIP_CACHE.pop(zip_path))

    opened = zipfile.ZipFile(zip_path, "r")
    fresh = _CachedZip(zip_file=opened, mtime_ns=mtime_ns, size=size, lock=threading.Lock())

    with _ZIP_CACHE_LOCK:
        existing = _ZIP_CACHE.get(zip_path)
        if existing is not None and existing.mtime_ns == mtime_ns and existing.size == size:
            _ZIP_CACHE.move_to_end(zip_path)
            evicted.append(fresh)
            result = existing
        else:
            if existing is not None:
                evicted.append(_ZIP_CACHE.pop(zip_path))
            _ZIP_CACHE[zip_path] = fresh
            while len(_ZIP_CACHE) > MAX_CACHED_ZIPS:
                _, oldest = _ZIP_CACHE.popitem(last=False)
                evicted.append(oldest)
            result = fresh

    for old in evicted:
        with old.lock:
            old.zip_file.close()
    return result


def read_local_archive_entry(url: str, base_dir: str | None = None) -> tuple[bytes, str]:
    rel_zip, entry_name = parse_local_archive_url(url)
    zip_path = resolve_local_archive_zip(rel_zip, base_dir=base_dir)
    cached = _get_cached_zip(zip_path)
    with cached.lock:
        data = cached.zip_file.read(entry_name)
    basename = os.path.basename(entry_name.replace("\\", "/")) or "filing.html"
    return data, basename
