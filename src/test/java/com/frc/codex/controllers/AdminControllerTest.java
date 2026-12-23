package com.frc.codex.controllers;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import com.frc.codex.database.impl.TestDatabaseManagerImpl;
import com.frc.codex.fulltext.impl.TestFullTextSearchServiceImpl;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingStatus;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.LiveEntityXbrlStats;
import com.frc.codex.model.LocalArchiveSettings;
import com.frc.codex.model.RegistryCode;

import java.util.List;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureRestTestClient
@ActiveProfiles("test")
class AdminControllerTest {

	@Autowired
	private RestTestClient restClient;

	@Autowired
	private TestDatabaseManagerImpl databaseManager;

	@Autowired
	private TestFullTextSearchServiceImpl fullTextSearchService;

	@AfterEach
	void resetStubs() {
		databaseManager.updateLocalArchiveSettings(LocalArchiveSettings.disabled());
		databaseManager.updateImportCutoffSettings(ImportCutoffSettings.disabled());
		databaseManager.setFcaFilingsEnabled(true);
		databaseManager.setFullTextSearchEnabled(false);
		databaseManager.setFullTextIndexedCount(0);
		databaseManager.setStubbedLiveEntityXbrlStats(LiveEntityXbrlStats.empty());
		databaseManager.setStubbedSearchFilings(List.of());
		fullTextSearchService.reset();
	}

	@Test
	void updateLocalArchivesRequiresAdminCookie() {
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("enabled", "false");
		form.add("directoryPath", "/tmp");

		restClient.post().uri("/admin/local-archives")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.exchange()
				.expectStatus().isUnauthorized();
	}

	@Test
	void updateLocalArchivesEnablesWithValidDirectoryAndShowsStatus(@TempDir Path tempDir) throws Exception {
		Files.writeString(tempDir.resolve("Accounts_Monthly_Data-January2025.zip"), "zip");
		Files.createDirectories(tempDir.resolve("archive"));
		Files.writeString(tempDir.resolve("archive").resolve("Accounts_Monthly_Data-January2020.zip"), "zip");

		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("enabled", "true");
		form.add("directoryPath", tempDir.toString());

		restClient.post().uri("/admin/local-archives")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=local-archives-updated");

		LocalArchiveSettings saved = databaseManager.getLocalArchiveSettings();
		assertThat(saved.enabled()).isTrue();
		assertThat(saved.directoryPath()).isEqualTo(tempDir.toString());

		restClient.get().uri("/admin?status=local-archives-updated")
				.cookie("frc_codex_admin_key", "XYZ")
				.exchange()
				.expectStatus().isOk()
				.expectBody(String.class)
				.value(body -> {
					assertThat(body).contains("Local archive settings updated.");
					assertThat(body).contains("Directory accessible: 2 matching ZIP file(s) found.");
					assertThat(body).contains(tempDir.toString());
				});
	}

	@Test
	void updateLocalArchivesRejectsEnablingWithoutPath() {
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("enabled", "true");
		form.add("directoryPath", "   ");

		restClient.post().uri("/admin/local-archives")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=local-archives-missing-path");

		assertThat(databaseManager.getLocalArchiveSettings().enabled()).isFalse();
	}

	@Test
	void updateLocalArchivesRejectsEnablingWithMissingDirectory(@TempDir Path tempDir) {
		Path missingDir = tempDir.resolve("missing");

		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("enabled", "true");
		form.add("directoryPath", missingDir.toString());

		restClient.post().uri("/admin/local-archives")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=local-archives-invalid-path");

		assertThat(databaseManager.getLocalArchiveSettings().enabled()).isFalse();
	}

