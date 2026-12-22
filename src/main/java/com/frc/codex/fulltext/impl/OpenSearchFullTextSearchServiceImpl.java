package com.frc.codex.fulltext.impl;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.frc.codex.database.DatabaseManager;
import com.frc.codex.fulltext.FullTextExportPage;
import com.frc.codex.fulltext.FullTextHit;
import com.frc.codex.fulltext.FullTextSearchException;
import com.frc.codex.fulltext.FullTextSearchResult;
import com.frc.codex.fulltext.FullTextSearchService;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingStatus;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.model.SearchFieldKey;
import com.frc.codex.model.SearchFilingsRequest;
import com.frc.codex.properties.FilingIndexProperties;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@Profile("application")
public class OpenSearchFullTextSearchServiceImpl implements FullTextSearchService {
	private static final Logger LOG = LoggerFactory.getLogger(OpenSearchFullTextSearchServiceImpl.class);
	private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
	private static final DateTimeFormatter ISO_UTC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'");
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
	private static final Duration BULK_REQUEST_TIMEOUT = Duration.ofSeconds(60);
	private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(3);
	private static final String MARK_OPEN_TOKEN = "__FRC_MARK_OPEN__";
	private static final String MARK_CLOSE_TOKEN = "__FRC_MARK_CLOSE__";

	private final DatabaseManager databaseManager;
	private final HttpClient httpClient;
	private final String baseUrl;
	private final String indexName;
	private final String authHeader;
	private volatile boolean indexVerified = false;

	@Autowired
	public OpenSearchFullTextSearchServiceImpl(
			FilingIndexProperties properties,
			DatabaseManager databaseManager
	) {
		this(
				properties,
				databaseManager,
				HttpClient.newBuilder()
						.connectTimeout(Duration.ofSeconds(5))
						.build()
		);
	}

	OpenSearchFullTextSearchServiceImpl(
			FilingIndexProperties properties,
			DatabaseManager databaseManager,
			HttpClient httpClient
	) {
		this.databaseManager = databaseManager;
		this.httpClient = httpClient;
		String configuredUrl = properties.openSearchUrl();
		this.baseUrl = configuredUrl == null ? "" : configuredUrl.trim().replaceAll("/+$", "");
		String configuredIndex = properties.openSearchIndexName();
		this.indexName = (configuredIndex == null || configuredIndex.isBlank())
				? "filings_full_text"
				: configuredIndex.trim();
		String user = properties.openSearchUsername();
		String pass = properties.openSearchPassword();
		if (user != null && !user.isBlank()) {
			String encoded = Base64.getEncoder().encodeToString(
					(user + ":" + (pass == null ? "" : pass)).getBytes(StandardCharsets.UTF_8)
			);
			this.authHeader = "Basic " + encoded;
		} else {
			this.authHeader = null;
		}
	}

	@Override
	public boolean isConfigured() {
		return !baseUrl.isEmpty();
	}

	@Override
	public boolean isEnabled() {
		return isConfigured() && databaseManager.isFullTextSearchEnabled();
	}

	@Override
	public String getEndpointUrl() {
		return isConfigured() ? baseUrl : "";
	}

	@Override
	public String getIndexName() {
		return indexName;
	}

	@Override
	public boolean isHealthy() {
		if (!isConfigured()) {
			return false;
		}
		try {
			HttpResponse<String> response = sendRequest("GET", "/_cluster/health", null, HEALTH_TIMEOUT);
			if (response.statusCode() < 200 || response.statusCode() >= 300) {
				return false;
			}
			JsonNode root = OBJECT_MAPPER.readTree(response.body());
			String status = root.path("status").asText("");
			return "green".equalsIgnoreCase(status) || "yellow".equalsIgnoreCase(status);
		} catch (Exception e) {
			LOG.debug("OpenSearch health check failed: {}", e.getMessage());
			return false;
		}
	}

