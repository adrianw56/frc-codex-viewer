package com.frc.codex.indexer.impl;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Date;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.frc.codex.clients.companieshouse.BasicCompanyDataParser;
import com.frc.codex.clients.companieshouse.CompaniesHouseClient;
import com.frc.codex.clients.companieshouse.CompaniesHouseCompaniesIndexer;
import com.frc.codex.clients.companieshouse.CompaniesHouseHistoryClient;
import com.frc.codex.clients.companieshouse.CompaniesHouseStreamIndexer;
import com.frc.codex.clients.companieshouse.CompaniesHouseStreamListener;
import com.frc.codex.clients.companieshouse.FilingFormat;
import com.frc.codex.clients.companieshouse.LocalArchiveScanner;
import com.frc.codex.clients.fca.FcaClient;
import com.frc.codex.clients.fca.FcaFiling;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.fulltext.FullTextSearchService;
import com.frc.codex.indexer.Indexer;
import com.frc.codex.indexer.IndexerJob;
import com.frc.codex.indexer.LambdaManager;
import com.frc.codex.indexer.MetricManager;
import com.frc.codex.indexer.QueueManager;
import com.frc.codex.indexer.UploadIndexer;
import com.frc.codex.model.ArchiveType;
import com.frc.codex.model.Company;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingPayload;
import com.frc.codex.model.FilingResultRequest;
import com.frc.codex.model.FilingStatus;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.LocalArchiveSettings;
import com.frc.codex.model.NewFilingRequest;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.model.companieshouse.CompaniesHouseArchive;
import com.frc.codex.properties.FilingIndexProperties;

import jakarta.annotation.PreDestroy;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

@Component
@Profile("application")
public class IndexerImpl implements Indexer {
	private static final Logger LOG = LoggerFactory.getLogger(IndexerImpl.class);
	private static final int COMPANY_DATA_UPSERT_BATCH_SIZE = 5000;
	private static final int COMPANY_DATA_UNLIMITED_QUEUE_BATCH_SIZE = 5000;
	private static final long DEFAULT_CH_METADATA_REQUEST_DELAY_MS = 2_000L;
	private final CompaniesHouseCompaniesIndexer companiesHouseCompaniesIndexer;
	private final CompaniesHouseClient companiesHouseClient;
	private final CompaniesHouseHistoryClient companiesHouseHistoryClient;
	private final CompaniesHouseStreamIndexer companiesHouseStreamIndexer;
	private final CompaniesHouseStreamListener companiesHouseStreamListener;
	private final DatabaseManager databaseManager;
	private final FcaClient fcaClient;
	private final FullTextSearchService fullTextSearchService;
	private final List<IndexerJob> jobs;
	private final LambdaManager lambdaManager;
	private final MetricManager metricManager;
	private final FilingIndexProperties properties;
	private final QueueManager queueManager;
	private final UploadIndexer uploadIndexer;

	private final Pattern companiesHouseFilenamePattern;
	private final LocalArchiveIngester localArchiveIngester;
	private final AtomicBoolean localArchiveIngestRunning = new AtomicBoolean(false);
	private final Map<RegistryCode, Instant> metadataCooldownUntil = new EnumMap<>(RegistryCode.class);
	private final long chMetadataRequestDelayMs;
	private long nextChMetadataRequestAtMs = 0L;
	private Date fcaSessionLastStartedDate;
	private Date fcaSessionLastEndedDate;

	public IndexerImpl(
			CompaniesHouseClient companiesHouseClient,
			CompaniesHouseCompaniesIndexer companiesHouseCompaniesIndexer,
			CompaniesHouseHistoryClient companiesHouseHistoryClient,
			CompaniesHouseStreamIndexer companiesHouseStreamIndexer,
			CompaniesHouseStreamListener companiesHouseStreamListener,
			DatabaseManager databaseManager,
			FcaClient fcaClient,
			FilingIndexProperties properties,
			LambdaManager lambdaManager,
			MetricManager metricManager,
			QueueManager queueManager,
			UploadIndexer uploadIndexer
	) {
		this(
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
				0L
		);
	}

