package com.frc.codex.clients.companieshouse.impl;

import static org.mockito.ArgumentMatchers.any;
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
import com.frc.codex.clients.companieshouse.CompaniesHouseFiling;
import com.frc.codex.clients.companieshouse.FilingFormat;
import com.frc.codex.clients.companieshouse.FilingUrl;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.NewFilingRequest;
import com.frc.codex.model.StreamEvent;
import com.frc.codex.properties.FilingIndexProperties;

@ExtendWith(MockitoExtension.class)
class CompaniesHouseStreamIndexerImplTest {

	@Mock
	private CompaniesHouseClient companiesHouseClient;

	@Mock
	private DatabaseManager databaseManager;

	@Mock
	private FilingIndexProperties properties;

	private CompaniesHouseStreamIndexerImpl indexer;

	@BeforeEach
	void setUp() {
		when(properties.companiesHouseStreamIndexerBatchSize()).thenReturn(10L);
		indexer = new CompaniesHouseStreamIndexerImpl(companiesHouseClient, databaseManager, properties);
	}

	@Test
	void skipsPreCutoffEventBeforeExtraApiCalls() throws Exception {
		UUID eventId = UUID.randomUUID();
		StreamEvent event = StreamEvent.builder()
				.streamEventId(eventId.toString())
				.json("{\"event\":\"old\"}")
				.build();
		CompaniesHouseFiling oldFiling = new CompaniesHouseFiling(
				LocalDateTime.of(2023, 6, 30, 0, 0),
				"accounts",
				"01234567",
				LocalDateTime.of(2023, 12, 15, 0, 0),
				"changed",
				"res-1",
				"filing-history",
				100L,
				"tx-old"
		);

		when(databaseManager.getStreamEvents(10L)).thenReturn(List.of(event));
		when(companiesHouseClient.parseStreamedFiling("{\"event\":\"old\"}")).thenReturn(oldFiling);
		when(companiesHouseClient.excludeCategory("accounts")).thenReturn(false);
		when(databaseManager.filingExists("CH", "tx-old")).thenReturn(false);
		when(databaseManager.getImportCutoffSettings())
				.thenReturn(new ImportCutoffSettings(LocalDate.of(2024, 1, 1), true));

		indexer.run(() -> true);

		verify(companiesHouseClient, never()).getCompanyFilingUrl(any(), any());
		verify(companiesHouseClient, never()).getFiling(any(), any());
		verify(companiesHouseClient, never()).getCompany(any());
		verify(databaseManager, never()).createFiling(any(NewFilingRequest.class));
		verify(databaseManager, times(1)).deleteStreamEvent(eventId);
	}

	@Test
	void skipsEventWhenFetchedFullFilingRevealsPreCutoffDocumentDate() throws Exception {
		UUID eventId = UUID.randomUUID();
		StreamEvent event = StreamEvent.builder()
				.streamEventId(eventId.toString())
				.json("{\"event\":\"fetched-dd\"}")
				.build();
		CompaniesHouseFiling streamFiling = new CompaniesHouseFiling(
				null,
				"accounts",
				"01234567",
				LocalDateTime.of(2024, 5, 1, 0, 0),
				"changed",
				"res-2",
				"filing-history",
				101L,
				"tx-old-dd"
		);
		CompaniesHouseFiling fullFiling = new CompaniesHouseFiling(
				LocalDateTime.of(2023, 12, 31, 0, 0),
				"accounts",
				"01234567",
				LocalDateTime.of(2024, 5, 1, 0, 0),
				null,
				"tx-old-dd",
				null,
				null,
				"tx-old-dd",
				"https://document-api.company-information.service.gov.uk/document/doc-old"
		);

		when(databaseManager.getStreamEvents(10L)).thenReturn(List.of(event));
		when(companiesHouseClient.parseStreamedFiling("{\"event\":\"fetched-dd\"}")).thenReturn(streamFiling);
		when(companiesHouseClient.excludeCategory("accounts")).thenReturn(false);
		when(databaseManager.filingExists("CH", "tx-old-dd")).thenReturn(false);
		when(databaseManager.getImportCutoffSettings())
				.thenReturn(new ImportCutoffSettings(LocalDate.of(2024, 1, 1), true));
		when(companiesHouseClient.getFiling("01234567", "res-2")).thenReturn(fullFiling);

		indexer.run(() -> true);

		verify(companiesHouseClient, times(1)).getFiling("01234567", "res-2");
		verify(companiesHouseClient, never()).getDocumentFilingUrl(any());
		verify(companiesHouseClient, never()).getCompany(any());
		verify(databaseManager, never()).createFiling(any(NewFilingRequest.class));
		verify(databaseManager, times(1)).deleteStreamEvent(eventId);
	}