	@Override
	public long getIndexedDocumentCount() {
		if (!isConfigured()) {
			return -1L;
		}
		try {
			HttpResponse<String> response = sendRequest("GET", "/" + encodeSegment(indexName) + "/_count", null, HEALTH_TIMEOUT);
			if (response.statusCode() == 404) {
				return 0L;
			}
			if (response.statusCode() < 200 || response.statusCode() >= 300) {
				return -1L;
			}
			JsonNode root = OBJECT_MAPPER.readTree(response.body());
			return root.path("count").asLong(-1L);
		} catch (Exception e) {
			LOG.debug("OpenSearch document count check failed: {}", e.getMessage());
			return -1L;
		}
	}

	@Override
	public synchronized void ensureIndexExists() {
		if (!isConfigured() || indexVerified) {
			return;
		}
		String indexPath = "/" + encodeSegment(indexName);
		HttpResponse<String> headResp = sendRequest("HEAD", indexPath, null, REQUEST_TIMEOUT);
		if (headResp.statusCode() == 200) {
			indexVerified = true;
			return;
		}
		if (headResp.statusCode() != 404) {
			throw new FullTextSearchException(
					"Unexpected status checking OpenSearch index '" + indexName + "': HTTP " + headResp.statusCode()
			);
		}
		String mappingJson = buildIndexDefinitionJson();
		HttpResponse<String> createResp = sendRequest("PUT", indexPath, mappingJson, REQUEST_TIMEOUT);
		if (createResp.statusCode() >= 200 && createResp.statusCode() < 300) {
			LOG.info("Created OpenSearch index '{}'.", indexName);
			indexVerified = true;
			return;
		}
		// Handle concurrent index creation gracefully.
		if (createResp.statusCode() == 400 && createResp.body() != null
				&& createResp.body().contains("resource_already_exists_exception")) {
			indexVerified = true;
			return;
		}
		throw new FullTextSearchException(
				"Failed to create OpenSearch index '" + indexName + "': HTTP "
						+ createResp.statusCode() + " - " + createResp.body()
		);
	}

	@Override
	public void indexFiling(Filing filing, String plainText) {
		if (!isConfigured() || filing == null || filing.getFilingId() == null) {
			return;
		}
		if (FilingStatus.DELETED.toString().equalsIgnoreCase(filing.getStatus())) {
			deleteFiling(filing.getFilingId());
			return;
		}
		ensureIndexExists();
		Map<String, Object> doc = buildMetadataMap(filing);
		doc.put("content", plainText == null ? "" : plainText);
		String body = OBJECT_MAPPER.writeValueAsString(doc);
		String path = "/" + encodeSegment(indexName) + "/_doc/" + encodeSegment(filing.getFilingId().toString());
		HttpResponse<String> response = sendRequest("PUT", path, body, REQUEST_TIMEOUT);
		if (response.statusCode() < 200 || response.statusCode() >= 300) {
			if (response.statusCode() == 404) {
				indexVerified = false;
			}
			throw new FullTextSearchException(
					"Failed to index filing " + filing.getFilingId() + " in OpenSearch: HTTP "
							+ response.statusCode() + " - " + response.body()
			);
		}
	}