	@Autowired
	public IndexerImpl(
			CompaniesHouseClient companiesHouseClient,
			CompaniesHouseCompaniesIndexer companiesHouseCompaniesIndexer,
			CompaniesHouseHistoryClient companiesHouseHistoryClient,
			CompaniesHouseStreamIndexer companiesHouseStreamIndexer,
			CompaniesHouseStreamListener companiesHouseStreamListener,
			DatabaseManager databaseManager,
			FcaClient fcaClient,
			FilingIndexProperties properties,
			LambdaManager lambdaManager,
			MetricManager metricManager,
			QueueManager queueManager,
			UploadIndexer uploadIndexer,
			FullTextSearchService fullTextSearchService
	) {
		this(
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
				fullTextSearchService,
				DEFAULT_CH_METADATA_REQUEST_DELAY_MS
		);
	}

	IndexerImpl(
			CompaniesHouseClient companiesHouseClient,
			CompaniesHouseCompaniesIndexer companiesHouseCompaniesIndexer,
			CompaniesHouseHistoryClient companiesHouseHistoryClient,
			CompaniesHouseStreamIndexer companiesHouseStreamIndexer,
			CompaniesHouseStreamListener companiesHouseStreamListener,
			DatabaseManager databaseManager,
			FcaClient fcaClient,
			FilingIndexProperties properties,
			LambdaManager lambdaManager,
			MetricManager metricManager,
			QueueManager queueManager,
			UploadIndexer uploadIndexer,
			FullTextSearchService fullTextSearchService,
			long chMetadataRequestDelayMs
	) {
		this.companiesHouseClient = companiesHouseClient;
		this.companiesHouseCompaniesIndexer = companiesHouseCompaniesIndexer;
		this.companiesHouseHistoryClient = companiesHouseHistoryClient;
		this.companiesHouseStreamIndexer = companiesHouseStreamIndexer;
		this.companiesHouseStreamListener = companiesHouseStreamListener;
		this.databaseManager = databaseManager;
		this.fcaClient = fcaClient;
		this.fullTextSearchService = fullTextSearchService;
		this.lambdaManager = lambdaManager;
		this.metricManager = metricManager;
		this.properties = properties;
		this.queueManager = queueManager;
		this.uploadIndexer = uploadIndexer;
		this.chMetadataRequestDelayMs = Math.max(0L, chMetadataRequestDelayMs);
		this.companiesHouseFilenamePattern = Pattern.compile(
				"Prod\\d+_\\d+_([a-zA-Z0-9]+)_(\\d{8})\\..*"
		);
		this.localArchiveIngester = new LocalArchiveIngester(
				databaseManager,
				fullTextSearchService,
				properties
		);
		this.jobs = List.of(
				companiesHouseCompaniesIndexer,
				companiesHouseStreamIndexer,
				companiesHouseStreamListener,
				this.uploadIndexer
		);
	}

	@PreDestroy
	public void shutdown() {
		this.localArchiveIngester.close();
	}

	public String getStatus() {
		boolean healthy = jobs.stream().allMatch(IndexerJob::isHealthy);
		boolean fcaEnabled = databaseManager.isFcaFilingsEnabled();
		return String.format("""
						Indexer Status: %s
						%s
						FCA: %s
						\tLast started: %s
						\tLast finished: %s""",
				healthy ? "Healthy" : "Unhealthy",
				String.join("\n", jobs.stream().map(IndexerJob::getStatus).toList()),
				fcaEnabled ? "Enabled" : "Disabled",
				fcaSessionLastStartedDate,
				fcaSessionLastEndedDate
		);
	}

	/*
	 * Indexes Companies House filings from captured filing stream events.
	 * Processes in batches to allow for other tasks to run.
	 */
	@Scheduled(initialDelay = 30, fixedDelay = 30, timeUnit = TimeUnit.SECONDS)
	public void indexCompaniesHouseFilings() throws IOException {
		Supplier<Boolean> continueCallback = () -> {
			if (!companiesHouseClient.isEnabled()) {
				LOG.info("Cannot index from Companies House stream. Companies House client is disabled.");
				return false;
			}
			return !databaseManager.checkRegistryLimit(RegistryCode.COMPANIES_HOUSE, properties.filingLimitCompaniesHouse());
		};
		companiesHouseStreamIndexer.run(continueCallback);
	}

