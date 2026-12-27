package com.frc.codex.indexer.impl;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.frc.codex.clients.companieshouse.FilingFormat;
import com.frc.codex.clients.companieshouse.LocalArchiveFilingExtractor;
import com.frc.codex.clients.companieshouse.LocalArchiveScanner;
import com.frc.codex.clients.companieshouse.LocalArchiveUri;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.fulltext.FullTextSearchService;
import com.frc.codex.model.ExistingFilingSource;
import com.frc.codex.model.Filing;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.LocalArchiveFilingUpgrade;
import com.frc.codex.model.LocalArchiveSettings;
import com.frc.codex.model.NewFilingRequest;
import com.frc.codex.model.PreIndexedFiling;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.model.companieshouse.CompaniesHouseArchive;
import com.frc.codex.properties.FilingIndexProperties;

/**
 * Directly ingests Companies House filings from mounted local bulk ZIP archives
 * (extracting company name, taxonomy metadata, and optional full text in-process)
 * without making any Companies House API calls or queueing companies for API crawling.
 */
public class LocalArchiveIngester implements AutoCloseable {
	private static final Logger LOG = LoggerFactory.getLogger(LocalArchiveIngester.class);
	private static final int DEFAULT_CHUNK_SIZE = 250;
	private static final int PROGRESS_LOG_INTERVAL = 2_500;
	private static final int MAX_EXTERNAL_FILING_ID_LENGTH = 50;
	private static final DateTimeFormatter DOC_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd");
	private static final Pattern ENTRY_FILENAME_PATTERN = Pattern.compile(
			"Prod\\d+_\\d+_([a-zA-Z0-9]+)_(\\d{8})\\.([a-zA-Z0-9]+)$"
	);

	private final DatabaseManager databaseManager;
	private final FullTextSearchService fullTextSearchService;
	private final FilingIndexProperties properties;
	private final int chunkSize;
	private final ExecutorService parserPool;
	private final ExecutorService writerPool;

	public enum ArchiveResult {
		COMPLETED,
		SKIPPED_EXISTING,
		FAILED_CORRUPT,
		STOPPED_AT_LIMIT,
		STOPPED_DISABLED
	}

	private record CandidateEntry(
			String entryName,
			String companyNumber,
			LocalDate documentDate,
			String format,
			String externalFilingId
	) {
		String companyDocKey() {
			return companyNumber + "|" + documentDate;
		}
	}

	private record RawCandidate(CandidateEntry entry, byte[] bytes) { }

	private record ParsedCandidate(
			PreIndexedFiling preIndexedFiling,
			String plainText
	) { }

	private record UpgradeCandidate(CandidateEntry entry, ExistingFilingSource existing) { }

	private record RawUpgradeCandidate(UpgradeCandidate upgrade, byte[] bytes) { }

	private record ParsedUpgrade(
			LocalArchiveFilingUpgrade upgrade,
			String plainText
	) { }

	private record BatchWriteResult(int insertedCount, int upgradedCount) { }

	public LocalArchiveIngester(
			DatabaseManager databaseManager,
			FullTextSearchService fullTextSearchService,
			FilingIndexProperties properties
	) {
		this(databaseManager, fullTextSearchService, properties, DEFAULT_CHUNK_SIZE,
				Math.max(2, Runtime.getRuntime().availableProcessors()));
	}

