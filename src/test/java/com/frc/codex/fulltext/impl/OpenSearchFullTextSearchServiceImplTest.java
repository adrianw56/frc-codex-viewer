package com.frc.codex.fulltext.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.frc.codex.database.DatabaseManager;
import com.frc.codex.fulltext.FullTextExportPage;
import com.frc.codex.fulltext.FullTextSearchResult;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.SearchFieldKey;
import com.frc.codex.model.SearchFilingsRequest;
import com.frc.codex.properties.FilingIndexProperties;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@ExtendWith(MockitoExtension.class)
class OpenSearchFullTextSearchServiceImplTest {
	private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

	@Mock
	private FilingIndexProperties properties;

	@Mock
	private DatabaseManager databaseManager;

	private OpenSearchFullTextSearchServiceImpl service;

	@BeforeEach
	void setUp() {
		when(properties.openSearchUrl()).thenReturn("http://opensearch.localhost:9200/");
		when(properties.openSearchIndexName()).thenReturn("filings_full_text");
		when(properties.openSearchUsername()).thenReturn("");
		when(properties.openSearchPassword()).thenReturn("");
		service = new OpenSearchFullTextSearchServiceImpl(properties, databaseManager);
	}

	@Test
	void isConfiguredStripsTrailingSlash() {
		assertThat(service.isConfigured()).isTrue();
		assertThat(service.getEndpointUrl()).isEqualTo("http://opensearch.localhost:9200");
		assertThat(service.getIndexName()).isEqualTo("filings_full_text");
	}

	@Test
	void sanitizeSnippetPreservesOnlyMarkTagsAndEscapesHtml() {
		String raw = "Before <mark>going concern</mark> <script>alert(1)</script> <b>bold</b>";
		String sanitized = OpenSearchFullTextSearchServiceImpl.sanitizeSnippet(raw);
		assertThat(sanitized).isEqualTo(
				"Before <mark>going concern</mark> &lt;script&gt;alert(1)&lt;/script&gt; &lt;b&gt;bold&lt;/b&gt;"
		);
	}

	@Test
	void buildSearchRequestBodyCombinesFullTextWithMetadataFiltersAndRelevanceSort() throws Exception {
		when(databaseManager.companyNumberExists("01234567")).thenReturn(true);

		SearchFilingsRequest req = new SearchFilingsRequest();
		req.setSearchText("01234567");
		req.setFullTextQuery("\"going concern\" +audit* -dormant");
		req.setFullTextSort(SearchFilingsRequest.FULL_TEXT_SORT_RELEVANCE);
		req.setRegistryCode("CH");
		req.setMinFilingDateYear(2024);
		req.setMaxFilingDateYear(2025);
		req.setEntityDormantFilter(true);
		req.setEntityDormant(List.of(SearchFilingsRequest.DORMANT_FALSE));
		req.setAccountingStandardsAppliedFilter(true);
		req.setAccountingStandardsApplied(List.of("FRS102", SearchFilingsRequest.UNKNOWN_VALUE));
		req.setPageNumber(2);
		req.setPageSize(25);

		Map<String, Boolean> settings = Map.of(
				SearchFieldKey.DOCUMENT_DATE.getKey(), true,
				SearchFieldKey.ENTITY_DORMANT.getKey(), true,
				SearchFieldKey.ACCOUNTING_STANDARDS_APPLIED.getKey(), true
		);

		Map<String, Object> body = service.buildSearchRequestBody(req, false, settings);
		JsonNode root = OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(body));

		assertThat(root.path("from").asInt()).isEqualTo(25);
		assertThat(root.path("size").asInt()).isEqualTo(25);
		assertThat(root.path("track_total_hits").asBoolean()).isTrue();
		assertThat(root.path("query").path("bool").path("must").get(0)
				.path("simple_query_string").path("query").asText())
				.isEqualTo("\"going concern\" +audit* -dormant");
		assertThat(root.path("sort").get(0).has("_score")).isTrue();
		assertThat(root.path("highlight").path("encoder").asText()).isEqualTo("html");

