package com.frc.codex.clients.companieshouse.impl;

import static java.util.Objects.requireNonNull;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResponseExtractor;
import org.springframework.web.client.RestTemplate;

import com.frc.codex.clients.companieshouse.CompaniesHouseHistoryClient;

@Component
public class CompaniesHouseHistoryClientImpl implements CompaniesHouseHistoryClient {

	private final URI DOWNLOAD_ARCHIVE_PAGE_URL = URI.create("https://download.companieshouse.gov.uk/historicmonthlyaccountsdata.html");
	private final URI DOWNLOAD_COMPANY_DATA_PAGE_URL = URI.create("https://download.companieshouse.gov.uk/en_output.html");
	private final URI DOWNLOAD_DAILY_PAGE_URL = URI.create("https://download.companieshouse.gov.uk/en_accountsdata.html");
	private final URI DOWNLOAD_MONTHLY_PAGE_URL = URI.create("https://download.companieshouse.gov.uk/en_monthlyaccountsdata.html");

	private final Pattern archiveHrefPattern;
	private final Pattern companyDataPartHrefPattern;
	private final Pattern companyDataSingleHrefPattern;
	private final Pattern dailyHrefPattern;
	private final Pattern hrefPattern;
	private final Pattern monthlyHrefPattern;
	private final RestTemplate restTemplate;

	public CompaniesHouseHistoryClientImpl(RestTemplate restTemplate) {
		this.archiveHrefPattern = Pattern.compile("archive/Accounts_Monthly_Data-.*\\.zip");
		this.companyDataPartHrefPattern = Pattern.compile("BasicCompanyData-\\d{4}-\\d{2}-\\d{2}-part\\d+_\\d+\\.zip");
		this.companyDataSingleHrefPattern = Pattern.compile("BasicCompanyDataAsOneFile-\\d{4}-\\d{2}-\\d{2}\\.zip");
		this.dailyHrefPattern = Pattern.compile("Accounts_Bulk_Data-.*\\.zip");
		this.hrefPattern = Pattern.compile("<a href=\"(.*?)\">");
		this.monthlyHrefPattern = Pattern.compile("Accounts_Monthly_Data-.*\\.zip");
		this.restTemplate = requireNonNull(restTemplate);
	}

	@Override
	public void downloadArchive(URI uri, Path outputFilePath) {
		ResponseExtractor<Void> responseExtractor = response -> {
			try (InputStream inputStream = response.getBody()) {
				Files.copy(inputStream, outputFilePath, StandardCopyOption.REPLACE_EXISTING);
			}
			return null;
		};
		restTemplate.execute(
				uri,
				HttpMethod.GET,
				null,
				responseExtractor
		);
	}

	@Override
	public List<URI> getArchiveDownloadLinks() {
		return scrapeMatchingHrefs(DOWNLOAD_ARCHIVE_PAGE_URL, archiveHrefPattern);
	}

	@Override
	public List<URI> getCompanyDataDownloadLinks() {
		List<String> hrefs = scrapeLinkHrefs(DOWNLOAD_COMPANY_DATA_PAGE_URL);
		List<URI> partLinks = filterMatchingHrefs(hrefs, companyDataPartHrefPattern);
		if (!partLinks.isEmpty()) {
			return partLinks;
		}
		return filterMatchingHrefs(hrefs, companyDataSingleHrefPattern);
	}

	@Override
	public List<URI> getDailyDownloadLinks() {
		return scrapeMatchingHrefs(DOWNLOAD_DAILY_PAGE_URL, dailyHrefPattern);
	}

	private List<URI> scrapeMatchingHrefs(URI pageUri, Pattern pattern) {
		List<String> hrefs = scrapeLinkHrefs(pageUri);
		return filterMatchingHrefs(hrefs, pattern);
	}

	private List<URI> filterMatchingHrefs(List<String> hrefs, Pattern pattern) {
		URI baseUri = DOWNLOAD_ARCHIVE_PAGE_URL.resolve(".");
		List<URI> uris = new ArrayList<>();
		for (String href : hrefs) {
			if (pattern.matcher(href).matches()) {
				URI uri = baseUri.resolve(href);
				uris.add(uri);
			}
		}
		return uris;
	}

	private List<String> scrapeLinkHrefs(URI uri) {
		HttpHeaders headers = new HttpHeaders();
		headers.setAccept(List.of(MediaType.TEXT_HTML));
		HttpEntity<String> entity = new HttpEntity<>(null, headers);
		ResponseEntity<String> response = restTemplate.exchange(
				uri,
				HttpMethod.GET,
				entity,
				String.class
		);
		String body = requireNonNull(response.getBody());
		Matcher matcher = hrefPattern.matcher(body);
		List<String> matches = new ArrayList<>();
		while (matcher.find()) {
			matches.add(matcher.group(1));
		}
		return matches;
	}

	@Override
	public List<URI> getMonthlyDownloadLinks() {
		return scrapeMatchingHrefs(DOWNLOAD_MONTHLY_PAGE_URL, monthlyHrefPattern);
	}
}