	@Override
	public Set<UUID> indexFilingsBulk(Map<Filing, String> filingsWithText) {
		if (!isConfigured() || filingsWithText == null || filingsWithText.isEmpty()) {
			return Set.of();
		}
		ensureIndexExists();
		StringBuilder ndjson = new StringBuilder();
		List<UUID> sentIds = new ArrayList<>(filingsWithText.size());
		for (Map.Entry<Filing, String> entry : filingsWithText.entrySet()) {
			Filing filing = entry.getKey();
			if (filing == null || filing.getFilingId() == null) {
				continue;
			}
			if (FilingStatus.DELETED.toString().equalsIgnoreCase(filing.getStatus())) {
				continue;
			}
			Map<String, Object> action = Map.of(
					"index", Map.of("_index", indexName, "_id", filing.getFilingId().toString())
			);
			Map<String, Object> doc = buildMetadataMap(filing);
			doc.put("content", entry.getValue() == null ? "" : entry.getValue());
			ndjson.append(OBJECT_MAPPER.writeValueAsString(action)).append('\n');
			ndjson.append(OBJECT_MAPPER.writeValueAsString(doc)).append('\n');
			sentIds.add(filing.getFilingId());
		}
		if (sentIds.isEmpty()) {
			return Set.of();
		}
		HttpResponse<String> response = sendRequest("POST", "/_bulk", ndjson.toString(), BULK_REQUEST_TIMEOUT, "application/x-ndjson");
		if (response.statusCode() < 200 || response.statusCode() >= 300) {
			if (response.statusCode() == 404) {
				indexVerified = false;
			}
			throw new FullTextSearchException(
					"Failed OpenSearch _bulk indexing of " + sentIds.size() + " filings: HTTP "
							+ response.statusCode() + " - " + response.body()
			);
		}
		JsonNode root = OBJECT_MAPPER.readTree(response.body());
		JsonNode items = root.path("items");
		Set<UUID> succeeded = new LinkedHashSet<>();
		if (!items.isArray()) {
			succeeded.addAll(sentIds);
			return succeeded;
		}
		int failedCount = 0;
		for (JsonNode item : items) {
			JsonNode indexResp = item.path("index");
			int status = indexResp.path("status").asInt(0);
			String idStr = indexResp.path("_id").asText(null);
			if (status >= 200 && status < 300 && idStr != null) {
				try {
					succeeded.add(UUID.fromString(idStr));
				} catch (IllegalArgumentException ignored) {
					// Ignore malformed ID
				}
			} else {
				failedCount++;
			}
		}
		if (failedCount > 0) {
			LOG.warn("OpenSearch _bulk indexing had {} failed item(s) out of {}.", failedCount, sentIds.size());
		}
		return succeeded;
	}

	@Override
	public void syncFilingMetadata(Filing filing) {
		if (!isConfigured() || filing == null || filing.getFilingId() == null) {
			return;
		}
		if (FilingStatus.DELETED.toString().equalsIgnoreCase(filing.getStatus())) {
			deleteFiling(filing.getFilingId());
			return;
		}
		try {
			Map<String, Object> payload = Map.of("doc", buildMetadataMap(filing));
			String body = OBJECT_MAPPER.writeValueAsString(payload);
			String path = "/" + encodeSegment(indexName) + "/_update/" + encodeSegment(filing.getFilingId().toString());
			HttpResponse<String> response = sendRequest("POST", path, body, REQUEST_TIMEOUT);
			// 404 means this filing has not been full-text indexed yet; ignore safely.
			if (response.statusCode() != 404 && (response.statusCode() < 200 || response.statusCode() >= 300)) {
				LOG.warn("OpenSearch metadata sync returned HTTP {} for filing {}: {}",
						response.statusCode(), filing.getFilingId(), response.body());
			}
		} catch (Exception e) {
			LOG.warn("Failed to sync metadata to OpenSearch for filing {}: {}", filing.getFilingId(), e.getMessage());
		}
	}

	@Override
	public void deleteFiling(UUID filingId) {
		if (!isConfigured() || filingId == null) {
			return;
		}
		try {
			String path = "/" + encodeSegment(indexName) + "/_doc/" + encodeSegment(filingId.toString());
			HttpResponse<String> response = sendRequest("DELETE", path, null, REQUEST_TIMEOUT);
			if (response.statusCode() != 404 && (response.statusCode() < 200 || response.statusCode() >= 300)) {
				LOG.warn("OpenSearch delete returned HTTP {} for filing {}: {}",
						response.statusCode(), filingId, response.body());
			}
		} catch (Exception e) {
			LOG.warn("Failed to delete filing {} from OpenSearch: {}", filingId, e.getMessage());
		}
	}

	@Override
	public FullTextSearchResult search(
			SearchFilingsRequest request,
			boolean fcaFilingsEnabled,
			Map<String, Boolean> searchFieldSettings,
			ImportCutoffSettings importCutoffSettings
	) {
		if (!isConfigured() || request == null || !request.hasFullTextQuery()) {
			return FullTextSearchResult.empty();
		}
		ensureIndexExists();
		Map<String, Object> queryBody = buildSearchRequestBody(
				request,
				fcaFilingsEnabled,
				searchFieldSettings,
				importCutoffSettings
		);
		String jsonBody = OBJECT_MAPPER.writeValueAsString(queryBody);
		String path = "/" + encodeSegment(indexName) + "/_search";
		HttpResponse<String> response = sendRequest("POST", path, jsonBody, REQUEST_TIMEOUT);
		if (response.statusCode() == 404) {
			indexVerified = false;
			return FullTextSearchResult.empty();
		}
		if (response.statusCode() < 200 || response.statusCode() >= 300) {
			throw new FullTextSearchException(
					"OpenSearch query failed with HTTP " + response.statusCode() + ": " + response.body()
			);
		}
		return parseSearchResponse(response.body());
	}