	/*
	 * Captures Companies House filing stream events for later processing.
	 * Runs continuously as long as HTTP connection remains open.
	 * If the connection closes, resumes after one minute.
	 * One scheduler thread is effectively dedicated to this task.
	 */
	@Scheduled(initialDelay = 1, fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
	public void listenToCompaniesHouseFilingsStream() throws IOException {
		Supplier<Boolean> continueCallback = () -> {
			if (!companiesHouseClient.isEnabled()) {
				LOG.info("Cannot listen to Companies House stream. Companies House client is disabled.");
				return false;
			}
			return !databaseManager.checkRegistryLimit(RegistryCode.COMPANIES_HOUSE, properties.filingLimitCompaniesHouse());
		};
		companiesHouseStreamListener.run(continueCallback);
	}

	/*
	 * Indexes Companies House filings from local companies index.
	 */
	@Scheduled(initialDelay = 90, fixedDelay = 60, timeUnit = TimeUnit.SECONDS)
	public void indexFilingsFromCompaniesIndex() throws IOException {
		Supplier<Boolean> continueCallback = () -> {
			if (!companiesHouseClient.isEnabled()) {
				LOG.info("Cannot index filings from companies index: Companies House client is disabled.");
				return false;
			}
			return !databaseManager.checkRegistryLimit(RegistryCode.COMPANIES_HOUSE, properties.filingLimitCompaniesHouse());
		};
		companiesHouseCompaniesIndexer.run(continueCallback);
	}

	/*
	 * Indexes filings from uploaded CSVs.
	 */
	@Scheduled(initialDelay = 60, fixedDelay = 60, timeUnit = TimeUnit.SECONDS)
	public void indexFilingsFromUploads() throws IOException {
		LOG.info("Starting indexing from uploads.");
		Supplier<Boolean> continueCallback = () -> true; // CSV uploads circumvent the filing limit.
		uploadIndexer.run(continueCallback);
		LOG.info("Completed indexing from uploads.");
	}

	/*
	 * Processes a Companies House archive by downloading it and index known companies by
	 * extracting company numbers from the contained filenames.
	 * Returns true if the archive was processed successfully or doesn't need processing.
	 */
	private boolean processCompaniesHouseArchive(
			URI uri,
			ArchiveType archiveType,
			Set<String> existingCompanyNumbers,
			Set<String> processedArchiveFilenames
	) {
		if (databaseManager.checkCompaniesLimit(properties.unprocessedCompaniesLimit())) {
			return false;
		}
		String filename = new File(uri.getPath()).getName();
		if (processedArchiveFilenames.contains(filename) || databaseManager.companiesHouseArchiveExists(filename)) {
			LOG.debug("Skipping existing CH archive: {}", uri);
			return true;
		}
		Path tempFile;
		try {
			tempFile = Files.createTempFile(filename, ".zip");
		} catch (IOException e) {
			LOG.error("Failed to create temporary file", e);
			return false;
		}
		try (Closeable ignored = () -> Files.deleteIfExists(tempFile)) {
			return processCompaniesHouseArchiveUsingTempFile(
					uri,
					archiveType,
					filename,
					tempFile,
					existingCompanyNumbers,
					processedArchiveFilenames
			);
		} catch (IOException e) {
			LOG.error("Failed to delete temporary file: {}", tempFile, e);
			return false;
		}
	}

	private boolean processCompaniesHouseArchiveUsingTempFile(
			URI uri,
			ArchiveType archiveType,
			String filename,
			Path tempFile,
			Set<String> existingCompanyNumbers,
			Set<String> processedArchiveFilenames
	) {
		LOG.info("Downloading archive: {}", uri);
		try {
			this.companiesHouseHistoryClient.downloadArchive(uri, tempFile);
		} catch (IOException e) {
			LOG.error("Failed to download archive: {}", uri, e);
			return false;
		}
		LOG.info("Downloaded archive: {}", tempFile);

		return processCompaniesHouseArchiveZipFile(
				uri,
				archiveType,
				filename,
				tempFile,
				existingCompanyNumbers,
				processedArchiveFilenames
		);
	}

	private boolean processCompaniesHouseArchiveZipFile(
			URI uri,
			ArchiveType archiveType,
			String filename,
			Path zipPath,
			Set<String> existingCompanyNumbers,
			Set<String> processedArchiveFilenames
	) {
		List<String> arcnames;
		try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
			arcnames = zipFile.stream()
					.map(ZipEntry::getName)
					.sorted()
					.toList();
		} catch (Exception e) {
			LOG.error("Failed to get arcnames for archive: {}", uri, e);
			return false;
		}
		LOG.info("Found arcnames: {}", arcnames.size());

		// Example: Prod223_3785_13056435_20240331.html
		for (String arcname : arcnames) {
			Matcher matcher = companiesHouseFilenamePattern.matcher(arcname);
			if (!matcher.matches()) {
				LOG.warn("Found invalid archive entry in {}: {}", uri, arcname);
				continue;
			}
			String companyNumber = matcher.group(1);
			if (existingCompanyNumbers.contains(companyNumber)) {
				if (archiveType.isResetsCompany()) {
					String documentDateStr = matcher.group(2);
					DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd");
					LocalDate documentDate = LocalDate.parse(documentDateStr, formatter);
					ImportCutoffSettings cutoffSettings = databaseManager.getImportCutoffSettings();
					if (cutoffSettings != null && cutoffSettings.isDocumentDateExcluded(documentDate)) {
						LOG.debug("Skipped reset for company {}, document date {} is before import cutoff.", companyNumber, documentDate);
						continue;
					}
					Filing existingFiling = databaseManager.getFiling(companyNumber, documentDate);
					if (existingFiling == null) {
						databaseManager.resetCompany(companyNumber);
						LOG.info("Reset company {}.", companyNumber);
						continue;
					}
					LOG.debug("Skipped reset, found filing matching company number {} and document date {}.", companyNumber, documentDate);
				}
				LOG.debug("Skipping existing company: {}", companyNumber);
				continue;
			}
			Company company = Company.builder()
					.companyNumber(companyNumber)
					.build();
			databaseManager.createCompany(company);
			LOG.debug("Created company {}.", companyNumber);
			existingCompanyNumbers.add(companyNumber);
		}
		CompaniesHouseArchive archive = CompaniesHouseArchive.builder()
				.filename(filename)
				.uri(uri)
				.archiveType(archiveType.getCode())
				.build();
		databaseManager.createCompaniesHouseArchive(archive);
		processedArchiveFilenames.add(filename);
		LOG.info("Completed archive: {}", filename);
		return true;
	}

