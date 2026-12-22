package com.frc.codex.clients.companieshouse.impl;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;

import jakarta.annotation.PostConstruct;

import com.frc.codex.clients.companieshouse.CompaniesHouseClient;
import com.frc.codex.clients.companieshouse.CompaniesHouseStreamListener;
import com.frc.codex.clients.companieshouse.RateLimitException;
import com.frc.codex.database.DatabaseManager;

@Component
public class CompaniesHouseStreamListenerImpl implements CompaniesHouseStreamListener {
	private static final Logger LOG = LoggerFactory.getLogger(CompaniesHouseStreamListenerImpl.class);
	private static final Duration RECEIPT_PERSIST_INTERVAL = Duration.ofMinutes(1);
	private static final int EVENT_INSERT_BATCH_SIZE = 50;
	private static final long EVENT_INSERT_FLUSH_INTERVAL_MS = 1_000L;
	private static final long CONTINUE_CHECK_INTERVAL_MS = 10_000L;
	private final CompaniesHouseClient companiesHouseClient;
	private final DatabaseManager databaseManager;
	private int companiesHouseSessionEventCount;
	private int companiesHouseSessionFilteredCount;
	private Date companiesHouseStreamLastOpenedDate;
	private volatile Instant lastEventReceivedDate;
	private Instant lastPersistedEventReceivedDate;
	private final Pattern timepointPattern;
	private final Pattern resourceKindPattern;
	private final Pattern eventTypePattern;
	private final Pattern categoryPattern;

	public CompaniesHouseStreamListenerImpl(
			CompaniesHouseClient companiesHouseClient,
			DatabaseManager databaseManager
	) {
		this.companiesHouseClient = companiesHouseClient;
		this.databaseManager = databaseManager;
		this.timepointPattern = Pattern.compile("\"timepoint\"\\s*:\\s*(\\d+)");
		this.resourceKindPattern = Pattern.compile("\"resource_kind\"\\s*:\\s*\"([^\"]+)\"");
		this.eventTypePattern = Pattern.compile("\"type\"\\s*:\\s*\"([^\"]+)\"");
		this.categoryPattern = Pattern.compile("\"category\"\\s*:\\s*\"([^\"]+)\"");
	}

	public Instant getLastEventReceivedDate() {
		return lastEventReceivedDate;
	}

	@PostConstruct
	public void postConstruct() {
		try {
			Instant receivedDate = databaseManager.getLastStreamEventReceivedDate();
			lastEventReceivedDate = receivedDate == null ? Instant.now() : receivedDate;
		} catch (RuntimeException e) {
			LOG.warn("Could not read the last stream event receipt date. Its age will go unpublished.", e);
			lastEventReceivedDate = null;
		}
		lastPersistedEventReceivedDate = lastEventReceivedDate;
	}

	public String getStatus() {
		Instant receivedDate = lastEventReceivedDate;
		String lastEventReceived = receivedDate == null ? "unknown" : "%s (%s seconds ago)".formatted(
				receivedDate,
				Duration.between(receivedDate, Instant.now()).toSeconds()
		);
		return String.format("""
						Companies House Stream Listener:
						\tStream last opened: %s
						\tEvents discovered this session: %s
						\tLast event received: %s""",
				companiesHouseStreamLastOpenedDate,
				companiesHouseSessionEventCount,
				lastEventReceived
		);
	}

	private void recordEventReceived(Instant receivedDate) {
		lastEventReceivedDate = receivedDate;
		if (lastPersistedEventReceivedDate != null
				&& Duration.between(lastPersistedEventReceivedDate, receivedDate).compareTo(RECEIPT_PERSIST_INTERVAL) < 0) {
			return;
		}
		try {
			databaseManager.updateLastStreamEventReceivedDate(receivedDate);
			lastPersistedEventReceivedDate = receivedDate;
		} catch (RuntimeException e) {
			LOG.warn("Could not record the last stream event receipt date.", e);
		}
	}

