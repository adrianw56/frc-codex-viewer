package com.frc.codex.clients.companieshouse;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.YearMonth;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Utility for constructing, parsing, and safely resolving {@code local-archive://} URIs
 * that point to a specific entry inside a mounted Companies House local bulk ZIP archive.
 *
 * <p>Format: {@code local-archive://<relativeZipPath>#<entryName>}
 */
public final class LocalArchiveUri {
	public static final String SCHEME = "local-archive://";

	private static final Pattern MONTHLY_ARCHIVE_DATE_PATTERN = Pattern.compile(
			"Accounts_Monthly_Data-([A-Za-z]+)(\\d{4})\\.zip$",
			Pattern.CASE_INSENSITIVE
	);

	public record Parsed(String relativeZipPath, String entryName) {
		public String entryBasename() {
			int slash = Math.max(entryName.lastIndexOf('/'), entryName.lastIndexOf('\\'));
			return slash >= 0 ? entryName.substring(slash + 1) : entryName;
		}
	}

	private LocalArchiveUri() { }

	public static boolean isLocalArchiveUri(String uri) {
		return uri != null && uri.startsWith(SCHEME);
	}

	public static String build(Path rootDirectory, Path zipPath, String entryName) {
		Path normalizedRoot = rootDirectory.toAbsolutePath().normalize();
		Path normalizedZip = zipPath.toAbsolutePath().normalize();
		String relativePath;
		if (normalizedZip.startsWith(normalizedRoot)) {
			relativePath = normalizedRoot.relativize(normalizedZip).toString().replace('\\', '/');
		} else {
			relativePath = normalizedZip.getFileName().toString();
		}
		return SCHEME + relativePath + "#" + entryName;
	}

	public static Parsed parse(String uri) {
		if (!isLocalArchiveUri(uri)) {
			return null;
		}
		String remainder = uri.substring(SCHEME.length());
		int hashIdx = remainder.indexOf('#');
		if (hashIdx <= 0 || hashIdx >= remainder.length() - 1) {
			return null;
		}
		String relativeZipPath = remainder.substring(0, hashIdx);
		String entryName = remainder.substring(hashIdx + 1);
		if (relativeZipPath.isBlank() || entryName.isBlank()) {
			return null;
		}
		return new Parsed(relativeZipPath, entryName);
	}

	public static Path resolveZipPath(Path rootDirectory, String relativeZipPath) throws IOException {
		if (rootDirectory == null || relativeZipPath == null || relativeZipPath.isBlank()) {
			throw new IOException("Local archive root directory or path is not configured.");
		}
		Path normalizedRoot = rootDirectory.toAbsolutePath().normalize();
		Path resolved = normalizedRoot.resolve(relativeZipPath).normalize();
		if (!resolved.startsWith(normalizedRoot)) {
			throw new IOException("Invalid local archive path outside root directory: " + relativeZipPath);
		}
		if (!Files.isRegularFile(resolved) || !Files.isReadable(resolved)) {
			throw new IOException("Local archive file not found or unreadable: " + resolved);
		}
		return resolved;
	}

	public static byte[] readEntryBytes(Path rootDirectory, String uri) throws IOException {
		Parsed parsed = parse(uri);
		if (parsed == null) {
			throw new IOException("Invalid local archive URI: " + uri);
		}
		Path zipPath = resolveZipPath(rootDirectory, parsed.relativeZipPath());
		try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
			ZipEntry entry = zipFile.getEntry(parsed.entryName());
			if (entry == null) {
				throw new IOException("Archive entry not found: " + parsed.entryName() + " in " + zipPath);
			}
			try (InputStream is = zipFile.getInputStream(entry)) {
				return is.readAllBytes();
			}
		}
	}

	/**
	 * Derives the filing date from a monthly archive filename such as
	 * {@code Accounts_Monthly_Data-December2025.zip} (returns end-of-month, e.g. {@code 2025-12-31T00:00}).
	 */
	public static LocalDateTime deriveArchiveFilingDate(String archiveFilename, LocalDateTime fallback) {
		if (archiveFilename != null) {
			Matcher matcher = MONTHLY_ARCHIVE_DATE_PATTERN.matcher(archiveFilename.trim());
			if (matcher.find()) {
				String monthName = matcher.group(1).toUpperCase(Locale.ROOT);
				int year = Integer.parseInt(matcher.group(2));
				try {
					Month month = Month.valueOf(monthName);
					return YearMonth.of(year, month).atEndOfMonth().atStartOfDay();
				} catch (IllegalArgumentException ignored) {
					// Fall through to fallback
				}
			}
		}
		return fallback;
	}
}