	@Scheduled(initialDelay = 20, fixedDelay = 60, timeUnit = TimeUnit.SECONDS)
	public void ingestLocalCompaniesHouseArchives() {
		ingestLocalCompaniesHouseArchives(new HashSet<>());
	}

	private void ingestLocalCompaniesHouseArchives(Set<String> processedArchiveFilenames) {
		if (!localArchiveIngestRunning.compareAndSet(false, true)) {
			return;
		}
		try {
			LocalArchiveSettings localArchiveSettings = databaseManager.getLocalArchiveSettings();
			if (localArchiveSettings == null || !localArchiveSettings.isActive()) {
				return;
			}
			if (databaseManager.checkRegistryLimit(RegistryCode.COMPANIES_HOUSE, properties.filingLimitCompaniesHouse())) {
				return;
			}
			Path rootDirectory = Path.of(localArchiveSettings.directoryPath().trim()).toAbsolutePath().normalize();
			List<LocalArchiveScanner.LocalArchiveFile> localArchives =
					LocalArchiveScanner.findArchiveFiles(localArchiveSettings.directoryPath());
			for (LocalArchiveScanner.LocalArchiveFile localArchive : localArchives) {
				LocalArchiveIngester.ArchiveResult result = localArchiveIngester.ingestArchive(
						localArchive,
						rootDirectory,
						processedArchiveFilenames
				);
				if (result == LocalArchiveIngester.ArchiveResult.STOPPED_AT_LIMIT
						|| result == LocalArchiveIngester.ArchiveResult.STOPPED_DISABLED) {
					return;
				}
			}
		} finally {
			localArchiveIngestRunning.set(false);
		}
	}

