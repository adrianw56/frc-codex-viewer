import json
import logging
import os
import re
import shutil
import time
from pathlib import Path

import requests

from processor.main.local_archive_reader import is_local_archive_url, read_local_archive_entry
from processor.main.main_download_manager import MainDownloadManager
from processor.main.main_upload_manager import MainUploadManager
from processor.main.main_worker_factory import MainWorkerFactory
from processor.main.metadata_extractor import extract_metadata_from_bytes
from processor.main.text_extractor import extract_plain_text_from_bytes
from processor.processor import Processor
from processor.processor_options import ProcessorOptions

logger = logging.getLogger(__name__)
_HTTP_SESSION = requests.Session()
_PROCESSOR_OPTIONS: ProcessorOptions | None = None
_PROCESSOR: Processor | None = None


def _get_processor() -> tuple[ProcessorOptions, Processor]:
    global _PROCESSOR_OPTIONS, _PROCESSOR
    if _PROCESSOR_OPTIONS is None or _PROCESSOR is None:
        options = ProcessorOptions()
        _seed_http_cache(options.http_cache_directory)
        _PROCESSOR_OPTIONS = options
        _PROCESSOR = Processor(
            download_manager=MainDownloadManager(options),
            upload_manager=MainUploadManager(options),
            worker_factory=MainWorkerFactory(options),
        )
    return _PROCESSOR_OPTIONS, _PROCESSOR


def _extract_filename(filing_url: str, response: requests.Response) -> str:
    content_disposition = response.headers.get("Content-Disposition", "")
    match = re.search(r'filename="?([^";]+)"?', content_disposition)
    if match:
        return match.group(1).strip()
    return os.path.basename(filing_url.split("?", 1)[0]) or ""


def _seed_http_cache(cache_dir: Path) -> None:
    seed_dir = Path(os.getenv("LAMBDA_TASK_ROOT", ".")) / "_http_cache_seed"
    if not seed_dir.is_dir():
        return
    if cache_dir.is_dir() and any(cache_dir.iterdir()):
        return
    cache_dir.mkdir(parents=True, exist_ok=True)
    shutil.copytree(seed_dir, cache_dir, dirs_exist_ok=True)


def _run_metadata_only(event):
    start_time = time.perf_counter()
    filing_id = event["filing_id"]
    filing_url = event["filing_url"]
    include_full_text = bool(event.get("include_full_text"))
    full_text_only = bool(event.get("full_text_only"))
    result = {
        "FilingId": filing_id,
        "MetadataOnly": not full_text_only,
        "FullTextOnly": full_text_only,
        "Success": False,
        "Error": "",
        "Logs": "",
        "DownloadTime": 0.0,
        "WorkerTime": 0.0,
        "TotalProcessingTime": 0.0,
    }
    try:
        dl_start = time.perf_counter()
        if is_local_archive_url(filing_url):
            raw_bytes, filename = read_local_archive_entry(filing_url)
        else:
            response = _HTTP_SESSION.get(filing_url, timeout=60)
            response.raise_for_status()
            raw_bytes = response.content
            filename = _extract_filename(filing_url, response)
        download_time = time.perf_counter() - dl_start

        work_start = time.perf_counter()
        metadata = None if full_text_only else extract_metadata_from_bytes(raw_bytes, filename)
        full_text = (
            extract_plain_text_from_bytes(raw_bytes, filename)
            if (include_full_text or full_text_only)
            else None
        )
        worker_time = time.perf_counter() - work_start

        result["Success"] = True
        result["DownloadTime"] = download_time
        result["WorkerTime"] = worker_time
        if metadata is not None:
            if metadata["entity_dormant"] is not None:
                result["EntityDormantTruefalse"] = metadata["entity_dormant"]
            if metadata["accounting_standards_applied"] is not None:
                result["AccountingStandardsApplied"] = metadata["accounting_standards_applied"]
            if metadata["accounts_status_audited_or_unaudited"] is not None:
                result["AccountsStatusAuditedOrUnaudited"] = metadata["accounts_status_audited_or_unaudited"]
            if metadata["accounts_type"] is not None:
                result["AccountsType"] = metadata["accounts_type"]
            if metadata["legal_form_entity"] is not None:
                result["LegalFormEntity"] = metadata["legal_form_entity"]
        if full_text is not None:
            result["FullText"] = full_text
    except Exception as exc:
        logger.exception("Lightweight extraction failed for filing %s", filing_id)
        result["Error"] = str(exc)
    result["TotalProcessingTime"] = time.perf_counter() - start_time
    return result


def lambda_handler(event, context):
    body = json.loads(event["body"]) if "body" in event and isinstance(event["body"], str) else event
    if body.get("metadata_only") or body.get("full_text_only"):
        return _run_metadata_only(body)

    processor_options, processor = _get_processor()
    worker_result = processor.run_from_lambda(event, context)
    result = {
        "ArelleVersion": processor_options.arelle_version,
        "ArelleViewerVersion": processor_options.ixbrl_viewer_version,
        "ServiceVersion": processor_options.service_version,
        "CompanyName": worker_result.company_name,
        "CompanyNumber": worker_result.company_number,
        "Error": worker_result.error,
        "FilingId": worker_result.filing_id,
        "Logs": worker_result.logs,
        "MetadataOnly": False,
        "Success": worker_result.success,
        "Filename": worker_result.filename,
        "ViewerEntrypoint": worker_result.viewer_entrypoint,
        "OimDirectory": worker_result.oim_directory,
        # Analytics
        "DownloadTime": worker_result.download_time,
        "TotalProcessingTime": worker_result.total_processing_time,
        "TotalUploadedBytes": worker_result.total_uploaded_bytes,
        "UploadTime": worker_result.upload_time,
        "WorkerTime": worker_result.worker_time,
    }
    if worker_result.document_date is not None:
        result["DocumentDate"] = worker_result.document_date.strftime("%Y-%m-%d")
    if worker_result.entity_dormant is not None:
        result["EntityDormantTruefalse"] = worker_result.entity_dormant
    if worker_result.accounting_standards_applied is not None:
        result["AccountingStandardsApplied"] = worker_result.accounting_standards_applied
    if worker_result.accounts_status_audited_or_unaudited is not None:
        result["AccountsStatusAuditedOrUnaudited"] = worker_result.accounts_status_audited_or_unaudited
    if worker_result.accounts_type is not None:
        result["AccountsType"] = worker_result.accounts_type
    if worker_result.legal_form_entity is not None:
        result["LegalFormEntity"] = worker_result.legal_form_entity
    return result
