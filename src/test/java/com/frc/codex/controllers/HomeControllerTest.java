package com.frc.codex.controllers;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.RestTestClient;

import com.frc.codex.database.impl.TestDatabaseManagerImpl;
import com.frc.codex.fulltext.FullTextHit;
import com.frc.codex.fulltext.impl.TestFullTextSearchServiceImpl;
import com.frc.codex.impl.TestFilingIndexPropertiesImpl;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingStatus;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.model.SearchFilingsRequest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@ActiveProfiles("test")
class HomeControllerTest {

	@Autowired
	private RestTestClient restClient;

	@Autowired
	private TestDatabaseManagerImpl databaseManager;

	@Autowired
	private TestFullTextSearchServiceImpl fullTextSearchService;

	@Autowired
	private TestFilingIndexPropertiesImpl properties;

	@AfterEach
	void resetStubs() {
		databaseManager.setStubbedSearchFilings(List.of());
		databaseManager.setStubbedSearchFilingsCountOverride(null);
		databaseManager.setFcaFilingsEnabled(true);
		databaseManager.setFullTextSearchEnabled(false);
		databaseManager.updateImportCutoffSettings(ImportCutoffSettings.disabled());
		fullTextSearchService.reset();
		properties.setSupportEmail(null);
		properties.setPrivacyNoticeUrl(TestFilingIndexPropertiesImpl.DEFAULT_PRIVACY_NOTICE_URL);
		properties.setShowBetaBanner(true);
	}

	@Test
	void healthPage() {
		restClient.get().uri("/health")
			.exchange()
			.expectStatus().isOk();
	}