		String json = root.toString();
		assertThat(json).contains("\"company_number\":\"01234567\"");
		assertThat(json).contains("\"registry_code\":\"FCA\"");
		assertThat(json).contains("\"registry_code\":\"CH\"");
		assertThat(json).contains("\"entity_dormant\":false");
		assertThat(json).contains("\"FRS102\"");
	}

	@Test
	void buildSearchRequestBodyUsesFilingDateSortWhenRequested() throws Exception {
		SearchFilingsRequest req = new SearchFilingsRequest();
		req.setFullTextQuery("climate");
		req.setFullTextSort(SearchFilingsRequest.FULL_TEXT_SORT_DATE);
		req.setPageNumber(1);
		req.setPageSize(25);

		Map<String, Object> body = service.buildSearchRequestBody(req, true, Map.of());
		JsonNode root = OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(body));

		assertThat(root.path("sort").get(0).has("filing_date")).isTrue();
		assertThat(root.path("sort").get(1).has("_score")).isTrue();
	}

	@Test
	void buildSearchRequestBodyAddsImportCutoffMustNotRanges() throws Exception {
		SearchFilingsRequest req = new SearchFilingsRequest();
		req.setFullTextQuery("climate");
		req.setPageNumber(1);
		req.setPageSize(25);

		ImportCutoffSettings filingOnly = new ImportCutoffSettings(LocalDate.of(2024, 1, 1), false);
		Map<String, Object> bodyFilingOnly = service.buildSearchRequestBody(req, true, Map.of(), filingOnly);
		String jsonFilingOnly = OBJECT_MAPPER.writeValueAsString(bodyFilingOnly);
		assertThat(jsonFilingOnly).contains("\"filing_date\":{\"lt\":\"2024-01-01T00:00:00Z\"}");
		assertThat(jsonFilingOnly).doesNotContain("\"document_date\":{\"lt\":");

		ImportCutoffSettings bothDates = new ImportCutoffSettings(LocalDate.of(2024, 1, 1), true);
		Map<String, Object> bodyBoth = service.buildSearchRequestBody(req, true, Map.of(), bothDates);
		String jsonBoth = OBJECT_MAPPER.writeValueAsString(bodyBoth);
		assertThat(jsonBoth).contains("\"filing_date\":{\"lt\":\"2024-01-01T00:00:00Z\"}");
		assertThat(jsonBoth).contains("\"document_date\":{\"lt\":\"2024-01-01T00:00:00Z\"}");
	}

	@Test
	void parseSearchResponseExtractsTotalIdsAndSanitizedSnippets() {
		UUID id1 = UUID.fromString("11111111-1111-1111-1111-111111111111");
		UUID id2 = UUID.fromString("22222222-2222-2222-2222-222222222222");
		String responseJson = """
				{
				  "hits": {
				    "total": { "value": 42, "relation": "eq" },
				    "hits": [
				      {
				        "_id": "11111111-1111-1111-1111-111111111111",
				        "highlight": {
				          "content": [
				            "The directors reviewed <mark>going concern</mark>.",
				            "Unescaped <img src=x> <mark>audit</mark> note."
				          ]
				        }
				      },
				      {
				        "_id": "22222222-2222-2222-2222-222222222222"
				      }
				    ]
				  }
				}
				""";

		FullTextSearchResult result = service.parseSearchResponse(responseJson);
		assertThat(result.totalHits()).isEqualTo(42L);
		assertThat(result.hits()).hasSize(2);
		assertThat(result.hits().get(0).filingId()).isEqualTo(id1);
		assertThat(result.hits().get(0).snippetHtml())
				.contains("<mark>going concern</mark>")
				.contains("&lt;img src=x&gt; <mark>audit</mark>")
				.contains("&hellip;");
		assertThat(result.hits().get(1).filingId()).isEqualTo(id2);
		assertThat(result.hits().get(1).snippetHtml()).isNull();
	}

	@Test
	void buildExportRequestBodyOmitsHighlightAndUsesSearchAfter() throws Exception {
		SearchFilingsRequest req = new SearchFilingsRequest();
		req.setFullTextQuery("climate");
		req.setFullTextSort(SearchFilingsRequest.FULL_TEXT_SORT_DATE);

		Map<String, Object> body = service.buildExportRequestBody(
				req,
				true,
				Map.of(),
				ImportCutoffSettings.disabled(),
				List.of(1700000000000L, 1.5d, "11111111-1111-1111-1111-111111111111"),
				500
		);
		JsonNode root = OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(body));

		assertThat(root.has("highlight")).isFalse();
		assertThat(root.has("from")).isFalse();
		assertThat(root.path("track_total_hits").asBoolean()).isFalse();
		assertThat(root.path("size").asInt()).isEqualTo(500);
		assertThat(root.path("search_after").size()).isEqualTo(3);
	}

	@Test
	void parseExportResponseExtractsIdsAndSortCursor() {
		String responseJson = """
				{
				  "hits": {
				    "hits": [
				      {
				        "_id": "11111111-1111-1111-1111-111111111111",
				        "sort": [1735689600000, 2.5, "11111111-1111-1111-1111-111111111111"]
				      },
				      {
				        "_id": "22222222-2222-2222-2222-222222222222",
				        "sort": [1735603200000, 1.25, "22222222-2222-2222-2222-222222222222"]
				      }
				    ]
				  }
				}
				""";

		FullTextExportPage page = service.parseExportResponse(responseJson);
		assertThat(page.filingIds()).containsExactly(
				UUID.fromString("11111111-1111-1111-1111-111111111111"),
				UUID.fromString("22222222-2222-2222-2222-222222222222")
		);
		assertThat(page.nextSearchAfter()).containsExactly(
				1735603200000L,
				1.25d,
				"22222222-2222-2222-2222-222222222222"
		);
	}
}