	@Scheduled(initialDelay = 5, fixedDelay = 30, timeUnit = TimeUnit.MINUTES)
	public void indexCompaniesFromCompaniesHouseArchives() {
		var processedArchiveFilenames = new HashSet<String>();
		LocalArchiveSettings localArchiveSettings = databaseManager.getLocalArchiveSettings();
		boolean localArchivesActive = localArchiveSettings != null && localArchiveSettings.isActive();

		if (localArchivesActive) {
			ingestLocalCompaniesHouseArchives(processedArchiveFilenames);
		}

		if (!properties.enableIndexingDailyArchives() &&
				!properties.enableIndexingMonthlyArchives() &&
				!properties.enableIndexingArchiveArchives() &&
				!properties.enableIndexingCompanyData()
		) {
			return;
		}

		if (properties.enableIndexingCompanyData()) {
			ingestCompaniesHouseCompanyData(processedArchiveFilenames);
		}

		if (!properties.enableIndexingDailyArchives() &&
				!properties.enableIndexingMonthlyArchives() &&
				!properties.enableIndexingArchiveArchives()
		) {
			return;
		}

		if (databaseManager.checkCompaniesLimit(properties.unprocessedCompaniesLimit())) {
			return;
		}

		var existingCompanyNumbers = new HashSet<String>(databaseManager.getCompaniesCompanyNumbers());
		List<URI> downloadLinks;
		if (properties.enableIndexingDailyArchives()) {
			downloadLinks = companiesHouseHistoryClient.getDailyDownloadLinks();
			for (URI uri : downloadLinks) {
				if (!processCompaniesHouseArchive(uri, ArchiveType.DAILY, existingCompanyNumbers, processedArchiveFilenames)) {
					return;
				}
			}
		}
		if (properties.enableIndexingMonthlyArchives()) {
			downloadLinks = companiesHouseHistoryClient.getMonthlyDownloadLinks();
			for (URI uri : downloadLinks) {
				if (!processCompaniesHouseArchive(uri, ArchiveType.MONTHLY, existingCompanyNumbers, processedArchiveFilenames)) {
					return;
				}
			}
		}
		if (properties.enableIndexingArchiveArchives()) {
			downloadLinks = companiesHouseHistoryClient.getArchiveDownloadLinks();
			for (URI uri : downloadLinks) {
				if (!processCompaniesHouseArchive(uri, ArchiveType.ARCHIVE, existingCompanyNumbers, processedArchiveFilenames)) {
					return;
				}
			}
		}
	}

	private void ingestCompaniesHouseCompanyData(Set<String> processedArchiveFilenames) {
		List<URI> downloadLinks = companiesHouseHistoryClient.getCompanyDataDownloadLinks();
		for (URI uri : downloadLinks) {
			if (!processCompanyDataArchive(uri, processedArchiveFilenames)) {
				break;
			}
		}
		int limit = properties.unprocessedCompaniesLimit();
		int maxToQueue;
		if (limit < 0) {
			maxToQueue = COMPANY_DATA_UNLIMITED_QUEUE_BATCH_SIZE;
		} else {
			long incomplete = databaseManager.getIncompleteCompaniesCount();
			long remaining = limit - incomplete;
			if (remaining <= 0) {
				return;
			}
			maxToQueue = (int) Math.min(remaining, COMPANY_DATA_UNLIMITED_QUEUE_BATCH_SIZE);
		}
		int queued = databaseManager.queueLiveCompaniesForIndexing(
				maxToQueue,
				databaseManager.getImportCutoffSettings()
		);
		if (queued > 0) {
			LOG.info("Queued {} live companies from Free Company Data Product for filing history indexing.", queued);
		}
	}

	private boolean processCompanyDataArchive(URI uri, Set<String> processedArchiveFilenames) {
		String filename = new File(uri.getPath()).getName();
		if (processedArchiveFilenames.contains(filename) || databaseManager.companiesHouseArchiveExists(filename)) {
			LOG.debug("Skipping existing CH company data archive: {}", uri);
			return true;
		}
		Path tempFile;
		try {
			tempFile = Files.createTempFile(filename, ".zip");
		} catch (IOException e) {
			LOG.error("Failed to create temporary file for company data archive", e);
			return false;
		}
		try (Closeable ignored = () -> Files.deleteIfExists(tempFile)) {
			LOG.info("Downloading company data archive: {}", uri);
			try {
				companiesHouseHistoryClient.downloadArchive(uri, tempFile);
			} catch (IOException e) {
				LOG.error("Failed to download company data archive: {}", uri, e);
				return false;
			}
			LocalDate snapshotDate = BasicCompanyDataParser.extractSnapshotDate(filename, LocalDate.now());
			long count = BasicCompanyDataParser.parseZip(
					tempFile,
					snapshotDate,
					COMPANY_DATA_UPSERT_BATCH_SIZE,
					databaseManager::upsertLiveCompanies
			);
			CompaniesHouseArchive archive = CompaniesHouseArchive.builder()
					.filename(filename)
					.uri(uri)
					.archiveType(ArchiveType.COMPANY_DATA.getCode())
					.build();
			databaseManager.createCompaniesHouseArchive(archive);
			processedArchiveFilenames.add(filename);
			LOG.info("Completed company data archive {} (snapshot {}): {} live companies upserted.",
					filename, snapshotDate, count);
			return true;
		} catch (Exception e) {
			LOG.error("Failed to process company data archive {}: {}", uri, e.getMessage(), e);
			return false;
		}
	}

