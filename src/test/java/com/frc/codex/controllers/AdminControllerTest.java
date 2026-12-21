package com.frc.codex.controllers;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;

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
import com.frc.codex.model.LocalArchiveSettings;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureRestTestClient
@ActiveProfiles("test")
class AdminControllerTest {

	@Autowired
	private RestTestClient restClient;

	@Autowired
	private TestDatabaseManagerImpl databaseManager;

	@AfterEach
	void resetStubs() {
		databaseManager.updateLocalArchiveSettings(LocalArchiveSettings.disabled());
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
}
