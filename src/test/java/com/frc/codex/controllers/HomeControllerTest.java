package com.frc.codex.controllers;

import static org.assertj.core.api.Assertions.assertThat;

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

	@AfterEach
	void resetStubs() {
		databaseManager.setStubbedSearchFilings(List.of());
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
			.value(body -> assertThat(body).contains("UK iXBRL Viewer"));
	}

	@Test
	void notFoundPage() {
		restClient.get().uri("/nonexistent")
			.exchange()
			.expectStatus().isNotFound();
	}

	@Test
	void searchResultsPageShowsExportLink() {
		databaseManager.setStubbedSearchFilings(List.of(sampleFiling()));

		restClient.get().uri("/?searchText=Acme&registryCode=CH")
			.exchange()
			.expectStatus().isOk()
			.expectBody(String.class)
			.value(body -> {
				assertThat(body).contains("Export results as CSV");
				assertThat(body).contains("/export?searchText=Acme&amp;registryCode=CH");
			});
	}

	@Test
	void exportSearchResultsReturnsCsvWithViewerLink() {
		databaseManager.setStubbedSearchFilings(List.of(sampleFiling()));

		restClient.get().uri("/export?searchText=Acme")
			.exchange()
			.expectStatus().isOk()
			.expectHeader().contentType("text/csv; charset=UTF-8")
			.expectHeader().valueEquals("Content-Disposition", "attachment; filename=\"search-results.csv\"")
			.expectBody(String.class)
			.value(csv -> {
				String[] lines = csv.stripTrailing().split("\\r?\\n");
				assertThat(lines).hasSize(2);
				assertThat(lines[0]).isEqualTo(
						"Company Name,Company Number,Registry,Document Date,Date Filed,Entity Dormant,Accounting Standards,Audit Status,Accounts Type,Legal Form,Viewer Link");
				assertThat(lines[1]).contains("\"Acme, Ltd\"");
				assertThat(lines[1]).contains("01234567");
				assertThat(lines[1]).contains("Companies House");
				assertThat(lines[1]).contains("2025-03-31");
				assertThat(lines[1]).contains("2025-06-15");
				assertThat(lines[1]).contains("Not dormant");
				assertThat(lines[1]).contains("/view/11111111-1111-1111-1111-111111111111/index.html");
				assertThat(lines[1]).contains("http://");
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
				.accountsType("Full")
				.legalFormEntity("PrivateLimitedCompany")
				.stubViewerUrl("index.html")
				.build();
	}

}