	/*
	 * Indexes FCA filings.
	 * Runs hourly, taking only a few seconds.
	 * Can share a scheduler thread with other tasks.
	 */
	@Scheduled(initialDelay = 1, fixedDelay = 60, timeUnit = TimeUnit.MINUTES)
	public void indexFca() {
		// TODO: Implement as IndexerJob
		if (!databaseManager.isFcaFilingsEnabled()) {
			LOG.info("Skipping FCA indexing because FCA filings are disabled.");
			return;
		}
		fcaSessionLastStartedDate = new Date();
		LOG.info("Starting FCA indexing at {}", fcaSessionLastStartedDate);
		if (databaseManager.checkRegistryLimit(RegistryCode.FCA, properties.filingLimitFca())) {
			return;
		}
		LocalDateTime fcaStartDate = null;
		// Negative `fcaStartDate` value causes full scan of index.
		// Positive value adds overlap to avoid missed filings due to FCA entries being added out
		// of `submission-date` order.
		if (properties.fcaPastDays() >= 0) {
			fcaStartDate = databaseManager
					.getLatestFcaFilingDate(LocalDateTime.now());
			fcaStartDate = fcaStartDate.minusDays(this.properties.fcaPastDays());
		}
		ImportCutoffSettings cutoffSettings = databaseManager.getImportCutoffSettings();
		if (cutoffSettings != null && cutoffSettings.isActive()) {
			LocalDateTime cutoffStart = cutoffSettings.cutoffStartOfDay();
			if (fcaStartDate == null || fcaStartDate.isBefore(cutoffStart)) {
				fcaStartDate = cutoffStart;
			}
		}
		List<FcaFiling> filings = fcaClient.fetchAllSinceDate(fcaStartDate);
		for (FcaFiling filing : filings) {
			if (!databaseManager.isFcaFilingsEnabled()) {
				LOG.info("Stopping FCA indexing because FCA filings were disabled.");
				break;
			}
			NewFilingRequest newFilingRequest = NewFilingRequest.builder()
					.companyName(filing.companyName())
					.companyNumber(filing.lei())
					.documentDate(filing.documentDate())
					.downloadUrl(filing.downloadUrl())
					.externalFilingId(filing.sequenceId())
					.externalViewUrl(filing.infoUrl())
					.filingDate(filing.submittedDate())
					.format(FilingFormat.ZIP.getFormat())
					.registryCode(RegistryCode.FCA.getCode())
					.build();
			ImportCutoffSettings currentCutoff = databaseManager.getImportCutoffSettings();
			if (currentCutoff != null && currentCutoff.isExcluded(newFilingRequest)) {
				LOG.debug("Skipping FCA filing before import cutoff: {}", filing.downloadUrl());
				continue;
			}
			if (databaseManager.filingExists(newFilingRequest.getRegistryCode(), newFilingRequest.getExternalFilingId())) {
				LOG.info("Skipping existing FCA filing: {}", filing.downloadUrl());
				continue;
			}
			if (databaseManager.checkRegistryLimit(RegistryCode.FCA, properties.filingLimitFca())) {
				break;
			}
			UUID filingId = databaseManager.createFiling(newFilingRequest);
			LOG.info("Created FCA filing for {}: {}", filing.downloadUrl(), filingId);
		}
		fcaSessionLastEndedDate = new Date();
		LOG.info("Completed FCA indexing at {}", fcaSessionLastEndedDate);
	}

