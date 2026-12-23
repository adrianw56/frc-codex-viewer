package com.frc.codex.clients.companieshouse;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.frc.codex.model.LiveCompany;
import com.opencsv.CSVReader;
import com.opencsv.CSVReaderBuilder;
import com.opencsv.RFC4180Parser;
import com.opencsv.RFC4180ParserBuilder;
import com.opencsv.exceptions.CsvValidationException;

/**
 * Streaming parser for Companies House Free Company Data Product ZIP files
 * ({@code BasicCompanyData-YYYY-MM-DD-partN_M.zip} or {@code BasicCompanyDataAsOneFile-YYYY-MM-DD.zip}).
 */
public final class BasicCompanyDataParser {
	private static final Logger LOG = LoggerFactory.getLogger(BasicCompanyDataParser.class);
	private static final Pattern SNAPSHOT_DATE_PATTERN = Pattern.compile(
			"BasicCompanyData(?:AsOneFile)?-(\\d{4}-\\d{2}-\\d{2}).*\\.zip$",
			Pattern.CASE_INSENSITIVE
	);
	private static final DateTimeFormatter CH_CSV_DATE_FORMAT = DateTimeFormatter.ofPattern("dd/MM/yyyy");
	private static final int MAX_COMPANY_NUMBER_LEN = 20;
	private static final int MAX_COMPANY_NAME_LEN = 500;
	private static final int MAX_SHORT_FIELD_LEN = 100;

	private BasicCompanyDataParser() { }

	public static LocalDate extractSnapshotDate(String filename, LocalDate fallback) {
		if (filename != null) {
			Matcher matcher = SNAPSHOT_DATE_PATTERN.matcher(filename.trim());
			if (matcher.find()) {
				try {
					return LocalDate.parse(matcher.group(1));
				} catch (DateTimeParseException ignored) {
					// Fall through to fallback
				}
			}
		}
		return fallback;
	}

	public static long parseZip(
			Path zipPath,
			LocalDate snapshotDate,
			int batchSize,
			Consumer<List<LiveCompany>> batchConsumer
	) throws IOException {
		long totalParsed = 0L;
		try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
			Enumeration<? extends ZipEntry> entries = zipFile.entries();
			while (entries.hasMoreElements()) {
				ZipEntry entry = entries.nextElement();
				if (entry.isDirectory() || !entry.getName().toLowerCase(Locale.ROOT).endsWith(".csv")) {
					continue;
				}
				try (InputStream is = zipFile.getInputStream(entry)) {
					totalParsed += parseCsv(is, snapshotDate, batchSize, batchConsumer);
				}
			}
		}
		return totalParsed;
	}

	public static long parseCsv(
			InputStream csvStream,
			LocalDate snapshotDate,
			int batchSize,
			Consumer<List<LiveCompany>> batchConsumer
	) throws IOException {
		int effectiveBatchSize = Math.max(1, batchSize);
		long totalParsed = 0L;
		RFC4180Parser rfc4180Parser = new RFC4180ParserBuilder().build();
		try (CSVReader reader = new CSVReaderBuilder(new InputStreamReader(csvStream, StandardCharsets.UTF_8))
				.withCSVParser(rfc4180Parser)
				.build()) {
			String[] header = reader.readNext();
			if (header == null) {
				return 0L;
			}
			Map<String, Integer> colIndex = new HashMap<>();
			for (int i = 0; i < header.length; i++) {
				if (header[i] != null) {
					String normalized = header[i].replace("\uFEFF", "").trim().toLowerCase(Locale.ROOT);
					colIndex.putIfAbsent(normalized, i);
				}
			}

			Integer companyNumberIdx = colIndex.get("companynumber");
			if (companyNumberIdx == null) {
				throw new IOException("BasicCompanyData CSV is missing required CompanyNumber column.");
			}
			Integer companyNameIdx = colIndex.get("companyname");
			Integer companyStatusIdx = colIndex.get("companystatus");
			Integer companyCategoryIdx = colIndex.get("companycategory");
			Integer accountsCategoryIdx = colIndex.get("accounts.accountcategory");
			Integer accountsLastMadeUpIdx = colIndex.get("accounts.lastmadeupdate");
			Integer incorporationDateIdx = colIndex.get("incorporationdate");

			List<LiveCompany> batch = new ArrayList<>(effectiveBatchSize);
			String[] row;
			while ((row = reader.readNext()) != null) {
				String companyNumber = clean(getField(row, companyNumberIdx), MAX_COMPANY_NUMBER_LEN);
				if (companyNumber == null) {
					continue;
				}
				companyNumber = companyNumber.toUpperCase(Locale.ROOT);
				LiveCompany record = new LiveCompany(
						companyNumber,
						clean(getField(row, companyNameIdx), MAX_COMPANY_NAME_LEN),
						clean(getField(row, companyStatusIdx), MAX_SHORT_FIELD_LEN),
						clean(getField(row, companyCategoryIdx), MAX_SHORT_FIELD_LEN),
						clean(getField(row, accountsCategoryIdx), MAX_SHORT_FIELD_LEN),
						parseDate(getField(row, accountsLastMadeUpIdx)),
						parseDate(getField(row, incorporationDateIdx)),
						snapshotDate
				);
				batch.add(record);
				totalParsed++;
				if (batch.size() >= effectiveBatchSize) {
					batchConsumer.accept(batch);
					batch = new ArrayList<>(effectiveBatchSize);
				}
			}
			if (!batch.isEmpty()) {
				batchConsumer.accept(batch);
			}
		} catch (CsvValidationException e) {
			LOG.warn("Malformed CSV line encountered while parsing BasicCompanyData: {}", e.getMessage());
			throw new IOException("Failed to parse BasicCompanyData CSV", e);
		}
		return totalParsed;
	}

	private static String getField(String[] row, Integer idx) {
		if (idx == null || idx < 0 || idx >= row.length) {
			return null;
		}
		return row[idx];
	}

	private static String clean(String value, int maxLen) {
		if (value == null) {
			return null;
		}
		String trimmed = value.trim();
		if (trimmed.isEmpty()) {
			return null;
		}
		return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
	}

	private static LocalDate parseDate(String value) {
		if (value == null) {
			return null;
		}
		String trimmed = value.trim();
		if (trimmed.isEmpty()) {
			return null;
		}
		try {
			return LocalDate.parse(trimmed, CH_CSV_DATE_FORMAT);
		} catch (DateTimeParseException e) {
			try {
				return LocalDate.parse(trimmed);
			} catch (DateTimeParseException ignored) {
				return null;
			}
		}
	}
}
