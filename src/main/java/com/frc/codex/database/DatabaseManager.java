package com.frc.codex.database;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import com.frc.codex.model.AdminFilingStats;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.model.Company;
import com.frc.codex.model.ExistingFilingSource;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingResultRequest;
import com.frc.codex.model.FilingStatus;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.IndexedFieldStats;
import com.frc.codex.model.LiveCompany;
import com.frc.codex.model.LiveEntityXbrlStats;
import com.frc.codex.model.LocalArchiveFilingUpgrade;
import com.frc.codex.model.LocalArchiveSettings;
import com.frc.codex.model.NewFilingRequest;
import com.frc.codex.model.PreIndexedFiling;
import com.frc.codex.model.SearchFilingsRequest;
import com.frc.codex.model.StreamEvent;
import com.frc.codex.model.StreamEventsStats;
import com.frc.codex.model.companieshouse.CompaniesHouseArchive;

public interface DatabaseManager {
	void applyFilingResult(FilingResultRequest filingResultRequest);
	boolean checkCompaniesLimit(int companiesLimit);
	boolean checkRegistryLimit(RegistryCode registryCode, int limit);
	boolean companiesHouseArchiveExists(String filename);
	boolean companyNumberExists(String companyNumber);
	default String getCompanyName(String companyNumber) {
		return null;
	}
	String createCompaniesHouseArchive(CompaniesHouseArchive archive);
	UUID createFiling(NewFilingRequest newFilingRequest);
	default List<Filing> createPreIndexedFilings(List<PreIndexedFiling> filings) {
		return List.of();
	}
	default Set<String> findExistingFilingCompanyDocumentKeys(
			RegistryCode registryCode,
			Collection<String> companyNumbers
	) {
		return Set.of();
	}
	default Map<String, ExistingFilingSource> findExistingFilingSourcesByCompanyDocumentKey(
			RegistryCode registryCode,
			Collection<String> companyNumbers
	) {
		Set<String> keys = findExistingFilingCompanyDocumentKeys(registryCode, companyNumbers);
		if (keys == null || keys.isEmpty()) {
			return Map.of();
		}
		Map<String, ExistingFilingSource> sources = new java.util.HashMap<>(keys.size());
		for (String key : keys) {
			sources.put(key, new ExistingFilingSource(null, true, false, false, false));
		}
		return sources;
	}
	default int upgradeFilingsToLocalArchive(List<LocalArchiveFilingUpgrade> upgrades) {
		return 0;
	}
	UUID createStreamEvent(long timepoint, String json);
	default void createStreamEvents(List<Map.Entry<Long, String>> events) {
		if (events == null) {
			return;
		}
		for (Map.Entry<Long, String> event : events) {
			createStreamEvent(event.getKey(), event.getValue());
		}
	}
	void deleteStreamEvent(UUID streamEventId);
	default void deleteStreamEvents(Collection<UUID> streamEventIds) {
		if (streamEventIds == null) {
			return;
		}
		for (UUID id : streamEventIds) {
			deleteStreamEvent(id);
		}
	}
	boolean filingExists(String registryCode, String externalFilingId);
	Filing getFiling(UUID filingId);
	Filing getFiling(String companyNumber, LocalDate documentDate);
	UUID getFilingId(String registryCode, String externalFilingId);
	List<Filing> getFilingsByStatus(FilingStatus status);
	default List<Filing> getFilingsByStatus(FilingStatus status, int limit) {
		if (limit <= 0) {
			return List.of();
		}
		List<Filing> filings = getFilingsByStatus(status);
		return filings.size() <= limit ? filings : filings.subList(0, limit);
	}
	List<Filing> getFilingsByStatus(FilingStatus status, RegistryCode registryCode);
	default List<Filing> getFilingsByStatus(FilingStatus status, RegistryCode registryCode, int limit) {
		if (limit <= 0) {
			return List.of();
		}
		List<Filing> filings = getFilingsByStatus(status, registryCode);
		return filings.size() <= limit ? filings : filings.subList(0, limit);
	}
	default Map<FilingStatus, Long> getFilingCountsByStatus() {
		Map<FilingStatus, Long> counts = new java.util.EnumMap<>(FilingStatus.class);
		for (FilingStatus status : FilingStatus.values()) {
			counts.put(status, (long) getFilingsByStatus(status).size());
		}
		return counts;
	}
	List<Filing> getFilingsByIds(List<UUID> filingIds);
	List<Filing> getFilingsNeedingMetadata(RegistryCode registryCode, int limit);
	List<Filing> getFilingsNeedingFullText(RegistryCode registryCode, int limit);
	long getFullTextIndexedCount();
	long getFilingsCount(SearchFilingsRequest searchFilingsRequest);
	Instant getLastStreamEventReceivedDate();
	LocalDateTime getLatestFcaFilingDate(LocalDateTime defaultDate);
	LocalDateTime getLatestStreamDiscoveredDate();
	Long getLatestStreamTimepoint(Long defaultTimepoint);
	long getRegistryCount(RegistryCode registryCode);
	void resetCompany(String companyNumber);
	List<StreamEvent> getStreamEvents(long limit);
	StreamEventsStats getStreamEventsStats();
	void resetFiling(UUID filingId);
	int resetAllFilings();
	boolean queueCompany(String companyNumber);
	List<IndexedFieldStats> getIndexedFieldStats();
	default AdminFilingStats getAdminFilingStats() {
		return new AdminFilingStats(
				getIndexedFieldStats(),
				getRegistryCount(RegistryCode.FCA),
				getFullTextIndexedCount(),
				getCutoffHiddenCount()
		);
	}
	Map<String, Boolean> getSearchFieldSettings();
	void updateSearchFieldSettings(Map<String, Boolean> settings);
	LocalArchiveSettings getLocalArchiveSettings();
	void updateLocalArchiveSettings(LocalArchiveSettings settings);
	ImportCutoffSettings getImportCutoffSettings();
	void updateImportCutoffSettings(ImportCutoffSettings settings);
	long getCutoffHiddenCount();
	boolean isFcaFilingsEnabled();
	void setFcaFilingsEnabled(boolean enabled);
	boolean isFullTextSearchEnabled();
	void setFullTextSearchEnabled(boolean enabled);
	void markFullTextIndexed(UUID filingId);
	default void markFullTextIndexedBatch(Collection<UUID> filingIds) {
		if (filingIds == null) {
			return;
		}
		for (UUID filingId : filingIds) {
			markFullTextIndexed(filingId);
		}
	}
	int resetFullTextIndex();
	List<Filing> searchFilings(SearchFilingsRequest searchFilingsRequest);
	default void streamSearchFilings(
			SearchFilingsRequest searchFilingsRequest,
			int maxRows,
			Consumer<Filing> consumer
	) {
		int batchSize = Math.max(1, (int) searchFilingsRequest.getLimit());
		int pageNumber = 1;
		int streamed = 0;
		while (streamed < maxRows) {
			searchFilingsRequest.setPageNumber(pageNumber);
			List<Filing> batch = searchFilings(searchFilingsRequest);
			if (batch.isEmpty()) {
				break;
			}
			for (Filing filing : batch) {
				if (streamed >= maxRows) {
					break;
				}
				consumer.accept(filing);
				streamed++;
			}
			if (batch.size() < batchSize) {
				break;
			}
			pageNumber++;
		}
	}
	void updateFilingStatus(UUID filingId, String status);
	void updateLastStreamEventReceivedDate(Instant receivedDate);
	Set<String> getCompaniesCompanyNumbers();
	void createCompany(Company company);
	void updateCompany(Company company);
	List<Company> getIncompleteCompanies(int limit);
	default long getIncompleteCompaniesCount() {
		return 0L;
	}
	default void upsertLiveCompanies(List<LiveCompany> companies) { }
	default int queueLiveCompaniesForIndexing(int maxToQueue, ImportCutoffSettings cutoffSettings) {
		return 0;
	}
	default LiveEntityXbrlStats getLiveEntityXbrlStats() {
		return LiveEntityXbrlStats.empty();
	}
	boolean isHealthy();
}