	@Override
	public FullTextExportPage searchForExport(
			SearchFilingsRequest request,
			boolean fcaFilingsEnabled,
			Map<String, Boolean> searchFieldSettings,
			ImportCutoffSettings importCutoffSettings,
			List<Object> searchAfter,
			int batchSize
	) {
		if (!isConfigured() || request == null || !request.hasFullTextQuery()) {
			return FullTextExportPage.empty();
		}
		ensureIndexExists();
		Map<String, Object> queryBody = buildExportRequestBody(
				request,
				fcaFilingsEnabled,
				searchFieldSettings,
				importCutoffSettings,
				searchAfter,
				batchSize
		);
		String jsonBody = OBJECT_MAPPER.writeValueAsString(queryBody);
		String path = "/" + encodeSegment(indexName) + "/_search";
		HttpResponse<String> response = sendRequest("POST", path, jsonBody, REQUEST_TIMEOUT);
		if (response.statusCode() == 404) {
			indexVerified = false;
			return FullTextExportPage.empty();
		}
		if (response.statusCode() < 200 || response.statusCode() >= 300) {
			throw new FullTextSearchException(
					"OpenSearch export query failed with HTTP " + response.statusCode() + ": " + response.body()
			);
		}
		return parseExportResponse(response.body());
	}

	Map<String, Object> buildExportRequestBody(
			SearchFilingsRequest request,
			boolean fcaFilingsEnabled,
			Map<String, Boolean> searchFieldSettings,
			ImportCutoffSettings importCutoffSettings,
			List<Object> searchAfter,
			int batchSize
	) {
		Map<String, Object> body = buildSearchRequestBody(
				request,
				fcaFilingsEnabled,
				searchFieldSettings,
				importCutoffSettings
		);
		body.remove("highlight");
		body.remove("from");
		body.put("track_total_hits", false);
		body.put("size", Math.max(1, batchSize));
		if (searchAfter != null && !searchAfter.isEmpty()) {
			body.put("search_after", searchAfter);
		}
		return body;
	}

	FullTextExportPage parseExportResponse(String responseBody) {
		JsonNode root = OBJECT_MAPPER.readTree(responseBody);
		JsonNode hitArray = root.path("hits").path("hits");
		if (!hitArray.isArray() || hitArray.isEmpty()) {
			return FullTextExportPage.empty();
		}
		List<UUID> ids = new ArrayList<>(hitArray.size());
		List<Object> lastSortValues = null;
		for (JsonNode hit : hitArray) {
			String idStr = hit.path("_id").asText(null);
			if (idStr != null && !idStr.isBlank()) {
				try {
					ids.add(UUID.fromString(idStr));
				} catch (IllegalArgumentException ignored) {
					// Skip malformed IDs
				}
			}
			JsonNode sortNode = hit.path("sort");
			if (sortNode.isArray() && !sortNode.isEmpty()) {
				List<Object> values = new ArrayList<>(sortNode.size());
				for (JsonNode val : sortNode) {
					if (val.isNull()) {
						values.add(null);
					} else if (val.isIntegralNumber()) {
						values.add(val.longValue());
					} else if (val.isFloatingPointNumber()) {
						values.add(val.doubleValue());
					} else if (val.isBoolean()) {
						values.add(val.booleanValue());
					} else {
						values.add(val.asText());
					}
				}
				lastSortValues = values;
			}
		}
		return new FullTextExportPage(ids, lastSortValues);
	}

	Map<String, Object> buildSearchRequestBody(
			SearchFilingsRequest request,
			boolean fcaFilingsEnabled,
			Map<String, Boolean> searchFieldSettings
	) {
		return buildSearchRequestBody(request, fcaFilingsEnabled, searchFieldSettings, ImportCutoffSettings.disabled());
	}

