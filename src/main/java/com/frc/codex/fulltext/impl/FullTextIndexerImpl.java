package com.frc.codex.fulltext.impl;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.frc.codex.database.DatabaseManager;
import com.frc.codex.fulltext.FullTextSearchService;
import com.frc.codex.indexer.LambdaManager;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingPayload;
import com.frc.codex.model.FilingResultRequest;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.properties.FilingIndexProperties;

import software.amazon.awssdk.services.lambda.model.InvokeResponse;

/**
 * Independent background backfill indexer for OpenSearch full-text search.
 * Picks up already metadata-indexed (or completed) filings that do not yet have
 * {@code full_text_indexed_at} set, extracts plain text via Lambda, and indexes
 * them into OpenSearch. Pauses automatically when Free Text Search is disabled,
 * paces Companies House document downloads conservatively, and enters a cooldown
 * immediately if an upstream 403/429 rate-limit response is encountered.
 */
@Component
@Profile("application")
public class FullTextIndexerImpl {
	private static final Logger LOG = LoggerFactory.getLogger(FullTextIndexerImpl.class);
	private static final long DEFAULT_CH_REQUEST_DELAY_MS = 2_000L;
	private static final Duration RATE_LIMIT_COOLDOWN = Duration.ofMinutes(15);

	private final DatabaseManager databaseManager;
	private final FullTextSearchService fullTextSearchService;
	private final LambdaManager lambdaManager;
	private final FilingIndexProperties properties;
	private final long chRequestDelayMs;
	private final Map<RegistryCode, Instant> registryCooldownUntil = new EnumMap<>(RegistryCode.class);
	private long nextChRequestAtMs = 0L;

	@Autowired
	public FullTextIndexerImpl(
			DatabaseManager databaseManager,
			FullTextSearchService fullTextSearchService,
			LambdaManager lambdaManager,
			FilingIndexProperties properties
	) {
		this(databaseManager, fullTextSearchService, lambdaManager, properties, DEFAULT_CH_REQUEST_DELAY_MS);
	}

	FullTextIndexerImpl(
			DatabaseManager databaseManager,
			FullTextSearchService fullTextSearchService,
			LambdaManager lambdaManager,
			FilingIndexProperties properties,
			long chRequestDelayMs
	) {
		this.databaseManager = databaseManager;
		this.fullTextSearchService = fullTextSearchService;
		this.lambdaManager = lambdaManager;
		this.properties = properties;
		this.chRequestDelayMs = Math.max(0L, chRequestDelayMs);
	}

