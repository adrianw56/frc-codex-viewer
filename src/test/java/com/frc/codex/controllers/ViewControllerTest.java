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
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingStatus;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.RegistryCode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureRestTestClient
@ActiveProfiles("test")
class ViewControllerTest {

	private static final String CH_FILING_ID = "11111111-1111-1111-1111-111111111111";
	private static final String FCA_FILING_ID = "33333333-3333-3333-3333-333333333333";

	@Autowired
	private RestTestClient restClient;

	@Autowired
	private TestDatabaseManagerImpl databaseManager;

	@AfterEach
	void resetStubs() {
		databaseManager.setStubbedSearchFilings(List.of());
		databaseManager.setFcaFilingsEnabled(true);
		databaseManager.updateImportCutoffSettings(ImportCutoffSettings.disabled());
	}

	@Test
	void fcaFilingsAreCompletelyInaccessibleWhenDisabledAndRestoredWhenReenabled() {
		Filing chFiling = Filing.builder()
				.filingId(CH_FILING_ID)
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("ACME LTD")
				.companyNumber("01234567")
				.externalFilingId("ch-tx-1")
				.stubViewerUrl("index.html")
				.build();
		Filing fcaFiling = Filing.builder()
				.filingId(FCA_FILING_ID)
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.FCA.getCode())
				.companyName("FCA CORP PLC")
				.companyNumber("5493001KJTIIGC8Y1R12")
				.externalFilingId("fca-seq-1")
				.externalViewUrl("https://data.fca.org.uk/view/1")
				.downloadUrl("https://data.fca.org.uk/download/1.zip")
				.stubViewerUrl("index.html")
				.oimDirectory("oim")
				.filename("report.zip")
				.build();
		databaseManager.setStubbedSearchFilings(List.of(chFiling, fcaFiling));

		// Enabled by default: FCA viewer routes work
		restClient.get().uri("/view/" + FCA_FILING_ID + "/viewer")
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/view/" + FCA_FILING_ID + "/index.html");

		restClient.get().uri("/view/FCA/fca-seq-1/viewer")
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/view/" + FCA_FILING_ID + "/index.html");

		restClient.get().uri("/view/" + FCA_FILING_ID + "/loading")
				.exchange()
				.expectStatus().isOk();

		// Turn FCA filings OFF
		databaseManager.setFcaFilingsEnabled(false);

		// Every FCA access route must return 404 Not Found
		restClient.get().uri("/view/" + FCA_FILING_ID + "/viewer")
				.exchange()
				.expectStatus().isNotFound();

		restClient.get().uri("/view/FCA/fca-seq-1/viewer")
				.exchange()
				.expectStatus().isNotFound();

		restClient.get().uri("/view/fca/fca-seq-1/viewer")
				.exchange()
				.expectStatus().isNotFound();

		restClient.get().uri("/view/" + FCA_FILING_ID + "/loading")
				.exchange()
				.expectStatus().isNotFound();

		restClient.get().uri("/view/" + FCA_FILING_ID + "/wait")
				.exchange()
				.expectStatus().isNotFound();

		restClient.get().uri("/view/" + FCA_FILING_ID + "/public")
				.exchange()
				.expectStatus().isNotFound();

		restClient.get().uri("/view/" + FCA_FILING_ID + "/index.html")
				.exchange()
				.expectStatus().isNotFound();

		restClient.get().uri("/download/" + FCA_FILING_ID + "/csv")
				.exchange()
				.expectStatus().isNotFound();

		restClient.get().uri("/download/" + FCA_FILING_ID + "/json")
				.exchange()
				.expectStatus().isNotFound();

		// Companies House routes continue working normally
		restClient.get().uri("/view/" + CH_FILING_ID + "/viewer")
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/view/" + CH_FILING_ID + "/index.html");