	Map<String, Object> buildSearchRequestBody(
			SearchFilingsRequest request,
			boolean fcaFilingsEnabled,
			Map<String, Boolean> searchFieldSettings,
			ImportCutoffSettings importCutoffSettings
	) {
		List<Object> must = new ArrayList<>();
		List<Object> filter = new ArrayList<>();
		List<Object> mustNot = new ArrayList<>();

		// Free text query on document content using simple_query_string (safe on arbitrary user input).
		Map<String, Object> sqs = new LinkedHashMap<>();
		sqs.put("query", request.getFullTextQuery().trim());
		sqs.put("fields", List.of("content"));
		sqs.put("default_operator", "and");
		sqs.put("lenient", true);
		sqs.put("flags", "ALL");
		must.add(Map.of("simple_query_string", sqs));

		// Company name or company number filter
		String searchText = request.getSearchText();
		if (searchText != null && !searchText.isBlank()) {
			String trimmed = searchText.trim();
			if (databaseManager.companyNumberExists(trimmed)) {
				filter.add(Map.of("term", Map.of("company_number", trimmed)));
			} else {
				Map<String, Object> nameQuery = new LinkedHashMap<>();
				nameQuery.put("query", trimmed);
				nameQuery.put("fields", List.of("company_name"));
				nameQuery.put("default_operator", "and");
				nameQuery.put("lenient", true);
				must.add(Map.of("simple_query_string", nameQuery));
			}
		}

		// Status filter
		if (request.getStatus() != null && !request.getStatus().isBlank()) {
			filter.add(Map.of("term", Map.of("status", request.getStatus())));
		} else {
			mustNot.add(Map.of("term", Map.of("status", FilingStatus.DELETED.toString())));
		}

		// Registry & FCA toggle filter
		if (!fcaFilingsEnabled) {
			mustNot.add(Map.of("term", Map.of("registry_code", RegistryCode.FCA.getCode())));
		}
		if (request.getRegistryCode() != null && !request.getRegistryCode().isBlank()) {
			filter.add(Map.of("term", Map.of("registry_code", request.getRegistryCode())));
		}

		// Import cutoff date filter (matches SQL: exclude known dates strictly before cutoff, allow nulls)
		if (importCutoffSettings != null && importCutoffSettings.isActive()) {
			String cutoffIso = ISO_UTC.format(importCutoffSettings.cutoffStartOfDay());
			mustNot.add(Map.of("range", Map.of("filing_date", Map.of("lt", cutoffIso))));
			if (importCutoffSettings.applyToDocumentDate()) {
				mustNot.add(Map.of("range", Map.of("document_date", Map.of("lt", cutoffIso))));
			}
		}

		// Filing date range
		addDateRangeFilter("filing_date", request.getMinFilingDate(), request.getMaxFilingDate(), filter);

		// Document date range (if enabled)
		Map<String, Boolean> settings = searchFieldSettings == null ? Map.of() : searchFieldSettings;
		if (Boolean.TRUE.equals(settings.get(SearchFieldKey.DOCUMENT_DATE.getKey()))) {
			addDateRangeFilter("document_date", request.getMinDocumentDate(), request.getMaxDocumentDate(), filter);
		}

		// Advanced search facets
		if (Boolean.TRUE.equals(settings.get(SearchFieldKey.ENTITY_DORMANT.getKey()))
				&& request.isEntityDormantFilter()) {
			addDormantFilter(request.getEntityDormant(), filter);
		}
		if (Boolean.TRUE.equals(settings.get(SearchFieldKey.ACCOUNTING_STANDARDS_APPLIED.getKey()))
				&& request.isAccountingStandardsAppliedFilter()) {
			addTextFacetFilter(SearchFieldKey.ACCOUNTING_STANDARDS_APPLIED, request.getAccountingStandardsApplied(), filter);
		}
		if (Boolean.TRUE.equals(settings.get(SearchFieldKey.ACCOUNTS_STATUS_AUDITED_OR_UNAUDITED.getKey()))
				&& request.isAccountsStatusAuditedOrUnauditedFilter()) {
			addTextFacetFilter(SearchFieldKey.ACCOUNTS_STATUS_AUDITED_OR_UNAUDITED, request.getAccountsStatusAuditedOrUnaudited(), filter);
		}
		if (Boolean.TRUE.equals(settings.get(SearchFieldKey.ACCOUNTS_TYPE.getKey()))
				&& request.isAccountsTypeFilter()) {
			addTextFacetFilter(SearchFieldKey.ACCOUNTS_TYPE, request.getAccountsType(), filter);
		}
		if (Boolean.TRUE.equals(settings.get(SearchFieldKey.LEGAL_FORM_ENTITY.getKey()))
				&& request.isLegalFormEntityFilter()) {
			addTextFacetFilter(SearchFieldKey.LEGAL_FORM_ENTITY, request.getLegalFormEntity(), filter);
		}

		Map<String, Object> boolQuery = new LinkedHashMap<>();
		boolQuery.put("must", must);
		if (!filter.isEmpty()) {
			boolQuery.put("filter", filter);
		}
		if (!mustNot.isEmpty()) {
			boolQuery.put("must_not", mustNot);
		}

		List<Object> sort = new ArrayList<>();
		if (SearchFilingsRequest.FULL_TEXT_SORT_DATE.equals(request.getEffectiveFullTextSort())) {
			sort.add(Map.of("filing_date", Map.of("order", "desc", "missing", "_last")));
			sort.add(Map.of("_score", Map.of("order", "desc")));
		} else {
			sort.add(Map.of("_score", Map.of("order", "desc")));
			sort.add(Map.of("filing_date", Map.of("order", "desc", "missing", "_last")));
		}
		sort.add(Map.of("filing_id", Map.of("order", "asc")));

		Map<String, Object> contentHighlight = new LinkedHashMap<>();
		contentHighlight.put("type", "unified");
		contentHighlight.put("fragment_size", 200);
		contentHighlight.put("number_of_fragments", 2);

		Map<String, Object> highlight = new LinkedHashMap<>();
		highlight.put("encoder", "html");
		highlight.put("pre_tags", List.of("<mark>"));
		highlight.put("post_tags", List.of("</mark>"));
		highlight.put("fields", Map.of("content", contentHighlight));

		Map<String, Object> body = new LinkedHashMap<>();
		body.put("_source", false);
		body.put("track_total_hits", true);
		body.put("from", Math.max(0L, request.getOffset()));
		body.put("size", Math.max(1L, request.getLimit()));
		body.put("query", Map.of("bool", boolQuery));
		body.put("sort", sort);
		body.put("highlight", highlight);
		return body;
	}

