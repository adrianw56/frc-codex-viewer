package com.frc.codex.clients.companieshouse;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.frc.codex.model.ArchiveType;

public final class LocalArchiveScanner {
	private static final Logger LOG = LoggerFactory.getLogger(LocalArchiveScanner.class);
	private static final int MAX_SCAN_DEPTH = 3;
	private static final Pattern MONTHLY_ARCHIVE_FILENAME_PATTERN =
			Pattern.compile("Accounts_Monthly_Data-.*\\.zip");

	public record LocalArchiveFile(Path path, String filename, ArchiveType archiveType) { }

	private LocalArchiveScanner() { }

	public static boolean isValidPathSyntax(String directoryPath) {
		if (directoryPath == null || directoryPath.isBlank()) {
			return false;
		}
		try {
			Path.of(directoryPath.trim());
			return true;
		} catch (InvalidPathException e) {
			return false;
		}
	}

	public static boolean isReadableDirectory(String directoryPath) {
		if (!isValidPathSyntax(directoryPath)) {
			return false;
		}
		Path path = Path.of(directoryPath.trim());
		return Files.isDirectory(path) && Files.isReadable(path);
	}

	public static List<LocalArchiveFile> findArchiveFiles(String directoryPath) {
		if (!isReadableDirectory(directoryPath)) {
			LOG.warn("Local archive directory does not exist or is not readable: {}", directoryPath);
			return List.of();
		}
		Path rootDirectory = Path.of(directoryPath.trim()).toAbsolutePath().normalize();
		List<LocalArchiveFile> discovered = new ArrayList<>();
		try {
			Files.walkFileTree(
					rootDirectory,
					EnumSet.noneOf(FileVisitOption.class),
					MAX_SCAN_DEPTH,
					new SimpleFileVisitor<>() {
						@Override
						public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
							if (!attrs.isRegularFile() || !Files.isReadable(file)) {
								return FileVisitResult.CONTINUE;
							}
							Path fileNamePath = file.getFileName();
							if (fileNamePath == null) {
								return FileVisitResult.CONTINUE;
							}
							String filename = fileNamePath.toString();
							if (!MONTHLY_ARCHIVE_FILENAME_PATTERN.matcher(filename).matches()) {
								return FileVisitResult.CONTINUE;
							}
							ArchiveType archiveType = classifyArchiveType(rootDirectory, file);
							discovered.add(new LocalArchiveFile(
									file.toAbsolutePath().normalize(),
									filename,
									archiveType
							));
							return FileVisitResult.CONTINUE;
						}

						@Override
						public FileVisitResult visitFileFailed(Path file, IOException exc) {
							LOG.warn("Skipping unreadable path while scanning local archives: {}", file, exc);
							return FileVisitResult.CONTINUE;
						}
					}
			);
		} catch (IOException e) {
			LOG.error("Failed to scan local archive directory: {}", rootDirectory, e);
			return List.of();
		}

		discovered.sort(Comparator
				.comparingInt((LocalArchiveFile f) -> f.archiveType() == ArchiveType.MONTHLY ? 0 : 1)
				.thenComparing(LocalArchiveFile::filename)
				.thenComparing(f -> f.path().toString()));

		Map<String, LocalArchiveFile> uniqueByFilename = new LinkedHashMap<>();
		for (LocalArchiveFile file : discovered) {
			uniqueByFilename.putIfAbsent(file.filename(), file);
		}
		return List.copyOf(uniqueByFilename.values());
	}

	private static ArchiveType classifyArchiveType(Path rootDirectory, Path file) {
		Path relative = rootDirectory.relativize(file);
		for (int i = 0; i < relative.getNameCount() - 1; i++) {
			if ("archive".equalsIgnoreCase(relative.getName(i).toString())) {
				return ArchiveType.ARCHIVE;
			}
		}
		return ArchiveType.MONTHLY;
	}
}
