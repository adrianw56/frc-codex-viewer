import io
import unittest
import zipfile

from processor.main.metadata_extractor import extract_metadata_from_bytes


SAMPLE_XHTML = b"""<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml"
      xmlns:ix="http://www.xbrl.org/2013/inlineXBRL"
      xmlns:xbrli="http://www.xbrl.org/2003/instance"
      xmlns:xbrldi="http://xbrl.org/2006/xbrldi"
      xmlns:uk-bus="http://xbrl.frc.org.uk/cd/2023-01-01/business">
  <body>
    <ix:header>
      <ix:resources>
        <xbrli:context id="c1">
          <xbrli:entity>
            <xbrli:identifier scheme="http://www.companieshouse.gov.uk/">12345678</xbrli:identifier>
            <xbrli:segment>
              <xbrldi:explicitMember dimension="uk-bus:AccountingStandardsDimension">uk-bus:FRS102</xbrldi:explicitMember>
              <xbrldi:explicitMember dimension="uk-bus:AccountsStatusDimension">uk-bus:Audited</xbrldi:explicitMember>
              <xbrldi:explicitMember dimension="uk-bus:AccountsTypeDimension">uk-bus:FullAccounts</xbrldi:explicitMember>
              <xbrldi:explicitMember dimension="uk-bus:LegalFormEntityDimension">uk-bus:PrivateLimitedCompanyLtd</xbrldi:explicitMember>
            </xbrli:segment>
          </xbrli:entity>
        </xbrli:context>
      </ix:resources>
    </ix:header>
    <ix:nonNumeric contextRef="c1" name="uk-bus:EntityDormantTruefalse">false</ix:nonNumeric>
  </body>
</html>
"""


class TestMetadataExtractor(unittest.TestCase):
    def test_extract_from_xhtml_bytes(self):
        result = extract_metadata_from_bytes(SAMPLE_XHTML, "sample.xhtml")
        self.assertEqual(result["entity_dormant"], False)
        self.assertEqual(result["accounting_standards_applied"], "FRS102")
        self.assertEqual(result["accounts_status_audited_or_unaudited"], "Audited")
        self.assertEqual(result["accounts_type"], "FullAccounts")
        self.assertEqual(result["legal_form_entity"], "PrivateLimitedCompanyLtd")

    def test_extract_from_zip_package(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as zf:
            zf.writestr("report/accounts.xhtml", SAMPLE_XHTML)
        result = extract_metadata_from_bytes(buf.getvalue(), "report.zip")
        self.assertEqual(result["entity_dormant"], False)
        self.assertEqual(result["accounting_standards_applied"], "FRS102")
        self.assertEqual(result["legal_form_entity"], "PrivateLimitedCompanyLtd")

    def test_ignores_html_in_inline_legal_form(self):
        html = b"""<html><body>
        <ix:nonNumeric name="uk-bus:LegalFormEntity"><div>some long html snippet</div></ix:nonNumeric>
        </body></html>"""
        result = extract_metadata_from_bytes(html, "bad.html")
        self.assertIsNone(result["legal_form_entity"])

    def test_missing_fields_return_none(self):
        result = extract_metadata_from_bytes(b"<html><body>Empty</body></html>", "empty.xhtml")
        self.assertTrue(all(v is None for v in result.values()))


if __name__ == "__main__":
    unittest.main()