	private void addDateRangeFilter(String fieldName, LocalDateTime min, LocalDateTime max, List<Object> filter) {
		if (min == null && max == null) {
			return;
		}
		Map<String, Object> range = new LinkedHashMap<>();
		if (min != null) {
			range.put("gte", ISO_UTC.format(min));
		}
		if (max != null) {
			range.put("lte", ISO_UTC.format(max));
		}
		filter.add(Map.of("range", Map.of(fieldName, range)));
	}

	private void addDormantFilter(List<String> selectedValues, List<Object> filter) {
		if (selectedValues == null || selectedValues.isEmpty()) {
			filter.add(Map.of("terms", Map.of("filing_id", List.of())));
			return;
		}
		boolean includeTrue = selectedValues.contains(SearchFilingsRequest.DORMANT_TRUE);
		boolean includeFalse = selectedValues.contains(SearchFilingsRequest.DORMANT_FALSE);
		boolean includeUnknown = selectedValues.contains(SearchFilingsRequest.DORMANT_UNKNOWN);
		if (includeTrue && includeFalse && includeUnknown) {
			return;
		}
		List<Object> should = new ArrayList<>();
		if (includeTrue) {
			should.add(Map.of("term", Map.of("entity_dormant", true)));
		}
		if (includeFalse) {
			should.add(Map.of("term", Map.of("entity_dormant", false)));
		}
		if (includeUnknown) {
			should.add(Map.of("bool", Map.of("must_not", List.of(Map.of("exists", Map.of("field", "entity_dormant"))))));
		}
		if (should.isEmpty()) {
			filter.add(Map.of("terms", Map.of("filing_id", List.of())));
		} else {
			filter.add(Map.of("bool", Map.of("should", should, "minimum_should_match", 1)));
		}
	}

