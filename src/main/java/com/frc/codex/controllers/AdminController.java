package com.frc.codex.controllers;

import java.net.URI;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;
import org.thymeleaf.util.StringUtils;

import tools.jackson.core.JacksonException;
import com.frc.codex.properties.FilingIndexProperties;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.database.impl.DatabaseManagerImpl;
import com.frc.codex.clients.companieshouse.CompaniesHouseClient;
import com.frc.codex.clients.companieshouse.CompaniesHouseCompany;
import com.frc.codex.clients.companieshouse.CompaniesHouseHistoryClient;
import com.frc.codex.clients.companieshouse.CompaniesHouseRateLimiter;
import com.frc.codex.clients.companieshouse.LocalArchiveScanner;
import com.frc.codex.clients.fca.FcaClient;
import com.frc.codex.clients.fca.FcaFiling;
import com.frc.codex.fulltext.FullTextSearchService;
import com.frc.codex.indexer.Indexer;
import com.frc.codex.indexer.QueueManager;
import com.frc.codex.model.AdminFilingStats;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingStatus;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.IndexedFieldStats;
import com.frc.codex.model.LiveEntityXbrlStats;
import com.frc.codex.model.LocalArchiveSettings;
import com.frc.codex.model.NewFilingRequest;
import com.frc.codex.model.SearchFieldKey;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Controller
public class AdminController extends BaseController {
	private static final Logger LOG = LoggerFactory.getLogger(AdminController.class);
	private final CompaniesHouseClient companiesHouseClient;
	private final CompaniesHouseHistoryClient companiesHouseHistoryClient;
	private final CompaniesHouseRateLimiter companiesHouseRateLimiter;
	private final DatabaseManager databaseManager;
	private final FcaClient fcaClient;
	private final FullTextSearchService fullTextSearchService;
	private final Indexer indexer;
	private final QueueManager queueManager;

	public AdminController(
			FilingIndexProperties properties,
			CompaniesHouseClient companiesHouseClient,
			CompaniesHouseHistoryClient companiesHouseHistoryClient,
			CompaniesHouseRateLimiter companiesHouseRateLimiter,
			DatabaseManager databaseManager,
			FcaClient fcaClient,
			FullTextSearchService fullTextSearchService,
			Indexer indexer,
			QueueManager queueManager
	) {
		super(properties);
		this.companiesHouseClient = companiesHouseClient;
		this.companiesHouseHistoryClient = companiesHouseHistoryClient;
		this.companiesHouseRateLimiter = companiesHouseRateLimiter;
		this.databaseManager = databaseManager;
		this.fcaClient = fcaClient;
		this.fullTextSearchService = fullTextSearchService;
		this.indexer = indexer;
		this.queueManager = queueManager;
	}

	@GetMapping("/admin/login/{key}")
	public String adminLogin(HttpServletResponse response,	@PathVariable("key") String key) {
		Cookie cookie = new Cookie(properties.adminCookieName(), key);
		cookie.setMaxAge(60 * 60 * 24); // 1 day
		cookie.setPath("/");
		response.addCookie(cookie);
		return "redirect:/admin";
	}

	@GetMapping("/admin/logout")
	public String adminLogout(HttpServletResponse response) {
		Cookie cookie = new Cookie(properties.adminCookieName(), "");
		cookie.setMaxAge(0);
		cookie.setPath("/");
		response.addCookie(cookie);
		return "redirect:/";
	}

