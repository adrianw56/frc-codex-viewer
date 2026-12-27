package com.frc.codex.indexer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.frc.codex.clients.companieshouse.LocalArchiveScanner;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.fulltext.FullTextSearchService;
import com.frc.codex.model.ArchiveType;
import com.frc.codex.model.ExistingFilingSource;
import com.frc.codex.model.Filing;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.LocalArchiveFilingUpgrade;
import com.frc.codex.model.LocalArchiveSettings;
import com.frc.codex.model.PreIndexedFiling;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.model.companieshouse.CompaniesHouseArchive;
import com.frc.codex.properties.FilingIndexProperties;

@ExtendWith(MockitoExtension.class)
class LocalArchiveIngesterTest {

	@Mock
	private DatabaseManager databaseManager;
	@Mock
	private FullTextSearchService fullTextSearchService;
	@Mock
	private FilingIndexProperties properties;

	private LocalArchiveIngester ingester;

	@TempDir
	Path tempDir;

	@BeforeEach
	void setUp() {
		ingester = new LocalArchiveIngester(databaseManager, fullTextSearchService, properties, 10, 2);
	}

	@AfterEach
	void tearDown() {
		ingester.close();
	}

	private Path createZip(String zipName, Map<String, String> entries) throws Exception {
		Path zipPath = tempDir.resolve(zipName);
		try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
			for (Map.Entry<String, String> e : entries.entrySet()) {
				zos.putNextEntry(new ZipEntry(e.getKey()));
				zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
				zos.closeEntry();
			}
		}
		return zipPath;
	}

	private String sampleHtml(String companyName) {
		return "<html><body><ix:header><ix:resources>"
				+ "<xbrldi:explicitMember dimension=\"uk-bus:AccountingStandardsDimension\">uk-bus:FRS102</xbrldi:explicitMember>"
				+ "</ix:resources></ix:header>"
				+ "<ix:nonNumeric name=\"uk-bus:EntityCurrentLegalOrRegisteredName\">" + companyName + "</ix:nonNumeric>"
				+ "<p>Annual accounts report</p></body></html>";
	}

	@Test
	void ingestsPostCutoffFilingsDirectlyAndBulkIndexesOpenSearch() throws Exception {
		Path zipPath = createZip("Accounts_Monthly_Data-December2025.zip", Map.of(
				"Prod224_2512_00001111_20250331.html", sampleHtml("ALPHA LTD"),
				"Prod224_2512_00002222_20230331.html", sampleHtml("OLD CO LTD"),
				"Prod224_2512_00003333_20250630.html", sampleHtml("EXISTING CO LTD")
		));
		LocalArchiveScanner.LocalArchiveFile archiveFile = new LocalArchiveScanner.LocalArchiveFile(
				zipPath, "Accounts_Monthly_Data-December2025.zip", ArchiveType.MONTHLY
		);

		when(databaseManager.companiesHouseArchiveExists("Accounts_Monthly_Data-December2025.zip")).thenReturn(false);
		when(properties.filingLimitCompaniesHouse()).thenReturn(-1);
		when(databaseManager.getLocalArchiveSettings()).thenReturn(new LocalArchiveSettings(true, tempDir.toString()));
		when(databaseManager.getImportCutoffSettings()).thenReturn(new ImportCutoffSettings(LocalDate.of(2024, 1, 1), true));
		when(databaseManager.findExistingFilingSourcesByCompanyDocumentKey(eq(RegistryCode.COMPANIES_HOUSE), any()))
				.thenReturn(Map.of("00003333|2025-06-30", new ExistingFilingSource(UUID.randomUUID(), true, false, false, false)));
		when(fullTextSearchService.isEnabled()).thenReturn(true);
		when(fullTextSearchService.isHealthy()).thenReturn(true);

		List<PreIndexedFiling> captured = new ArrayList<>();
		UUID createdId = UUID.randomUUID();
		when(databaseManager.createPreIndexedFilings(any())).thenAnswer(inv -> {
			List<PreIndexedFiling> batch = inv.getArgument(0);
			captured.addAll(batch);
			return batch.stream().map(p -> Filing.builder()
					.filingId(createdId.toString())
					.companyName(p.request().getCompanyName())
					.companyNumber(p.request().getCompanyNumber())
					.externalFilingId(p.request().getExternalFilingId())
					.downloadUrl(p.request().getDownloadUrl())
					.registryCode("CH")
					.status("pending")
					.build()).toList();
		});
		when(fullTextSearchService.indexFilingsBulk(any())).thenReturn(Set.of(createdId));

		LocalArchiveIngester.ArchiveResult result = ingester.ingestArchive(archiveFile, tempDir, new HashSet<>());

		assertEquals(LocalArchiveIngester.ArchiveResult.COMPLETED, result);
		assertEquals(1, captured.size());
		assertEquals("ALPHA LTD", captured.get(0).request().getCompanyName());
		assertEquals("00001111", captured.get(0).request().getCompanyNumber());
		assertEquals("FRS102", captured.get(0).accountingStandardsApplied());
		assertEquals(
				"local-archive://Accounts_Monthly_Data-December2025.zip#Prod224_2512_00001111_20250331.html",
				captured.get(0).request().getDownloadUrl()
		);
		verify(fullTextSearchService, times(1)).indexFilingsBulk(any());
		verify(databaseManager, times(1)).markFullTextIndexedBatch(Set.of(createdId));
		verify(databaseManager, times(1)).createCompaniesHouseArchive(any(CompaniesHouseArchive.class));
	}

	@Test
	void pausesMidArchiveAtFilingLimitWithoutMarkingArchiveCompleted() throws Exception {
		Path zipPath = createZip("Accounts_Monthly_Data-December2025.zip", Map.of(
				"Prod224_2512_00001111_20250331.html", sampleHtml("ALPHA LTD"),
				"Prod224_2512_00002222_20250331.html", sampleHtml("BETA LTD"),
				"Prod224_2512_00003333_20250331.html", sampleHtml("GAMMA LTD")
		));
		LocalArchiveScanner.LocalArchiveFile archiveFile = new LocalArchiveScanner.LocalArchiveFile(
				zipPath, "Accounts_Monthly_Data-December2025.zip", ArchiveType.MONTHLY
		);

		when(databaseManager.companiesHouseArchiveExists("Accounts_Monthly_Data-December2025.zip")).thenReturn(false);
		when(properties.filingLimitCompaniesHouse()).thenReturn(2);
		when(databaseManager.getRegistryCount(RegistryCode.COMPANIES_HOUSE)).thenReturn(0L);
		when(databaseManager.getLocalArchiveSettings()).thenReturn(new LocalArchiveSettings(true, tempDir.toString()));
		when(databaseManager.getImportCutoffSettings()).thenReturn(ImportCutoffSettings.disabled());
		when(databaseManager.findExistingFilingSourcesByCompanyDocumentKey(eq(RegistryCode.COMPANIES_HOUSE), any()))
				.thenReturn(Map.of());
		when(fullTextSearchService.isEnabled()).thenReturn(false);

		List<PreIndexedFiling> captured = new ArrayList<>();
		when(databaseManager.createPreIndexedFilings(any())).thenAnswer(inv -> {
			List<PreIndexedFiling> batch = inv.getArgument(0);
			captured.addAll(batch);
			return List.of();
		});

		LocalArchiveIngester.ArchiveResult result = ingester.ingestArchive(archiveFile, tempDir, new HashSet<>());

		assertEquals(LocalArchiveIngester.ArchiveResult.STOPPED_AT_LIMIT, result);
		assertEquals(2, captured.size());
		verify(databaseManager, never()).createCompaniesHouseArchive(any(CompaniesHouseArchive.class));
	}

	@Test
	void upgradesApiSourcedFilingsInPlaceAndSkipsLocalOrAmbiguousRows() throws Exception {
		Path zipPath = createZip("Accounts_Monthly_Data-December2025.zip", Map.of(
				"Prod224_2512_00001111_20250331.html", sampleHtml("ALREADY INDEXED API LTD"),
				"Prod224_2512_00002222_20250331.html", sampleHtml("NEEDS BACKFILL API LTD"),
				"Prod224_2512_00003333_20250331.html", sampleHtml("ALREADY LOCAL LTD"),
				"Prod224_2512_00004444_20250331.html", sampleHtml("AMBIGUOUS DUPES LTD"),
				"Prod224_2512_00005555_20250331.html", sampleHtml("BRAND NEW LTD")
		));
		LocalArchiveScanner.LocalArchiveFile archiveFile = new LocalArchiveScanner.LocalArchiveFile(
				zipPath, "Accounts_Monthly_Data-December2025.zip", ArchiveType.MONTHLY
		);

		UUID alreadyIndexedApiId = UUID.fromString("00000000-0000-0000-0000-000000000001");
		UUID needsBackfillApiId = UUID.fromString("00000000-0000-0000-0000-000000000002");
		UUID alreadyLocalId = UUID.fromString("00000000-0000-0000-0000-000000000003");
		UUID newFilingId = UUID.fromString("00000000-0000-0000-0000-000000000005");

		when(databaseManager.companiesHouseArchiveExists("Accounts_Monthly_Data-December2025.zip")).thenReturn(false);
		// Limit of 1 remaining slot: upgrades must NOT consume the new-filing budget.
		when(properties.filingLimitCompaniesHouse()).thenReturn(5);
		when(databaseManager.getRegistryCount(RegistryCode.COMPANIES_HOUSE)).thenReturn(4L);
		when(databaseManager.getLocalArchiveSettings()).thenReturn(new LocalArchiveSettings(true, tempDir.toString()));
		when(databaseManager.getImportCutoffSettings()).thenReturn(ImportCutoffSettings.disabled());
		when(databaseManager.findExistingFilingSourcesByCompanyDocumentKey(eq(RegistryCode.COMPANIES_HOUSE), any()))
				.thenReturn(Map.of(
						"00001111|2025-03-31", new ExistingFilingSource(alreadyIndexedApiId, false, false, false, false),
						"00002222|2025-03-31", new ExistingFilingSource(needsBackfillApiId, false, true, true, false),
						"00003333|2025-03-31", new ExistingFilingSource(alreadyLocalId, true, false, false, false),
						"00004444|2025-03-31", new ExistingFilingSource(null, false, false, false, true)
				));
		when(fullTextSearchService.isEnabled()).thenReturn(true);
		when(fullTextSearchService.isHealthy()).thenReturn(true);

		List<PreIndexedFiling> insertedBatch = new ArrayList<>();
		when(databaseManager.createPreIndexedFilings(any())).thenAnswer(inv -> {
			List<PreIndexedFiling> batch = inv.getArgument(0);
			insertedBatch.addAll(batch);
			return batch.stream().map(p -> Filing.builder()
					.filingId(newFilingId.toString())
					.companyName(p.request().getCompanyName())
					.companyNumber(p.request().getCompanyNumber())
					.externalFilingId(p.request().getExternalFilingId())
					.downloadUrl(p.request().getDownloadUrl())
					.registryCode("CH")
					.status("pending")
					.build()).toList();
		});

		List<LocalArchiveFilingUpgrade> upgradedBatch = new ArrayList<>();
		when(databaseManager.upgradeFilingsToLocalArchive(any())).thenAnswer(inv -> {
			List<LocalArchiveFilingUpgrade> batch = inv.getArgument(0);
			upgradedBatch.addAll(batch);
			return batch.size();
		});
		when(databaseManager.getFilingsByIds(List.of(needsBackfillApiId))).thenReturn(List.of(
				Filing.builder()
						.filingId(needsBackfillApiId.toString())
						.companyName("NEEDS BACKFILL API LTD")
						.companyNumber("00002222")
						.externalFilingId("ch-tx-2222")
						.downloadUrl("local-archive://Accounts_Monthly_Data-December2025.zip#Prod224_2512_00002222_20250331.html")
						.registryCode("CH")
						.status("pending")
						.build()
		));

		Map<UUID, String> bulkIndexedTexts = new java.util.HashMap<>();
		when(fullTextSearchService.indexFilingsBulk(any())).thenAnswer(inv -> {
			Map<Filing, String> docs = inv.getArgument(0);
			Set<UUID> ids = new HashSet<>();
			for (Map.Entry<Filing, String> e : docs.entrySet()) {
				bulkIndexedTexts.put(e.getKey().getFilingId(), e.getValue());
				ids.add(e.getKey().getFilingId());
			}
			return ids;
		});

		LocalArchiveIngester.ArchiveResult result = ingester.ingestArchive(archiveFile, tempDir, new HashSet<>());

		assertEquals(LocalArchiveIngester.ArchiveResult.COMPLETED, result);
		// Only BRAND NEW LTD inserted (fitting within the 1-filing remaining budget)
		assertEquals(1, insertedBatch.size());
		assertEquals("00005555", insertedBatch.get(0).request().getCompanyNumber());

		// Both unambiguous remote API filings upgraded in place; local and ambiguous skipped.
		assertEquals(2, upgradedBatch.size());
		LocalArchiveFilingUpgrade fastUpgrade = upgradedBatch.stream()
				.filter(u -> u.filingId().equals(alreadyIndexedApiId))
				.findFirst().orElseThrow();
		assertEquals(
				"local-archive://Accounts_Monthly_Data-December2025.zip#Prod224_2512_00001111_20250331.html",
				fastUpgrade.downloadUrl()
		);
		assertEquals("xhtml", fastUpgrade.format());
		assertFalse(fastUpgrade.backfillMetadata());
		assertNull(fastUpgrade.companyName());

		LocalArchiveFilingUpgrade backfillUpgrade = upgradedBatch.stream()
				.filter(u -> u.filingId().equals(needsBackfillApiId))
				.findFirst().orElseThrow();
		assertEquals(
				"local-archive://Accounts_Monthly_Data-December2025.zip#Prod224_2512_00002222_20250331.html",
				backfillUpgrade.downloadUrl()
		);
		assertTrue(backfillUpgrade.backfillMetadata());
		assertEquals("NEEDS BACKFILL API LTD", backfillUpgrade.companyName());
		assertEquals("FRS102", backfillUpgrade.accountingStandardsApplied());

		// OpenSearch indexed both the new filing and the upgraded filing needing full text,
		// but NOT the already-indexed API filing.
		assertEquals(Set.of(newFilingId, needsBackfillApiId), bulkIndexedTexts.keySet());
		assertTrue(bulkIndexedTexts.get(needsBackfillApiId).contains("Annual accounts report"));
		verify(databaseManager, times(1)).markFullTextIndexedBatch(Set.of(newFilingId, needsBackfillApiId));
		verify(databaseManager, times(1)).createCompaniesHouseArchive(any(CompaniesHouseArchive.class));
	}
}