	@Test
	void updateLocalArchivesAllowsDisablingWithUnmountedPath(@TempDir Path tempDir) {
		Path unmountedDir = tempDir.resolve("not-yet-mounted");
		databaseManager.updateLocalArchiveSettings(new LocalArchiveSettings(true, tempDir.toString()));

		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("directoryPath", unmountedDir.toString());

		restClient.post().uri("/admin/local-archives")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=local-archives-updated");

		LocalArchiveSettings saved = databaseManager.getLocalArchiveSettings();
		assertThat(saved.enabled()).isFalse();
		assertThat(saved.directoryPath()).isEqualTo(unmountedDir.toString());
	}

	@Test
	void updateFcaSettingsRequiresAdminCookie() {
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("enabled", "false");

		restClient.post().uri("/admin/fca-settings")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.exchange()
				.expectStatus().isUnauthorized();
	}

	@Test
	void adminPageDefaultsToFcaFilingsEnabled() {
		assertThat(databaseManager.isFcaFilingsEnabled()).isTrue();

		restClient.get().uri("/admin")
				.cookie("frc_codex_admin_key", "XYZ")
				.exchange()
				.expectStatus().isOk()
				.expectBody(String.class)
				.value(body -> {
					assertThat(body).contains("action=\"/admin/fca-settings\"");
					assertThat(body).contains("FCA Filings Enabled");
					assertThat(body).contains("Enable FCA filings");
				});
	}

	@Test
	void updateFcaSettingsDisablesPreservesAndReenablesFcaFilings() {
		Filing fcaFiling = Filing.builder()
				.filingId("33333333-3333-3333-3333-333333333333")
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.FCA.getCode())
				.companyName("FCA CORP PLC")
				.companyNumber("5493001KJTIIGC8Y1R12")
				.stubViewerUrl("index.html")
				.build();
		databaseManager.setStubbedSearchFilings(List.of(fcaFiling));

		// Turn OFF FCA filings (unchecked checkbox omits "enabled" param)
		restClient.post().uri("/admin/fca-settings")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(new LinkedMultiValueMap<>())
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=fca-settings-disabled");

		assertThat(databaseManager.isFcaFilingsEnabled()).isFalse();
		assertThat(databaseManager.getRegistryCount(RegistryCode.FCA)).isEqualTo(1L);

		restClient.get().uri("/admin?status=fca-settings-disabled")
				.cookie("frc_codex_admin_key", "XYZ")
				.exchange()
				.expectStatus().isOk()
				.expectBody(String.class)
				.value(body -> {
					assertThat(body).contains("FCA filings disabled. Existing FCA filings are preserved and hidden until re-enabled.");
					assertThat(body).contains("Stored FCA filings in database:");
				});

		// Smoke test endpoint refuses to call FCA API when disabled
		restClient.get().uri("/admin/smoketest/fca")
				.cookie("frc_codex_admin_key", "XYZ")
				.exchange()
				.expectStatus().isEqualTo(503)
				.expectBody(String.class)
				.value(body -> assertThat(body).contains("FCA filings are disabled"));

		// Turn BACK ON FCA filings
		MultiValueMap<String, String> enableForm = new LinkedMultiValueMap<>();
		enableForm.add("enabled", "true");
		restClient.post().uri("/admin/fca-settings")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(enableForm)
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=fca-settings-enabled");

