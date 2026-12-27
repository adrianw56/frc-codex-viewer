package com.frc.codex.indexer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.frc.codex.clients.companieshouse.CompaniesHouseClient;
import com.frc.codex.clients.companieshouse.CompaniesHouseCompaniesIndexer;
import com.frc.codex.clients.companieshouse.CompaniesHouseHistoryClient;
import com.frc.codex.clients.companieshouse.CompaniesHouseStreamIndexer;
import com.frc.codex.clients.companieshouse.CompaniesHouseStreamListener;
import com.frc.codex.clients.fca.FcaClient;
import com.frc.codex.clients.fca.FcaFiling;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.indexer.LambdaManager;
import com.frc.codex.indexer.MetricManager;
import com.frc.codex.indexer.QueueManager;
import com.frc.codex.indexer.UploadIndexer;
import com.frc.codex.model.Company;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingPayload;
import com.frc.codex.model.FilingResultRequest;
import com.frc.codex.model.FilingStatus;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.LiveCompany;
import com.frc.codex.model.LocalArchiveSettings;
import com.frc.codex.model.NewFilingRequest;
import com.frc.codex.model.PreIndexedFiling;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.model.companieshouse.CompaniesHouseArchive;
import com.frc.codex.properties.FilingIndexProperties;

import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

@ExtendWith(MockitoExtension.class)
class IndexerImplTest {

	@Mock
	private CompaniesHouseClient companiesHouseClient;
	@Mock
	private CompaniesHouseCompaniesIndexer companiesHouseCompaniesIndexer;
	@Mock
	private CompaniesHouseHistoryClient companiesHouseHistoryClient;
	@Mock
	private CompaniesHouseStreamIndexer companiesHouseStreamIndexer;
	@Mock
	private CompaniesHouseStreamListener companiesHouseStreamListener;
	@Mock
	private DatabaseManager databaseManager;
	@Mock
	private FcaClient fcaClient;
	@Mock
	private FilingIndexProperties properties;
	@Mock
	private LambdaManager lambdaManager;
	@Mock
	private MetricManager metricManager;
	@Mock
	private QueueManager queueManager;
	@Mock
	private UploadIndexer uploadIndexer;

	private IndexerImpl indexer;

	@BeforeEach
	void setUp() {
		indexer = new IndexerImpl(
				companiesHouseClient,
				companiesHouseCompaniesIndexer,
				companiesHouseHistoryClient,
				companiesHouseStreamIndexer,
				companiesHouseStreamListener,
				databaseManager,
				fcaClient,
				properties,
				lambdaManager,
				metricManager,
				queueManager,
				uploadIndexer
		);
	}

	private Filing filing(String uuid, RegistryCode registry) {
		return Filing.builder()
				.filingId(uuid)
				.registryCode(registry.getCode())
				.downloadUrl("https://example.com/" + uuid)
				.format("xhtml")
				.build();
	}

