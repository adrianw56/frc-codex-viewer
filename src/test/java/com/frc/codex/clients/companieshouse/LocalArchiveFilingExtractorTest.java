package com.frc.codex.clients.companieshouse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;

class LocalArchiveFilingExtractorTest {

	private static final String SAMPLE_IXBRL = """
			<?xml version="1.0" encoding="UTF-8"?>
			<html xmlns:ix="http://www.xbrl.org/2013/inlineXBRL" xmlns:xbrldi="http://xbrl.org/2006/xbrldi">
			<head><title>Hidden Title</title><style>.a { color: red; }</style></head>
			<body>
			  <ix:header>
			    <ix:hidden>
			      <ix:nonNumeric name="core:EntityDormantTruefalse" format="ixt:fixed-false">false</ix:nonNumeric>
			    </ix:hidden>
			    <ix:resources>
			      <xbrli:context id="c1">
			        <xbrldi:explicitMember dimension="uk-bus:AccountingStandardsDimension">uk-bus:FRS102</xbrldi:explicitMember>
			        <xbrldi:explicitMember dimension="uk-bus:AccountsStatusDimension">uk-bus:Audited</xbrldi:explicitMember>
			        <xbrldi:explicitMember dimension="uk-bus:AccountsTypeDimension">uk-bus:FullAccounts</xbrldi:explicitMember>
			        <xbrldi:explicitMember dimension="uk-bus:LegalFormEntityDimension">uk-bus:PrivateLimitedCompanyLtd</xbrldi:explicitMember>
			      </xbrli:context>
			    </ix:resources>
			  </ix:header>
			  <h1><ix:nonNumeric name="uk-bus:EntityCurrentLegalOrRegisteredName"><span>ACME &amp; SONS</span> LIMITED</ix:nonNumeric></h1>
			  <p>Turnover for the year was &pound;1,250,000.</p>
			  <script>var ignored = true;</script>
			</body>
			</html>
			""";

	@Test
	void extractsCompanyNameMetadataAndPlainTextFromHtml() {
		LocalArchiveFilingExtractor.ExtractedFilingData data = LocalArchiveFilingExtractor.extract(
				SAMPLE_IXBRL.getBytes(StandardCharsets.UTF_8),
				"Prod224_2512_00001452_20250331.html",
				true
		);

		assertEquals("ACME & SONS LIMITED", data.companyName());
		assertEquals(Boolean.FALSE, data.entityDormant());
		assertEquals("FRS102", data.accountingStandardsApplied());
		assertEquals("Audited", data.accountsStatusAuditedOrUnaudited());
		assertEquals("FullAccounts", data.accountsType());
		assertEquals("PrivateLimitedCompanyLtd", data.legalFormEntity());
		assertNotNull(data.plainText());
		assertTrue(data.plainText().contains("ACME & SONS LIMITED"));
		assertTrue(data.plainText().contains("Turnover for the year was \u00A31,250,000."));
		assertFalse(data.plainText().contains("Hidden Title"));
		assertFalse(data.plainText().contains("ignored"));
	}

	@Test
	void omitsPlainTextWhenIncludeFullTextIsFalse() {
		LocalArchiveFilingExtractor.ExtractedFilingData data = LocalArchiveFilingExtractor.extract(
				SAMPLE_IXBRL.getBytes(StandardCharsets.UTF_8),
				"sample.html",
				false
		);

		assertEquals("ACME & SONS LIMITED", data.companyName());
		assertEquals("FRS102", data.accountingStandardsApplied());
		assertNull(data.plainText());
	}

	@Test
	void extractsFromNestedZipReportPackage() throws Exception {
		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		try (ZipOutputStream zos = new ZipOutputStream(baos)) {
			zos.putNextEntry(new ZipEntry("reports/annual_report.xhtml"));
			zos.write(SAMPLE_IXBRL.getBytes(StandardCharsets.UTF_8));
			zos.closeEntry();
		}

		LocalArchiveFilingExtractor.ExtractedFilingData data = LocalArchiveFilingExtractor.extract(
				baos.toByteArray(),
				"Prod224_2512_00001452_20250331.zip",
				true
		);

		assertEquals("ACME & SONS LIMITED", data.companyName());
		assertEquals("FRS102", data.accountingStandardsApplied());
		assertTrue(data.plainText().contains("Turnover for the year"));
	}
}
