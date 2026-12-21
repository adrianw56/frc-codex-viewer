package com.frc.codex.clients.companieshouse.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.frc.codex.clients.companieshouse.CompaniesHouseClient;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.model.Company;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.NewFilingRequest;
import com.frc.codex.model.RegistryCode;

@ExtendWith(MockitoExtension.class)
class CompaniesHouseCompaniesIndexerImplTest {

	@Mock
	private CompaniesHouseClient companiesHouseClient;

	@Mock
	private DatabaseManager databaseManager;

	private CompaniesHouseCompaniesIndexerImpl indexer;

	@BeforeEach
	void setUp() {
		indexer = new CompaniesHouseCompaniesIndexerImpl(companiesHouseClient, databaseManager);
	}

	@Test
	void runCompanyPassesCutoffAndSkipsPreCutoffFilings() throws Exception {
		ImportCutoffSettings cutoff = new ImportCutoffSettings(LocalDate.of(2024, 1, 1), true);
		when(databaseManager.getImportCutoffSettings()).thenReturn(cutoff);

		Company company = Company.builder()
				.companyNumber("01234567")
				.companyName("ACME LTD")
				.build();

		NewFilingRequest oldFilingDate = NewFilingRequest.builder()
				.companyName("ACME LTD")
				.companyNumber("01234567")
				.filingDate(LocalDateTime.of(2023, 12, 31, 0, 0))
				.documentDate(LocalDateTime.of(2023, 9, 30, 0, 0))
				.downloadUrl("https://example.com/old-fd")
				.externalFilingId("tx-old-fd")
				.externalViewUrl("https://example.com/old-fd")
				.format("xhtml")
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.build();

		NewFilingRequest oldDocumentDate = NewFilingRequest.builder()
				.companyName("ACME LTD")
				.companyNumber("01234567")
				.filingDate(LocalDateTime.of(2024, 5, 1, 0, 0))
				.documentDate(LocalDateTime.of(2023, 12, 31, 0, 0))
				.downloadUrl("https://example.com/old-dd")
				.externalFilingId("tx-old-dd")
				.externalViewUrl("https://example.com/old-dd")
				.format("xhtml")
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.build();

		NewFilingRequest validNullDocDate = NewFilingRequest.builder()
				.companyName("ACME LTD")
				.companyNumber("01234567")
				.filingDate(LocalDateTime.of(2024, 2, 1, 0, 0))
				.documentDate(null)
				.downloadUrl("https://example.com/null-dd")
				.externalFilingId("tx-null-dd")
				.externalViewUrl("https://example.com/null-dd")
				.format("xhtml")
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.build();

		NewFilingRequest validBothDates = NewFilingRequest.builder()
				.companyName("ACME LTD")
				.companyNumber("01234567")
				.filingDate(LocalDateTime.of(2025, 3, 1, 0, 0))
				.documentDate(LocalDateTime.of(2024, 12, 31, 0, 0))
				.downloadUrl("https://example.com/valid")
				.externalFilingId("tx-valid")
				.externalViewUrl("https://example.com/valid")
				.format("xhtml")
				.registryCode(RegistryCode.COMPANIES_HOUSE.getCode())
				.build();

		when(companiesHouseClient.getCompanyFilings(eq("01234567"), eq("ACME LTD"), eq(cutoff), any()))
				.thenReturn(List.of(oldFilingDate, oldDocumentDate, validNullDocDate, validBothDates));
		when(databaseManager.filingExists(RegistryCode.COMPANIES_HOUSE.getCode(), "tx-null-dd")).thenReturn(false);
		when(databaseManager.filingExists(RegistryCode.COMPANIES_HOUSE.getCode(), "tx-valid")).thenReturn(false);
		when(databaseManager.createFiling(any(NewFilingRequest.class))).thenReturn(UUID.randomUUID());

		indexer.runCompany(company, () -> true);

		verify(companiesHouseClient, times(1)).getCompanyFilings(eq("01234567"), eq("ACME LTD"), eq(cutoff), any());
		verify(databaseManager, never()).createFiling(eq(oldFilingDate));
		verify(databaseManager, never()).createFiling(eq(oldDocumentDate));
		verify(databaseManager, times(1)).createFiling(eq(validNullDocDate));
		verify(databaseManager, times(1)).createFiling(eq(validBothDates));
		verify(databaseManager, times(1)).updateCompany(any(Company.class));
	}
}