		restClient.get().uri("/view/" + CH_FILING_ID + "/loading")
				.exchange()
				.expectStatus().isOk()
				.expectBody(String.class)
				.value(body -> assertThat(body).contains("/view/" + CH_FILING_ID + "/public"));

		// Turn FCA filings BACK ON: existing preprocessed FCA filing is immediately accessible again
		databaseManager.setFcaFilingsEnabled(true);

		restClient.get().uri("/view/" + FCA_FILING_ID + "/viewer")
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/view/" + FCA_FILING_ID + "/index.html");

		restClient.get().uri("/view/FCA/fca-seq-1/viewer")
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/view/" + FCA_FILING_ID + "/index.html");
	}

	@Test
	void preCutoffFilingsReturnNotFoundAndAreRestoredWhenCutoffCleared() {
		String oldDocFilingId = "44444444-4444-4444-4444-444444444444";
		String noDocRecentFilingId = "55555555-5555-5555-5555-555555555555";
		Filing oldDocFiling = Filing.builder()
				.filingId(oldDocFilingId)
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("OLD DOC CORP")
				.companyNumber("01234567")
				.externalFilingId("ch-old-doc")
				.filingDate(LocalDateTime.of(2024, 4, 1, 0, 0))
				.documentDate(LocalDateTime.of(2023, 12, 31, 0, 0))
				.stubViewerUrl("index.html")
				.oimDirectory("oim")
				.filename("report.html")
				.build();
		Filing noDocRecentFiling = Filing.builder()
				.filingId(noDocRecentFilingId)
				.status(FilingStatus.COMPLETED.toString())
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.companyName("NO DOC RECENT CORP")
				.companyNumber("01234568")
				.externalFilingId("ch-recent-null-dd")
				.filingDate(LocalDateTime.of(2024, 4, 1, 0, 0))
				.documentDate(null)
				.stubViewerUrl("index.html")
				.build();
		databaseManager.setStubbedSearchFilings(List.of(oldDocFiling, noDocRecentFiling));

		// Cutoff on filing date only: oldDocFiling (filed 2024-04-01) is still accessible
		databaseManager.updateImportCutoffSettings(new ImportCutoffSettings(LocalDate.of(2024, 1, 1), false));
		restClient.get().uri("/view/" + oldDocFilingId + "/viewer")
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/view/" + oldDocFilingId + "/index.html");

		// Cutoff on both filing date and document date: oldDocFiling is hidden on all routes
		databaseManager.updateImportCutoffSettings(new ImportCutoffSettings(LocalDate.of(2024, 1, 1), true));
		restClient.get().uri("/view/" + oldDocFilingId + "/viewer")
				.exchange().expectStatus().isNotFound();
		restClient.get().uri("/view/CH/ch-old-doc/viewer")
				.exchange().expectStatus().isNotFound();
		restClient.get().uri("/view/" + oldDocFilingId + "/loading")
				.exchange().expectStatus().isNotFound();
		restClient.get().uri("/view/" + oldDocFilingId + "/wait")
				.exchange().expectStatus().isNotFound();
		restClient.get().uri("/view/" + oldDocFilingId + "/public")
				.exchange().expectStatus().isNotFound();
		restClient.get().uri("/view/" + oldDocFilingId + "/index.html")
				.exchange().expectStatus().isNotFound();
		restClient.get().uri("/download/" + oldDocFilingId + "/csv")
				.exchange().expectStatus().isNotFound();

		// Filing with null document date and filing date >= cutoff remains accessible
		restClient.get().uri("/view/" + noDocRecentFilingId + "/viewer")
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/view/" + noDocRecentFilingId + "/index.html");

		// Clearing cutoff restores access immediately
		databaseManager.updateImportCutoffSettings(ImportCutoffSettings.disabled());
		restClient.get().uri("/view/" + oldDocFilingId + "/viewer")
				.exchange()
				.expectStatus().is3xxRedirection()
				.expectHeader().valueEquals("Location", "/view/" + oldDocFilingId + "/index.html");
	}
}
