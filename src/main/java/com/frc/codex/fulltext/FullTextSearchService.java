package com.frc.codex.fulltext;

import java.util.Map;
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
}
