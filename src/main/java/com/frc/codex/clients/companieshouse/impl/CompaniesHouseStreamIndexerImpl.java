package com.frc.codex.clients.companieshouse.impl;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;

import tools.jackson.core.JacksonException;
import com.frc.codex.clients.companieshouse.CompaniesHouseClient;
import com.frc.codex.clients.companieshouse.CompaniesHouseCompany;
import com.frc.codex.clients.companieshouse.CompaniesHouseFiling;
import com.frc.codex.clients.companieshouse.CompaniesHouseStreamIndexer;
import com.frc.codex.clients.companieshouse.FilingUrl;
import com.frc.codex.clients.companieshouse.RateLimitException;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.NewFilingRequest;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.model.StreamEvent;
import com.frc.codex.properties.FilingIndexProperties;

@Component
public class CompaniesHouseStreamIndexerImpl implements CompaniesHouseStreamIndexer {
	private static final Logger LOG = LoggerFactory.getLogger(CompaniesHouseStreamIndexerImpl.class);
	private final CompaniesHouseClient companiesHouseClient;
	private final long companiesHouseStreamIndexerBatchSize;
	private final DatabaseManager databaseManager;
	private int companiesHouseSessionFilingCount;
	private Long companiesHouseSessionLatestTimepoint;
	private Long companiesHouseSessionStartTimepoint;

	public CompaniesHouseStreamIndexerImpl(
			CompaniesHouseClient companiesHouseClient,
			DatabaseManager databaseManager,
			FilingIndexProperties properties
	) {
		this.companiesHouseClient = companiesHouseClient;
		this.companiesHouseStreamIndexerBatchSize = properties.companiesHouseStreamIndexerBatchSize();
		this.databaseManager = databaseManager;
	}

	public String getStatus() {
		return String.format("""
						Companies House Stream Indexer:
						\tFilings discovered this session: %s
						\tEarliest timepoint this session: %s
						\tLatest timepoint this session: %s""",
				companiesHouseSessionFilingCount,
				companiesHouseSessionStartTimepoint,
				companiesHouseSessionLatestTimepoint
		);
	}

	/*
	 * Processes a filing event from the Companies House streaming API.
	 * Returns the timepoint of the event.
	 */
	private long handleFilingStreamEvent(CompaniesHouseFiling companiesHouseFiling) throws JacksonException {
		LOG.debug("CH filing stream event. Handling {}.", companiesHouseFiling.transactionId());
		long timepoint = companiesHouseFiling.timepoint();
		// Streaming event is a filing (should always be the case, but might as well check)
		if (!"filing-history".equals(companiesHouseFiling.resourceKind())) {
			LOG.debug("CH filing stream event: Skipped {}, not a filing.", companiesHouseFiling.transactionId());
			return timepoint;
		}
		// Event does not indicate the filing is deleted
		if ("deleted".equals(companiesHouseFiling.eventType())) {
			LOG.debug("CH filing stream event: Skipped {}, deleted.", companiesHouseFiling.transactionId());
			return timepoint;
		}
		// Category is not explicitly excluded
		if (companiesHouseClient.excludeCategory(companiesHouseFiling.category())) {
			LOG.debug(
					"CH filing stream event: Skipped {}, category \"{}\" excluded.",
					companiesHouseFiling.transactionId(),
					companiesHouseFiling.category()
			);
			return timepoint;
		}
		// Filing has already been indexed
		if (databaseManager.filingExists(RegistryCode.COMPANIES_HOUSE.getCode(), companiesHouseFiling.transactionId())) {
			LOG.debug("CH filing stream event: Skipped {}, filing already exists.", companiesHouseFiling.transactionId());
			return timepoint;
		}
		// Filing is before the configured import cutoff date
		ImportCutoffSettings cutoffSettings = databaseManager.getImportCutoffSettings();
		if (cutoffSettings != null && cutoffSettings.isExcluded(companiesHouseFiling.date(), companiesHouseFiling.actionDate())) {
			LOG.debug("CH filing stream event: Skipped {}, before import cutoff date.", companiesHouseFiling.transactionId());
			return timepoint;
		}
		// Check if an IXBRL document is associated with the filing.
		// Prefer the document_metadata URL already present in the stream payload to avoid a
		// /filing-history/{id} API call on every stream event. When it is absent, fetch the full
		// filing once to obtain both document_metadata and action_date without a second call later.
		LocalDateTime documentDate = companiesHouseFiling.actionDate();
		String documentMetadataUrl = companiesHouseFiling.documentMetadataUrl();
		boolean fetchedFullFiling = false;
		if (documentMetadataUrl == null || documentMetadataUrl.isBlank()) {
			String filingLookupId = companiesHouseFiling.resourceId() != null
					? companiesHouseFiling.resourceId()
					: companiesHouseFiling.transactionId();
			CompaniesHouseFiling fullFiling = companiesHouseClient.getFiling(
					companiesHouseFiling.companyNumber(),
					filingLookupId
			);
			fetchedFullFiling = true;
			if (fullFiling == null) {
				LOG.debug("CH filing stream event: Skipped {}, filing not found.", companiesHouseFiling.transactionId());
				return timepoint;
			}
			if (documentDate == null) {
				documentDate = fullFiling.actionDate();
			}
			documentMetadataUrl = fullFiling.documentMetadataUrl();
			// Re-check cutoff before hitting the Document API if documentDate was just populated
			cutoffSettings = databaseManager.getImportCutoffSettings();
			if (cutoffSettings != null && cutoffSettings.isExcluded(companiesHouseFiling.date(), documentDate)) {
				LOG.debug("CH filing stream event: Skipped {}, before import cutoff date.", companiesHouseFiling.transactionId());
				return timepoint;
			}
		}
		if (documentMetadataUrl == null || documentMetadataUrl.isBlank()) {
			LOG.debug("CH filing stream event: Skipped {}, no document metadata URL.", companiesHouseFiling.transactionId());
			return timepoint;
		}

		FilingUrl filingUrl = companiesHouseClient.getDocumentFilingUrl(documentMetadataUrl);
		if (filingUrl == null) {
			LOG.debug("CH filing stream event: Skipped {}, no IXBRL documents.", companiesHouseFiling.transactionId());
			return timepoint;
		}

		// Retrieve document date if it wasn't on the stream event and we haven't already fetched the full filing
		if (documentDate == null && !fetchedFullFiling) {
			CompaniesHouseFiling fullFiling = companiesHouseClient.getFiling(
					companiesHouseFiling.companyNumber(),
					companiesHouseFiling.transactionId()
			);
			if (fullFiling != null) {
				documentDate = fullFiling.actionDate();
			}
		}
		// Re-check cutoff now that documentDate may have been populated from the full filing
		cutoffSettings = databaseManager.getImportCutoffSettings();
		if (cutoffSettings != null && cutoffSettings.isExcluded(companiesHouseFiling.date(), documentDate)) {
			LOG.debug("CH filing stream event: Skipped {}, before import cutoff date.", companiesHouseFiling.transactionId());
			return timepoint;
		}

		// Retrieve company name (check local companies table before making an API call)
		String companyName = databaseManager.getCompanyName(companiesHouseFiling.companyNumber());
		if (companyName == null || companyName.isBlank()) {
			CompaniesHouseCompany company = companiesHouseClient.getCompany(companiesHouseFiling.companyNumber());
			companyName = company.getCompanyName();
		}

		String format = filingUrl.getFilingFormat().getFormat();
		String downloadUrl = ("https://find-and-update.company-information.service.gov.uk" +
				"/company/%s" +
				"/filing-history/%s" +
				"/document?format=%s&download=0")
				.formatted(
						companiesHouseFiling.companyNumber(),
						companiesHouseFiling.transactionId(),
						format);

		NewFilingRequest newFilingRequest = NewFilingRequest.builder()
				.companyName(companyName)
				.companyNumber(companiesHouseFiling.companyNumber())
				.documentDate(documentDate)
				.downloadUrl(downloadUrl)
				.externalFilingId(companiesHouseFiling.transactionId())
				.externalViewUrl(downloadUrl)
				.filingDate(companiesHouseFiling.date())
				.format(format)
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.streamTimepoint(companiesHouseFiling.timepoint())
				.build();
		UUID filingId = this.databaseManager.createFiling(newFilingRequest);
		LOG.info("Created CH filing for {}: {}", newFilingRequest.getDownloadUrl(), filingId);
		this.companiesHouseSessionFilingCount += 1;
		return timepoint;
	}

