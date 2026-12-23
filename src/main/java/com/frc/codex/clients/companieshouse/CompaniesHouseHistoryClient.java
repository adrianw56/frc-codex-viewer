package com.frc.codex.clients.companieshouse;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;

public interface CompaniesHouseHistoryClient {
	void downloadArchive(URI uri, Path outputFilePath) throws IOException;
	List<URI> getArchiveDownloadLinks();
	default List<URI> getCompanyDataDownloadLinks() {
		return List.of();
	}
	List<URI> getDailyDownloadLinks();
	List<URI> getMonthlyDownloadLinks();
}