	@Scheduled(initialDelay = 10, fixedDelay = 10, timeUnit = TimeUnit.SECONDS)
	public void preprocessFcaViaLambda() throws InterruptedException {
		int concurrency = properties.lambdaPreprocessingConcurrency();
		if (concurrency < 1) {
			return;
		}
		int batchSize = Math.max(concurrency * 4, 20);
		Queue<Filing> fcaQueue = new LinkedList<>();
		boolean fcaExhausted = false;
		Set<UUID> inFlight = new HashSet<>();
		Set<UUID> failedThisRun = new HashSet<>();
		@SuppressWarnings("unchecked")
		CompletableFuture<InvokeResponse>[] futures = new CompletableFuture[concurrency];
		UUID[] slotFilingIds = new UUID[concurrency];
		String[] slotRegistries = new String[concurrency];
		while (true) {
			for (int i = 0; i < futures.length; i++) {
				CompletableFuture<InvokeResponse> future = futures[i];
				if (future != null && future.isDone()) {
					UUID filingId = slotFilingIds[i];
					String slotRegistry = slotRegistries[i];
					futures[i] = null;
					slotFilingIds[i] = null;
					slotRegistries[i] = null;
					inFlight.remove(filingId);
					InvokeResponse response;
					try {
						response = future.get();
					} catch (ExecutionException e) {
						LOG.error("Metadata-only indexing via Lambda encountered an exception for filing {}.", filingId, e);
						failedThisRun.add(filingId);
						continue;
					}
					FilingResultRequest result = lambdaManager.parseResult(response);
					if (result == null) {
						failedThisRun.add(filingId);
						continue;
					}
					if (!result.isSuccess()) {
						LOG.warn("Metadata-only indexing failed for filing {}: {}", filingId, result.getError());
						if (isRateLimitOrForbiddenError(result.getError())) {
							triggerMetadataCooldown(slotRegistry, result.getError());
						}
						failedThisRun.add(filingId);
						continue;
					}
					if (!filingId.equals(result.getFilingId())) {
						LOG.warn("Metadata-only result filingId {} did not match requested filingId {}.", result.getFilingId(), filingId);
						failedThisRun.add(filingId);
						continue;
					}
					LOG.info("Completed metadata-only indexing of filing via Lambda: {}", result.getFilingId());
					databaseManager.applyFilingResult(result);
					if (result.getFullText() != null && fullTextSearchService != null && fullTextSearchService.isEnabled()) {
						try {
							Filing updatedFiling = databaseManager.getFiling(filingId);
							if (updatedFiling != null) {
								fullTextSearchService.indexFiling(updatedFiling, result.getFullText());
								databaseManager.markFullTextIndexed(filingId);
							}
						} catch (Exception e) {
							LOG.warn("Failed to index full text for filing {} during metadata pass (will retry in backfill): {}",
									filingId, e.getMessage());
						}
					}
				}
			}
			for (int i = 0; i < futures.length; i++) {
				if (futures[i] != null) {
					continue;
				}
				Filing filing = null;
				if (!isMetadataInCooldown(RegistryCode.COMPANIES_HOUSE)) {
					filing = nextFilingNeedingMetadata(
							RegistryCode.COMPANIES_HOUSE,
							batchSize,
							inFlight,
							failedThisRun
					);
				}
				if (filing == null) {
					if (databaseManager.isFcaFilingsEnabled() && !isMetadataInCooldown(RegistryCode.FCA)) {
						filing = pollNextFcaFiling(fcaQueue, inFlight, failedThisRun);
						if (filing == null && !fcaExhausted) {
							int fetchLimit = batchSize + inFlight.size() + failedThisRun.size();
							List<Filing> fetchedFca = databaseManager.getFilingsNeedingMetadata(
									RegistryCode.FCA,
									fetchLimit
							);
							for (Filing candidate : fetchedFca) {
								UUID id = candidate.getFilingId();
								if (!inFlight.contains(id) && !failedThisRun.contains(id)) {
									fcaQueue.add(candidate);
								}
							}
							if (fetchedFca.size() < fetchLimit) {
								fcaExhausted = true;
							}
							filing = fcaQueue.poll();
						}
					} else {
						fcaQueue.clear();
						fcaExhausted = true;
					}
				}
				if (filing == null) {
					continue;
				}
				if (RegistryCode.COMPANIES_HOUSE.getCode().equalsIgnoreCase(filing.getRegistryCode())) {
					paceCompaniesHouseMetadataRequest();
				}
				// Invoke the Lambda function in lightweight metadata-only mode (also extracting full text if enabled).
				boolean includeFullText = fullTextSearchService != null && fullTextSearchService.isEnabled();
				LOG.info("Started metadata-only indexing of {} filing via Lambda: {}", filing.getRegistryCode(), filing.getFilingId());
				futures[i] = lambdaManager.invokeAsync(new FilingPayload(
						filing.getFilingId(),
						filing.getDownloadUrl(),
						filing.getFormat(),
						filing.getRegistryCode(),
						true,
						includeFullText,
						false
				));
				slotFilingIds[i] = filing.getFilingId();
				slotRegistries[i] = filing.getRegistryCode();
				inFlight.add(filing.getFilingId());
			}
			if (Arrays.stream(futures).allMatch(Objects::isNull)) {
				break;
			}
			Thread.sleep(200);
		}
	}

	private void paceCompaniesHouseMetadataRequest() throws InterruptedException {
		if (chMetadataRequestDelayMs <= 0L) {
			return;
		}
		long now = System.currentTimeMillis();
		long waitMs = nextChMetadataRequestAtMs - now;
		if (waitMs > 0L) {
			Thread.sleep(waitMs);
		}
		nextChMetadataRequestAtMs = System.currentTimeMillis() + chMetadataRequestDelayMs;
	}

