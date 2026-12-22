package com.frc.codex.controllers;

import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import com.frc.codex.model.RegistryCode;
import com.frc.codex.model.SearchFieldKey;
import com.frc.codex.model.SearchFieldOption;
import com.frc.codex.model.SearchFilingsResult;
import com.frc.codex.properties.FilingIndexProperties;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.fulltext.FullTextExportPage;
import com.frc.codex.fulltext.FullTextHit;
import com.frc.codex.fulltext.FullTextSearchException;
import com.frc.codex.fulltext.FullTextSearchResult;
import com.frc.codex.fulltext.FullTextSearchService;
import com.frc.codex.model.Filing;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.SearchFilingsRequest;
import com.frc.codex.model.SurveyRequest;
import com.frc.codex.support.SupportManager;
import com.opencsv.CSVWriter;

import jakarta.servlet.http.HttpServletRequest;

@Controller
public class HomeController {
	private static final Logger LOG = LoggerFactory.getLogger(HomeController.class);
	private static final int EXPORT_BATCH_SIZE = 500;
	private static final int EXPORT_MAX_ROWS = 50_000;
	private static final Set<String> SEARCH_PARAM_NAMES = Set.of(
			"searchText",
			"fullTextQuery",
			"fullTextSort",
			"pageNumber",
			"minDocumentDateDay",
			"minDocumentDateMonth",
			"minDocumentDateYear",
			"maxDocumentDateDay",
			"maxDocumentDateMonth",
			"maxDocumentDateYear",
			"minFilingDateDay",
			"minFilingDateMonth",
			"minFilingDateYear",
			"maxFilingDateDay",
			"maxFilingDateMonth",
			"maxFilingDateYear",
			"registryCode",
			"admin",
			"entityDormant",
			"entityDormantFilter",
			"accountingStandardsApplied",
			"accountingStandardsAppliedFilter",
			"accountsStatusAuditedOrUnaudited",
			"accountsStatusAuditedOrUnauditedFilter",
			"accountsType",
			"accountsTypeFilter",
			"legalFormEntity",
			"legalFormEntityFilter"
	);
	private static final DateTimeFormatter EXPORT_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
	private static final DateTimeFormatter CUTOFF_DISPLAY_DATE_FORMAT = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK);
	private static final String[] EXPORT_HEADERS = {
			"Company Name",
			"Company Number",
			"Registry",
			"Document Date",
			"Date Filed",
			"Entity Dormant",
			"Accounting Standards",
			"Audit Status",
			"Accounts Type",
			"Legal Form",
			"Viewer Link"
	};
	private final DatabaseManager databaseManager;
	private final FullTextSearchService fullTextSearchService;
	private final int searchMaximumPages;
	private final int searchPageSize;
	private final SupportManager supportManager;

	public HomeController(
			DatabaseManager databaseManager,
			FullTextSearchService fullTextSearchService,
			FilingIndexProperties properties,
			SupportManager supportManager
	) {
		this.databaseManager = databaseManager;
		this.fullTextSearchService = fullTextSearchService;
		this.searchMaximumPages = properties.searchMaximumPages();
		this.searchPageSize = properties.searchPageSize();
		this.supportManager = supportManager;
	}

	@GetMapping("/health")
	public ResponseEntity<String> healthPage() {
		if (databaseManager.isHealthy()) {
			return ResponseEntity.ok().build();
		}
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
	}

	private String getDateValidation(Callable<LocalDateTime> callable) throws Exception {
		try {
			callable.call();
			return null;
		} catch (DateTimeException e) {
			return "Please provide a valid date.";
		}
	}

	private List<Map.Entry<Integer,String>> buildPageLinks(SearchFilingsResult searchFilingsResult) {
		int currentPageNumber = searchFilingsResult.getPageNumber();
		int previousPageNumber = currentPageNumber - 1;
		int nextPageNumber = currentPageNumber + 1;
		int lastPageNumber = searchFilingsResult.getLastPageNumber();

		String ellipsesClass = "govuk-pagination__item--ellipses";
		String currentClass = "govuk-pagination__item--current";

		List<Map.Entry<Integer,String>> pageLinks = new java.util.ArrayList<>();
		// First Page
		if (previousPageNumber > 1) {
			pageLinks.add(new java.util.AbstractMap.SimpleEntry<>(1, null));
		}
		// Previous Ellipsis
		if (previousPageNumber > 2) {
			pageLinks.add(new java.util.AbstractMap.SimpleEntry<>(null, ellipsesClass));
		}
		// Previous Page
		if (previousPageNumber >= 1) {
			pageLinks.add(new java.util.AbstractMap.SimpleEntry<>(previousPageNumber, null));
		}
		// Current Page
		pageLinks.add(new java.util.AbstractMap.SimpleEntry<>(currentPageNumber, currentClass));
		// Next Page
		if (nextPageNumber <= lastPageNumber) {
			pageLinks.add(new java.util.AbstractMap.SimpleEntry<>(nextPageNumber, null));
		}
		// Next Ellipsis
		if (nextPageNumber < lastPageNumber - 1) {
			pageLinks.add(new java.util.AbstractMap.SimpleEntry<>(null, ellipsesClass));
		}
		// Last Page
		if (nextPageNumber < lastPageNumber) {
			pageLinks.add(new java.util.AbstractMap.SimpleEntry<>(lastPageNumber, null));
		}
		return pageLinks;
	}

	@GetMapping("/")
	public ModelAndView indexPage(
			@ModelAttribute SearchFilingsRequest searchFilingsRequest,
			HttpServletRequest request
	) throws Exception {
		ModelAndView model = new ModelAndView("index");
		boolean fcaFilingsEnabled = databaseManager.isFcaFilingsEnabled();
		ImportCutoffSettings importCutoffSettings = databaseManager.getImportCutoffSettings();
		if (importCutoffSettings == null) {
			importCutoffSettings = ImportCutoffSettings.disabled();
		}
		if (!fcaFilingsEnabled && (searchFilingsRequest.getRegistryCode() == null || searchFilingsRequest.getRegistryCode().isEmpty())) {
			searchFilingsRequest.setRegistryCode(RegistryCode.COMPANIES_HOUSE.getCode());
		}
		boolean fullTextSearchEnabled = fullTextSearchService != null && fullTextSearchService.isEnabled();
		if (!fullTextSearchEnabled) {
			searchFilingsRequest.setFullTextQuery(null);
			searchFilingsRequest.setFullTextSort(null);
		}
		boolean fullTextSearchActive = fullTextSearchEnabled && searchFilingsRequest.hasFullTextQuery();
		if (fullTextSearchActive && (searchFilingsRequest.getFullTextSort() == null || searchFilingsRequest.getFullTextSort().isBlank())) {
			searchFilingsRequest.setFullTextSort(SearchFilingsRequest.FULL_TEXT_SORT_RELEVANCE);
		}
		Map<String, Boolean> searchFieldSettings = databaseManager.getSearchFieldSettings();
		boolean anyAdvancedSearchEnabled = searchFieldSettings.values().stream().anyMatch(Boolean.TRUE::equals);

		boolean documentDateEnabled = Boolean.TRUE.equals(searchFieldSettings.get(SearchFieldKey.DOCUMENT_DATE.getKey()));
		String minDocumentDateError = null;
		String maxDocumentDateError = null;
		if (documentDateEnabled) {
			minDocumentDateError = getDateValidation(searchFilingsRequest::getMinDocumentDate);
			maxDocumentDateError = getDateValidation(searchFilingsRequest::getMaxDocumentDate);
			model.addObject("minDocumentDateError", minDocumentDateError);
			model.addObject("maxDocumentDateError", maxDocumentDateError);
		}
		model.addObject("minFilingDateError", getDateValidation(searchFilingsRequest::getMinFilingDate));
		model.addObject("maxFilingDateError", getDateValidation(searchFilingsRequest::getMaxFilingDate));

		Map<String, List<SearchFieldOption>> fieldOptions = new LinkedHashMap<>();
		for (SearchFieldKey field : SearchFieldKey.values()) {
			if (field == SearchFieldKey.DOCUMENT_DATE) {
				continue;
			}
			fieldOptions.put(field.getKey(), field.buildOptions());
		}

		List<String> allDormantOptions = optionValues(fieldOptions, SearchFieldKey.ENTITY_DORMANT);
		if (!searchFilingsRequest.isEntityDormantFilter()) {
			searchFilingsRequest.setEntityDormant(allDormantOptions);
		}
		List<String> standardsOptions = optionValues(fieldOptions, SearchFieldKey.ACCOUNTING_STANDARDS_APPLIED);
		if (!searchFilingsRequest.isAccountingStandardsAppliedFilter()) {
			searchFilingsRequest.setAccountingStandardsApplied(standardsOptions);
		}
		List<String> auditOptions = optionValues(fieldOptions, SearchFieldKey.ACCOUNTS_STATUS_AUDITED_OR_UNAUDITED);
		if (!searchFilingsRequest.isAccountsStatusAuditedOrUnauditedFilter()) {
			searchFilingsRequest.setAccountsStatusAuditedOrUnaudited(auditOptions);
		}
		List<String> accountsTypeOptions = optionValues(fieldOptions, SearchFieldKey.ACCOUNTS_TYPE);
		if (!searchFilingsRequest.isAccountsTypeFilter()) {
			searchFilingsRequest.setAccountsType(accountsTypeOptions);
		}
		List<String> legalFormOptions = optionValues(fieldOptions, SearchFieldKey.LEGAL_FORM_ENTITY);
		if (!searchFilingsRequest.isLegalFormEntityFilter()) {
			searchFilingsRequest.setLegalFormEntity(legalFormOptions);
		}

		boolean advancedSearchOpen = anyAdvancedSearchEnabled && (
				(documentDateEnabled && (
						minDocumentDateError != null
								|| maxDocumentDateError != null
								|| searchFilingsRequest.getMinDocumentDateYear() != null
								|| searchFilingsRequest.getMinDocumentDateMonth() != null
								|| searchFilingsRequest.getMinDocumentDateDay() != null
								|| searchFilingsRequest.getMaxDocumentDateYear() != null
								|| searchFilingsRequest.getMaxDocumentDateMonth() != null
								|| searchFilingsRequest.getMaxDocumentDateDay() != null
				))
				|| isNarrowed(searchFieldSettings, SearchFieldKey.ENTITY_DORMANT, searchFilingsRequest.isEntityDormantFilter(), searchFilingsRequest.getEntityDormant(), allDormantOptions)
				|| isNarrowed(searchFieldSettings, SearchFieldKey.ACCOUNTING_STANDARDS_APPLIED, searchFilingsRequest.isAccountingStandardsAppliedFilter(), searchFilingsRequest.getAccountingStandardsApplied(), standardsOptions)
				|| isNarrowed(searchFieldSettings, SearchFieldKey.ACCOUNTS_STATUS_AUDITED_OR_UNAUDITED, searchFilingsRequest.isAccountsStatusAuditedOrUnauditedFilter(), searchFilingsRequest.getAccountsStatusAuditedOrUnaudited(), auditOptions)
				|| isNarrowed(searchFieldSettings, SearchFieldKey.ACCOUNTS_TYPE, searchFilingsRequest.isAccountsTypeFilter(), searchFilingsRequest.getAccountsType(), accountsTypeOptions)
				|| isNarrowed(searchFieldSettings, SearchFieldKey.LEGAL_FORM_ENTITY, searchFilingsRequest.isLegalFormEntityFilter(), searchFilingsRequest.getLegalFormEntity(), legalFormOptions)
		);
		searchFilingsRequest.setStatus(null);
		searchFilingsRequest.setPageSize(this.searchPageSize);
		int clampedPageNumber = Math.max(1, searchFilingsRequest.getPageNumber());
		if (this.searchMaximumPages > 0) {
			clampedPageNumber = Math.min(clampedPageNumber, this.searchMaximumPages);
		}
		searchFilingsRequest.setPageNumber(clampedPageNumber);
		List<Filing> filings;
		Map<UUID, String> fullTextSnippets = new LinkedHashMap<>();
		long filingsCount = 0;
		String message = null;
		if (!hasSearchParameters(request.getParameterMap())) {
			LOG.info("[ANALYTICS] HOME_PAGE");
			filings = null;
		} else {
			LOG.info("[ANALYTICS] SEARCH");
			try {
				if (fullTextSearchActive) {
					validateSearchDates(searchFilingsRequest, documentDateEnabled);
					FullTextSearchResult ftResult = fullTextSearchService.search(
							searchFilingsRequest,
							fcaFilingsEnabled,
							searchFieldSettings,
							importCutoffSettings
					);
					filingsCount = ftResult.totalHits();
					long calculatedLastPage = filingsCount == 0 ? 1 : (filingsCount + this.searchPageSize - 1) / this.searchPageSize;
					int maxAllowedPage = this.searchMaximumPages > 0
							? (int) Math.min(this.searchMaximumPages, calculatedLastPage)
							: (int) Math.min(Integer.MAX_VALUE, calculatedLastPage);
					int adjustedPage = Math.min(clampedPageNumber, Math.max(1, maxAllowedPage));
					if (adjustedPage != clampedPageNumber) {
						searchFilingsRequest.setPageNumber(adjustedPage);
						ftResult = fullTextSearchService.search(
								searchFilingsRequest,
								fcaFilingsEnabled,
								searchFieldSettings,
								importCutoffSettings
						);
						filingsCount = ftResult.totalHits();
					}
					List<UUID> hitIds = new ArrayList<>(ftResult.hits().size());
					for (FullTextHit hit : ftResult.hits()) {
						hitIds.add(hit.filingId());
						if (hit.snippetHtml() != null && !hit.snippetHtml().isBlank()) {
							fullTextSnippets.put(hit.filingId(), hit.snippetHtml());
						}
					}
					filings = databaseManager.getFilingsByIds(hitIds);
				} else {
					filingsCount = databaseManager.getFilingsCount(searchFilingsRequest);
					long calculatedLastPage = filingsCount == 0 ? 1 : (filingsCount + this.searchPageSize - 1) / this.searchPageSize;
					int maxAllowedPage = this.searchMaximumPages > 0
							? (int) Math.min(this.searchMaximumPages, calculatedLastPage)
							: (int) Math.min(Integer.MAX_VALUE, calculatedLastPage);
					searchFilingsRequest.setPageNumber(Math.min(clampedPageNumber, Math.max(1, maxAllowedPage)));
					filings = databaseManager.searchFilings(searchFilingsRequest);
				}
			} catch (DateTimeException e) {
				filingsCount = 0;
				filings = List.of();
				message = e.getMessage();
			} catch (FullTextSearchException e) {
				LOG.error("Free text search failed: {}", e.getMessage(), e);
				filingsCount = 0;
				filings = List.of();
				message = "Free text search is temporarily unavailable. Please try again later or clear the free text query.";
			}
			if (filings.isEmpty()) {
				if (message == null) {
					message = "No filings matched your search criteria.";
				}
			}
		}
		SearchFilingsResult searchFilingsResult = SearchFilingsResult.builder()
				.filings(filings)
				.maximumPageNumber(this.searchMaximumPages)
				.pageNumber(searchFilingsRequest.getPageNumber())
				.pageSize(this.searchPageSize)
				.totalFilings(filingsCount)
				.build();

		List<Map.Entry<Integer,String>> pageLinks = buildPageLinks(searchFilingsResult);

		model.addObject("filingsCount", String.format("%,d", searchFilingsResult.getTotalFilings()));
		model.addObject("exportTruncated", searchFilingsResult.getTotalFilings() > EXPORT_MAX_ROWS);
		model.addObject("message", message);
		model.addObject("pageLinks", pageLinks);
		model.addObject("searchFilingsRequest", searchFilingsRequest);
		model.addObject("searchFilingsResult", searchFilingsResult);
		model.addObject("searchFieldSettings", searchFieldSettings);
		model.addObject("anyAdvancedSearchEnabled", anyAdvancedSearchEnabled);
		model.addObject("advancedSearchOpen", advancedSearchOpen);
		model.addObject("fullTextSearchEnabled", fullTextSearchEnabled);
		model.addObject("fullTextSearchOpen", fullTextSearchActive);
		model.addObject("fullTextSearchActive", fullTextSearchActive);
		model.addObject("fullTextSnippets", fullTextSnippets);
		model.addObject("fieldOptions", fieldOptions);
		model.addObject("fcaFilingsEnabled", fcaFilingsEnabled);
		model.addObject("importCutoffSettings", importCutoffSettings);
		model.addObject(
				"importCutoffDateFormatted",
				importCutoffSettings.isActive() ? CUTOFF_DISPLAY_DATE_FORMAT.format(importCutoffSettings.cutoffDate()) : null
		);
		return model;
	}

	private void validateSearchDates(SearchFilingsRequest searchFilingsRequest, boolean documentDateEnabled) {
		searchFilingsRequest.getMinFilingDate();
		searchFilingsRequest.getMaxFilingDate();
		if (documentDateEnabled) {
			searchFilingsRequest.getMinDocumentDate();
			searchFilingsRequest.getMaxDocumentDate();
		}
	}

	private boolean hasSearchParameters(Map<String, String[]> parameterMap) {
		for (String key : parameterMap.keySet()) {
			if (SEARCH_PARAM_NAMES.contains(key)) {
				return true;
			}
		}
		return false;
	}

	private List<String> optionValues(Map<String, List<SearchFieldOption>> fieldOptions, SearchFieldKey key) {
		List<SearchFieldOption> options = fieldOptions.getOrDefault(key.getKey(), List.of());
		List<String> values = new ArrayList<>(options.size());
		for (SearchFieldOption option : options) {
			values.add(option.value());
		}
		return values;
	}

	private boolean isNarrowed(
			Map<String, Boolean> settings,
			SearchFieldKey key,
			boolean filterApplied,
			List<String> selected,
			List<String> allOptions
	) {
		if (!Boolean.TRUE.equals(settings.get(key.getKey())) || !filterApplied) {
			return false;
		}
		if (selected == null) {
			return true;
		}
		return selected.size() < allOptions.size();
	}

	@GetMapping("/export")
	public ResponseEntity<StreamingResponseBody> exportSearchResults(
			@ModelAttribute SearchFilingsRequest searchFilingsRequest,
			HttpServletRequest request
	) {
		LOG.info("[ANALYTICS] EXPORT_CSV");
		boolean fcaFilingsEnabled = databaseManager.isFcaFilingsEnabled();
		ImportCutoffSettings importCutoffSettings = databaseManager.getImportCutoffSettings();
		final ImportCutoffSettings effectiveCutoffSettings = importCutoffSettings == null
				? ImportCutoffSettings.disabled()
				: importCutoffSettings;
		if (!fcaFilingsEnabled && (searchFilingsRequest.getRegistryCode() == null || searchFilingsRequest.getRegistryCode().isEmpty())) {
			searchFilingsRequest.setRegistryCode(RegistryCode.COMPANIES_HOUSE.getCode());
		}
		boolean fullTextSearchEnabled = fullTextSearchService != null && fullTextSearchService.isEnabled();
		if (!fullTextSearchEnabled) {
			searchFilingsRequest.setFullTextQuery(null);
			searchFilingsRequest.setFullTextSort(null);
		}
		boolean fullTextSearchActive = fullTextSearchEnabled && searchFilingsRequest.hasFullTextQuery();
		Map<String, Boolean> searchFieldSettings = databaseManager.getSearchFieldSettings();
		boolean documentDateEnabled = Boolean.TRUE.equals(searchFieldSettings.get(SearchFieldKey.DOCUMENT_DATE.getKey()));
		try {
			validateSearchDates(searchFilingsRequest, documentDateEnabled);
		} catch (DateTimeException e) {
			return ResponseEntity.badRequest()
					.contentType(MediaType.TEXT_PLAIN)
					.body(out -> out.write(e.getMessage().getBytes(StandardCharsets.UTF_8)));
		}

		searchFilingsRequest.setStatus(null);
		searchFilingsRequest.setPageSize(EXPORT_BATCH_SIZE);
		searchFilingsRequest.setPageNumber(1);
		final FullTextExportPage firstFullTextPage;
		if (fullTextSearchActive) {
			try {
				// Fetch the first batch upfront both to validate OpenSearch availability and to reuse it in the stream.
				firstFullTextPage = fullTextSearchService.searchForExport(
						searchFilingsRequest,
						fcaFilingsEnabled,
						searchFieldSettings,
						effectiveCutoffSettings,
						null,
						EXPORT_BATCH_SIZE
				);
			} catch (FullTextSearchException e) {
				LOG.error("Free text CSV export failed: {}", e.getMessage(), e);
				return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
						.contentType(MediaType.TEXT_PLAIN)
						.body(out -> out.write("Free text search is temporarily unavailable.".getBytes(StandardCharsets.UTF_8)));
			}
		} else {
			firstFullTextPage = null;
		}
		final String baseUrl = ServletUriComponentsBuilder.fromContextPath(request).build().toUriString();

		StreamingResponseBody body = outputStream -> {
			try (CSVWriter writer = new CSVWriter(new OutputStreamWriter(outputStream, StandardCharsets.UTF_8))) {
				writer.writeNext(EXPORT_HEADERS, false);
				if (fullTextSearchActive) {
					int exportedRows = 0;
					int pageNumber = 1;
					FullTextExportPage currentPage = firstFullTextPage;
					while (exportedRows < EXPORT_MAX_ROWS && currentPage != null && !currentPage.filingIds().isEmpty()) {
						List<Filing> batch = databaseManager.getFilingsByIds(currentPage.filingIds());
						for (Filing filing : batch) {
							if (exportedRows >= EXPORT_MAX_ROWS) {
								break;
							}
							writeExportRow(writer, filing, baseUrl);
							exportedRows++;
						}
						if (currentPage.filingIds().size() < EXPORT_BATCH_SIZE || exportedRows >= EXPORT_MAX_ROWS) {
							break;
						}
						pageNumber++;
						searchFilingsRequest.setPageNumber(pageNumber);
						currentPage = fullTextSearchService.searchForExport(
								searchFilingsRequest,
								fcaFilingsEnabled,
								searchFieldSettings,
								effectiveCutoffSettings,
								currentPage.nextSearchAfter(),
								EXPORT_BATCH_SIZE
						);
					}
				} else {
					databaseManager.streamSearchFilings(
							searchFilingsRequest,
							EXPORT_MAX_ROWS,
							filing -> writeExportRow(writer, filing, baseUrl)
					);
				}
				writer.flush();
			}
		};

		return ResponseEntity.ok()
				.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"search-results.csv\"")
				.contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
				.body(body);
	}

	private void writeExportRow(CSVWriter writer, Filing filing, String baseUrl) {
		String viewerPath = filing.getViewerLink();
		String viewerUrl = baseUrl + (viewerPath.startsWith("/") ? viewerPath : "/" + viewerPath);
		writer.writeNext(new String[] {
				sanitizeCsvField(filing.getCompanyName()),
				sanitizeCsvField(filing.getCompanyNumber()),
				sanitizeCsvField(displayRegistryName(filing.getRegistryCode())),
				filing.getDocumentDate() != null ? EXPORT_DATE_FORMAT.format(filing.getDocumentDate()) : "",
				sanitizeCsvField(filing.displayFilingDate()),
				sanitizeCsvField(filing.displayEntityDormant()),
				sanitizeCsvField(filing.displayAccountingStandardsApplied()),
				sanitizeCsvField(filing.displayAccountsStatusAuditedOrUnaudited()),
				sanitizeCsvField(filing.displayAccountsType()),
				sanitizeCsvField(filing.displayLegalFormEntity()),
				sanitizeCsvField(viewerUrl)
		}, false);
	}

	private String displayRegistryName(String registryCode) {
		if (registryCode == null) {
			return "";
		}
		for (RegistryCode code : RegistryCode.values()) {
			if (code.getCode().equals(registryCode)) {
				return code.getShortName();
			}
		}
		return registryCode;
	}

	private String sanitizeCsvField(String value) {
		if (value == null) {
			return "";
		}
		String sanitized = value.replace('\r', ' ').replace('\n', ' ');
		if (!sanitized.isEmpty()) {
			char first = sanitized.charAt(0);
			if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t') {
				return "'" + sanitized;
			}
		}
		return sanitized;
	}

	@GetMapping("/user-guide")
	public ModelAndView userGuidePage() {
		return new ModelAndView("user-guide");
	}

	@GetMapping("/User_Guide.pdf")
	public ModelAndView legacyUserGuidePdfRedirect() {
		return new ModelAndView("redirect:/user-guide");
	}

	@GetMapping("/accessibility-statement")
	public ModelAndView accessibilityStatementPage() {
		ModelAndView model = new ModelAndView("accessibility-statement");
		model.addObject("supportEmail", supportManager.getSupportEmail());
		return model;
	}

	@GetMapping("/UK_iXBRL_Viewer_Accessibility_Statement_January_2025.pdf")
	public ModelAndView legacyAccessibilityStatementPdfRedirect() {
		return new ModelAndView("redirect:/accessibility-statement");
	}

	@GetMapping("/help")
	public ModelAndView helpPage(HttpServletRequest request) {
		ModelAndView model = new ModelAndView("help");
		model.addObject("success", null);
		model.addObject("supportEmail", supportManager.getSupportEmail());
		return model;
	}

	@GetMapping("/survey")
	public ModelAndView surveyPage() {
		SurveyRequest surveyRequest = new SurveyRequest();
		ModelAndView model = new ModelAndView("survey");
		model.addObject("success", null);
		model.addObject("surveyRequest", surveyRequest);
		return model;
	}

	@PostMapping("/survey")
	public ModelAndView surveyPost(SurveyRequest surveyRequest) {
		UUID id = supportManager.sendSurveyRequest(surveyRequest);
		ModelAndView model = new ModelAndView("survey");
		model.addObject("success", id != null);
		model.addObject("id", id);
		model.addObject("surveyRequest", id != null ? new SurveyRequest() : surveyRequest);
		model.setStatus(id == null ? HttpStatus.INTERNAL_SERVER_ERROR : HttpStatus.OK);
		return model;
	}
}
