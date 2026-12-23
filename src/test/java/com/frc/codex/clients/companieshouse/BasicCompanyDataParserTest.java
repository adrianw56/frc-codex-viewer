package com.frc.codex.clients.companieshouse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.nio.file.Files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.frc.codex.model.LiveCompany;

class BasicCompanyDataParserTest {

	@Test
	void extractSnapshotDateParsesPartAndSingleFilenames() {
		LocalDate fallback = LocalDate.of(2020, 1, 1);
		assertEquals(
				LocalDate.of(2026, 12, 23),
				BasicCompanyDataParser.extractSnapshotDate("BasicCompanyData-2026-12-23-part1_7.zip", fallback)
		);
		assertEquals(
				LocalDate.of(2026, 12, 23),
				BasicCompanyDataParser.extractSnapshotDate("BasicCompanyDataAsOneFile-2026-12-23.zip", fallback)
		);
		assertEquals(
				fallback,
				BasicCompanyDataParser.extractSnapshotDate("unexpected.zip", fallback)
		);
	}

	@Test
	void parseZipStreamsRowsWithTrimmedHeadersAndBatches(@TempDir Path tempDir) throws Exception {
		String csv = String.join("\n",
				"CompanyName, CompanyNumber,CompanyCategory,CompanyStatus,IncorporationDate,Accounts.LastMadeUpDate,Accounts.AccountCategory",
				"\"THE REFRAME PROJECT LTD\",\"15147282\",\"Private Limited Company\",\"Active\",\"19/09/2023\",\"30/09/2025\",\"MICRO ENTITY\"",
				"\"NO ACCOUNTS CO LTD\",\"16804185\",\"Private Limited Company\",\"Active\",\"23/10/2025\",\"\",\"NO ACCOUNTS FILED\"",
				"\"SCOTTISH CO LTD\",\"sc123456\",\"Private Limited Company\",\"Active\",\"01/09/2021\",\"31/12/2024\",\"FULL\""
		);
		Path zipPath = tempDir.resolve("BasicCompanyData-2026-12-23-part1_7.zip");
		try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
			zos.putNextEntry(new ZipEntry("BasicCompanyData-2026-12-23-part1_7.csv"));
			zos.write(csv.getBytes(StandardCharsets.UTF_8));
			zos.closeEntry();
		}

		LocalDate snapshotDate = LocalDate.of(2026, 12, 23);
		List<Integer> batchSizes = new ArrayList<>();
		List<LiveCompany> all = new ArrayList<>();
		long count = BasicCompanyDataParser.parseZip(zipPath, snapshotDate, 2, batch -> {
			batchSizes.add(batch.size());
			all.addAll(batch);
		});

		assertEquals(3L, count);
		assertEquals(List.of(2, 1), batchSizes);

		LiveCompany first = all.get(0);
		assertEquals("15147282", first.companyNumber());
		assertEquals("THE REFRAME PROJECT LTD", first.companyName());
		assertEquals("Active", first.companyStatus());
		assertEquals("Private Limited Company", first.companyCategory());
		assertEquals("MICRO ENTITY", first.accountsCategory());
		assertEquals(LocalDate.of(2025, 9, 30), first.accountsLastMadeUpDate());
		assertEquals(LocalDate.of(2023, 9, 19), first.incorporationDate());
		assertEquals(snapshotDate, first.snapshotDate());

		LiveCompany second = all.get(1);
		assertEquals("16804185", second.companyNumber());
		assertNull(second.accountsLastMadeUpDate());
		assertEquals("NO ACCOUNTS FILED", second.accountsCategory());

		LiveCompany third = all.get(2);
		assertEquals("SC123456", third.companyNumber());
		assertEquals(LocalDate.of(2024, 12, 31), third.accountsLastMadeUpDate());
	}

	@Test
	void parseCsvHandlesTrailingBackslashInsideQuotedAddressField() throws Exception {
		String csv = String.join("\n",
				"CompanyName, CompanyNumber,RegAddress.AddressLine1, RegAddress.AddressLine2,CompanyCategory,CompanyStatus,IncorporationDate,Accounts.LastMadeUpDate,Accounts.AccountCategory",
				"\"BACKSLASH CO LTD\",\"12345678\",\"UNIT 1\\\",\"OLD COTTAGE HOSPITAL\",\"Private Limited Company\",\"Active\",\"01/01/2020\",\"31/12/2025\",\"FULL\"",
				"\"NEXT CO LTD\",\"87654321\",\"2 HIGH STREET\",\"\",\"Private Limited Company\",\"Active\",\"01/01/2021\",\"31/12/2025\",\"MICRO ENTITY\""
		);
		List<LiveCompany> all = new ArrayList<>();
		long count = BasicCompanyDataParser.parseCsv(
				new java.io.ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)),
				LocalDate.of(2026, 12, 23),
				10,
				all::addAll
		);

		assertEquals(2L, count);
		assertEquals("12345678", all.get(0).companyNumber());
		assertEquals("BACKSLASH CO LTD", all.get(0).companyName());
		assertEquals(LocalDate.of(2025, 12, 31), all.get(0).accountsLastMadeUpDate());
		assertEquals("87654321", all.get(1).companyNumber());
		assertEquals("NEXT CO LTD", all.get(1).companyName());
	}
}
