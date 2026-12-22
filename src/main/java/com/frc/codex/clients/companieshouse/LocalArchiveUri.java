package com.frc.codex.clients.companieshouse;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.YearMonth;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;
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
	private static final int MAX_CACHED_ZIPS = 6;

	private static final Pattern MONTHLY_ARCHIVE_DATE_PATTERN = Pattern.compile(
			"Accounts_Monthly_Data-([A-Za-z]+)(\\d{4})\\.zip$",
			Pattern.CASE_INSENSITIVE
	);

	private static final class CachedZip {
		final ZipFile zipFile;
		final long lastModifiedMillis;
		final long fileSize;
		final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
		volatile boolean closed = false;

		CachedZip(ZipFile zipFile, long lastModifiedMillis, long fileSize) {
			this.zipFile = zipFile;
			this.lastModifiedMillis = lastModifiedMillis;
			this.fileSize = fileSize;
		}

		void closeSafely() {
			lock.writeLock().lock();
			try {
				if (!closed) {
					closed = true;
					try {
						zipFile.close();
					} catch (IOException ignored) {
						// Ignore close failures during eviction/shutdown
					}
				}
			} finally {
				lock.writeLock().unlock();
			}
		}
	}

	private static final LinkedHashMap<Path, CachedZip> ZIP_CACHE =
			new LinkedHashMap<>(MAX_CACHED_ZIPS + 2, 0.75f, true);

	static {
		Runtime.getRuntime().addShutdownHook(new Thread(LocalArchiveUri::clearZipCache, "local-archive-zip-cleanup"));
	}

	@FunctionalInterface
	private interface EntryReader<T> {
		T read(ZipEntry entry, InputStream inputStream) throws IOException;
	}

	@FunctionalInterface
	public interface StreamCallback {
		OutputStream prepare(long uncompressedSize) throws IOException;
	}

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

	private static <T> T withCachedZipEntry(Path rootDirectory, String uri, EntryReader<T> reader) throws IOException {
		Parsed parsed = parse(uri);
		if (parsed == null) {
			throw new IOException("Invalid local archive URI: " + uri);
		}
		Path zipPath = resolveZipPath(rootDirectory, parsed.relativeZipPath());
		BasicFileAttributes attrs = Files.readAttributes(zipPath, BasicFileAttributes.class);
		long lastModified = attrs.lastModifiedTime().toMillis();
		long fileSize = attrs.size();

		CachedZip cached = acquireCachedZip(zipPath, lastModified, fileSize);
		try {
			ZipEntry entry = cached.zipFile.getEntry(parsed.entryName());
			if (entry == null) {
				throw new IOException("Archive entry not found: " + parsed.entryName() + " in " + zipPath);
			}
			try (InputStream is = cached.zipFile.getInputStream(entry)) {
				return reader.read(entry, is);
			}
		} finally {
			cached.lock.readLock().unlock();
		}
	}

	/**
	 * Returns a {@link CachedZip} with its {@code readLock} ALREADY ACQUIRED so the caller
	 * can safely read entries while preventing concurrent eviction from closing the underlying handle.
	 */
	private static CachedZip acquireCachedZip(Path zipPath, long lastModified, long fileSize) throws IOException {
		while (true) {
			CachedZip existing;
			CachedZip evicted = null;
			synchronized (ZIP_CACHE) {
				existing = ZIP_CACHE.get(zipPath);
				if (existing != null
						&& existing.lastModifiedMillis == lastModified
						&& existing.fileSize == fileSize
						&& !existing.closed) {
					// Acquire read lock inside synchronized block? No, tryLock avoids blocking cache lock.
					if (existing.lock.readLock().tryLock()) {
						if (!existing.closed) {
							return existing;
						}
						existing.lock.readLock().unlock();
					}
				} else if (existing != null) {
					ZIP_CACHE.remove(zipPath);
					evicted = existing;
				}
			}
			if (evicted != null) {
				evicted.closeSafely();
			}

			// Open outside synchronized block so other archives aren't blocked during central-directory parsing.
			ZipFile opened = new ZipFile(zipPath.toFile());
			CachedZip fresh = new CachedZip(opened, lastModified, fileSize);
			CachedZip toCloseAfter = null;
			synchronized (ZIP_CACHE) {
				CachedZip race = ZIP_CACHE.get(zipPath);
				if (race != null
						&& race.lastModifiedMillis == lastModified
						&& race.fileSize == fileSize
						&& !race.closed
						&& race.lock.readLock().tryLock()) {
					if (!race.closed) {
						// Another thread opened the same archive first; discard ours.
						toCloseAfter = fresh;
						existing = race;
					} else {
						race.lock.readLock().unlock();
						existing = null;
					}
				} else {
					if (race != null) {
						toCloseAfter = race;
					}
					fresh.lock.readLock().lock();
					ZIP_CACHE.put(zipPath, fresh);
					while (ZIP_CACHE.size() > MAX_CACHED_ZIPS) {
						Iterator<Map.Entry<Path, CachedZip>> it = ZIP_CACHE.entrySet().iterator();
						Map.Entry<Path, CachedZip> eldest = it.next();
						if (eldest.getValue() == fresh) {
							break;
						}
						it.remove();
						// Close eldest outside lock if possible; if we already have one to close, close eldest now safely?
						// Never close while holding ZIP_CACHE lock to prevent lock-order inversion.
						CachedZip eldestZip = eldest.getValue();
						if (toCloseAfter == null) {
							toCloseAfter = eldestZip;
						} else {
							final CachedZip extra = eldestZip;
							Thread.startVirtualThread(extra::closeSafely);
						}
					}
					existing = fresh;
				}
			}
			if (toCloseAfter != null) {
				toCloseAfter.closeSafely();
			}
			if (existing != null) {
				return existing;
			}
		}
	}

	public static void clearZipCache() {
		java.util.List<CachedZip> toClose;
		synchronized (ZIP_CACHE) {
			toClose = new java.util.ArrayList<>(ZIP_CACHE.values());
			ZIP_CACHE.clear();
		}
		for (CachedZip cached : toClose) {
			cached.closeSafely();
		}
	}

	public static byte[] readEntryBytes(Path rootDirectory, String uri) throws IOException {
		return withCachedZipEntry(rootDirectory, uri, (entry, is) -> is.readAllBytes());
	}

	public static long streamEntry(Path rootDirectory, String uri, StreamCallback callback) throws IOException {
		return withCachedZipEntry(rootDirectory, uri, (entry, is) -> {
			try (OutputStream out = callback.prepare(entry.getSize())) {
				return is.transferTo(out);
			}
		});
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
