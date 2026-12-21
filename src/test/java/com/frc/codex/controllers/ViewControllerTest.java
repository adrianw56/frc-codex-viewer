package com.frc.codex.controllers;

import static org.assertj.core.api.Assertions.assertThat;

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
}
