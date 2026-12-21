package com.frc.codex.clients.companieshouse.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;

import com.frc.codex.clients.companieshouse.CompaniesHouseConfig;
import com.frc.codex.clients.companieshouse.CompaniesHouseFiling;
import com.frc.codex.clients.companieshouse.CompaniesHouseRateLimiter;

class CompaniesHouseClientImplTest {

	private CompaniesHouseClientImpl createClient() {
		CompaniesHouseConfig config = mock(CompaniesHouseConfig.class);
		when(config.restApiKey()).thenReturn(null);
		when(config.streamApiKey()).thenReturn(null);
		when(config.rapidRateLimit()).thenReturn(20);
		when(config.rapidRateWindow()).thenReturn(10_000);
		CompaniesHouseRateLimiter rateLimiter = mock(CompaniesHouseRateLimiter.class);
		return new CompaniesHouseClientImpl(config, rateLimiter);
	}

	@Test
	void usesSeparateRateLimitersForInformationAndDocumentApis() {
		CompaniesHouseConfig config = mock(CompaniesHouseConfig.class);
		when(config.restApiKey()).thenReturn(null);
		when(config.streamApiKey()).thenReturn(null);
		when(config.rapidRateLimit()).thenReturn(20);
		when(config.rapidRateWindow()).thenReturn(10_000);
		CompaniesHouseRateLimiter infoRateLimiter = mock(CompaniesHouseRateLimiter.class);

		CompaniesHouseClientImpl client = new CompaniesHouseClientImpl(config, infoRateLimiter);

		assertSame(infoRateLimiter, client.getInformationRateLimiter());
		assertNotSame(infoRateLimiter, client.getDocumentRateLimiter());
	}

	@Test
	void parseFilingExtractsActionDateAndDocumentMetadataUrl() throws Exception {
		CompaniesHouseClientImpl client = createClient();
		String json = """
				{
				  "action_date": "2025-12-31",
				  "category": "accounts",
				  "date": "2026-03-01",
				  "transaction_id": "tx789",
				  "links": {
				    "document_metadata": "https://document-api.company-information.service.gov.uk/document/docXYZ",
				    "self": "/company/01234567/filing-history/tx789"
				  }
				}
				""";

		CompaniesHouseFiling filing = client.parseFiling(json, "01234567");

		assertEquals(LocalDateTime.of(2025, 12, 31, 0, 0), filing.actionDate());
		assertEquals("tx789", filing.transactionId());
		assertEquals(
				"https://document-api.company-information.service.gov.uk/document/docXYZ",
				filing.documentMetadataUrl()
		);
	}

	@Test
	void parseStreamedFilingExtractsDocumentMetadataUrlWhenPresent() throws Exception {
		CompaniesHouseClientImpl client = createClient();
		String json = """
				{
				  "resource_kind": "filing-history",
				  "resource_uri": "/company/10101250/filing-history/tx123",
				  "resource_id": "tx123",
				  "data": {
				    "category": "accounts",
				    "date": "2026-12-21",
				    "links": {
				      "document_metadata": "https://document-api.company-information.service.gov.uk/document/docABC",
				      "self": "/company/10101250/filing-history/tx123"
				    },
				    "transaction_id": "tx123"
				  },
				  "event": {
				    "timepoint": 252355048,
				    "type": "changed"
				  }
				}
				""";

		CompaniesHouseFiling filing = client.parseStreamedFiling(json);

		assertEquals("10101250", filing.companyNumber());
		assertEquals("tx123", filing.transactionId());
		assertEquals("accounts", filing.category());
		assertEquals(
				"https://document-api.company-information.service.gov.uk/document/docABC",
				filing.documentMetadataUrl()
		);
	}

	@Test
	void parseStreamedFilingLeavesDocumentMetadataUrlNullWhenMissing() throws Exception {
		CompaniesHouseClientImpl client = createClient();
		String json = """
				{
				  "resource_kind": "filing-history",
				  "resource_uri": "/company/04180796/filing-history/tx456",
				  "resource_id": "tx456",
				  "data": {
				    "category": "accounts",
				    "date": "2026-12-21",
				    "links": {
				      "self": "/company/04180796/filing-history/tx456"
				    },
				    "transaction_id": "tx456"
				  },
				  "event": {
				    "timepoint": 252355064,
				    "type": "changed"
				  }
				}
				""";

		CompaniesHouseFiling filing = client.parseStreamedFiling(json);

		assertNull(filing.documentMetadataUrl());
	}
}