	@Test
	void indexPage() {
		restClient.get().uri("/")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("UK iXBRL Viewer");
				assertThat(body).doesNotContain("const translationResources =");
				assertThat(body).contains("supportedLanguages");
				assertThat(body).contains("href=\"/user-guide\"");
				assertThat(body).doesNotContain("href=\"/User_Guide.pdf\"");
			});
	}

	@Test
	void userGuidePageRendersHtmlGuideAndScreenshots() {
		var pageResult = restClient.get().uri("/user-guide")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.returnResult();
		String body = pageResult.getResponseBody();
		assertThat(body).contains("User Guide - UK iXBRL Viewer");
		assertThat(body).contains("Free Text Search");
		assertThat(body).contains("Advanced Search &amp; Taxonomy Filters");
		assertThat(body).contains("Exporting Search Results to CSV");
		assertThat(body).contains("/images/user-guide/search-form-mobile.png");
		assertThat(body).contains("/images/user-guide/search-results-desktop.png");
		assertThat(body).contains("https://docs.ukixbrlviewer.org.uk/en/latest/");
		assertThat(body).doesNotContainIgnoringCase("fork");

		var cssMatcher = java.util.regex.Pattern.compile("(/style-[a-f0-9]+\\.css)").matcher(body);
		assertThat(cssMatcher.find()).isTrue();
		restClient.get().uri(cssMatcher.group(1))
			.exchange()
			.expectStatus().isOk()
			.expectHeader().contentTypeCompatibleWith("text/css")
			.expectHeader().value("Cache-Control", cc -> assertThat(cc).contains("public"));

		restClient.get().uri("/images/user-guide/search-form-mobile.png")
			.exchange()
			.expectStatus().isOk()
			.expectHeader().contentType("image/png");
	}

	@Test
	void legacyUserGuidePdfRedirectsToHtmlUserGuide() {
		restClient.get().uri("/User_Guide.pdf")
			.exchange()
			.expectStatus().isOk()
			.expectHeader().contentTypeCompatibleWith("text/html")
			.expectBody(String.class)
			.value(body -> assertThat(body).contains("User Guide - UK iXBRL Viewer"));
	}

	@Test
	void contactUsUsesConfiguredSupportEmailAndFooterUsesConfiguredPrivacyNoticeUrl() {
		properties.setSupportEmail("support@example.org");
		properties.setPrivacyNoticeUrl("https://example.org/privacy");

		restClient.get().uri("/help")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("href=\"mailto:support@example.org\"");
				assertThat(body).contains("support@example.org");
				assertThat(body).contains("href=\"https://example.org/privacy\"");
				assertThat(body).doesNotContain("Stakeholder_Engagement_Privacy_Notice");
			});

		properties.setPrivacyNoticeUrl(null);
		restClient.get().uri("/")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> assertThat(body).doesNotContain("data-i18n=\"fragments:privacyNotice\""));
	}

	@Test
	void betaBannerShownByDefaultAndHiddenWhenDisabled() {
		restClient.get().uri("/")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> assertThat(body).contains("class=\"govuk-phase-banner\""));

		properties.setShowBetaBanner(false);
		restClient.get().uri("/")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> assertThat(body).doesNotContain("class=\"govuk-phase-banner\""));

		restClient.get().uri("/user-guide")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> assertThat(body).doesNotContain("class=\"govuk-phase-banner\""));
	}

	@Test
	void accessibilityStatementPageAndLegacyPdfRedirectWork() {
		properties.setSupportEmail("a11y@example.org");

		restClient.get().uri("/accessibility-statement")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("Accessibility Statement - UK iXBRL Viewer");
				assertThat(body).contains("href=\"mailto:a11y@example.org\"");
				assertThat(body).contains("id=\"dark-mode\"");
				assertThat(body).contains("aria-label=\"Toggle dark mode\"");
			});

		restClient.get().uri("/UK_iXBRL_Viewer_Accessibility_Statement_January_2025.pdf")
			.exchange()
			.expectStatus().isOk()
			.expectHeader().contentTypeCompatibleWith("text/html")
			.expectBody(String.class)
			.value(body -> assertThat(body).contains("Accessibility Statement - UK iXBRL Viewer"));
	}

	@Test
	void searchPageUsesAccessibleHeadingsAndTooltipButtons() {
		databaseManager.setStubbedSearchFilings(List.of(sampleFiling()));

		restClient.get().uri("/?searchText=Acme")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("<h2 class=\"govuk-heading-m\" data-i18n=\"index:results.header\">Results</h2>");
				assertThat(body).doesNotContain("<h1 class=\"govuk-fieldset__legend\">");
				assertThat(body).contains("class=\"index-link tooltip-trigger-btn\"");
				assertThat(body).contains("aria-label=\"Toggle dark mode\"");
				assertThat(body).contains("href=\"/accessibility-statement\"");
				assertThat(body).doesNotContain("UK_iXBRL_Viewer_Accessibility_Statement_January_2025.pdf");
			});
	}

	@Test
	void i18nEndpointServesCachedLanguageJsonWithEtag() {
		var result = restClient.get().uri("/i18n/en.json")
			.exchange()
			.expectStatus().isOk()
			.expectHeader().value("Cache-Control", cc -> assertThat(cc).contains("public").contains("max-age=86400"))
			.expectHeader().exists("ETag")
			.expectBody(String.class)
			.returnResult();

		assertThat(result.getResponseBody()).contains("UK iXBRL Viewer");
		String etag = result.getResponseHeaders().getETag();

		restClient.get().uri("/i18n/en.json")
			.header("If-None-Match", etag)
			.exchange()
			.expectStatus().isEqualTo(304);

		restClient.get().uri("/i18n/zz.json")
			.exchange()
			.expectStatus().isNotFound();
	}

	@Test
	void staticAssetsReturnPublicCacheControlHeaders() {
		restClient.get().uri("/style.css")
			.exchange()
			.expectStatus().isOk()
			.expectHeader().value("Cache-Control", cc -> {
				assertThat(cc).contains("public");
				assertThat(cc).doesNotContain("no-store");
			});
	}

	@Test
	void notFoundPage() {
		restClient.get().uri("/nonexistent")
			.exchange()
			.expectStatus().isNotFound();
	}

	@Test
	void searchResultsPageShowsCleanExportLink() {
		databaseManager.setStubbedSearchFilings(List.of(sampleFiling()));

		restClient.get().uri("/?searchText=Acme&registryCode=CH")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("Export results as CSV");
				assertThat(body).contains("href=\"/export?searchText=Acme&amp;registryCode=CH\"");
				assertThat(body).doesNotContain("data-tooltip-key=\"index:results.exportCsvLimitTooltip\"");
				assertThat(body).doesNotContain("aria-label=\"Export limited to 50,000 results\"");
			});
	}

	@Test
	void searchResultsPageShowsExportLimitWarningWhenMoreThan50000Results() {
		databaseManager.setStubbedSearchFilings(List.of(sampleFiling()));
		databaseManager.setStubbedSearchFilingsCountOverride(50_000L);

		restClient.get().uri("/?searchText=Acme")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).doesNotContain("data-tooltip-key=\"index:results.exportCsvLimitTooltip\"");
				assertThat(body).doesNotContain("aria-label=\"Export limited to 50,000 results\"");
			});

		databaseManager.setStubbedSearchFilingsCountOverride(50_001L);

		restClient.get().uri("/?searchText=Acme")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("data-tooltip-key=\"index:results.exportCsvLimitTooltip\"");
				assertThat(body).contains("aria-label=\"Export limited to 50,000 results\"");
				assertThat(body).contains("data-tooltip-key=\"index:results.exportCsvLimitTooltip\" data-export-limit-warning=\"true\"");
			});
	}

	@Test
	void searchResultsPageClampsOutOfRangePageNumber() {
		databaseManager.setStubbedSearchFilings(List.of(sampleFiling()));

		restClient.get().uri("/?searchText=Acme&pageNumber=99")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("Acme,");
				assertThat(body).doesNotContain("No filings matched your search criteria.");
			});
	}

	@Test
	void searchResultsPageOpensAdvancedSearchWhenDocumentDateUsed() {
		databaseManager.setStubbedSearchFilings(List.of(sampleFiling()));

		restClient.get().uri("/?searchText=Acme&minDocumentDateYear=2025")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> assertThat(body).contains("<details class=\"govuk-details\" open=\"open\">"));
	}

	@Test
	void strayQueryParameterDoesNotTriggerSearch() {
		databaseManager.setStubbedSearchFilings(List.of(sampleFiling()));

		restClient.get().uri("/?utm_source=test")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> assertThat(body).doesNotContain("class=\"search-result\""));
	}

	@Test
	void exportSearchResultsReturnsCsvWithViewerLinkAndSanitizedFormulas() {
		Filing formulaFiling = Filing.builder()
				.filingId("22222222-2222-2222-2222-222222222222")
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("=HYPERLINK(\"http://evil\")")
				.companyNumber("99999999")
				.stubViewerUrl("index.html")
				.build();
		databaseManager.setStubbedSearchFilings(List.of(sampleFiling(), formulaFiling));

		restClient.get().uri("/export?searchText=Acme")
			.exchange()
			.expectStatus().isOk()
			.expectHeader().contentType("text/csv; charset=UTF-8")
			.expectHeader().valueEquals("Content-Disposition", "attachment; filename=\"search-results.csv\"")
			.expectBody(String.class)
			.value(csv -> {
				String[] lines = csv.stripTrailing().split("\\r?\\n");
				assertThat(lines).hasSize(3);
				assertThat(lines[0]).isEqualTo(
						"Company Name,Company Number,Registry,Document Date,Date Filed,Entity Dormant,Accounting Standards,Audit Status,Accounts Type,Legal Form,Viewer Link");
				assertThat(lines[1]).contains("\"Acme, Ltd\"");
				assertThat(lines[1]).contains("01234567");
				assertThat(lines[1]).contains("Companies House");
				assertThat(lines[1]).contains("2025-03-31");
				assertThat(lines[1]).contains("2025-06-15");
				assertThat(lines[1]).contains("Not dormant");
				assertThat(lines[1]).contains("FRS 102");
				assertThat(lines[1]).contains("Full accounts");
				assertThat(lines[1]).contains("\"Private limited company, Ltd\"");
				assertThat(lines[1]).contains("/view/11111111-1111-1111-1111-111111111111/index.html");
				assertThat(lines[1]).contains("http://");
				assertThat(lines[2]).startsWith("\"'=HYPERLINK(");
			});
	}

	@Test
	void exportSearchResultsRejectsInvalidDate() {
		restClient.get().uri("/export?minFilingDateMonth=5")
			.exchange()
			.expectStatus().isBadRequest();
	}

	@Test
	void searchFilingsRequestExportLinkOmitsPageNumber() {
		SearchFilingsRequest request = new SearchFilingsRequest();
		request.setSearchText("Acme");
		request.setPageNumber(3);
		request.setRegistryCode("CH");
		assertThat(request.getExportLink()).isEqualTo("/export?searchText=Acme&registryCode=CH");
	}

	@Test
	void indexPageShowsAllRegistryOptionsWhenFcaEnabled() {
		restClient.get().uri("/")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("Financial Conduct Authority (FCA)");
				assertThat(body).contains("Companies House");
				assertThat(body).contains("data-i18n=\"index:registry.any\"");
			});
	}

	@Test
	void indexPageFixesRegistryDropdownToCompaniesHouseWhenFcaDisabled() {
		databaseManager.setFcaFilingsEnabled(false);

		restClient.get().uri("/")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("<select class=\"govuk-select\" id=\"registryCode\" disabled=\"disabled\"");
				assertThat(body).contains("<input type=\"hidden\" name=\"registryCode\" value=\"CH\">");
				assertThat(body).contains("<option value=\"CH\" selected=\"selected\">Companies House</option>");
				assertThat(body).doesNotContain("Financial Conduct Authority (FCA)");
				assertThat(body).doesNotContain("data-i18n=\"index:registry.any\"");
			});
	}

	@Test
	void searchAndExportExcludeFcaFilingsWhenDisabledAndRestoreWhenReenabled() {
		databaseManager.setStubbedSearchFilings(List.of(sampleFiling(), sampleFcaFiling()));

		// Enabled by default: both CH and FCA filings appear in search and CSV export
		restClient.get().uri("/?searchText=Acme")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("Acme,");
				assertThat(body).contains("FCA ACME PLC");
			});

		// Turn FCA filings OFF
		databaseManager.setFcaFilingsEnabled(false);

		// Search returns only CH filings
		restClient.get().uri("/?searchText=Acme")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("Acme,");
				assertThat(body).doesNotContain("FCA ACME PLC");
				assertThat(body).contains("href=\"/export?searchText=Acme&amp;registryCode=CH\"");
			});

		// Explicit registryCode=FCA query returns no results
		restClient.get().uri("/?registryCode=FCA")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("No filings matched your search criteria.");
				assertThat(body).doesNotContain("FCA ACME PLC");
			});

		// CSV export omits FCA filings
		restClient.get().uri("/export?searchText=Acme")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(csv -> {
				String[] lines = csv.stripTrailing().split("\\r?\\n");
				assertThat(lines).hasSize(2);
				assertThat(lines[1]).contains("01234567");
				assertThat(csv).doesNotContain("FCA ACME PLC");
			});

		// CSV export with explicit registryCode=FCA returns headers only
		restClient.get().uri("/export?registryCode=FCA")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(csv -> {
				String[] lines = csv.stripTrailing().split("\\r?\\n");
				assertThat(lines).hasSize(1);
			});

		// Turn FCA filings BACK ON: preserved FCA filing is immediately restored
		databaseManager.setFcaFilingsEnabled(true);

		restClient.get().uri("/?searchText=Acme")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("Acme,");
				assertThat(body).contains("FCA ACME PLC");
			});
	}

	@Test
	void freeTextSearchBlockHiddenWhenDisabledAndShownWithTooltipWhenEnabled() {
		// Disabled by default
		restClient.get().uri("/")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> assertThat(body).doesNotContain("id=\"free-text-search-details\""));

		// Enabled via admin setting
		databaseManager.setFullTextSearchEnabled(true);
		restClient.get().uri("/")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("id=\"free-text-search-details\"");
				assertThat(body).contains("Free text search");
				assertThat(body).contains("Prefix wildcard: audit*");
				assertThat(body).contains("id=\"full-text-sort\"");
				assertThat(body.indexOf("id=\"free-text-search-details\""))
						.isLessThan(body.indexOf("data-i18n=\"index:advancedSearch.header\""));
			});
	}

	@Test
	void freeTextSearchRendersSnippetsAndRespectsSortAndExport() {
		Filing filing = sampleFiling();
		databaseManager.setFullTextSearchEnabled(true);
		databaseManager.setStubbedSearchFilings(List.of(filing));
		fullTextSearchService.setStubbedHits(List.of(
				new FullTextHit(filing.getFilingId(), "Directors reviewed <mark>going concern</mark> assumptions.")
		));

		restClient.get().uri("/?fullTextQuery=going+concern&fullTextSort=date")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("id=\"free-text-search-details\" class=\"govuk-details\" open=\"open\"");
				assertThat(body).contains("Acme,");
				assertThat(body).contains("class=\"full-text-snippet\"");
				assertThat(body).contains("<mark>going concern</mark>");
				assertThat(body).contains("fullTextQuery=going+concern");
			});

		assertThat(fullTextSearchService.getLastSearchRequest().getEffectiveFullTextSort()).isEqualTo("date");

		// CSV export uses OpenSearch results when free text query is active
		restClient.get().uri("/export?fullTextQuery=going+concern")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(csv -> {
				String[] lines = csv.stripTrailing().split("\\r?\\n");
				assertThat(lines).hasSize(2);
				assertThat(lines[1]).contains("01234567");
			});
	}

	@Test
	void freeTextSearchShowsFriendlyErrorWhenOpenSearchUnavailable() {
		databaseManager.setFullTextSearchEnabled(true);
		fullTextSearchService.setFailNextSearch(true);

		restClient.get().uri("/?fullTextQuery=climate")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> assertThat(body).contains("Free text search is temporarily unavailable."));
	}

	@Test
	void importCutoffNoticeShownOnFrontendAndHidesPreCutoffFilingsAcrossSearchAndExport() {
		// Unset by default: notice is not shown
		restClient.get().uri("/")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> assertThat(body).doesNotContain("id=\"import-cutoff-notice\""));

		Filing oldFilingDate = Filing.builder()
				.filingId("44444444-4444-4444-4444-444444444444")
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("OLD FILING DATE LTD")
				.companyNumber("11111111")
				.filingDate(LocalDateTime.of(2023, 12, 31, 0, 0))
				.documentDate(LocalDateTime.of(2023, 9, 30, 0, 0))
				.stubViewerUrl("index.html")
				.build();
		Filing oldDocDate = Filing.builder()
				.filingId("55555555-5555-5555-5555-555555555555")
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("OLD DOC DATE LTD")
				.companyNumber("22222222")
				.filingDate(LocalDateTime.of(2024, 5, 1, 0, 0))
				.documentDate(LocalDateTime.of(2023, 12, 31, 0, 0))
				.stubViewerUrl("index.html")
				.build();
		Filing noDocDateRecent = Filing.builder()
				.filingId("66666666-6666-6666-6666-666666666666")
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("NO DOC DATE RECENT LTD")
				.companyNumber("33333333")
				.filingDate(LocalDateTime.of(2024, 3, 1, 0, 0))
				.documentDate(null)
				.stubViewerUrl("index.html")
				.build();
		databaseManager.setStubbedSearchFilings(List.of(sampleFiling(), oldFilingDate, oldDocDate, noDocDateRecent));

		// Filing date only mode: hides oldFilingDate, keeps oldDocDate and noDocDateRecent
		databaseManager.updateImportCutoffSettings(new ImportCutoffSettings(LocalDate.of(2024, 1, 1), false));
		restClient.get().uri("/?searchText=LTD")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("id=\"import-cutoff-notice\"");
				assertThat(body).contains("Only filings with a filing date on or after");
				assertThat(body).contains("1 January 2024");
				assertThat(body).doesNotContain("OLD FILING DATE LTD");
				assertThat(body).contains("OLD DOC DATE LTD");
				assertThat(body).contains("NO DOC DATE RECENT LTD");
			});

		// Both dates mode: hides oldFilingDate and oldDocDate, keeps sampleFiling and noDocDateRecent
		databaseManager.updateImportCutoffSettings(new ImportCutoffSettings(LocalDate.of(2024, 1, 1), true));
		restClient.get().uri("/?searchText=LTD")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("id=\"import-cutoff-notice\"");
				assertThat(body).contains("Only filings with a filing date and document date on or after");
				assertThat(body).contains("1 January 2024");
				assertThat(body).contains("filings without a recorded document date are included based on their filing date");
				assertThat(body).doesNotContain("OLD FILING DATE LTD");
				assertThat(body).doesNotContain("OLD DOC DATE LTD");
				assertThat(body).contains("NO DOC DATE RECENT LTD");
				assertThat(body).contains("Acme,");
			});

		// CSV export also excludes pre-cutoff filings
		restClient.get().uri("/export?searchText=LTD")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(csv -> {
				assertThat(csv).doesNotContain("OLD FILING DATE LTD");
				assertThat(csv).doesNotContain("OLD DOC DATE LTD");
				assertThat(csv).contains("NO DOC DATE RECENT LTD");
				assertThat(csv).contains("01234567");
			});

		// Full text search passes cutoff to OpenSearch service
		databaseManager.setFullTextSearchEnabled(true);
		fullTextSearchService.setStubbedHits(List.of(
				new FullTextHit(sampleFiling().getFilingId(), "<mark>audit</mark>"),
				new FullTextHit(oldDocDate.getFilingId(), "<mark>audit</mark>")
		));
		restClient.get().uri("/?fullTextQuery=audit")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("Acme,");
				assertThat(body).doesNotContain("OLD DOC DATE LTD");
			});
		assertThat(fullTextSearchService.getLastImportCutoffSettings())
				.isEqualTo(new ImportCutoffSettings(LocalDate.of(2024, 1, 1), true));
	}

	private Filing sampleFcaFiling() {
		return Filing.builder()
				.filingId("33333333-3333-3333-3333-333333333333")
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.FCA.getCode())
				.companyName("FCA ACME PLC")
				.companyNumber("5493001KJTIIGC8Y1R12")
				.externalFilingId("fca-seq-1")
				.documentDate(LocalDateTime.of(2025, 3, 31, 0, 0))
				.filingDate(LocalDateTime.of(2025, 6, 15, 0, 0))
				.stubViewerUrl("index.html")
				.build();
	}

	private Filing sampleFiling() {
		return Filing.builder()
				.filingId("11111111-1111-1111-1111-111111111111")
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("Acme,\nLtd")
				.companyNumber("01234567")
				.documentDate(LocalDateTime.of(2025, 3, 31, 0, 0))
				.filingDate(LocalDateTime.of(2025, 6, 15, 0, 0))
				.entityDormant(false)
				.accountingStandardsApplied("FRS102")
				.accountsStatusAuditedOrUnaudited("Audited")
				.accountsType("FullAccounts")
				.legalFormEntity("PrivateLimitedCompanyLtd")
				.stubViewerUrl("index.html")
				.build();
	}

}