	@Scheduled(initialDelay = 15, fixedDelay = 10, timeUnit = TimeUnit.SECONDS)
	public void backfillFullTextViaLambda() throws InterruptedException {
		if (!fullTextSearchService.isEnabled()) {
			return;
		}
		int concurrency = properties.lambdaPreprocessingConcurrency();
		if (concurrency < 1) {
			return;
		}
		if (!fullTextSearchService.isHealthy()) {
			LOG.warn("Skipping full-text backfill because OpenSearch is not healthy.");
			return;
		}
		int batchSize = Math.max(concurrency * 4, 20);
		Queue<Filing> fcaQueue = new LinkedList<>();
		boolean fcaExhausted = false;
		Set<UUID> inFlight = new HashSet<>();
		Set<UUID> failedThisRun = new HashSet<>();
		@SuppressWarnings("unchecked")
		CompletableFuture<InvokeResponse>[] futures = new CompletableFuture[concurrency];
		Filing[] slotFilings = new Filing[concurrency];

		while (true) {
			boolean stillEnabled = fullTextSearchService.isEnabled();
			for (int i = 0; i < futures.length; i++) {
				CompletableFuture<InvokeResponse> future = futures[i];
				if (future != null && future.isDone()) {
					Filing slotFiling = slotFilings[i];
					UUID filingId = slotFiling.getFilingId();
					futures[i] = null;
					slotFilings[i] = null;
					inFlight.remove(filingId);
					InvokeResponse response;
					try {
						response = future.get();
					} catch (ExecutionException e) {
						LOG.error("Full-text extraction via Lambda encountered an exception for filing {}.", filingId, e);
						failedThisRun.add(filingId);
						continue;
					}
					FilingResultRequest result = lambdaManager.parseResult(response);
					if (result == null || !result.isSuccess()) {
						String errorMsg = result == null ? "null result" : result.getError();
						LOG.warn("Full-text extraction failed for filing {}: {}", filingId, errorMsg);
						if (isRateLimitOrForbiddenError(errorMsg)) {
							triggerRegistryCooldown(slotFiling.getRegistryCode(), errorMsg);
						}
						failedThisRun.add(filingId);
						continue;
					}
					if (!filingId.equals(result.getFilingId())) {
						LOG.warn("Full-text result filingId {} did not match requested filingId {}.",
								result.getFilingId(), filingId);
						failedThisRun.add(filingId);
						continue;
					}
					try {
						Filing latestFiling = databaseManager.getFiling(filingId);
						fullTextSearchService.indexFiling(
								latestFiling != null ? latestFiling : slotFiling,
								result.getFullText()
						);
						databaseManager.markFullTextIndexed(filingId);
						LOG.info("Indexed full text in OpenSearch for filing: {}", filingId);
					} catch (Exception e) {
						LOG.error("Failed to store full text in OpenSearch for filing {}: {}", filingId, e.getMessage());
						failedThisRun.add(filingId);
					}
				}
			}
			if (stillEnabled) {
				for (int i = 0; i < futures.length; i++) {
					if (futures[i] != null) {
						continue;
					}
					Filing filing = null;
					if (!isInCooldown(RegistryCode.COMPANIES_HOUSE)) {
						filing = nextFilingNeedingFullText(
								RegistryCode.COMPANIES_HOUSE,
								batchSize,
								inFlight,
								failedThisRun
						);
					}
					if (filing == null) {
						if (databaseManager.isFcaFilingsEnabled() && !isInCooldown(RegistryCode.FCA)) {
							filing = pollNextFcaFiling(fcaQueue, inFlight, failedThisRun);
							if (filing == null && !fcaExhausted) {
								int fetchLimit = batchSize + inFlight.size() + failedThisRun.size();
								List<Filing> fetchedFca = databaseManager.getFilingsNeedingFullText(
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
						paceCompaniesHouseRequest();
					}
					LOG.info("Started full-text indexing of {} filing via Lambda: {}",
							filing.getRegistryCode(), filing.getFilingId());
					futures[i] = lambdaManager.invokeAsync(new FilingPayload(
							filing.getFilingId(),
							filing.getDownloadUrl(),
							filing.getFormat(),
							filing.getRegistryCode(),
							false,
							true,
							true
					));
					slotFilings[i] = filing;
					inFlight.add(filing.getFilingId());
				}
			}
			if (Arrays.stream(futures).allMatch(Objects::isNull)) {
				break;
			}
			Thread.sleep(200);
		}
	}

	private void paceCompaniesHouseRequest() throws InterruptedException {
		if (chRequestDelayMs <= 0L) {
			return;
		}
		long now = System.currentTimeMillis();
		long waitMs = nextChRequestAtMs - now;
		if (waitMs > 0L) {
			Thread.sleep(waitMs);
		}
		nextChRequestAtMs = System.currentTimeMillis() + chRequestDelayMs;
	}

	private boolean isInCooldown(RegistryCode registryCode) {
		Instant until = registryCooldownUntil.get(registryCode);
		return until != null && Instant.now().isBefore(until);
	}

	private void triggerRegistryCooldown(String registryCodeStr, String errorMsg) {
		for (RegistryCode code : RegistryCode.values()) {
			if (code.getCode().equalsIgnoreCase(registryCodeStr)) {
				Instant until = Instant.now().plus(RATE_LIMIT_COOLDOWN);
				registryCooldownUntil.put(code, until);
				LOG.warn("Upstream returned rate-limit/forbidden error for {} ({}); pausing full-text backfill for {} until {}.",
						code, errorMsg, code, until);
				return;
			}
		}
	}

	static boolean isRateLimitOrForbiddenError(String errorMsg) {
		if (errorMsg == null) {
			return false;
		}
		return errorMsg.contains("403 ") || errorMsg.contains("429 ")
				|| errorMsg.contains("Forbidden") || errorMsg.contains("Too Many Requests");
	}

	private Filing nextFilingNeedingFullText(
			RegistryCode registryCode,
			int batchSize,
			Set<UUID> inFlight,
			Set<UUID> failedThisRun
	) {
		int fetchLimit = batchSize + inFlight.size() + failedThisRun.size();
		List<Filing> pending = databaseManager.getFilingsNeedingFullText(registryCode, fetchLimit);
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
}