	@Test
	void preprocessFcaViaLambda_doesNotSubmitDuplicatesAndTerminatesOnFailure() throws Exception {
		when(properties.lambdaPreprocessingConcurrency()).thenReturn(3);
		when(databaseManager.isFcaFilingsEnabled()).thenReturn(true);

		Filing ch1 = filing("00000000-0000-0000-0000-000000000001", RegistryCode.COMPANIES_HOUSE);
		Filing ch2 = filing("00000000-0000-0000-0000-000000000002", RegistryCode.COMPANIES_HOUSE);
		Filing fca1 = filing("00000000-0000-0000-0000-000000000003", RegistryCode.FCA);

		Set<UUID> indexed = ConcurrentHashMap.newKeySet();
		List<UUID> submittedOrder = new ArrayList<>();

		when(databaseManager.getFilingsNeedingMetadata(eq(RegistryCode.COMPANIES_HOUSE), anyInt()))
				.thenAnswer(inv -> List.of(ch1, ch2).stream()
						.filter(f -> !indexed.contains(f.getFilingId()))
						.toList());
		when(databaseManager.getFilingsNeedingMetadata(eq(RegistryCode.FCA), anyInt()))
				.thenAnswer(inv -> List.of(fca1).stream()
						.filter(f -> !indexed.contains(f.getFilingId()))
						.toList());

		InvokeResponse okCh1 = InvokeResponse.builder().statusCode(200).payload(SdkBytes.fromUtf8String("ch1")).build();
		InvokeResponse okFca1 = InvokeResponse.builder().statusCode(200).payload(SdkBytes.fromUtf8String("fca1")).build();

		when(lambdaManager.invokeAsync(any(FilingPayload.class))).thenAnswer(inv -> {
			FilingPayload payload = inv.getArgument(0);
			submittedOrder.add(payload.filingId());
			if (payload.filingId().equals(ch2.getFilingId())) {
				return CompletableFuture.failedFuture(new RuntimeException("lambda boom"));
			}
			if (payload.filingId().equals(ch1.getFilingId())) {
				return CompletableFuture.completedFuture(okCh1);
			}
			return CompletableFuture.completedFuture(okFca1);
		});

		when(lambdaManager.parseResult(okCh1)).thenReturn(
				FilingResultRequest.builder().filingId(ch1.getFilingId()).metadataOnly(true).success(true).build()
		);
		when(lambdaManager.parseResult(okFca1)).thenReturn(
				FilingResultRequest.builder().filingId(fca1.getFilingId()).metadataOnly(true).success(true).build()
		);

		doAnswer(inv -> {
			FilingResultRequest req = inv.getArgument(0);
			indexed.add(req.getFilingId());
			return null;
		}).when(databaseManager).applyFilingResult(any(FilingResultRequest.class));

		indexer.preprocessFcaViaLambda();

		// Each filing submitted exactly once; CH prioritized ahead of FCA; failure on ch2 does not infinite-loop.
		assertEquals(List.of(ch1.getFilingId(), ch2.getFilingId(), fca1.getFilingId()), submittedOrder);
		verify(lambdaManager, times(3)).invokeAsync(any(FilingPayload.class));
		verify(databaseManager, times(2)).applyFilingResult(any(FilingResultRequest.class));
	}

	@Test
	void preprocessFcaViaLambda_doesNotApplyUnsuccessfulMetadataResult() throws Exception {
		when(properties.lambdaPreprocessingConcurrency()).thenReturn(1);
		when(databaseManager.isFcaFilingsEnabled()).thenReturn(true);
		Filing ch1 = filing("00000000-0000-0000-0000-000000000010", RegistryCode.COMPANIES_HOUSE);

		when(databaseManager.getFilingsNeedingMetadata(eq(RegistryCode.COMPANIES_HOUSE), anyInt()))
				.thenReturn(List.of(ch1));
		when(databaseManager.getFilingsNeedingMetadata(eq(RegistryCode.FCA), anyInt()))
				.thenReturn(List.of());

		InvokeResponse failedResp = InvokeResponse.builder().statusCode(200).build();
		when(lambdaManager.invokeAsync(any(FilingPayload.class)))
				.thenReturn(CompletableFuture.completedFuture(failedResp));
		when(lambdaManager.parseResult(failedResp)).thenReturn(
				FilingResultRequest.builder()
						.filingId(ch1.getFilingId())
						.metadataOnly(true)
						.success(false)
						.error("429 Too Many Requests")
						.build()
		);

		indexer.preprocessFcaViaLambda();

		verify(lambdaManager, times(1)).invokeAsync(any(FilingPayload.class));
		verify(databaseManager, never()).applyFilingResult(any());
	}

