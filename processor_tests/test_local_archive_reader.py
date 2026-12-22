import tempfile
import unittest
import zipfile
from pathlib import Path

from processor.main.local_archive_reader import (
    clear_zip_cache,
    is_local_archive_url,
    parse_local_archive_url,
    read_local_archive_entry,
    resolve_local_archive_zip,
)


class TestLocalArchiveReader(unittest.TestCase):
    def tearDown(self) -> None:
        clear_zip_cache()

    def test_is_local_archive_url(self):
        self.assertTrue(is_local_archive_url("local-archive://foo.zip#bar.html"))
        self.assertFalse(is_local_archive_url("https://example.com/foo.html"))
        self.assertFalse(is_local_archive_url(None))

    def test_reads_entry_from_zip(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            zip_path = root / "Accounts_Monthly_Data-December2025.zip"
            with zipfile.ZipFile(zip_path, "w") as zf:
                zf.writestr("Prod224_2512_00001452_20250331.html", b"<html>ok</html>")

            uri = "local-archive://Accounts_Monthly_Data-December2025.zip#Prod224_2512_00001452_20250331.html"
            rel_zip, entry = parse_local_archive_url(uri)
            self.assertEqual(rel_zip, "Accounts_Monthly_Data-December2025.zip")
            self.assertEqual(entry, "Prod224_2512_00001452_20250331.html")

            data, filename = read_local_archive_entry(uri, base_dir=tmp)
            self.assertEqual(data, b"<html>ok</html>")
            self.assertEqual(filename, "Prod224_2512_00001452_20250331.html")

            # Repeated read hits the cached ZipFile handle
            data2, filename2 = read_local_archive_entry(uri, base_dir=tmp)
            self.assertEqual(data2, b"<html>ok</html>")
            self.assertEqual(filename2, "Prod224_2512_00001452_20250331.html")

    def test_rejects_path_traversal(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(ValueError):
                resolve_local_archive_zip("../../etc/passwd", base_dir=tmp)


if __name__ == "__main__":
    unittest.main()