	public boolean isHealthy() {
		return companiesHouseSessionStartTimepoint != null;
	}

	private static final int DELETE_BATCH_SIZE = 50;

	private void flushDeletes(List<UUID> pendingDeletes) {
		if (pendingDeletes.isEmpty()) {
			return;
		}
		if (pendingDeletes.size() == 1) {
			databaseManager.deleteStreamEvent(pendingDeletes.get(0));
		} else {
			databaseManager.deleteStreamEvents(List.copyOf(pendingDeletes));
		}
		pendingDeletes.clear();
	}

	public void run(Supplier<Boolean> continueCallback) {
		if (!continueCallback.get()) {
			return;
		}
		LOG.info("Starting Companies House stream indexing at {}", System.currentTimeMillis() / 1000);
		List<StreamEvent> streamEvents = this.databaseManager.getStreamEvents(companiesHouseStreamIndexerBatchSize);
		List<UUID> pendingDeletes = new ArrayList<>(DELETE_BATCH_SIZE);
		try {
			for (StreamEvent streamEvent : streamEvents) {
				if (!continueCallback.get()) {
					break;
				}

				CompaniesHouseFiling companiesHouseFiling;
				try {
					companiesHouseFiling = companiesHouseClient.parseStreamedFiling(streamEvent.getJson());
				} catch (Exception e) {
					// Parsing failed, skip this event.
					// Note that this event will attempt processing again in the next batch, so
					// the underlying issue should be addressed promptly, otherwise indexing
					// progress will slow as each batch fills in with events that can't be parsed.
					// If this ends up being problematic, we can make a change here to delete
					// these stream events.
					LOG.error("Failed to parse CH filing stream event: {}", streamEvent.getStreamEventId(), e);
					continue;
				}

				long timepoint;
				try {
					timepoint = handleFilingStreamEvent(companiesHouseFiling);
					pendingDeletes.add(streamEvent.getStreamEventId());
					if (pendingDeletes.size() >= DELETE_BATCH_SIZE) {
						flushDeletes(pendingDeletes);
					}
				} catch (RateLimitException e) {
					LOG.warn("Rate limit exceeded while streaming CH filings. Resuming later.", e);
					break;
				} catch (HttpStatusCodeException e) {
					if (e.getStatusCode().is5xxServerError()) {
						LOG.warn("Companies House API responded with a 5xx server error.", e);
						return;
					}
					throw e;
				} catch (Exception e) {
					LOG.error("Failed to handle CH filing stream event: {}", streamEvent.getStreamEventId(), e);
					break;
				}

				if (companiesHouseSessionStartTimepoint == null) {
					companiesHouseSessionStartTimepoint = timepoint;
				}
				companiesHouseSessionLatestTimepoint = timepoint;
			}
		} finally {
			flushDeletes(pendingDeletes);
		}
	}
}