	@Test
	void preprocessFcaViaLambda_pacesConsecutiveCompaniesHouseRequests() throws Exception {
		long delayMs = 80L;
		IndexerImpl pacedIndexer = new IndexerImpl(
				companiesHouseClient,
				companiesHouseCompaniesIndexer,
				companiesHouseHistoryClient,
				companiesHouseStreamIndexer,
				companiesHouseStreamListener,
				databaseManager,
				fcaClient,
				properties,
				lambdaManager,
				metricManager,
				queueManager,
				uploadIndexer,
				null,
				delayMs
		);

		when(properties.lambdaPreprocessingConcurrency()).thenReturn(2);
		when(databaseManager.isFcaFilingsEnabled()).thenReturn(false);

		Filing ch1 = filing("00000000-0000-0000-0000-000000000021", RegistryCode.COMPANIES_HOUSE);
		Filing ch2 = filing("00000000-0000-0000-0000-000000000022", RegistryCode.COMPANIES_HOUSE);
		Set<UUID> indexed = ConcurrentHashMap.newKeySet();
		List<Long> invokeTimestamps = new ArrayList<>();

		when(databaseManager.getFilingsNeedingMetadata(eq(RegistryCode.COMPANIES_HOUSE), anyInt()))
				.thenAnswer(inv -> List.of(ch1, ch2).stream()
						.filter(f -> !indexed.contains(f.getFilingId()))
						.toList());

		InvokeResponse ok1 = InvokeResponse.builder().statusCode(200).payload(SdkBytes.fromUtf8String("1")).build();
		InvokeResponse ok2 = InvokeResponse.builder().statusCode(200).payload(SdkBytes.fromUtf8String("2")).build();
		when(lambdaManager.invokeAsync(any(FilingPayload.class))).thenAnswer(inv -> {
			FilingPayload payload = inv.getArgument(0);
			invokeTimestamps.add(System.currentTimeMillis());
			return CompletableFuture.completedFuture(payload.filingId().equals(ch1.getFilingId()) ? ok1 : ok2);
		});
		when(lambdaManager.parseResult(ok1)).thenReturn(
				FilingResultRequest.builder().filingId(ch1.getFilingId()).metadataOnly(true).success(true).build()
		);
		when(lambdaManager.parseResult(ok2)).thenReturn(
				FilingResultRequest.builder().filingId(ch2.getFilingId()).metadataOnly(true).success(true).build()
		);
		doAnswer(inv -> {
			FilingResultRequest req = inv.getArgument(0);
			indexed.add(req.getFilingId());
			return null;
		}).when(databaseManager).applyFilingResult(any(FilingResultRequest.class));

		pacedIndexer.preprocessFcaViaLambda();

		assertEquals(2, invokeTimestamps.size());
		long elapsedMs = invokeTimestamps.get(1) - invokeTimestamps.get(0);
		assertTrue(elapsedMs >= delayMs - 10L, "Expected pacing delay >= " + (delayMs - 10L) + "ms, got " + elapsedMs + "ms");
	}