	@Test
	void fetchesFullFilingOnlyOnceWhenStreamEventLacksDocumentMetadataAndActionDate() throws Exception {
		UUID eventId = UUID.randomUUID();
		StreamEvent event = StreamEvent.builder()
				.streamEventId(eventId.toString())
				.json("{\"event\":\"no-doc-meta\"}")
				.build();
		String docMetaUrl = "https://document-api.company-information.service.gov.uk/document/doc456";
		CompaniesHouseFiling streamFiling = new CompaniesHouseFiling(
				null,
				"accounts",
				"01234567",
				LocalDateTime.of(2026, 3, 1, 0, 0),
				"changed",
				"tx-single",
				"filing-history",
				103L,
				"tx-single"
		);
		CompaniesHouseFiling fullFiling = new CompaniesHouseFiling(
				LocalDateTime.of(2025, 12, 31, 0, 0),
				"accounts",
				"01234567",
				LocalDateTime.of(2026, 3, 1, 0, 0),
				null,
				"tx-single",
				null,
				null,
				"tx-single",
				docMetaUrl
		);

		when(databaseManager.getStreamEvents(10L)).thenReturn(List.of(event));
		when(companiesHouseClient.parseStreamedFiling("{\"event\":\"no-doc-meta\"}")).thenReturn(streamFiling);
		when(companiesHouseClient.excludeCategory("accounts")).thenReturn(false);
		when(databaseManager.filingExists("CH", "tx-single")).thenReturn(false);
		when(databaseManager.getImportCutoffSettings()).thenReturn(ImportCutoffSettings.disabled());
		when(companiesHouseClient.getFiling("01234567", "tx-single")).thenReturn(fullFiling);
		when(companiesHouseClient.getDocumentFilingUrl(docMetaUrl))
				.thenReturn(new FilingUrl(FilingFormat.XHTML, "https://doc/456"));
		when(databaseManager.getCompanyName("01234567")).thenReturn("CACHED CO LTD");
		when(databaseManager.createFiling(any(NewFilingRequest.class))).thenReturn(UUID.randomUUID());

		indexer.run(() -> true);

		verify(companiesHouseClient, times(1)).getFiling("01234567", "tx-single");
		verify(companiesHouseClient, times(1)).getDocumentFilingUrl(docMetaUrl);
		verify(companiesHouseClient, never()).getCompanyFilingUrl(any(), any());
		verify(companiesHouseClient, never()).getCompany(any());
		verify(databaseManager, times(1)).createFiling(any(NewFilingRequest.class));
		verify(databaseManager, times(1)).deleteStreamEvent(eventId);
	}

	@Test
	void usesDocumentMetadataUrlAndCachedCompanyNameToAvoidExtraApiCalls() throws Exception {
		UUID eventId = UUID.randomUUID();
		StreamEvent event = StreamEvent.builder()
				.streamEventId(eventId.toString())
				.json("{\"event\":\"with-doc-meta\"}")
				.build();
		String docMetaUrl = "https://document-api.company-information.service.gov.uk/document/doc123";
		CompaniesHouseFiling streamFiling = new CompaniesHouseFiling(
				LocalDateTime.of(2025, 12, 31, 0, 0),
				"accounts",
				"01234567",
				LocalDateTime.of(2026, 3, 1, 0, 0),
				"changed",
				"res-3",
				"filing-history",
				102L,
				"tx-new",
				docMetaUrl
		);

		when(databaseManager.getStreamEvents(10L)).thenReturn(List.of(event));
		when(companiesHouseClient.parseStreamedFiling("{\"event\":\"with-doc-meta\"}")).thenReturn(streamFiling);
		when(companiesHouseClient.excludeCategory("accounts")).thenReturn(false);
		when(databaseManager.filingExists("CH", "tx-new")).thenReturn(false);
		when(databaseManager.getImportCutoffSettings()).thenReturn(ImportCutoffSettings.disabled());
		when(companiesHouseClient.getDocumentFilingUrl(docMetaUrl))
				.thenReturn(new FilingUrl(FilingFormat.XHTML, "https://doc/123"));
		when(databaseManager.getCompanyName("01234567")).thenReturn("CACHED CO LTD");
		when(databaseManager.createFiling(any(NewFilingRequest.class))).thenReturn(UUID.randomUUID());

		indexer.run(() -> true);

		verify(companiesHouseClient, times(1)).getDocumentFilingUrl(docMetaUrl);
		verify(companiesHouseClient, never()).getCompanyFilingUrl(any(), any());
		verify(companiesHouseClient, never()).getFiling(any(), any());
		verify(companiesHouseClient, never()).getCompany(any());
		verify(databaseManager, times(1)).createFiling(any(NewFilingRequest.class));
		verify(databaseManager, times(1)).deleteStreamEvent(eventId);
	}
}
