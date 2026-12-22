package com.frc.codex.fulltext;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.frc.codex.model.Filing;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.SearchFilingsRequest;

public interface FullTextSearchService {
	boolean isConfigured();
	boolean isEnabled();
	boolean isHealthy();
	String getEndpointUrl();
	String getIndexName();
	long getIndexedDocumentCount();
	void ensureIndexExists();
	void indexFiling(Filing filing, String plainText);
	default Set<UUID> indexFilingsBulk(Map<Filing, String> filingsWithText) {
		if (filingsWithText == null || filingsWithText.isEmpty()) {
			return Set.of();
		}
		Set<UUID> indexed = new LinkedHashSet<>();
		for (Map.Entry<Filing, String> entry : filingsWithText.entrySet()) {
			Filing filing = entry.getKey();
			if (filing != null && filing.getFilingId() != null) {
				indexFiling(filing, entry.getValue());
				indexed.add(filing.getFilingId());
			}
		}
		return indexed;
	}
	void syncFilingMetadata(Filing filing);
	void deleteFiling(UUID filingId);
	default FullTextSearchResult search(
			SearchFilingsRequest request,
			boolean fcaFilingsEnabled,
			Map<String, Boolean> searchFieldSettings
	) {
		return search(request, fcaFilingsEnabled, searchFieldSettings, ImportCutoffSettings.disabled());
	}
	FullTextSearchResult search(
			SearchFilingsRequest request,
			boolean fcaFilingsEnabled,
			Map<String, Boolean> searchFieldSettings,
			ImportCutoffSettings importCutoffSettings
	);
	default FullTextExportPage searchForExport(
			SearchFilingsRequest request,
			boolean fcaFilingsEnabled,
			Map<String, Boolean> searchFieldSettings,
			ImportCutoffSettings importCutoffSettings,
			List<Object> searchAfter,
			int batchSize
	) {
		request.setPageSize(batchSize);
		FullTextSearchResult result = search(request, fcaFilingsEnabled, searchFieldSettings, importCutoffSettings);
		List<UUID> ids = result.hits().stream().map(FullTextHit::filingId).toList();
		return new FullTextExportPage(ids, null);
	}
}