	private Path createTestArchiveZip(Path zipPath, String... entryNames) throws IOException {
		Files.createDirectories(zipPath.getParent());
		try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
			for (String entryName : entryNames) {
				zos.putNextEntry(new ZipEntry(entryName));
				zos.write("<html></html>".getBytes());
				zos.closeEntry();
			}
		}
		return zipPath;
	}

	@Test
	void indexCompaniesFromCompaniesHouseArchives_processesLocalFirstAndSkipsDuplicatesOnCompaniesHouse(@TempDir Path tempDir) throws Exception {
		Path localMonthly = createTestArchiveZip(
				tempDir.resolve("Accounts_Monthly_Data-January2025.zip"),
				"Prod223_3785_11111111_20241231.html"
		);
		Path localArchive = createTestArchiveZip(
				tempDir.resolve("archive").resolve("Accounts_Monthly_Data-January2020.zip"),
				"Prod223_3785_22222222_20191231.html"
		);

		when(databaseManager.getLocalArchiveSettings())
				.thenReturn(new LocalArchiveSettings(true, tempDir.toString()));
		when(properties.enableIndexingDailyArchives()).thenReturn(false);
		when(properties.enableIndexingMonthlyArchives()).thenReturn(true);
		when(properties.enableIndexingArchiveArchives()).thenReturn(true);
		when(properties.unprocessedCompaniesLimit()).thenReturn(1000);
		when(properties.filingLimitCompaniesHouse()).thenReturn(-1);
		when(databaseManager.checkRegistryLimit(RegistryCode.COMPANIES_HOUSE, -1)).thenReturn(false);
		when(databaseManager.checkCompaniesLimit(1000)).thenReturn(false);
		when(databaseManager.getCompaniesCompanyNumbers()).thenReturn(Set.of());
		when(databaseManager.findExistingFilingSourcesByCompanyDocumentKey(eq(RegistryCode.COMPANIES_HOUSE), any()))
				.thenReturn(java.util.Map.of());

		Set<String> recordedArchives = new HashSet<>();
		List<CompaniesHouseArchive> createdArchives = new ArrayList<>();
		List<String> createdCompanies = new ArrayList<>();
		List<String> directlyIngestedCompanies = new ArrayList<>();

		when(databaseManager.companiesHouseArchiveExists(anyString()))
				.thenAnswer(inv -> recordedArchives.contains(inv.getArgument(0)));
		when(databaseManager.createCompaniesHouseArchive(any(CompaniesHouseArchive.class)))
				.thenAnswer(inv -> {
					CompaniesHouseArchive archive = inv.getArgument(0);
					recordedArchives.add(archive.getFilename());
					createdArchives.add(archive);
					return archive.getFilename();
				});
		when(databaseManager.createPreIndexedFilings(any())).thenAnswer(inv -> {
			List<PreIndexedFiling> batch = inv.getArgument(0);
			batch.forEach(p -> directlyIngestedCompanies.add(p.request().getCompanyNumber()));
			return List.of();
		});
		doAnswer(inv -> {
			Company company = inv.getArgument(0);
			createdCompanies.add(company.getCompanyNumber());
			return null;
		}).when(databaseManager).createCompany(any(Company.class));

		URI remoteMonthlyDuplicate = URI.create("https://download.companieshouse.gov.uk/Accounts_Monthly_Data-January2025.zip");
		URI remoteMonthlyNew = URI.create("https://download.companieshouse.gov.uk/Accounts_Monthly_Data-February2025.zip");
		URI remoteArchiveDuplicate = URI.create("https://download.companieshouse.gov.uk/archive/Accounts_Monthly_Data-January2020.zip");

		when(companiesHouseHistoryClient.getMonthlyDownloadLinks())
				.thenReturn(List.of(remoteMonthlyDuplicate, remoteMonthlyNew));
		when(companiesHouseHistoryClient.getArchiveDownloadLinks())
				.thenReturn(List.of(remoteArchiveDuplicate));

		doAnswer(inv -> {
			Path target = inv.getArgument(1);
			createTestArchiveZip(target, "Prod223_3785_33333333_20250131.html");
			return null;
		}).when(companiesHouseHistoryClient).downloadArchive(eq(remoteMonthlyNew), any(Path.class));

		indexer.indexCompaniesFromCompaniesHouseArchives();

		// Local files directly ingested as filings (without queueing companies); only the non-duplicate remote zip is downloaded.
		assertEquals(List.of("11111111", "22222222"), directlyIngestedCompanies);
		assertEquals(List.of("33333333"), createdCompanies);
		assertEquals(
				List.of(
						"Accounts_Monthly_Data-January2025.zip",
						"Accounts_Monthly_Data-January2020.zip",
						"Accounts_Monthly_Data-February2025.zip"
				),
				createdArchives.stream().map(CompaniesHouseArchive::getFilename).toList()
		);
		assertEquals("monthly", createdArchives.get(0).getArchiveType());
		assertEquals(localMonthly.toAbsolutePath().normalize().toUri(), createdArchives.get(0).getUri());
		assertEquals("archive", createdArchives.get(1).getArchiveType());
		assertEquals(localArchive.toAbsolutePath().normalize().toUri(), createdArchives.get(1).getUri());
		assertEquals("monthly", createdArchives.get(2).getArchiveType());
		assertEquals(remoteMonthlyNew, createdArchives.get(2).getUri());

		verify(companiesHouseHistoryClient, never()).downloadArchive(eq(remoteMonthlyDuplicate), any(Path.class));
		verify(companiesHouseHistoryClient, never()).downloadArchive(eq(remoteArchiveDuplicate), any(Path.class));
		verify(companiesHouseHistoryClient, times(1)).downloadArchive(eq(remoteMonthlyNew), any(Path.class));

		// Original local files must remain intact on disk.
		assertTrue(Files.exists(localMonthly));
		assertTrue(Files.exists(localArchive));
	}

	@Test
	void indexCompaniesFromCompaniesHouseArchives_processesLocalEvenWhenRemoteFlagsDisabled(@TempDir Path tempDir) throws Exception {
		createTestArchiveZip(
				tempDir.resolve("Accounts_Monthly_Data-March2025.zip"),
				"Prod223_3785_44444444_20250228.html"
		);

		when(databaseManager.getLocalArchiveSettings())
				.thenReturn(new LocalArchiveSettings(true, tempDir.toString()));
		when(properties.enableIndexingDailyArchives()).thenReturn(false);
		when(properties.enableIndexingMonthlyArchives()).thenReturn(false);
		when(properties.enableIndexingArchiveArchives()).thenReturn(false);
		when(properties.filingLimitCompaniesHouse()).thenReturn(-1);
		when(databaseManager.checkRegistryLimit(RegistryCode.COMPANIES_HOUSE, -1)).thenReturn(false);
		when(databaseManager.companiesHouseArchiveExists("Accounts_Monthly_Data-March2025.zip")).thenReturn(false);
		when(databaseManager.findExistingFilingSourcesByCompanyDocumentKey(eq(RegistryCode.COMPANIES_HOUSE), any()))
				.thenReturn(java.util.Map.of());
		when(databaseManager.createPreIndexedFilings(any())).thenReturn(List.of());

		indexer.indexCompaniesFromCompaniesHouseArchives();

		verify(databaseManager, times(1)).createPreIndexedFilings(any());
		verify(databaseManager, never()).createCompany(any(Company.class));
		verify(databaseManager, times(1)).createCompaniesHouseArchive(any(CompaniesHouseArchive.class));
		verify(companiesHouseHistoryClient, never()).getDailyDownloadLinks();
		verify(companiesHouseHistoryClient, never()).getMonthlyDownloadLinks();
		verify(companiesHouseHistoryClient, never()).getArchiveDownloadLinks();
	}

	@Test
	void indexCompaniesFromCompaniesHouseArchives_continuesPastCorruptLocalZip(@TempDir Path tempDir) throws Exception {
		Files.writeString(tempDir.resolve("Accounts_Monthly_Data-April2025.zip"), "not-a-valid-zip");
		createTestArchiveZip(
				tempDir.resolve("Accounts_Monthly_Data-May2025.zip"),
				"Prod223_3785_55555555_20250430.html"
		);

		when(databaseManager.getLocalArchiveSettings())
				.thenReturn(new LocalArchiveSettings(true, tempDir.toString()));
		when(properties.enableIndexingDailyArchives()).thenReturn(false);
		when(properties.enableIndexingMonthlyArchives()).thenReturn(false);
		when(properties.enableIndexingArchiveArchives()).thenReturn(false);
		when(properties.filingLimitCompaniesHouse()).thenReturn(-1);
		when(databaseManager.checkRegistryLimit(RegistryCode.COMPANIES_HOUSE, -1)).thenReturn(false);
		when(databaseManager.companiesHouseArchiveExists(anyString())).thenReturn(false);
		when(databaseManager.findExistingFilingSourcesByCompanyDocumentKey(eq(RegistryCode.COMPANIES_HOUSE), any()))
				.thenReturn(java.util.Map.of());
		when(databaseManager.createPreIndexedFilings(any())).thenReturn(List.of());

		indexer.indexCompaniesFromCompaniesHouseArchives();

		verify(databaseManager, times(1)).createPreIndexedFilings(any());
		verify(databaseManager, never()).createCompany(any(Company.class));
		verify(databaseManager, times(1)).createCompaniesHouseArchive(any(CompaniesHouseArchive.class));
	}

	@Test
	void indexFca_skipsApiCallsAndDatabaseWritesWhenDisabled() {
		when(databaseManager.isFcaFilingsEnabled()).thenReturn(false);

		indexer.indexFca();

		verifyNoInteractions(fcaClient);
		verify(databaseManager, never()).getLatestFcaFilingDate(any());
		verify(databaseManager, never()).createFiling(any(NewFilingRequest.class));
	}

	@Test
	void indexFca_fetchesAndCreatesFilingsWhenEnabled() {
		when(databaseManager.isFcaFilingsEnabled()).thenReturn(true);
		when(properties.filingLimitFca()).thenReturn(-1);
		when(databaseManager.checkRegistryLimit(RegistryCode.FCA, -1)).thenReturn(false);
		when(properties.fcaPastDays()).thenReturn(7);
		LocalDateTime latestDate = LocalDateTime.of(2026, 1, 10, 0, 0);
		when(databaseManager.getLatestFcaFilingDate(any())).thenReturn(latestDate);

		FcaFiling fcaFiling = new FcaFiling(
				"ACME PLC",
				LocalDateTime.of(2025, 12, 31, 0, 0),
				"https://data.fca.org.uk/filing.zip",
				"filing.zip",
				"https://data.fca.org.uk/info.html",
				"5493001KJTIIGC8Y1R12",
				"seq-123",
				LocalDateTime.of(2026, 1, 12, 0, 0)
		);
		when(fcaClient.fetchAllSinceDate(latestDate.minusDays(7))).thenReturn(List.of(fcaFiling));
		when(databaseManager.filingExists("FCA", "seq-123")).thenReturn(false);
		when(databaseManager.createFiling(any(NewFilingRequest.class))).thenReturn(UUID.randomUUID());

		indexer.indexFca();

		verify(fcaClient, times(1)).fetchAllSinceDate(latestDate.minusDays(7));
		verify(databaseManager, times(1)).createFiling(any(NewFilingRequest.class));
	}

	@Test
	void preprocessFcaViaLambda_skipsFcaFilingsWhenDisabled() throws Exception {
		when(properties.lambdaPreprocessingConcurrency()).thenReturn(2);
		when(databaseManager.isFcaFilingsEnabled()).thenReturn(false);

		Filing ch1 = filing("00000000-0000-0000-0000-000000000020", RegistryCode.COMPANIES_HOUSE);
		Set<UUID> indexed = ConcurrentHashMap.newKeySet();
		when(databaseManager.getFilingsNeedingMetadata(eq(RegistryCode.COMPANIES_HOUSE), anyInt()))
				.thenAnswer(inv -> List.of(ch1).stream()
						.filter(f -> !indexed.contains(f.getFilingId()))
						.toList());

		InvokeResponse okCh1 = InvokeResponse.builder().statusCode(200).payload(SdkBytes.fromUtf8String("ch1")).build();
		when(lambdaManager.invokeAsync(any(FilingPayload.class))).thenReturn(CompletableFuture.completedFuture(okCh1));
		when(lambdaManager.parseResult(okCh1)).thenReturn(
				FilingResultRequest.builder().filingId(ch1.getFilingId()).metadataOnly(true).success(true).build()
		);
		doAnswer(inv -> {
			FilingResultRequest req = inv.getArgument(0);
			indexed.add(req.getFilingId());
			return null;
		}).when(databaseManager).applyFilingResult(any(FilingResultRequest.class));

		indexer.preprocessFcaViaLambda();

		verify(lambdaManager, times(1)).invokeAsync(any(FilingPayload.class));
		verify(databaseManager, never()).getFilingsNeedingMetadata(eq(RegistryCode.FCA), anyInt());
	}

	@Test
	void queueJobs_onlyQueuesCompaniesHouseWhenFcaDisabled() {
		when(properties.enablePreprocessing()).thenReturn(true);
		when(databaseManager.isFcaFilingsEnabled()).thenReturn(false);
		Filing ch1 = filing("00000000-0000-0000-0000-000000000030", RegistryCode.COMPANIES_HOUSE);
		when(databaseManager.getFilingsByStatus(FilingStatus.PENDING, RegistryCode.COMPANIES_HOUSE))
				.thenReturn(List.of(ch1));

		indexer.queueJobs();

		verify(databaseManager, times(1)).getFilingsByStatus(FilingStatus.PENDING, RegistryCode.COMPANIES_HOUSE);
		verify(databaseManager, never()).getFilingsByStatus(FilingStatus.PENDING);
		verify(queueManager, times(1)).addJobs(eq(List.of(ch1)), any());
	}

	@Test
	void indexFca_clampsStartDateToCutoffAndSkipsPreCutoffDocumentDates() {
		when(databaseManager.isFcaFilingsEnabled()).thenReturn(true);
		when(properties.filingLimitFca()).thenReturn(-1);
		when(databaseManager.checkRegistryLimit(RegistryCode.FCA, -1)).thenReturn(false);
		when(properties.fcaPastDays()).thenReturn(-1);
		when(databaseManager.getImportCutoffSettings())
				.thenReturn(new ImportCutoffSettings(LocalDate.of(2024, 1, 1), true));

		FcaFiling preCutoffDocDate = new FcaFiling(
				"OLD DOC PLC",
				LocalDateTime.of(2023, 12, 31, 0, 0),
				"https://data.fca.org.uk/old.zip",
				"old.zip",
				"https://data.fca.org.uk/old.html",
				"5493001KJTIIGC8Y1R12",
				"seq-old",
				LocalDateTime.of(2024, 3, 1, 0, 0)
		);
		FcaFiling postCutoff = new FcaFiling(
				"NEW PLC",
				LocalDateTime.of(2024, 12, 31, 0, 0),
				"https://data.fca.org.uk/new.zip",
				"new.zip",
				"https://data.fca.org.uk/new.html",
				"5493001KJTIIGC8Y1R13",
				"seq-new",
				LocalDateTime.of(2025, 3, 1, 0, 0)
		);
		LocalDateTime expectedStart = LocalDateTime.of(2024, 1, 1, 0, 0);
		when(fcaClient.fetchAllSinceDate(expectedStart)).thenReturn(List.of(preCutoffDocDate, postCutoff));
		when(databaseManager.filingExists("FCA", "seq-new")).thenReturn(false);
		when(databaseManager.createFiling(any(NewFilingRequest.class))).thenReturn(UUID.randomUUID());

		indexer.indexFca();

		verify(fcaClient, times(1)).fetchAllSinceDate(expectedStart);
		verify(databaseManager, never()).filingExists("FCA", "seq-old");
		verify(databaseManager, times(1)).createFiling(any(NewFilingRequest.class));
	}

	@Test
	void indexCompaniesFromCompaniesHouseArchives_ingestsCompanyDataAndQueuesRemainingCapacity() throws Exception {
		when(databaseManager.getLocalArchiveSettings()).thenReturn(LocalArchiveSettings.disabled());
		when(properties.enableIndexingDailyArchives()).thenReturn(false);
		when(properties.enableIndexingMonthlyArchives()).thenReturn(false);
		when(properties.enableIndexingArchiveArchives()).thenReturn(false);
		when(properties.enableIndexingCompanyData()).thenReturn(true);
		when(properties.unprocessedCompaniesLimit()).thenReturn(100);
		when(databaseManager.getIncompleteCompaniesCount()).thenReturn(25L);
		ImportCutoffSettings cutoff = new ImportCutoffSettings(LocalDate.of(2024, 1, 1), false);
		when(databaseManager.getImportCutoffSettings()).thenReturn(cutoff);

		URI part1 = URI.create("https://download.companieshouse.gov.uk/BasicCompanyData-2026-12-23-part1_7.zip");
		when(companiesHouseHistoryClient.getCompanyDataDownloadLinks()).thenReturn(List.of(part1));
		when(databaseManager.companiesHouseArchiveExists("BasicCompanyData-2026-12-23-part1_7.zip")).thenReturn(false);

		String csv = String.join("\n",
				"CompanyName, CompanyNumber,CompanyStatus,CompanyCategory,Accounts.AccountCategory,Accounts.LastMadeUpDate,IncorporationDate",
				"\"ALPHA LTD\",\"00000001\",\"Active\",\"Private Limited Company\",\"FULL\",\"31/12/2025\",\"01/01/2010\"",
				"\"BETA LTD\",\"00000002\",\"Active\",\"Private Limited Company\",\"NO ACCOUNTS FILED\",\"\",\"01/01/2026\""
		);
		doAnswer(inv -> {
			Path target = inv.getArgument(1);
			try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
				zos.putNextEntry(new ZipEntry("BasicCompanyData-2026-12-23-part1_7.csv"));
				zos.write(csv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
				zos.closeEntry();
			}
			return null;
		}).when(companiesHouseHistoryClient).downloadArchive(eq(part1), any(Path.class));

		List<LiveCompany> upserted = new ArrayList<>();
		doAnswer(inv -> {
			List<LiveCompany> batch = inv.getArgument(0);
			upserted.addAll(batch);
			return null;
		}).when(databaseManager).upsertLiveCompanies(any());
		when(databaseManager.queueLiveCompaniesForIndexing(75, cutoff)).thenReturn(1);

		indexer.indexCompaniesFromCompaniesHouseArchives();

		assertEquals(2, upserted.size());
		assertEquals("00000001", upserted.get(0).companyNumber());
		assertEquals("ALPHA LTD", upserted.get(0).companyName());
		assertEquals(LocalDate.of(2026, 12, 23), upserted.get(0).snapshotDate());
		verify(databaseManager, times(1)).createCompaniesHouseArchive(any(CompaniesHouseArchive.class));
		verify(databaseManager, times(1)).queueLiveCompaniesForIndexing(75, cutoff);
		verify(databaseManager, never()).getCompaniesCompanyNumbers();
	}
}
