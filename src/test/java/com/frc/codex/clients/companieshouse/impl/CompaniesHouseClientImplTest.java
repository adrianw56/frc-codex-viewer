package com.frc.codex.clients.companieshouse.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import com.frc.codex.clients.companieshouse.CompaniesHouseConfig;
import com.frc.codex.clients.companieshouse.CompaniesHouseFiling;
import com.frc.codex.clients.companieshouse.CompaniesHouseRateLimiter;

class CompaniesHouseClientImplTest {

	private CompaniesHouseClientImpl createClient() {
		CompaniesHouseConfig config = mock(CompaniesHouseConfig.class);
		when(config.restApiKey()).thenReturn(null);
		when(config.streamApiKey()).thenReturn(null);
		CompaniesHouseRateLimiter rateLimiter = mock(CompaniesHouseRateLimiter.class);
		return new CompaniesHouseClientImpl(config, rateLimiter);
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
