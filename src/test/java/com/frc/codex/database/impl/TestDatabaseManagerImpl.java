package com.frc.codex.database.impl;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.frc.codex.model.RegistryCode;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.model.Company;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingResultRequest;
import com.frc.codex.model.FilingStatus;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.IndexedFieldStats;
import com.frc.codex.model.LiveEntityXbrlStats;
import com.frc.codex.model.LocalArchiveSettings;
import com.frc.codex.model.NewFilingRequest;
import com.frc.codex.model.SearchFieldKey;
import com.frc.codex.model.SearchFilingsRequest;
import com.frc.codex.model.StreamEvent;
import com.frc.codex.model.StreamEventsStats;
import com.frc.codex.model.companieshouse.CompaniesHouseArchive;

@Component
@Profile("test")
public class TestDatabaseManagerImpl implements DatabaseManager {
	private List<Filing> stubbedSearchFilings = List.of();
	private Long stubbedSearchFilingsCountOverride = null;
	private LocalArchiveSettings localArchiveSettings = LocalArchiveSettings.disabled();
	private ImportCutoffSettings importCutoffSettings = ImportCutoffSettings.disabled();
	private boolean fcaFilingsEnabled = true;
	private boolean fullTextSearchEnabled = false;
	private long fullTextIndexedCount = 0;
	private LiveEntityXbrlStats stubbedLiveEntityXbrlStats = LiveEntityXbrlStats.empty();

	public TestDatabaseManagerImpl() {}

	public void setStubbedSearchFilings(List<Filing> filings) {
		this.stubbedSearchFilings = filings == null ? List.of() : filings;
	}

	public void setStubbedSearchFilingsCountOverride(Long count) {
		this.stubbedSearchFilingsCountOverride = count;
	}

	public void applyFilingResult(FilingResultRequest filingResultRequest) { }

	public boolean checkCompaniesLimit(int companiesLimit) {
		return false;
	}

	public boolean checkRegistryLimit(RegistryCode registryCode, int limit) {
		return false;
	}

	public boolean companiesHouseArchiveExists(String filename) {
		return false;
	}

	public boolean companyNumberExists(String companyNumber) {
		return false;
	}

	public String createCompaniesHouseArchive(CompaniesHouseArchive archive) {
		return null;
	}

	public UUID createFiling(NewFilingRequest newFilingRequest) {
		return null;
	}

	public UUID createStreamEvent(long timepoint, String json) {
		return null;
	}

	public void deleteStreamEvent(UUID streamEventId) {

	}

	public boolean filingExists(String registryCode, String externalFilingId) {
		return false;
	}

	public Filing getFiling(UUID filingId) {
		if (filingId == null) {
			return null;
		}
		return stubbedSearchFilings.stream()
				.filter(f -> filingId.equals(f.getFilingId()))
				.findFirst()
				.orElse(null);
	}

	public Filing getFiling(String companyNumber, LocalDate documentDate) {
		return null;
	}

	public UUID getFilingId(String registryCode, String externalFilingId) {
		if (registryCode == null || externalFilingId == null) {
			return null;
		}
		return stubbedSearchFilings.stream()
				.filter(f -> registryCode.equalsIgnoreCase(f.getRegistryCode())
						&& externalFilingId.equals(f.getExternalFilingId()))
				.map(Filing::getFilingId)
				.findFirst()
				.orElse(null);
	}

	public LocalDateTime getLatestFcaFilingDate(LocalDateTime defaultDate) {
		return null;
	}

	public LocalDateTime getLatestStreamDiscoveredDate() {
		return null;
	}

	public Long getLatestStreamTimepoint(Long defaultTimepoint) {
		return defaultTimepoint;
	}

	public List<Filing> getFilingsByStatus(FilingStatus status) {
		List<Filing> matches = new java.util.ArrayList<>();
		for (Filing filing : stubbedSearchFilings) {
			if (!fcaFilingsEnabled && RegistryCode.FCA.getCode().equalsIgnoreCase(filing.getRegistryCode())) {
				continue;
			}
			if (importCutoffSettings.isExcluded(filing)) {
				continue;
			}
			if (status.toString().equalsIgnoreCase(filing.getStatus())) {
				matches.add(filing);
			}
		}
		return matches;
	}

	public List<Filing> getFilingsByStatus(FilingStatus status, RegistryCode registryCode) {
		List<Filing> matches = new java.util.ArrayList<>();
		for (Filing filing : stubbedSearchFilings) {
			if (importCutoffSettings.isExcluded(filing)) {
				continue;
			}
			if (status.toString().equalsIgnoreCase(filing.getStatus())
					&& registryCode.getCode().equalsIgnoreCase(filing.getRegistryCode())) {
				matches.add(filing);
			}
		}
		return matches;
	}

	public List<Filing> getFilingsByIds(List<UUID> filingIds) {
		if (filingIds == null || filingIds.isEmpty()) {
			return List.of();
		}
		Map<UUID, Filing> byId = new LinkedHashMap<>();
		for (Filing filing : stubbedSearchFilings) {
			if (!fcaFilingsEnabled && RegistryCode.FCA.getCode().equalsIgnoreCase(filing.getRegistryCode())) {
				continue;
			}
			if (importCutoffSettings.isExcluded(filing)) {
				continue;
			}
			byId.put(filing.getFilingId(), filing);
		}
		List<Filing> ordered = new java.util.ArrayList<>();
		for (UUID id : filingIds) {
			Filing filing = byId.get(id);
			if (filing != null) {
				ordered.add(filing);
			}
		}
		return ordered;
	}

