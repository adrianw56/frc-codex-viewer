package com.frc.codex.indexer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import com.frc.codex.model.Filing;
import com.frc.codex.model.ImportCutoffSettings;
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
		when(databaseManager.findExistingFilingCompanyDocumentKeys(eq(RegistryCode.COMPANIES_HOUSE), any()))
				.thenReturn(Set.of("00003333|2025-06-30"));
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
		when(databaseManager.findExistingFilingCompanyDocumentKeys(eq(RegistryCode.COMPANIES_HOUSE), any()))
				.thenReturn(Set.of());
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
}