	private boolean isMetadataInCooldown(RegistryCode registryCode) {
		Instant until = metadataCooldownUntil.get(registryCode);
		return until != null && Instant.now().isBefore(until);
	}

	private void triggerMetadataCooldown(String registryCodeStr, String errorMsg) {
		for (RegistryCode code : RegistryCode.values()) {
			if (code.getCode().equalsIgnoreCase(registryCodeStr)) {
				Instant until = Instant.now().plus(Duration.ofMinutes(15));
				metadataCooldownUntil.put(code, until);
				LOG.warn("Upstream returned rate-limit/forbidden error for {} ({}); pausing metadata-only indexing for {} until {}.",
						code, errorMsg, code, until);
				return;
			}
		}
	}

	private boolean isRateLimitOrForbiddenError(String errorMsg) {
		if (errorMsg == null) {
			return false;
		}
		return errorMsg.contains("403 ") || errorMsg.contains("429 ")
				|| errorMsg.contains("Forbidden") || errorMsg.contains("Too Many Requests");
	}

	private Filing nextFilingNeedingMetadata(
			RegistryCode registryCode,
			int batchSize,
			Set<UUID> inFlight,
			Set<UUID> failedThisRun
	) {
		int fetchLimit = batchSize + inFlight.size() + failedThisRun.size();
		List<Filing> pending = databaseManager.getFilingsNeedingMetadata(registryCode, fetchLimit);
		for (Filing candidate : pending) {
			UUID id = candidate.getFilingId();
			if (!inFlight.contains(id) && !failedThisRun.contains(id)) {
				return candidate;
			}
		}
		return null;
	}

	private Filing pollNextFcaFiling(
			Queue<Filing> fcaQueue,
			Set<UUID> inFlight,
			Set<UUID> failedThisRun
	) {
		while (!fcaQueue.isEmpty()) {
			Filing candidate = fcaQueue.poll();
			UUID id = candidate.getFilingId();
			if (!inFlight.contains(id) && !failedThisRun.contains(id)) {
				return candidate;
			}
		}
		return null;
	}

	/*
	 * Retrieves messages from the results queue and applies them to the database.
	 * Reruns after a delay of 20 seconds.
	 * Can share a scheduler thread with other tasks.
	 */
	@Scheduled(fixedDelay = 20, timeUnit = TimeUnit.SECONDS)
	public void processResults() {
		if (!properties.enablePreprocessing()) {
			return;
		}
		LOG.info("Starting to process results.");
		queueManager.processResults((FilingResultRequest filingResultRequest) -> {
			try {
				LOG.info("Applying filing result: {}", filingResultRequest);
				databaseManager.applyFilingResult(filingResultRequest);
				if (fullTextSearchService != null && fullTextSearchService.isConfigured()) {
					Filing updatedFiling = databaseManager.getFiling(filingResultRequest.getFilingId());
					if (updatedFiling != null) {
						fullTextSearchService.syncFilingMetadata(updatedFiling);
					}
				}
				return true;
			} catch (Exception e) {
				LOG.error("Failed to process result: {}", filingResultRequest.getFilingId(), e);
				return false;
			}
		});
	}

	/*
	 * Retrieves pending filings from the database and adds them to the job queue.
	 * Reruns after a delay of 20 seconds.
	 * Can share a scheduler thread with other tasks.
	 */
	@Scheduled(initialDelay = 5, fixedDelay = 20, timeUnit = TimeUnit.SECONDS)
	public void queueJobs() {
		if (!properties.enablePreprocessing()) {
			return;
		}
		LOG.info("Starting to queue jobs.");
		List<Filing> filings = databaseManager.isFcaFilingsEnabled()
				? databaseManager.getFilingsByStatus(FilingStatus.PENDING)
				: databaseManager.getFilingsByStatus(FilingStatus.PENDING, RegistryCode.COMPANIES_HOUSE);
		LOG.info("Pending filings: {}", filings.size());
		queueManager.addJobs(filings, (Filing filing) -> {
			databaseManager.updateFilingStatus(filing.getFilingId(), FilingStatus.QUEUED.toString());
		});
	}

	/*
	 * Calculates and uploads metrics on an approximate one-minute interval
	 */
	@Scheduled(initialDelay = 30, fixedDelay = 60, timeUnit = TimeUnit.SECONDS)
	public void uploadMetrics() {
		metricManager.uploadMetrics();
	}
}
