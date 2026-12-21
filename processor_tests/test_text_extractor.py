import io
import unittest
import zipfile

from processor.main.text_extractor import extract_plain_text_from_bytes

SAMPLE_IXBRL = b"""<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml"
      xmlns:ix="http://www.xbrl.org/2013/inlineXBRL"
      xmlns:xbrli="http://www.xbrl.org/2003/instance">
  <head>
    <title>Hidden Head Title</title>
    <style>body { color: red; }</style>
    <script>var secret = "ignore_me";</script>
  </head>
  <body>
    <ix:header>
      <ix:hidden>
        <ix:nonNumeric name="uk-bus:HiddenFact">SHOULD_NOT_APPEAR</ix:nonNumeric>
      </ix:hidden>
      <ix:resources>
        <xbrli:context id="c1">
          <xbrli:entity>
            <xbrli:identifier scheme="http://www.companieshouse.gov.uk/">12345678</xbrli:identifier>
          </xbrli:entity>
        </xbrli:context>
      </ix:resources>
    </ix:header>
    <!-- HTML comment should be removed -->
    <header><h1>ACME Widgets &amp; Co Ltd</h1></header>
    <p>The directors consider the company to be a <b>go</b>ing concern.</p>
    <table>
      <tr><td>Turnover</td><td>&pound;1,250,000</td></tr>
      <tr><td>Profit before tax</td><td>&#163;250,000</td></tr>
    </table>
  </body>
</html>
"""


class TestTextExtractor(unittest.TestCase):
    def test_extract_strips_ix_header_scripts_styles_and_preserves_text(self):
        text = extract_plain_text_from_bytes(SAMPLE_IXBRL, "sample.xhtml")
        self.assertIn("ACME Widgets & Co Ltd", text)
        self.assertIn("The directors consider the company to be a going concern.", text)
        self.assertIn("Turnover\n£1,250,000", text)
        self.assertIn("Profit before tax\n£250,000", text)
        self.assertNotIn("SHOULD_NOT_APPEAR", text)
        self.assertNotIn("ignore_me", text)
        self.assertNotIn("color: red", text)
        self.assertNotIn("HTML comment", text)
        self.assertNotIn("Hidden Head Title", text)

    def test_extract_from_zip_package(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as zf:
            zf.writestr("report/02_notes.xhtml", b"<html><body><p>Note 2: Climate risk</p></body></html>")
            zf.writestr("report/01_accounts.xhtml", b"<html><body><p>Primary statements</p></body></html>")
            zf.writestr("META-INF/reportPackage.json", b'{"ignored": true}')
        text = extract_plain_text_from_bytes(buf.getvalue(), "report.zip")
        self.assertIn("Primary statements", text)
        self.assertIn("Note 2: Climate risk", text)
        self.assertLess(text.index("Primary statements"), text.index("Note 2: Climate risk"))
        self.assertNotIn("ignored", text)

    def test_truncates_at_max_chars(self):
        html_doc = b"<html><body><p>" + (b"word " * 100) + b"</p></body></html>"
        text = extract_plain_text_from_bytes(html_doc, "long.html", max_chars=50)
        self.assertLessEqual(len(text), 50)
        self.assertTrue(text.startswith("word word"))

    def test_handles_empty_and_bad_zip(self):
        self.assertEqual(extract_plain_text_from_bytes(b"", "empty.html"), "")
        self.assertEqual(extract_plain_text_from_bytes(b"not a zip", "broken.zip"), "")


if __name__ == "__main__":
    unittest.main()