	LocalArchiveIngester(
			DatabaseManager databaseManager,
			FullTextSearchService fullTextSearchService,
			FilingIndexProperties properties,
			int chunkSize,
			int workerThreads
	) {
		this.databaseManager = databaseManager;
		this.fullTextSearchService = fullTextSearchService;
		this.properties = properties;
		this.chunkSize = Math.max(1, chunkSize);
		AtomicInteger threadSeq = new AtomicInteger(1);
		this.parserPool = Executors.newFixedThreadPool(Math.max(1, workerThreads), r -> {
			Thread t = new Thread(r, "local-archive-parser-" + threadSeq.getAndIncrement());
			t.setDaemon(true);
			return t;
		});
		this.writerPool = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "local-archive-writer");
			t.setDaemon(true);
			return t;
		});
	}

	public ArchiveResult ingestArchive(
			LocalArchiveScanner.LocalArchiveFile localArchive,
			Path rootDirectory,
			Set<String> processedArchiveFilenames
	) {
		String filename = localArchive.filename();
		if (processedArchiveFilenames.contains(filename) || databaseManager.companiesHouseArchiveExists(filename)) {
			LOG.debug("Skipping existing local CH archive: {}", localArchive.path());
			return ArchiveResult.SKIPPED_EXISTING;
		}

		long remainingBudget = computeRemainingFilingBudget();
		if (remainingBudget == 0L) {
			return ArchiveResult.STOPPED_AT_LIMIT;
		}

		LOG.info("Starting direct local archive ingestion: {}", localArchive.path());
		long startMs = System.currentTimeMillis();
		long ingestedCount = 0L;
		long upgradedCount = 0L;
		long skippedCutoffCount = 0L;
		long skippedExistingCount = 0L;
		long nextProgressLogAt = PROGRESS_LOG_INTERVAL;

		ImportCutoffSettings cutoffSettings = databaseManager.getImportCutoffSettings();
		LocalDateTime fallbackFilingDate = LocalDateTime.now(ZoneOffset.UTC).withNano(0);
		LocalDateTime archiveFilingDate = LocalArchiveUri.deriveArchiveFilingDate(filename, fallbackFilingDate);

		List<CandidateEntry> candidates = new ArrayList<>();
		try (ZipFile zipFile = new ZipFile(localArchive.path().toFile())) {
			Enumeration<? extends ZipEntry> entries = zipFile.entries();
			while (entries.hasMoreElements()) {
				ZipEntry zipEntry = entries.nextElement();
				if (zipEntry.isDirectory()) {
					continue;
				}
				String entryName = zipEntry.getName();
				Matcher matcher = ENTRY_FILENAME_PATTERN.matcher(entryName);
				if (!matcher.matches()) {
					continue;
				}
				String format = mapExtensionToFormat(matcher.group(3));
				if (format == null) {
					continue;
				}
				String companyNumber = matcher.group(1);
				LocalDate documentDate;
				try {
					documentDate = LocalDate.parse(matcher.group(2), DOC_DATE_FORMAT);
				} catch (Exception e) {
					LOG.debug("Skipping archive entry with invalid date in {}: {}", filename, entryName);
					continue;
				}
				LocalDateTime entryFilingDate = deriveEntryFilingDate(archiveFilingDate, zipEntry, documentDate);
				if (cutoffSettings != null && cutoffSettings.isExcluded(entryFilingDate, documentDate.atStartOfDay())) {
					skippedCutoffCount++;
					continue;
				}
				String externalFilingId = buildExternalFilingId(entryName, companyNumber, matcher.group(2));
				candidates.add(new CandidateEntry(entryName, companyNumber, documentDate, format, externalFilingId));
			}

			LOG.info(
					"Scanned local archive {}: {} post-cutoff candidates ({} skipped by cutoff).",
					filename, candidates.size(), skippedCutoffCount
			);

			Set<String> seenInArchive = new HashSet<>();
			boolean hitLimit = false;
			boolean disabledMidRun = false;
			Boolean openSearchHealthy = null;
			Future<BatchWriteResult> pendingWrite = null;

			for (int offset = 0; offset < candidates.size(); offset += chunkSize) {
				LocalArchiveSettings currentLocalSettings = databaseManager.getLocalArchiveSettings();
				if (currentLocalSettings == null || !currentLocalSettings.isActive()) {
					LOG.info("Stopping local archive ingestion of {} because local archives were disabled.", filename);
					disabledMidRun = true;
					break;
				}

				if (remainingBudget == 0L) {
					LOG.info("Reached Companies House filing limit during local archive ingestion of {}; pausing.", filename);
					hitLimit = true;
					break;
				}

				int end = Math.min(offset + chunkSize, candidates.size());
				List<CandidateEntry> chunk = candidates.subList(offset, end);

				Set<String> chunkCompanies = new HashSet<>(chunk.size());
				for (CandidateEntry c : chunk) {
					chunkCompanies.add(c.companyNumber());
				}
				Map<String, ExistingFilingSource> existingSources =
						databaseManager.findExistingFilingSourcesByCompanyDocumentKey(
								RegistryCode.COMPANIES_HOUSE,
								chunkCompanies
						);

				List<CandidateEntry> toIngest = new ArrayList<>(chunk.size());
				List<UpgradeCandidate> toUpgrade = new ArrayList<>();
				for (CandidateEntry c : chunk) {
					String key = c.companyDocKey();
					if (!seenInArchive.add(key)) {
						skippedExistingCount++;
						continue;
					}
					ExistingFilingSource existing = existingSources.get(key);
					if (existing != null) {
						if (existing.canUpgradeToLocal()) {
							toUpgrade.add(new UpgradeCandidate(c, existing));
						} else {
							skippedExistingCount++;
						}
						continue;
					}
					if (remainingBudget > 0L && toIngest.size() >= remainingBudget) {
						hitLimit = true;
						break;
					}
					toIngest.add(c);
				}

				if (toIngest.isEmpty() && toUpgrade.isEmpty()) {
					if (hitLimit) {
						break;
					}
					continue;
				}

				// Re-check cutoff settings before persisting this chunk (cached in DatabaseManagerImpl)
				ImportCutoffSettings currentCutoff = databaseManager.getImportCutoffSettings();
				boolean extractFullText = fullTextSearchService != null && fullTextSearchService.isEnabled();
				if (extractFullText && openSearchHealthy == null) {
					openSearchHealthy = fullTextSearchService.isHealthy();
				}

				// Read raw entry bytes sequentially from the ZipFile
				List<RawCandidate> rawCandidates = new ArrayList<>(toIngest.size());
				for (CandidateEntry c : toIngest) {
					ZipEntry zipEntry = zipFile.getEntry(c.entryName());
					if (zipEntry == null) {
						continue;
					}
					LocalDateTime entryFilingDate = deriveEntryFilingDate(archiveFilingDate, zipEntry, c.documentDate());
					if (currentCutoff != null && currentCutoff.isExcluded(entryFilingDate, c.documentDate().atStartOfDay())) {
						skippedCutoffCount++;
						continue;
					}
					try (InputStream is = zipFile.getInputStream(zipEntry)) {
						rawCandidates.add(new RawCandidate(c, is.readAllBytes()));
					} catch (IOException e) {
						LOG.warn("Failed reading entry {} from local archive {}: {}", c.entryName(), filename, e.getMessage());
					}
				}

				// For upgrades of API-sourced filings, skip ZIP decompression completely when
				// metadata and (if enabled) full text are already indexed.
				List<ParsedUpgrade> parsedUpgrades = new ArrayList<>(toUpgrade.size());
				List<RawUpgradeCandidate> rawUpgrades = new ArrayList<>();
				for (UpgradeCandidate u : toUpgrade) {
					boolean needsFullTextForEntry = extractFullText && u.existing().needsFullText();
					boolean needsParsing = u.existing().needsMetadata() || needsFullTextForEntry;
					if (!needsParsing) {
						String localUri = LocalArchiveUri.build(rootDirectory, localArchive.path(), u.entry().entryName());
						parsedUpgrades.add(new ParsedUpgrade(
								new LocalArchiveFilingUpgrade(
										u.existing().filingId(),
										localUri,
										localUri,
										u.entry().format(),
										null,
										false,
										null,
										null,
										null,
										null,
										null
								),
								null
						));
						continue;
					}
					ZipEntry zipEntry = zipFile.getEntry(u.entry().entryName());
					if (zipEntry == null) {
						continue;
					}
					try (InputStream is = zipFile.getInputStream(zipEntry)) {
						rawUpgrades.add(new RawUpgradeCandidate(u, is.readAllBytes()));
					} catch (IOException e) {
						LOG.warn("Failed reading entry {} for local upgrade from {}: {}", u.entry().entryName(), filename, e.getMessage());
					}
				}

				if (rawCandidates.isEmpty() && parsedUpgrades.isEmpty() && rawUpgrades.isEmpty()) {
					if (hitLimit) {
						break;
					}
					continue;
				}

				// Parse metadata, company name, and optional plain text in parallel while the
				// previous chunk's DB + OpenSearch bulk write finishes concurrently.
				List<ParsedCandidate> parsed = rawCandidates.isEmpty()
						? List.of()
						: parseChunkInParallel(
								rawCandidates,
								rootDirectory,
								localArchive.path(),
								archiveFilingDate,
								extractFullText
						);
				if (!rawUpgrades.isEmpty()) {
					parsedUpgrades.addAll(parseUpgradesInParallel(
							rawUpgrades,
							rootDirectory,
							localArchive.path(),
							extractFullText
					));
				}

				// Drain previous async write before submitting the next one (bounds in-flight memory to 1 chunk)
				if (pendingWrite != null) {
					BatchWriteResult writeResult = awaitWrite(pendingWrite);
					ingestedCount += writeResult.insertedCount();
					upgradedCount += writeResult.upgradedCount();
					pendingWrite = null;
				}

				if (!parsed.isEmpty() || !parsedUpgrades.isEmpty()) {
					if (remainingBudget > 0L && !parsed.isEmpty()) {
						remainingBudget = Math.max(0L, remainingBudget - parsed.size());
					}
					final boolean shouldIndexOpenSearch = extractFullText && Boolean.TRUE.equals(openSearchHealthy);
					final List<ParsedCandidate> batchToInsert = parsed;
					final List<ParsedUpgrade> batchToUpgrade = parsedUpgrades;
					pendingWrite = writerPool.submit(() -> persistAndIndexBatch(
							batchToInsert,
							batchToUpgrade,
							shouldIndexOpenSearch,
							filename
					));
				}

				if (ingestedCount + upgradedCount >= nextProgressLogAt) {
					double elapsedSec = Math.max(0.001, (System.currentTimeMillis() - startMs) / 1000.0);
					LOG.info(
							"Local archive {} progress: ingested={}, upgradedToLocal={}, skippedExisting={}, rate={} filings/sec",
							filename, ingestedCount, upgradedCount, skippedExistingCount,
							String.format(Locale.ROOT, "%.1f", (ingestedCount + upgradedCount) / elapsedSec)
					);
					nextProgressLogAt += PROGRESS_LOG_INTERVAL;
				}

				if (hitLimit) {
					break;
				}
			}

			if (pendingWrite != null) {
				BatchWriteResult writeResult = awaitWrite(pendingWrite);
				ingestedCount += writeResult.insertedCount();
				upgradedCount += writeResult.upgradedCount();
			}

			if (disabledMidRun) {
				return ArchiveResult.STOPPED_DISABLED;
			}
			if (hitLimit) {
				double elapsedSec = Math.max(0.001, (System.currentTimeMillis() - startMs) / 1000.0);
				LOG.info(
						"Paused local archive {} at CH filing limit: ingested={}, upgradedToLocal={}, skippedExisting={}, elapsed={}s ({} filings/sec).",
						filename, ingestedCount, upgradedCount, skippedExistingCount,
						String.format(Locale.ROOT, "%.1f", elapsedSec),
						String.format(Locale.ROOT, "%.1f", (ingestedCount + upgradedCount) / elapsedSec)
				);
				return ArchiveResult.STOPPED_AT_LIMIT;
			}
		} catch (Exception e) {
			LOG.error("Failed to ingest local archive {}: {}", localArchive.path(), e.getMessage(), e);
			return ArchiveResult.FAILED_CORRUPT;
		}

		CompaniesHouseArchive archive = CompaniesHouseArchive.builder()
				.filename(filename)
				.uri(localArchive.path().toUri())
				.archiveType(localArchive.archiveType().getCode())
				.build();
		databaseManager.createCompaniesHouseArchive(archive);
		processedArchiveFilenames.add(filename);

		double elapsedSec = Math.max(0.001, (System.currentTimeMillis() - startMs) / 1000.0);
		LOG.info(
				"Completed direct local archive {}: ingested={}, upgradedToLocal={}, skippedExisting={}, skippedCutoff={}, elapsed={}s ({} filings/sec).",
				filename, ingestedCount, upgradedCount, skippedExistingCount, skippedCutoffCount,
				String.format(Locale.ROOT, "%.1f", elapsedSec),
				String.format(Locale.ROOT, "%.1f", (ingestedCount + upgradedCount) / elapsedSec)
		);
		return ArchiveResult.COMPLETED;
	}

	private List<ParsedUpgrade> parseUpgradesInParallel(
			List<RawUpgradeCandidate> rawUpgrades,
			Path rootDirectory,
			Path zipPath,
			boolean extractFullText
	) {
		List<Callable<ParsedUpgrade>> tasks = new ArrayList<>(rawUpgrades.size());
		for (RawUpgradeCandidate raw : rawUpgrades) {
			tasks.add(() -> parseOneUpgrade(raw, rootDirectory, zipPath, extractFullText));
		}
		List<ParsedUpgrade> results = new ArrayList<>(rawUpgrades.size());
		try {
			List<Future<ParsedUpgrade>> futures = parserPool.invokeAll(tasks);
			for (Future<ParsedUpgrade> future : futures) {
				try {
					ParsedUpgrade parsed = future.get();
					if (parsed != null) {
						results.add(parsed);
					}
				} catch (ExecutionException e) {
					LOG.warn("Failed parsing local archive entry for upgrade: {}",
							e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return results;
	}

	private ParsedUpgrade parseOneUpgrade(
			RawUpgradeCandidate raw,
			Path rootDirectory,
			Path zipPath,
			boolean extractFullText
	) {
		UpgradeCandidate u = raw.upgrade();
		boolean includeFullText = extractFullText && u.existing().needsFullText();
		LocalArchiveFilingExtractor.ExtractedFilingData extracted =
				LocalArchiveFilingExtractor.extract(raw.bytes(), u.entry().entryName(), includeFullText);
		String localUri = LocalArchiveUri.build(rootDirectory, zipPath, u.entry().entryName());
		LocalArchiveFilingUpgrade upgrade = new LocalArchiveFilingUpgrade(
				u.existing().filingId(),
				localUri,
				localUri,
				u.entry().format(),
				extracted.companyName(),
				u.existing().needsMetadata(),
				extracted.entityDormant(),
				extracted.accountingStandardsApplied(),
				extracted.accountsStatusAuditedOrUnaudited(),
				extracted.accountsType(),
				extracted.legalFormEntity()
		);
		return new ParsedUpgrade(upgrade, includeFullText ? extracted.plainText() : null);
	}

	private List<ParsedCandidate> parseChunkInParallel(
			List<RawCandidate> rawCandidates,
			Path rootDirectory,
			Path zipPath,
			LocalDateTime archiveFilingDate,
			boolean extractFullText
	) {
		List<Callable<ParsedCandidate>> tasks = new ArrayList<>(rawCandidates.size());
		for (RawCandidate raw : rawCandidates) {
			tasks.add(() -> parseOne(raw, rootDirectory, zipPath, archiveFilingDate, extractFullText));
		}
		List<ParsedCandidate> results = new ArrayList<>(rawCandidates.size());
		try {
			List<Future<ParsedCandidate>> futures = parserPool.invokeAll(tasks);
			for (Future<ParsedCandidate> future : futures) {
				try {
					ParsedCandidate parsed = future.get();
					if (parsed != null) {
						results.add(parsed);
					}
				} catch (ExecutionException e) {
					LOG.warn("Failed parsing local archive entry: {}", e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return results;
	}

	private ParsedCandidate parseOne(
			RawCandidate raw,
			Path rootDirectory,
			Path zipPath,
			LocalDateTime archiveFilingDate,
			boolean extractFullText
	) {
		CandidateEntry c = raw.entry();
		LocalArchiveFilingExtractor.ExtractedFilingData extracted =
				LocalArchiveFilingExtractor.extract(raw.bytes(), c.entryName(), extractFullText);

		String companyName = extracted.companyName();
		if (companyName == null || companyName.isBlank()) {
			companyName = "Company " + c.companyNumber();
		}
		String localUri = LocalArchiveUri.build(rootDirectory, zipPath, c.entryName());
		NewFilingRequest request = NewFilingRequest.builder()
				.companyName(companyName)
				.companyNumber(c.companyNumber())
				.documentDate(c.documentDate().atStartOfDay())
				.filingDate(archiveFilingDate)
				.format(c.format())
				.downloadUrl(localUri)
				.externalViewUrl(localUri)
				.externalFilingId(c.externalFilingId())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.build();

		PreIndexedFiling preIndexed = new PreIndexedFiling(
				request,
				extracted.entityDormant(),
				extracted.accountingStandardsApplied(),
				extracted.accountsStatusAuditedOrUnaudited(),
				extracted.accountsType(),
				extracted.legalFormEntity()
		);
		return new ParsedCandidate(preIndexed, extracted.plainText());
	}

	private long computeRemainingFilingBudget() {
		int limit = properties.filingLimitCompaniesHouse();
		if (limit < 0) {
			return -1L; // Unlimited
		}
		long currentCount = databaseManager.getRegistryCount(RegistryCode.COMPANIES_HOUSE);
		return Math.max(0L, limit - currentCount);
	}

	private static LocalDateTime deriveEntryFilingDate(
			LocalDateTime archiveFilingDate,
			ZipEntry zipEntry,
			LocalDate documentDate
	) {
		if (archiveFilingDate != null) {
			return archiveFilingDate;
		}
		if (zipEntry.getLastModifiedTime() != null) {
			return LocalDateTime.ofInstant(Instant.ofEpochMilli(zipEntry.getLastModifiedTime().toMillis()), ZoneOffset.UTC)
					.withNano(0);
		}
		return documentDate.atStartOfDay();
	}

	private static String mapExtensionToFormat(String ext) {
		if (ext == null) {
			return null;
		}
		return switch (ext.toLowerCase(Locale.ROOT)) {
			case "html", "xhtml", "htm" -> FilingFormat.XHTML.getFormat();
			case "zip" -> FilingFormat.ZIP.getFormat();
			case "xml" -> FilingFormat.XML.getFormat();
			default -> null;
		};
	}

	static String buildExternalFilingId(String entryName, String companyNumber, String docDateCompact) {
		int slash = Math.max(entryName.lastIndexOf('/'), entryName.lastIndexOf('\\'));
		String base = slash >= 0 ? entryName.substring(slash + 1) : entryName;
		int dot = base.lastIndexOf('.');
		String stem = dot > 0 ? base.substring(0, dot) : base;
		String candidate = "local:" + stem;
		if (candidate.length() <= MAX_EXTERNAL_FILING_ID_LENGTH) {
			return candidate;
		}
		return "local:" + companyNumber + ":" + docDateCompact;
	}

	private BatchWriteResult persistAndIndexBatch(
			List<ParsedCandidate> parsedInserts,
			List<ParsedUpgrade> parsedUpgrades,
			boolean indexOpenSearch,
			String filename
	) {
		int insertedCount = 0;
		int upgradedCount = 0;
		Map<Filing, String> toIndex = indexOpenSearch ? new LinkedHashMap<>() : Map.of();

		if (!parsedInserts.isEmpty()) {
			List<PreIndexedFiling> preIndexedBatch = new ArrayList<>(parsedInserts.size());
			Map<String, String> plainTextByExternalId = indexOpenSearch ? new HashMap<>(parsedInserts.size()) : Map.of();
			for (ParsedCandidate p : parsedInserts) {
				preIndexedBatch.add(p.preIndexedFiling());
				if (indexOpenSearch && p.plainText() != null) {
					plainTextByExternalId.put(p.preIndexedFiling().request().getExternalFilingId(), p.plainText());
				}
			}

			List<Filing> inserted = databaseManager.createPreIndexedFilings(preIndexedBatch);
			insertedCount = inserted.size();
			if (indexOpenSearch && !inserted.isEmpty()) {
				for (Filing f : inserted) {
					String text = plainTextByExternalId.get(f.getExternalFilingId());
					if (text != null) {
						toIndex.put(f, text);
					}
				}
			}
		}

		if (!parsedUpgrades.isEmpty()) {
			List<LocalArchiveFilingUpgrade> upgradeBatch = new ArrayList<>(parsedUpgrades.size());
			Map<UUID, String> upgradePlainTextById = indexOpenSearch ? new LinkedHashMap<>() : Map.of();
			for (ParsedUpgrade p : parsedUpgrades) {
				upgradeBatch.add(p.upgrade());
				if (indexOpenSearch && p.plainText() != null) {
					upgradePlainTextById.put(p.upgrade().filingId(), p.plainText());
				}
			}
			upgradedCount = databaseManager.upgradeFilingsToLocalArchive(upgradeBatch);
			if (upgradedCount > 0 && indexOpenSearch && !upgradePlainTextById.isEmpty()) {
				List<Filing> upgradedFilings = databaseManager.getFilingsByIds(
						new ArrayList<>(upgradePlainTextById.keySet())
				);
				for (Filing f : upgradedFilings) {
					if (!f.isLocalArchive()) {
						continue;
					}
					String text = upgradePlainTextById.get(f.getFilingId());
					if (text != null) {
						toIndex.put(f, text);
					}
				}
			}
		}

		if (indexOpenSearch && !toIndex.isEmpty()) {
			try {
				Set<UUID> indexedIds = fullTextSearchService.indexFilingsBulk(toIndex);
				if (!indexedIds.isEmpty()) {
					databaseManager.markFullTextIndexedBatch(indexedIds);
				}
			} catch (Exception e) {
				LOG.warn(
						"Bulk full-text indexing failed for chunk in {} (will retry in backfill): {}",
						filename, e.getMessage()
				);
			}
		}
		return new BatchWriteResult(insertedCount, upgradedCount);
	}

	private BatchWriteResult awaitWrite(Future<BatchWriteResult> pendingWrite) throws Exception {
		try {
			return pendingWrite.get();
		} catch (ExecutionException e) {
			if (e.getCause() instanceof Exception ex) {
				throw ex;
			}
			throw new RuntimeException(e.getCause());
		}
	}

	@Override
	public void close() {
		parserPool.shutdownNow();
		writerPool.shutdownNow();
	}
}
