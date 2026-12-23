package com.frc.codex.clients.companieshouse.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

@ExtendWith(MockitoExtension.class)
class CompaniesHouseHistoryClientImplTest {

	@Mock
	private RestTemplate restTemplate;

	@Test
	void getCompanyDataDownloadLinksPrefersSplitPartsOverSingleFile() {
		String html = """
				<ul>
				  <li><a href="BasicCompanyDataAsOneFile-2026-12-23.zip">One file</a></li>
				  <li><a href="BasicCompanyData-2026-12-23-part1_7.zip">Part 1</a></li>
				  <li><a href="BasicCompanyData-2026-12-23-part2_7.zip">Part 2</a></li>
				</ul>
				""";
		when(restTemplate.exchange(
				eq(URI.create("https://download.companieshouse.gov.uk/en_output.html")),
				eq(HttpMethod.GET),
				any(HttpEntity.class),
				eq(String.class)
		)).thenReturn(ResponseEntity.ok(html));

		CompaniesHouseHistoryClientImpl client = new CompaniesHouseHistoryClientImpl(restTemplate);
		List<URI> links = client.getCompanyDataDownloadLinks();

		assertEquals(List.of(
				URI.create("https://download.companieshouse.gov.uk/BasicCompanyData-2026-12-23-part1_7.zip"),
				URI.create("https://download.companieshouse.gov.uk/BasicCompanyData-2026-12-23-part2_7.zip")
		), links);
	}

	@Test
	void getCompanyDataDownloadLinksFallsBackToSingleFileWhenNoPartsPresent() {
		String html = """
				<ul>
				  <li><a href="BasicCompanyDataAsOneFile-2026-12-23.zip">One file</a></li>
				</ul>
				""";
		when(restTemplate.exchange(
				eq(URI.create("https://download.companieshouse.gov.uk/en_output.html")),
				eq(HttpMethod.GET),
				any(HttpEntity.class),
				eq(String.class)
		)).thenReturn(ResponseEntity.ok(html));

		CompaniesHouseHistoryClientImpl client = new CompaniesHouseHistoryClientImpl(restTemplate);
		List<URI> links = client.getCompanyDataDownloadLinks();

		assertEquals(List.of(
				URI.create("https://download.companieshouse.gov.uk/BasicCompanyDataAsOneFile-2026-12-23.zip")
		), links);
	}
}
