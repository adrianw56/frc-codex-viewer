import logging
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import boto3

from processor.base.upload_manager import UploadManager

logger = logging.getLogger(__name__)
MAX_UPLOAD_WORKERS = 8


class MainUploadManager(UploadManager):

    def __init__(self, processor_options):
        self._processor_options = processor_options
        self._s3_client = boto3.client(
            "s3",
            region_name=processor_options.s3_region_name,
        )

    def _upload_one(self, viewer_file: Path, bucket_name: str, s3_key: str) -> int:
        size = viewer_file.stat().st_size
        logger.info("Uploading viewer file: (%s) to %s: %s", viewer_file, bucket_name, s3_key)
        self._s3_client.upload_file(str(viewer_file), bucket_name, s3_key)
        return size

    def upload_files(self, filing_id: str, viewer_directory: Path) -> int:
        bucket_name = self._processor_options.s3_results_bucket_name
        tasks: list[tuple[Path, str]] = []
        for viewer_file in viewer_directory.rglob("*"):
            if not viewer_file.is_file():
                continue
            relative_path = viewer_file.relative_to(viewer_directory)
            s3_key = str(Path(filing_id) / relative_path)
            tasks.append((viewer_file, s3_key))
        if not tasks:
            return 0
        if len(tasks) == 1:
            viewer_file, s3_key = tasks[0]
            return self._upload_one(viewer_file, bucket_name, s3_key)
        worker_count = min(MAX_UPLOAD_WORKERS, len(tasks))
        with ThreadPoolExecutor(max_workers=worker_count) as executor:
            futures = [
                executor.submit(self._upload_one, viewer_file, bucket_name, s3_key)
                for viewer_file, s3_key in tasks
            ]
            return sum(future.result() for future in futures)
