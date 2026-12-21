package com.frc.codex.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public class FilingMetadataTest {
	private final ObjectMapper objectMapper = new ObjectMapper();

	@Test
	void testFilingResultRequestParsesAllTaxonomyFields() {
		String json = """
				{
					"Success": true,
					"FilingId": "11111111-1111-1111-1111-111111111111",
					"CompanyName": "Test Co",
					"CompanyNumber": "12345678",
					"DocumentDate": "2024-12-31",
					"EntityDormantTruefalse": true,
					"AccountingStandardsApplied": "FRS 102",
					"AccountsStatusAuditedOrUnaudited": "Audited",
					"AccountsType": "FullAccounts",
					"LegalFormEntity": "PrivateLimitedCompany",
					"Filename": "test.xhtml",
					"OimDirectory": "OIM",
					"ViewerEntrypoint": "ixbrlviewer.html",
					"ArelleVersion": "1.0",
					"ArelleViewerVersion": "1.0",
					"ServiceVersion": "1.0",
					"Logs": "",
					"DownloadTime": 1.0,
					"TotalProcessingTime": 2.0,
					"TotalUploadedBytes": 100,
					"UploadTime": 0.5,
					"WorkerTime": 0.5
				}
				""";
		JsonNode node = objectMapper.readTree(json);
		FilingResultRequest request = FilingResultRequest.builder().json(node).build();

		assertEquals(Boolean.TRUE, request.getEntityDormant());
		assertEquals("FRS 102", request.getAccountingStandardsApplied());
		assertEquals("Audited", request.getAccountsStatusAuditedOrUnaudited());
		assertEquals("FullAccounts", request.getAccountsType());
		assertEquals("PrivateLimitedCompany", request.getLegalFormEntity());
	}

	@Test
	void testFilingResultRequestHandlesMissingTaxonomyFields() {
		String json = """
				{
					"Success": true,
					"FilingId": "11111111-1111-1111-1111-111111111111",
					"CompanyName": "Minimal Co",
					"CompanyNumber": "87654321",
					"Filename": "minimal.xhtml",
					"OimDirectory": null,
					"ViewerEntrypoint": "ixbrlviewer.html",
					"ArelleVersion": "1.0",
					"ArelleViewerVersion": "1.0",
					"ServiceVersion": "1.0",
					"Logs": ""
				}
				""";
		JsonNode node = objectMapper.readTree(json);
		FilingResultRequest request = FilingResultRequest.builder().json(node).build();

		assertNull(request.getEntityDormant());
		assertNull(request.getAccountingStandardsApplied());
		assertNull(request.getAccountsStatusAuditedOrUnaudited());
		assertNull(request.getAccountsType());
		assertNull(request.getLegalFormEntity());
	}

	@Test
	void testDisplayEntityDormant() {
		Filing dormant = Filing.builder().filingId("11111111-1111-1111-1111-111111111111").entityDormant(true).build();
		Filing active = Filing.builder().filingId("11111111-1111-1111-1111-111111111111").entityDormant(false).build();
		Filing unknown = Filing.builder().filingId("11111111-1111-1111-1111-111111111111").entityDormant(null).build();

		assertEquals("Dormant", dormant.displayEntityDormant());
		assertEquals("Not dormant", active.displayEntityDormant());
		assertEquals("", unknown.displayEntityDormant());
	}

	@Test
	void testSearchFilingsRequestLinkPreservesFacetFilters() {
		SearchFilingsRequest req = new SearchFilingsRequest();
		req.setEntityDormantFilter(true);
		req.setEntityDormant(List.of("false", "unknown"));
		req.setAccountingStandardsAppliedFilter(true);
		req.setAccountingStandardsApplied(List.of("FRS 102", SearchFilingsRequest.UNKNOWN_VALUE));

		String link = req.getLink(2);
		assertTrue(link.contains("pageNumber=2"));
		assertTrue(link.contains("entityDormantFilter=true"));
		assertTrue(link.contains("entityDormant=false"));
		assertTrue(link.contains("entityDormant=unknown"));
		assertTrue(link.contains("accountingStandardsAppliedFilter=true"));
		assertTrue(link.contains("accountingStandardsApplied=FRS+102"));
		assertTrue(link.contains("accountingStandardsApplied=__unknown__"));
		assertFalse(link.contains("accountsTypeFilter=true"));
	}

	@Test
	void testSearchFilingsRequestLinkOmitsDisabledFacetLists() {
		SearchFilingsRequest req = new SearchFilingsRequest();
		req.setSearchText("Acme");
		req.setEntityDormantFilter(false);
		req.setEntityDormant(List.of("true", "false", "unknown"));
		req.setAccountingStandardsAppliedFilter(false);
		req.setAccountingStandardsApplied(List.of("FRS102"));

		assertFalse(req.getLink(2).contains("entityDormant="));
		assertFalse(req.getLink(2).contains("accountingStandardsApplied="));
		assertEquals("/export?searchText=Acme", req.getExportLink());
	}

	@Test
	void testBuildOptionsUsesStandardMembersPlusOtherAndUnknown() {
		List<SearchFieldOption> options = SearchFieldKey.LEGAL_FORM_ENTITY.buildOptions();
		List<String> values = options.stream().map(SearchFieldOption::value).toList();

		assertTrue(values.contains("PrivateLimitedCompanyLtd"));
		assertTrue(values.contains("CharitableCompanyLimitedByGuarantee"));
		assertTrue(values.contains(SearchFilingsRequest.OTHER_VALUE));
		assertTrue(values.contains(SearchFilingsRequest.UNKNOWN_VALUE));
		assertFalse(values.contains("PJSC"));
	}

	@Test
	void testFilingResultRequestParsesMetadataOnlyPayload() {
		String json = """
				{
					"Success": true,
					"MetadataOnly": true,
					"FilingId": "11111111-1111-1111-1111-111111111111",
					"EntityDormantTruefalse": false,
					"AccountingStandardsApplied": "FRS102",
					"AccountsStatusAuditedOrUnaudited": "Audited",
					"AccountsType": "FullAccounts",
					"LegalFormEntity": "PrivateLimitedCompanyLtd",
					"Error": "",
					"Logs": "",
					"DownloadTime": 0.1,
					"WorkerTime": 0.002,
					"TotalProcessingTime": 0.102
				}
				""";
		JsonNode node = objectMapper.readTree(json);
		FilingResultRequest request = FilingResultRequest.builder().json(node).build();

		assertTrue(request.isMetadataOnly());
		assertTrue(request.isSuccess());
		assertEquals(Boolean.FALSE, request.getEntityDormant());
		assertEquals("FRS102", request.getAccountingStandardsApplied());
		assertEquals("Audited", request.getAccountsStatusAuditedOrUnaudited());
		assertEquals("FullAccounts", request.getAccountsType());
		assertEquals("PrivateLimitedCompanyLtd", request.getLegalFormEntity());
	}
}