		assertThat(databaseManager.isFcaFilingsEnabled()).isTrue();
		assertThat(databaseManager.getRegistryCount(RegistryCode.FCA)).isEqualTo(1L);
	}

	@Test
	void updateFullTextSearchSettingsRequiresAdminCookie() {
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("enabled", "true");

		restClient.post().uri("/admin/full-text-search")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.exchange()
				.expectStatus().isUnauthorized();
	}

	@Test
	void updateFullTextSearchSettingsTogglesAndReindexes() {
		assertThat(databaseManager.isFullTextSearchEnabled()).isFalse();
		fullTextSearchService.setIndexedDocumentCount(42);
		databaseManager.setFullTextIndexedCount(42);

		MultiValueMap<String, String> enableForm = new LinkedMultiValueMap<>();
		enableForm.add("enabled", "true");
		restClient.post().uri("/admin/full-text-search")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(enableForm)
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=full-text-enabled");

		assertThat(databaseManager.isFullTextSearchEnabled()).isTrue();

		restClient.get().uri("/admin?status=full-text-enabled")
				.cookie("frc_codex_admin_key", "XYZ")
				.exchange()
				.expectStatus().isOk()
				.expectBody(String.class)
				.value(body -> {
					assertThat(body).contains("Free text search enabled.");
					assertThat(body).contains("Connected");
					assertThat(body).contains("42");
				});

		// Turn OFF
		restClient.post().uri("/admin/full-text-search")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(new LinkedMultiValueMap<>())
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=full-text-disabled");

		assertThat(databaseManager.isFullTextSearchEnabled()).isFalse();

		// Reindex action resets count
		restClient.post().uri("/admin/full-text-search/reindex")
				.cookie("frc_codex_admin_key", "XYZ")
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=full-text-reindexed&count=42");

		assertThat(databaseManager.getFullTextIndexedCount()).isZero();
	}

	@Test
	void updateFullTextSearchSettingsRejectsEnablingWhenUnconfigured() {
		fullTextSearchService.setConfigured(false);

		MultiValueMap<String, String> enableForm = new LinkedMultiValueMap<>();
		enableForm.add("enabled", "true");
		restClient.post().uri("/admin/full-text-search")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(enableForm)
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=full-text-not-configured");

		assertThat(databaseManager.isFullTextSearchEnabled()).isFalse();
	}

	@Test
	void updateImportCutoffRequiresAdminCookie() {
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("cutoffDate", "2024-01-01");
		form.add("applyToDocumentDate", "true");

		restClient.post().uri("/admin/import-cutoff")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.exchange()
				.expectStatus().isUnauthorized();
	}

	@Test
	void updateImportCutoffSetsRejectsInvalidAndFutureDatesAndClears() {
		Filing oldFiling = Filing.builder()
				.filingId("44444444-4444-4444-4444-444444444444")
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("OLD CORP LTD")
				.companyNumber("01234567")
				.filingDate(LocalDateTime.of(2023, 6, 1, 0, 0))
				.documentDate(LocalDateTime.of(2022, 12, 31, 0, 0))
				.build();
		databaseManager.setStubbedSearchFilings(List.of(oldFiling));

		// Reject malformed date
		MultiValueMap<String, String> badForm = new LinkedMultiValueMap<>();
		badForm.add("cutoffDate", "not-a-date");
		restClient.post().uri("/admin/import-cutoff")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(badForm)
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=import-cutoff-invalid-date");
		assertThat(databaseManager.getImportCutoffSettings().isActive()).isFalse();

		// Reject today / future date
		MultiValueMap<String, String> todayForm = new LinkedMultiValueMap<>();
		todayForm.add("cutoffDate", LocalDate.now().toString());
		restClient.post().uri("/admin/import-cutoff")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(todayForm)
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=import-cutoff-not-in-past");
		assertThat(databaseManager.getImportCutoffSettings().isActive()).isFalse();

		// Save valid past date for both filing date and document date
		MultiValueMap<String, String> validForm = new LinkedMultiValueMap<>();
		validForm.add("cutoffDate", "2024-01-01");
		validForm.add("applyToDocumentDate", "true");
		restClient.post().uri("/admin/import-cutoff")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(validForm)
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=import-cutoff-updated");

		ImportCutoffSettings saved = databaseManager.getImportCutoffSettings();
		assertThat(saved.cutoffDate()).isEqualTo(LocalDate.of(2024, 1, 1));
		assertThat(saved.applyToDocumentDate()).isTrue();

		restClient.get().uri("/admin?status=import-cutoff-updated")
				.cookie("frc_codex_admin_key", "XYZ")
				.exchange()
				.expectStatus().isOk()
				.expectBody(String.class)
				.value(body -> {
					assertThat(body).contains("Import cutoff settings updated.");
					assertThat(body).contains("2024-01-01");
					assertThat(body).contains("Filing date and document date");
					assertThat(body).contains("Stored filings currently hidden by cutoff:");
				});

		// Clear cutoff via clear button
		MultiValueMap<String, String> clearForm = new LinkedMultiValueMap<>();
		clearForm.add("cutoffDate", "2024-01-01");
		clearForm.add("clear", "true");
		restClient.post().uri("/admin/import-cutoff")
				.cookie("frc_codex_admin_key", "XYZ")
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(clearForm)
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/admin?status=import-cutoff-cleared");

		assertThat(databaseManager.getImportCutoffSettings().isActive()).isFalse();
	}

	@Test
	void smokeTestDatabaseBoundsSampleAndReportsTotalCounts() {
		Filing completed1 = Filing.builder()
				.filingId("55555555-5555-5555-5555-555555555551")
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("ALPHA LTD")
				.companyNumber("00000001")
				.build();
		Filing completed2 = Filing.builder()
				.filingId("55555555-5555-5555-5555-555555555552")
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("BETA LTD")
				.companyNumber("00000002")
				.build();
		Filing completed3 = Filing.builder()
				.filingId("55555555-5555-5555-5555-555555555553")
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("GAMMA LTD")
				.companyNumber("00000003")
				.build();
		databaseManager.setStubbedSearchFilings(List.of(completed1, completed2, completed3));

		restClient.get().uri("/admin/smoketest/database?limit=2")
				.cookie("frc_codex_admin_key", "XYZ")
				.exchange()
				.expectStatus().isOk()
				.expectBody(String.class)
				.value(body -> {
					assertThat(body).contains("showing 2 of 3");
					assertThat(body).contains("ALPHA LTD");
					assertThat(body).contains("BETA LTD");
					assertThat(body).doesNotContain("GAMMA LTD");
				});

		// Adding a failed filing makes the endpoint return 500 while still bounded
		Filing failed = Filing.builder()
				.filingId("55555555-5555-5555-5555-555555555554")
				.status(FilingStatus.FAILED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("BROKEN LTD")
				.companyNumber("00000004")
				.build();
		databaseManager.setStubbedSearchFilings(List.of(completed1, completed2, completed3, failed));

		restClient.get().uri("/admin/smoketest/database?limit=2")
				.cookie("frc_codex_admin_key", "XYZ")
				.exchange()
				.expectStatus().isEqualTo(500)
				.expectBody(String.class)
				.value(body -> {
					assertThat(body).contains("BROKEN LTD");
					assertThat(body).contains("showing 2 of 3");
				});
	}

	@Test
	void adminIndexShowsLiveEntitiesXbrlCoverageStats() {
		restClient.get().uri("/admin")
				.cookie("frc_codex_admin_key", "XYZ")
				.exchange()
				.expectStatus().isOk()
				.expectBody(String.class)
				.value(body -> {
					assertThat(body).contains("Live Companies XBRL Coverage");
					assertThat(body).contains("No Companies House Free Company Data Product snapshot has been imported yet.");
				});

		databaseManager.updateImportCutoffSettings(new ImportCutoffSettings(LocalDate.of(2024, 1, 1), false));
		databaseManager.setStubbedLiveEntityXbrlStats(new LiveEntityXbrlStats(
				LocalDate.of(2026, 12, 23),
				5_000_000L,
				3_200_000L,
				2_000_000L,
				1_500_000L
		));

		restClient.get().uri("/admin")
				.cookie("frc_codex_admin_key", "XYZ")
				.exchange()
				.expectStatus().isOk()
				.expectBody(String.class)
				.value(body -> {
					assertThat(body).contains("2026-12-23");
					assertThat(body).contains("2024-01-01");
					assertThat(body).contains("5,000,000");
					assertThat(body).contains("3,200,000");
					assertThat(body).contains("2,000,000");
					assertThat(body).contains("1,500,000");
					assertThat(body).contains("75.0%");
					assertThat(body).contains("500,000");
					assertThat(body).contains("30.0%");
				});
	}
}