	public List<Filing> getFilingsNeedingMetadata(RegistryCode registryCode, int limit) {
		return List.of();
	}

	public List<Filing> getFilingsNeedingFullText(RegistryCode registryCode, int limit) {
		return List.of();
	}

	public long getFullTextIndexedCount() {
		return fullTextIndexedCount;
	}

	public void setFullTextIndexedCount(long count) {
		this.fullTextIndexedCount = count;
	}

	public void setStubbedLiveEntityXbrlStats(LiveEntityXbrlStats stats) {
		this.stubbedLiveEntityXbrlStats = stats == null ? LiveEntityXbrlStats.empty() : stats;
	}

	@Override
	public LiveEntityXbrlStats getLiveEntityXbrlStats() {
		return stubbedLiveEntityXbrlStats;
	}

	public long getFilingsCount(SearchFilingsRequest searchFilingsRequest) {
		if (stubbedSearchFilingsCountOverride != null) {
			return stubbedSearchFilingsCountOverride;
		}
		return filteredStubbedSearchFilings(searchFilingsRequest).size();
	}

	public long getRegistryCount(RegistryCode registryCode) {
		if (registryCode == null) {
			return 0;
		}
		return stubbedSearchFilings.stream()
				.filter(f -> registryCode.getCode().equalsIgnoreCase(f.getRegistryCode()))
				.count();
	}

	public void resetCompany(String companyNumber) { }

	public List<StreamEvent> getStreamEvents(long limit) {
		return null;
	}

	public StreamEventsStats getStreamEventsStats() {
		return new StreamEventsStats(0, 0);
	}

	public void resetFiling(UUID filingId) { }

	public int resetAllFilings() {
		return 0;
	}

	public boolean queueCompany(String companyNumber) {
		return true;
	}

	public List<IndexedFieldStats> getIndexedFieldStats() {
		return List.of();
	}

	public Map<String, Boolean> getSearchFieldSettings() {
		Map<String, Boolean> settings = new LinkedHashMap<>();
		for (SearchFieldKey field : SearchFieldKey.values()) {
			settings.put(field.getKey(), Boolean.TRUE);
		}
		return settings;
	}

	public void updateSearchFieldSettings(Map<String, Boolean> settings) { }

	public LocalArchiveSettings getLocalArchiveSettings() {
		return localArchiveSettings;
	}

	public void updateLocalArchiveSettings(LocalArchiveSettings settings) {
		this.localArchiveSettings = settings == null ? LocalArchiveSettings.disabled() : settings;
	}

	public ImportCutoffSettings getImportCutoffSettings() {
		return importCutoffSettings;
	}

	public void updateImportCutoffSettings(ImportCutoffSettings settings) {
		this.importCutoffSettings = settings == null ? ImportCutoffSettings.disabled() : settings;
	}

	public long getCutoffHiddenCount() {
		if (!importCutoffSettings.isActive()) {
			return 0L;
		}
		return stubbedSearchFilings.stream()
				.filter(f -> !FilingStatus.DELETED.toString().equalsIgnoreCase(f.getStatus()))
				.filter(f -> fcaFilingsEnabled || !RegistryCode.FCA.getCode().equalsIgnoreCase(f.getRegistryCode()))
				.filter(importCutoffSettings::isExcluded)
				.count();
	}

	public boolean isFcaFilingsEnabled() {
		return fcaFilingsEnabled;
	}

	public void setFcaFilingsEnabled(boolean enabled) {
		this.fcaFilingsEnabled = enabled;
	}

	public boolean isFullTextSearchEnabled() {
		return fullTextSearchEnabled;
	}

	public void setFullTextSearchEnabled(boolean enabled) {
		this.fullTextSearchEnabled = enabled;
	}

	public void markFullTextIndexed(UUID filingId) {
		fullTextIndexedCount++;
	}

	public int resetFullTextIndex() {
		int previous = (int) fullTextIndexedCount;
		fullTextIndexedCount = 0;
		return previous;
	}

	private List<Filing> filteredStubbedSearchFilings(SearchFilingsRequest searchFilingsRequest) {
		return stubbedSearchFilings.stream()
				.filter(filing -> fcaFilingsEnabled
						|| !RegistryCode.FCA.getCode().equalsIgnoreCase(filing.getRegistryCode()))
				.filter(filing -> !importCutoffSettings.isExcluded(filing))
				.filter(filing -> searchFilingsRequest == null
						|| searchFilingsRequest.getRegistryCode() == null
						|| searchFilingsRequest.getRegistryCode().isEmpty()
						|| searchFilingsRequest.getRegistryCode().equalsIgnoreCase(filing.getRegistryCode()))
				.toList();
	}

	public List<Filing> searchFilings(SearchFilingsRequest searchFilingsRequest) {
		List<Filing> filtered = filteredStubbedSearchFilings(searchFilingsRequest);
		int fromIndex = (int) Math.min(Math.max(0, searchFilingsRequest.getOffset()), filtered.size());
		int toIndex = (int) Math.min(fromIndex + Math.max(1, searchFilingsRequest.getLimit()), filtered.size());
		return filtered.subList(fromIndex, toIndex);
	}

	public void updateFilingStatus(UUID filingId, String status) { }

	public Instant getLastStreamEventReceivedDate() {
		return null;
	}

	public void updateLastStreamEventReceivedDate(Instant receivedDate) { }

	public Set<String> getCompaniesCompanyNumbers() {
		return Set.of();
	}

	public void createCompany(Company company) { }

	public void updateCompany(Company company) { }

	public List<Company> getIncompleteCompanies(int limit) {
		return List.of();
	}

	public boolean isHealthy() {
		return true;
	}
}
