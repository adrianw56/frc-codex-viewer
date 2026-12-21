package com.frc.codex.fulltext.impl;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.frc.codex.database.DatabaseManager;
import com.frc.codex.fulltext.FullTextHit;
import com.frc.codex.fulltext.FullTextSearchException;
import com.frc.codex.fulltext.FullTextSearchResult;
import com.frc.codex.fulltext.FullTextSearchService;
import com.frc.codex.model.Filing;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.SearchFilingsRequest;

@Component
@Profile("test")
public class TestFullTextSearchServiceImpl implements FullTextSearchService {
	private final DatabaseManager databaseManager;
	private boolean configured = true;
	private boolean healthy = true;
	private long indexedDocumentCount = 0L;
	private List<FullTextHit> stubbedHits = List.of();
	private boolean failNextSearch = false;
	private SearchFilingsRequest lastSearchRequest;
	private ImportCutoffSettings lastImportCutoffSettings;

	public TestFullTextSearchServiceImpl(DatabaseManager databaseManager) {
		this.databaseManager = databaseManager;
	}

	public void reset() {
		this.configured = true;
		this.healthy = true;
		this.indexedDocumentCount = 0L;
		this.stubbedHits = List.of();
		this.failNextSearch = false;
		this.lastSearchRequest = null;
		this.lastImportCutoffSettings = null;
	}

	public void setConfigured(boolean configured) {
		this.configured = configured;
	}

	public void setHealthy(boolean healthy) {
		this.healthy = healthy;
	}

	public void setIndexedDocumentCount(long indexedDocumentCount) {
		this.indexedDocumentCount = indexedDocumentCount;
	}

	public void setStubbedHits(List<FullTextHit> stubbedHits) {
		this.stubbedHits = stubbedHits == null ? List.of() : stubbedHits;
	}

	public void setFailNextSearch(boolean failNextSearch) {
		this.failNextSearch = failNextSearch;
	}

	public SearchFilingsRequest getLastSearchRequest() {
		return lastSearchRequest;
	}

	public ImportCutoffSettings getLastImportCutoffSettings() {
		return lastImportCutoffSettings;
	}

	@Override
	public boolean isConfigured() {
		return configured;
	}

	@Override
	public boolean isEnabled() {
		return configured && databaseManager.isFullTextSearchEnabled();
	}

	@Override
	public boolean isHealthy() {
		return configured && healthy;
	}

	@Override
	public String getEndpointUrl() {
		return configured ? "http://opensearch.localhost:9200" : "";
	}

	@Override
	public String getIndexName() {
		return "filings_full_text";
	}

	@Override
	public long getIndexedDocumentCount() {
		return configured ? indexedDocumentCount : -1L;
	}

	@Override
	public void ensureIndexExists() {
	}

	@Override
	public void indexFiling(Filing filing, String plainText) {
		indexedDocumentCount++;
	}

	@Override
	public void syncFilingMetadata(Filing filing) {
	}

	@Override
	public void deleteFiling(UUID filingId) {
	}

	@Override
	public FullTextSearchResult search(
			SearchFilingsRequest request,
			boolean fcaFilingsEnabled,
			Map<String, Boolean> searchFieldSettings,
			ImportCutoffSettings importCutoffSettings
	) {
		this.lastSearchRequest = request;
		this.lastImportCutoffSettings = importCutoffSettings;
		if (failNextSearch) {
			failNextSearch = false;
			throw new FullTextSearchException("Simulated OpenSearch failure");
		}
		List<FullTextHit> visibleHits = stubbedHits.stream()
				.filter(hit -> {
					Filing f = databaseManager.getFiling(hit.filingId());
					if (f == null) {
						return true;
					}
					return importCutoffSettings == null || !importCutoffSettings.isExcluded(f);
				})
				.toList();
		int fromIndex = (int) Math.min(Math.max(0L, request.getOffset()), visibleHits.size());
		int toIndex = (int) Math.min(fromIndex + Math.max(1L, request.getLimit()), visibleHits.size());
		return new FullTextSearchResult(visibleHits.size(), visibleHits.subList(fromIndex, toIndex));
	}
}