	private void addTextFacetFilter(SearchFieldKey field, List<String> selectedValues, List<Object> filter) {
		if (selectedValues == null || selectedValues.isEmpty()) {
			filter.add(Map.of("terms", Map.of("filing_id", List.of())));
			return;
		}
		String fieldName = field.getColumnName();
		List<String> standardValues = field.getStandardValues();
		boolean includeUnknown = false;
		boolean includeOther = false;
		List<String> exactValues = new ArrayList<>();
		for (String value : selectedValues) {
			if (SearchFilingsRequest.UNKNOWN_VALUE.equals(value)) {
				includeUnknown = true;
			} else if (SearchFilingsRequest.OTHER_VALUE.equals(value)) {
				includeOther = true;
			} else if (value != null && !value.isEmpty()) {
				exactValues.add(value);
			}
		}
		if (includeUnknown && includeOther && exactValues.containsAll(standardValues)) {
			return;
		}
		List<Object> should = new ArrayList<>();
		if (!exactValues.isEmpty()) {
			should.add(Map.of("terms", Map.of(fieldName, exactValues)));
		}
		if (includeOther) {
			List<Object> otherMustNot = new ArrayList<>();
			otherMustNot.add(Map.of("term", Map.of(fieldName, "")));
			if (!standardValues.isEmpty()) {
				otherMustNot.add(Map.of("terms", Map.of(fieldName, standardValues)));
			}
			Map<String, Object> otherBool = new LinkedHashMap<>();
			otherBool.put("filter", List.of(Map.of("exists", Map.of("field", fieldName))));
			otherBool.put("must_not", otherMustNot);
			should.add(Map.of("bool", otherBool));
		}
		if (includeUnknown) {
			List<Object> unknownShould = List.of(
					Map.of("bool", Map.of("must_not", List.of(Map.of("exists", Map.of("field", fieldName))))),
					Map.of("term", Map.of(fieldName, ""))
			);
			should.add(Map.of("bool", Map.of("should", unknownShould, "minimum_should_match", 1)));
		}
		if (should.isEmpty()) {
			filter.add(Map.of("terms", Map.of("filing_id", List.of())));
		} else {
			filter.add(Map.of("bool", Map.of("should", should, "minimum_should_match", 1)));
		}
	}

	FullTextSearchResult parseSearchResponse(String responseBody) {
		JsonNode root = OBJECT_MAPPER.readTree(responseBody);
		JsonNode hitsNode = root.path("hits");
		long totalHits = hitsNode.path("total").path("value").asLong(0L);
		List<FullTextHit> hits = new ArrayList<>();
		JsonNode hitArray = hitsNode.path("hits");
		if (hitArray.isArray()) {
			for (JsonNode hit : hitArray) {
				String idStr = hit.path("_id").asText(null);
				if (idStr == null || idStr.isBlank()) {
					continue;
				}
				UUID filingId;
				try {
					filingId = UUID.fromString(idStr);
				} catch (IllegalArgumentException e) {
					continue;
				}
				String snippetHtml = extractSnippetHtml(hit.path("highlight").path("content"));
				hits.add(new FullTextHit(filingId, snippetHtml));
			}
		}
		return new FullTextSearchResult(totalHits, hits);
	}

	private String extractSnippetHtml(JsonNode contentHighlights) {
		if (!contentHighlights.isArray() || contentHighlights.isEmpty()) {
			return null;
		}
		List<String> fragments = new ArrayList<>();
		for (JsonNode fragment : contentHighlights) {
			String text = fragment.asText("");
			if (!text.isBlank()) {
				fragments.add(sanitizeSnippet(text));
			}
		}
		if (fragments.isEmpty()) {
			return null;
		}
		return String.join(" &hellip; ", fragments);
	}

	/**
	 * Preserves only {@code <mark>} and {@code </mark>} highlight tags and escapes
	 * any other angle brackets so snippets can never inject raw HTML or scripts.
	 */
	public static String sanitizeSnippet(String raw) {
		if (raw == null || raw.isEmpty()) {
			return "";
		}
		String tokenized = raw
				.replace("<mark>", MARK_OPEN_TOKEN)
				.replace("</mark>", MARK_CLOSE_TOKEN);
		String escaped = tokenized
				.replace("<", "&lt;")
				.replace(">", "&gt;");
		return escaped
				.replace(MARK_OPEN_TOKEN, "<mark>")
				.replace(MARK_CLOSE_TOKEN, "</mark>");
	}