	@GetMapping("/admin")
	public Object indexPage(
			HttpServletRequest request,
			Model model,
			@RequestParam(value = "status", required = false) String status,
			@RequestParam(value = "company", required = false) String company,
			@RequestParam(value = "count", required = false) Integer count
	) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		String adminMessage = resolveAdminMessage(status, company, count);
		if (adminMessage != null) {
			model.addAttribute("adminMessage", adminMessage);
		}
		model.addAttribute("chDocumentUrl", properties.companiesHouseDocumentApiBaseUrl());
		model.addAttribute("chInformationUrl", properties.companiesHouseInformationApiBaseUrl());
		model.addAttribute("chRateLimiter", companiesHouseRateLimiter.toString());
		model.addAttribute("chRestApiKey", !StringUtils.isEmpty(properties.companiesHouseRestApiKey()));
		model.addAttribute("chStreamApiKey", !StringUtils.isEmpty(properties.companiesHouseStreamApiKey()));
		model.addAttribute("chStreamUrl", properties.companiesHouseStreamApiBaseUrl());
		model.addAttribute("chEnableDailyArchives", properties.enableIndexingDailyArchives());
		model.addAttribute("chEnableMonthlyArchives", properties.enableIndexingMonthlyArchives());
		model.addAttribute("chEnableArchiveArchives", properties.enableIndexingArchiveArchives());
		model.addAttribute("chEnableCompanyData", properties.enableIndexingCompanyData());
		boolean fcaFilingsEnabled = databaseManager.isFcaFilingsEnabled();
		AdminFilingStats adminStats = databaseManager.getAdminFilingStats();
		model.addAttribute("fcaFilingsEnabled", fcaFilingsEnabled);
		model.addAttribute("fcaFilingsCount", String.format("%,d", adminStats.fcaFilingsCount()));
		model.addAttribute("fcaDataApiBaseUrl", properties.fcaDataApiBaseUrl());
		model.addAttribute("fcaSearchApiUrl", properties.fcaSearchApiUrl());
		List<IndexedFieldStats> indexedFieldStats = adminStats.indexedFieldStats();
		long totalIndexedFilings = indexedFieldStats.isEmpty() ? 0 : indexedFieldStats.get(0).totalCount();
		model.addAttribute("indexedFieldStats", indexedFieldStats);
		model.addAttribute("totalIndexedFilings", String.format("%,d", totalIndexedFilings));
		model.addAttribute("searchFieldSettings", databaseManager.getSearchFieldSettings());
		model.addAttribute("searchFields", SearchFieldKey.values());
		boolean fullTextConfigured = fullTextSearchService != null && fullTextSearchService.isConfigured();
		boolean fullTextEnabled = databaseManager.isFullTextSearchEnabled();
		boolean fullTextHealthy = fullTextConfigured && fullTextSearchService.isHealthy();
		long openSearchDocCount = fullTextConfigured && fullTextHealthy
				? fullTextSearchService.getIndexedDocumentCount()
				: -1L;
		long fullTextIndexedCount = adminStats.fullTextIndexedCount();
		double fullTextCoveragePercent = totalIndexedFilings == 0
				? 0.0
				: Math.min(100.0, (fullTextIndexedCount * 100.0) / totalIndexedFilings);
		model.addAttribute("fullTextConfigured", fullTextConfigured);
		model.addAttribute("fullTextEnabled", fullTextEnabled);
		model.addAttribute("fullTextHealthy", fullTextHealthy);
		model.addAttribute("fullTextEndpointUrl", fullTextConfigured ? fullTextSearchService.getEndpointUrl() : "Not configured");
		model.addAttribute("fullTextIndexName", fullTextSearchService != null ? fullTextSearchService.getIndexName() : "N/A");
		model.addAttribute("fullTextOpenSearchDocCount", openSearchDocCount >= 0 ? String.format("%,d", openSearchDocCount) : "Unavailable");
		model.addAttribute("fullTextIndexedCount", String.format("%,d", fullTextIndexedCount));
		model.addAttribute("fullTextCoveragePercent", fullTextCoveragePercent);
		model.addAttribute("fullTextCoverageFormatted", String.format("%.1f%%", fullTextCoveragePercent));
		LocalArchiveSettings localArchiveSettings = databaseManager.getLocalArchiveSettings();
		if (localArchiveSettings == null) {
			localArchiveSettings = LocalArchiveSettings.disabled();
		}
		model.addAttribute("localArchiveSettings", localArchiveSettings);
		model.addAttribute("localArchiveDirectoryStatus", resolveLocalArchiveDirectoryStatus(localArchiveSettings));
		ImportCutoffSettings importCutoffSettings = databaseManager.getImportCutoffSettings();
		if (importCutoffSettings == null) {
			importCutoffSettings = ImportCutoffSettings.disabled();
		}
		model.addAttribute("importCutoffSettings", importCutoffSettings);
		model.addAttribute(
				"importCutoffDateValue",
				importCutoffSettings.cutoffDate() != null ? importCutoffSettings.cutoffDate().toString() : ""
		);
		model.addAttribute("importCutoffMaxDate", LocalDate.now().minusDays(1).toString());
		model.addAttribute("cutoffHiddenCount", String.format("%,d", adminStats.cutoffHiddenCount()));
		LiveEntityXbrlStats liveEntityXbrlStats = databaseManager.getLiveEntityXbrlStats();
		if (liveEntityXbrlStats == null) {
			liveEntityXbrlStats = LiveEntityXbrlStats.empty();
		}
		model.addAttribute("liveEntityXbrlStats", liveEntityXbrlStats);
		return "admin/index";
	}

	private String resolveLocalArchiveDirectoryStatus(LocalArchiveSettings settings) {
		if (settings == null || settings.directoryPath().isBlank()) {
			return null;
		}
		if (!LocalArchiveScanner.isReadableDirectory(settings.directoryPath())) {
			return "Directory not found or not readable on the server.";
		}
		int zipCount = LocalArchiveScanner.findArchiveFiles(settings.directoryPath()).size();
		return String.format("Directory accessible: %,d matching ZIP file(s) found.", zipCount);
	}

	private String resolveAdminMessage(String status, String company, Integer count) {
		if (status == null) {
			return null;
		}
		return switch (status) {
			case "settings-updated" -> "Search field settings updated.";
			case "fca-settings-enabled" -> "FCA filings enabled. Previously stored FCA filings are now active.";
			case "fca-settings-disabled" -> "FCA filings disabled. Existing FCA filings are preserved and hidden until re-enabled.";
			case "full-text-enabled" -> "Free text search enabled. Filings will be indexed into OpenSearch in the background.";
			case "full-text-disabled" -> "Free text search disabled. Existing OpenSearch data is preserved and background indexing is paused.";
			case "full-text-not-configured" -> "Cannot enable free text search because OPENSEARCH_URL is not configured on the server.";
			case "full-text-reindexed" -> count != null && count >= 0
					? String.format("Queued %,d filing(s) for full-text reindexing into OpenSearch.", count)
					: null;
			case "local-archives-updated" -> "Local archive settings updated.";
			case "local-archives-missing-path" -> "Please enter a directory path to enable local archive sourcing.";
			case "local-archives-invalid-path" -> "Local archive directory does not exist or is not readable on the server.";
			case "import-cutoff-updated" -> "Import cutoff settings updated.";
			case "import-cutoff-cleared" -> "Import cutoff date cleared. All filings are now visible and eligible for import.";
			case "import-cutoff-invalid-date" -> "Invalid import cutoff date. Please enter a valid date in YYYY-MM-DD format.";
			case "import-cutoff-not-in-past" -> "Import cutoff date must be a date in the past.";
			case "company-queued" -> company != null && company.matches("[A-Z0-9]{1,8}")
					? "Queued company " + company + " for filing history indexing."
					: null;
			case "company-requeued" -> company != null && company.matches("[A-Z0-9]{1,8}")
					? "Re-queued company " + company + " for filing history indexing."
					: null;
			case "invalid-company" -> "Invalid company number. Enter 1 to 8 letters or digits (e.g. 00324341).";
			case "reset-all" -> count != null && count >= 0
					? String.format("Queued %,d filing(s) for reimport.", count)
					: null;
			default -> null;
		};
	}

	@PostMapping("/admin/fca-settings")
	public Object updateFcaSettings(
			HttpServletRequest request,
			@RequestParam(value = "enabled", defaultValue = "false") boolean enabled
	) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		databaseManager.setFcaFilingsEnabled(enabled);
		return "redirect:/admin?status=" + (enabled ? "fca-settings-enabled" : "fca-settings-disabled");
	}

	@PostMapping("/admin/full-text-search")
	public Object updateFullTextSearchSettings(
			HttpServletRequest request,
			@RequestParam(value = "enabled", defaultValue = "false") boolean enabled
	) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		if (enabled && (fullTextSearchService == null || !fullTextSearchService.isConfigured())) {
			return "redirect:/admin?status=full-text-not-configured";
		}
		databaseManager.setFullTextSearchEnabled(enabled);
		return "redirect:/admin?status=" + (enabled ? "full-text-enabled" : "full-text-disabled");
	}

	@PostMapping("/admin/full-text-search/reindex")
	public Object reindexFullText(HttpServletRequest request) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		int count = databaseManager.resetFullTextIndex();
		return "redirect:/admin?status=full-text-reindexed&count=" + count;
	}

	@PostMapping("/admin/local-archives")
	public Object updateLocalArchiveSettings(
			HttpServletRequest request,
			@RequestParam(value = "enabled", defaultValue = "false") boolean enabled,
			@RequestParam(value = "directoryPath", required = false) String directoryPath
	) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		String normalizedPath = directoryPath == null ? "" : directoryPath.trim();
		if (enabled) {
			if (normalizedPath.isEmpty()) {
				return "redirect:/admin?status=local-archives-missing-path";
			}
			if (!LocalArchiveScanner.isReadableDirectory(normalizedPath)) {
				return "redirect:/admin?status=local-archives-invalid-path";
			}
		} else if (!normalizedPath.isEmpty() && !LocalArchiveScanner.isValidPathSyntax(normalizedPath)) {
			return "redirect:/admin?status=local-archives-invalid-path";
		}
		databaseManager.updateLocalArchiveSettings(new LocalArchiveSettings(enabled, normalizedPath));
		return "redirect:/admin?status=local-archives-updated";
	}

	@PostMapping("/admin/import-cutoff")
	public Object updateImportCutoffSettings(
			HttpServletRequest request,
			@RequestParam(value = "cutoffDate", required = false) String cutoffDateStr,
			@RequestParam(value = "applyToDocumentDate", defaultValue = "false") boolean applyToDocumentDate,
			@RequestParam(value = "clear", defaultValue = "false") boolean clear
	) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		if (clear || cutoffDateStr == null || cutoffDateStr.isBlank()) {
			databaseManager.updateImportCutoffSettings(ImportCutoffSettings.disabled());
			return "redirect:/admin?status=import-cutoff-cleared";
		}
		LocalDate parsedDate;
		try {
			parsedDate = LocalDate.parse(cutoffDateStr.trim());
		} catch (DateTimeParseException e) {
			return "redirect:/admin?status=import-cutoff-invalid-date";
		}
		if (!parsedDate.isBefore(LocalDate.now())) {
			return "redirect:/admin?status=import-cutoff-not-in-past";
		}
		databaseManager.updateImportCutoffSettings(new ImportCutoffSettings(parsedDate, applyToDocumentDate));
		return "redirect:/admin?status=import-cutoff-updated";
	}

	@PostMapping("/admin/search-settings")
	public Object updateSearchSettings(
			HttpServletRequest request,
			@RequestParam(value = "enabledFields", required = false) List<String> enabledFields
	) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		Set<String> enabledSet = enabledFields == null ? Set.of() : new HashSet<>(enabledFields);
		Map<String, Boolean> settings = new LinkedHashMap<>();
		for (SearchFieldKey field : SearchFieldKey.values()) {
			settings.put(field.getKey(), enabledSet.contains(field.getKey()));
		}
		databaseManager.updateSearchFieldSettings(settings);
		return "redirect:/admin?status=settings-updated";
	}

	@PostMapping("/admin/company/queue")
	public Object queueCompany(
			HttpServletRequest request,
			@RequestParam("companyNumber") String companyNumber
	) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		String normalized = companyNumber == null ? "" : companyNumber.trim().toUpperCase();
		if (normalized.matches("\\d{1,7}")) {
			normalized = String.format("%08d", Integer.parseInt(normalized));
		}
		if (!normalized.matches("[A-Z0-9]{1,8}")) {
			return "redirect:/admin?status=invalid-company";
		}
		boolean inserted = databaseManager.queueCompany(normalized);
		String status = inserted ? "company-queued" : "company-requeued";
		return "redirect:/admin?status=" + status + "&company=" + normalized;
	}

	@PostMapping("/admin/filing/reset-all")
	public Object resetAllFilings(HttpServletRequest request) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		int count = databaseManager.resetAllFilings();
		return "redirect:/admin?status=reset-all&count=" + count;
	}

	@PostMapping("/admin/filing/reset")
	public Object smokeTestSqsPage(HttpServletRequest request, @RequestParam("filingId") String filingId) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		databaseManager.resetFiling(UUID.fromString(filingId));
		return "redirect:/admin";
	}

	/**
	 * This endpoint demonstrates the Companies House client functionality
	 * by loading a company's information JSON.
	 */
	@GetMapping("/admin/smoketest/companieshouse/company/{companyNumber}")
	public Object smokeTestCompanyPage(
			HttpServletRequest request,
			Model model,
			@PathVariable("companyNumber") String companyNumber
	) throws JacksonException {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		if (!companiesHouseClient.isEnabled()) {
			return new ResponseEntity<>("Companies House client is disabled", HttpStatus.SERVICE_UNAVAILABLE);
		}
		CompaniesHouseCompany company = this.companiesHouseClient.getCompany(companyNumber);
		model.addAttribute("company", company);
		List<NewFilingRequest> filings = this.companiesHouseClient.getCompanyFilings(companyNumber, "");
		String filingUrls = filings.stream()
				.map(NewFilingRequest::getDownloadUrl)
				.collect(Collectors.joining("\n"));
		model.addAttribute("filingUrls", filingUrls);
		return "admin/smoketest/companieshouse/company";
	}

	@GetMapping("/admin/smoketest/companieshouse/history")
	public Object smokeTestHistoryPage(
			HttpServletRequest request,
			Model model
	) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		List<URI> dailyLinks = this.companiesHouseHistoryClient.getDailyDownloadLinks();
		List<URI> monthlyLinks = this.companiesHouseHistoryClient.getMonthlyDownloadLinks();
		List<URI> archiveLinks = this.companiesHouseHistoryClient.getArchiveDownloadLinks();
		List<URI> companyDataLinks = this.companiesHouseHistoryClient.getCompanyDataDownloadLinks();
		model.addAttribute("dailyLinks", dailyLinks);
		model.addAttribute("monthlyLinks", monthlyLinks);
		model.addAttribute("archiveLinks", archiveLinks);
		model.addAttribute("companyDataLinks", companyDataLinks);
		return "admin/smoketest/companieshouse/history";
	}

	private static final int DEFAULT_SMOKETEST_DATABASE_LIMIT = 50;
	private static final int MAX_SMOKETEST_DATABASE_LIMIT = 200;

	/**
	 * This endpoint demonstrates the database client functionality
	 * by loading filing counts and a bounded sample of filings from the database.
	 */
	@GetMapping("/admin/smoketest/database")
	public Object smokeTestDatabasePage(
			HttpServletRequest request,
			@RequestParam(value = "limit", required = false) Integer limitParam
	) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		int sampleLimit = limitParam == null
				? DEFAULT_SMOKETEST_DATABASE_LIMIT
				: Math.max(1, Math.min(limitParam, MAX_SMOKETEST_DATABASE_LIMIT));

		ModelAndView model = new ModelAndView("admin/smoketest/database");
		Map<FilingStatus, Long> statusCounts = this.databaseManager.getFilingCountsByStatus();
		long pendingCount = statusCounts.getOrDefault(FilingStatus.PENDING, 0L);
		long queuedCount = statusCounts.getOrDefault(FilingStatus.QUEUED, 0L);
		long unprocessedCount = pendingCount + queuedCount;
		long failedCount = statusCounts.getOrDefault(FilingStatus.FAILED, 0L);
		long completedCount = statusCounts.getOrDefault(FilingStatus.COMPLETED, 0L);

		List<Filing> pendingFilings = pendingCount > 0
				? this.databaseManager.getFilingsByStatus(FilingStatus.PENDING, sampleLimit)
				: List.of();
		int remainingUnprocessed = sampleLimit - pendingFilings.size();
		List<Filing> queuedFilings = (remainingUnprocessed > 0 && queuedCount > 0)
				? this.databaseManager.getFilingsByStatus(FilingStatus.QUEUED, remainingUnprocessed)
				: List.of();
		List<Filing> unprocessedFilings = Stream.concat(pendingFilings.stream(), queuedFilings.stream()).toList();
		List<Filing> failedFilings = failedCount > 0
				? this.databaseManager.getFilingsByStatus(FilingStatus.FAILED, sampleLimit)
				: List.of();
		List<Filing> completedFilings = completedCount > 0
				? this.databaseManager.getFilingsByStatus(FilingStatus.COMPLETED, sampleLimit)
				: List.of();

		model.addObject("unprocessedFilings", unprocessedFilings);
		model.addObject("unprocessedCount", unprocessedCount);
		model.addObject("failedFilings", failedFilings);
		model.addObject("failedCount", failedCount);
		model.addObject("completedFilings", completedFilings);
		model.addObject("completedCount", completedCount);
		model.addObject("sampleLimit", sampleLimit);
		boolean healthy = completedCount > 0 && failedCount == 0;
		model.setStatus(healthy ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR);
		return model;
	}

	/**
	 * This endpoint demonstrates progress of the indexer by showing
	 * its progress in discovering filings.
	 */
	@GetMapping("/admin/smoketest/indexer")
	public Object smokeTestIndexerPage(HttpServletRequest request) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		ModelAndView model = new ModelAndView("admin/smoketest/indexer");
		String indexerStatus = indexer.getStatus();
		model.addObject("indexerStatus", indexerStatus);
		boolean healthy = indexerStatus.contains("Healthy");
		model.setStatus(healthy ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR);
		return model;
	}

	/**
	 * This endpoint waits until a pending filing exists and then invokes it.
	 * The user is redirected to the /wait endpoint for the filing.
	 */
	@GetMapping("/admin/smoketest/invoke")
	public String smokeTestInvokePage() throws InterruptedException {
		Filing filing = null;
		while (filing == null) {
			List<Filing> pendingFilings = this.databaseManager.getFilingsByStatus(FilingStatus.PENDING, 1);
			if (pendingFilings.size() > 0) {
				filing = pendingFilings.get(0);
			} else {
				LOG.info("Invocation smoke test is waiting for pending filing...");
				Thread.sleep(5000);
			}
		}
		return "redirect:/view/" + filing.getFilingId() + "/wait";
	}

	/*
	 * This endpoint demonstrates the FCA client functionality
	 * by loading the last week's worth of filings.
	 */
	@GetMapping("/admin/smoketest/fca")
	public Object smokeTestFcaPage(HttpServletRequest request) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		if (!databaseManager.isFcaFilingsEnabled()) {
			return new ResponseEntity<>("FCA filings are disabled", HttpStatus.SERVICE_UNAVAILABLE);
		}
		ModelAndView model = new ModelAndView("admin/smoketest/fca");
		LocalDateTime sinceDate = LocalDateTime.now().minusDays(30);
		List<FcaFiling> filings = this.fcaClient.fetchAllSinceDate(sinceDate);
		model.addObject("sinceDate", sinceDate);
		model.addObject("filings", filings);
		boolean healthy = filings.size() > 0;
		model.setStatus(healthy ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR);
		return model;
	}

	/*
	 * This endpoint demonstrates progress of the indexer and processor by showing
	 * statistics of the associated SQS queues.
	 */
	@GetMapping("/admin/smoketest/queue")
	public Object smokeTestSqsPage(HttpServletRequest request) {
		if (!authenticateAdmin(request)) {
			return new ResponseEntity<>("Unauthorized", HttpStatus.UNAUTHORIZED);
		}
		ModelAndView model = new ModelAndView("admin/smoketest/queue");
		String queueStatus = queueManager.getStatus();
		model.addObject("queueStatus", queueStatus);
		return model;
	}

	/**
	 * Waits for certain criteria to be met
	 */
	@GetMapping("/admin/smoketest/wait")
	public ResponseEntity<String> smokeTestWaitPage() throws InterruptedException {
		HashMap<RegistryCode, Filing> filings = new HashMap<>();
		boolean filingsReady = false;
		while (!filingsReady) {
			List<RegistryCode> expectedRegistries = databaseManager.isFcaFilingsEnabled()
					? Arrays.asList(RegistryCode.values())
					: List.of(RegistryCode.COMPANIES_HOUSE);
			for (RegistryCode registryCode : expectedRegistries) {
				if (!filings.containsKey(registryCode)) {
					List<Filing> pendingFilings = this.databaseManager.getFilingsByStatus(FilingStatus.PENDING, registryCode, 1);
					if (pendingFilings.size() > 0) {
						filings.put(registryCode, pendingFilings.get(0));
					}
				}
			}
			filingsReady = expectedRegistries.stream().allMatch(filings::containsKey);
			if (!filingsReady) {
				Set<RegistryCode> missing = new HashSet<>(expectedRegistries);
				missing.removeAll(filings.keySet());
				LOG.info("Waiting for PENDING filings from registries: {}", missing);
				Thread.sleep(5000);
			}
		}
		return new ResponseEntity<>("Ready", HttpStatus.OK);
	}
}