	public boolean isHealthy() {
		return companiesHouseStreamLastOpenedDate != null;
	}

	private boolean shouldSkipEvent(String json) {
		Matcher kindMatcher = resourceKindPattern.matcher(json);
		if (kindMatcher.find() && !"filing-history".equals(kindMatcher.group(1))) {
			return true;
		}
		Matcher typeMatcher = eventTypePattern.matcher(json);
		if (typeMatcher.find() && "deleted".equals(typeMatcher.group(1))) {
			return true;
		}
		Matcher categoryMatcher = categoryPattern.matcher(json);
		if (categoryMatcher.find() && companiesHouseClient.excludeCategory(categoryMatcher.group(1))) {
			return true;
		}
		return false;
	}

	private void flushEventBuffer(List<Map.Entry<Long, String>> buffer) {
		if (buffer.isEmpty()) {
			return;
		}
		if (buffer.size() == 1) {
			Map.Entry<Long, String> only = buffer.get(0);
			databaseManager.createStreamEvent(only.getKey(), only.getValue());
		} else {
			databaseManager.createStreamEvents(List.copyOf(buffer));
		}
		buffer.clear();
	}

	public void run(Supplier<Boolean> continueCallback) {
		if (!continueCallback.get()) {
			return;
		}
		LOG.info("Starting Companies House stream listener at {}", System.currentTimeMillis() / 1000);
		List<Map.Entry<Long, String>> eventBuffer = new ArrayList<>(EVENT_INSERT_BATCH_SIZE);
		long[] lastFlushMs = { System.currentTimeMillis() };
		long[] lastContinueCheckMs = { System.currentTimeMillis() };
		Function<String, Boolean> callback = (String json) -> {
			long nowMs = System.currentTimeMillis();
			if (nowMs - lastContinueCheckMs[0] >= CONTINUE_CHECK_INTERVAL_MS) {
				lastContinueCheckMs[0] = nowMs;
				if (!continueCallback.get()) {
					flushEventBuffer(eventBuffer);
					return false;
				}
			}
			Matcher matcher = timepointPattern.matcher(json);
			if (!matcher.find()) {
				LOG.warn("Timepoint pattern did not match stream event JSON: {}", json);
				return false;
			}
			long timepoint = Long.parseLong(matcher.group(1));
			recordEventReceived(Instant.now());
			if (shouldSkipEvent(json)) {
				companiesHouseSessionFilteredCount++;
				return true;
			}
			eventBuffer.add(new AbstractMap.SimpleImmutableEntry<>(timepoint, json));
			companiesHouseSessionEventCount++;
			if (eventBuffer.size() >= EVENT_INSERT_BATCH_SIZE
					|| nowMs - lastFlushMs[0] >= EVENT_INSERT_FLUSH_INTERVAL_MS) {
				flushEventBuffer(eventBuffer);
				lastFlushMs[0] = nowMs;
			}
			return true; // Continue streaming
		};
		Long startTimepoint = databaseManager.getLatestStreamTimepoint(null);
		companiesHouseStreamLastOpenedDate = new Date();
		try {
			companiesHouseClient.streamFilings(startTimepoint, callback);
		} catch (RateLimitException e) {
			LOG.warn("Rate limit exceeded while streaming CH filings. Resuming later.", e);
		} catch (HttpStatusCodeException e) {
			if (e.getStatusCode().is5xxServerError()) {
				LOG.warn("Companies House API responded with a 5xx server error.", e);
				return;
			}
			throw e;
		} catch (IOException | InterruptedException e) {
			if (e.getMessage() != null && e.getMessage().contains("Premature EOF")) {
				LOG.info("Companies house stream closed: {}", e.getMessage());
				return;
			}
			LOG.error("Companies House stream closed with an exception.", e);
		} finally {
			flushEventBuffer(eventBuffer);
		}
	}
}