	private Map<String, Object> buildMetadataMap(Filing filing) {
		Map<String, Object> doc = new LinkedHashMap<>();
		doc.put("filing_id", filing.getFilingId().toString());
		doc.put("company_name", filing.getCompanyName());
		doc.put("company_number", filing.getCompanyNumber());
		doc.put("registry_code", filing.getRegistryCode());
		doc.put("status", filing.getStatus());
		doc.put("filing_date", filing.getFilingDate() == null ? null : ISO_UTC.format(filing.getFilingDate()));
		doc.put("document_date", filing.getDocumentDate() == null ? null : ISO_UTC.format(filing.getDocumentDate()));
		doc.put("entity_dormant", filing.getEntityDormant());
		doc.put("accounting_standards_applied", normalizeBlankToNull(filing.getAccountingStandardsApplied()));
		doc.put("accounts_status_audited_or_unaudited", normalizeBlankToNull(filing.getAccountsStatusAuditedOrUnaudited()));
		doc.put("accounts_type", normalizeBlankToNull(filing.getAccountsType()));
		doc.put("legal_form_entity", normalizeBlankToNull(filing.getLegalFormEntity()));
		return doc;
	}

	private String normalizeBlankToNull(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		return value;
	}

	private String buildIndexDefinitionJson() {
		Map<String, Object> properties = new LinkedHashMap<>();
		properties.put("filing_id", Map.of("type", "keyword"));
		properties.put("content", Map.of(
				"type", "text",
				"analyzer", "english",
				"index_options", "offsets"
		));
		properties.put("company_name", Map.of(
				"type", "text",
				"analyzer", "english",
				"fields", Map.of("keyword", Map.of("type", "keyword"))
		));
		properties.put("company_number", Map.of("type", "keyword"));
		properties.put("registry_code", Map.of("type", "keyword"));
		properties.put("status", Map.of("type", "keyword"));
		properties.put("filing_date", Map.of("type", "date"));
		properties.put("document_date", Map.of("type", "date"));
		properties.put("entity_dormant", Map.of("type", "boolean"));
		properties.put("accounting_standards_applied", Map.of("type", "keyword"));
		properties.put("accounts_status_audited_or_unaudited", Map.of("type", "keyword"));
		properties.put("accounts_type", Map.of("type", "keyword"));
		properties.put("legal_form_entity", Map.of("type", "keyword"));

		Map<String, Object> indexSettings = new LinkedHashMap<>();
		indexSettings.put("number_of_shards", 1);
		indexSettings.put("number_of_replicas", 0);
		indexSettings.put("codec", "best_compression");
		indexSettings.put("max_result_window", 100000);

		Map<String, Object> definition = new LinkedHashMap<>();
		definition.put("settings", Map.of("index", indexSettings));
		definition.put("mappings", Map.of("properties", properties));
		return OBJECT_MAPPER.writeValueAsString(definition);
	}

	private HttpResponse<String> sendRequest(String method, String path, String jsonBody, Duration timeout) {
		return sendRequest(method, path, jsonBody, timeout, "application/json");
	}

	private HttpResponse<String> sendRequest(
			String method,
			String path,
			String jsonBody,
			Duration timeout,
			String contentType
	) {
		HttpRequest.Builder builder = HttpRequest.newBuilder()
				.uri(URI.create(baseUrl + path))
				.timeout(timeout)
				.header("Accept", "application/json");
		if (authHeader != null) {
			builder.header("Authorization", authHeader);
		}
		if (jsonBody != null) {
			builder.header("Content-Type", contentType);
			builder.method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
		} else {
			builder.method(method, HttpRequest.BodyPublishers.noBody());
		}
		try {
			return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new FullTextSearchException("Interrupted while communicating with OpenSearch.", e);
		} catch (IOException e) {
			throw new FullTextSearchException("Failed to communicate with OpenSearch: " + e.getMessage(), e);
		}
	}

	private String encodeSegment(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}
}
