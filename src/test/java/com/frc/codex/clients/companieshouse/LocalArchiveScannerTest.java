package com.frc.codex.clients.companieshouse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.frc.codex.model.ArchiveType;

class LocalArchiveScannerTest {

	@TempDir
	Path tempDir;

	@Test
	void findArchiveFiles_discoversMonthlyAndArchiveAndIgnoresDailyAndNonMatching() throws Exception {
		Path monthlyZip = Files.writeString(tempDir.resolve("Accounts_Monthly_Data-February2025.zip"), "zip");
		Path monthlySubDir = Files.createDirectories(tempDir.resolve("monthly"));
		Path monthlySubZip = Files.writeString(monthlySubDir.resolve("Accounts_Monthly_Data-January2025.zip"), "zip");
		Path archiveDir = Files.createDirectories(tempDir.resolve("archive"));
		Path archiveZip = Files.writeString(archiveDir.resolve("Accounts_Monthly_Data-January2020.zip"), "zip");

		// Files that must be ignored
		Files.writeString(tempDir.resolve("Accounts_Bulk_Data-2025-02-01.zip"), "daily");
		Files.writeString(tempDir.resolve("Accounts_Monthly_Data-March2025.zip.part"), "partial");
		Files.writeString(tempDir.resolve("notes.txt"), "text");

		List<LocalArchiveScanner.LocalArchiveFile> found = LocalArchiveScanner.findArchiveFiles(tempDir.toString());

		assertEquals(3, found.size());
		assertEquals("Accounts_Monthly_Data-February2025.zip", found.get(0).filename());
		assertEquals(ArchiveType.MONTHLY, found.get(0).archiveType());
		assertEquals(monthlyZip.toAbsolutePath().normalize(), found.get(0).path());

		assertEquals("Accounts_Monthly_Data-January2025.zip", found.get(1).filename());
		assertEquals(ArchiveType.MONTHLY, found.get(1).archiveType());
		assertEquals(monthlySubZip.toAbsolutePath().normalize(), found.get(1).path());

		assertEquals("Accounts_Monthly_Data-January2020.zip", found.get(2).filename());
		assertEquals(ArchiveType.ARCHIVE, found.get(2).archiveType());
		assertEquals(archiveZip.toAbsolutePath().normalize(), found.get(2).path());
	}

	@Test
	void findArchiveFiles_deduplicatesDuplicateFilenamesPreferringMonthly() throws Exception {
		Path rootZip = Files.writeString(tempDir.resolve("Accounts_Monthly_Data-January2024.zip"), "root");
		Path archiveDir = Files.createDirectories(tempDir.resolve("archive"));
		Files.writeString(archiveDir.resolve("Accounts_Monthly_Data-January2024.zip"), "archive");

		List<LocalArchiveScanner.LocalArchiveFile> found = LocalArchiveScanner.findArchiveFiles(tempDir.toString());

		assertEquals(1, found.size());
		assertEquals(ArchiveType.MONTHLY, found.get(0).archiveType());
		assertEquals(rootZip.toAbsolutePath().normalize(), found.get(0).path());
	}

	@Test
	void directoryValidationHandlesMissingFilesAndInvalidSyntax() throws Exception {
		Path regularFile = Files.writeString(tempDir.resolve("file.txt"), "hello");

		assertTrue(LocalArchiveScanner.isReadableDirectory(tempDir.toString()));
		assertFalse(LocalArchiveScanner.isReadableDirectory(regularFile.toString()));
		assertFalse(LocalArchiveScanner.isReadableDirectory(tempDir.resolve("does-not-exist").toString()));
		assertFalse(LocalArchiveScanner.isReadableDirectory(""));
		assertFalse(LocalArchiveScanner.isReadableDirectory("bad\0path"));
		assertFalse(LocalArchiveScanner.isValidPathSyntax("bad\0path"));
		assertTrue(LocalArchiveScanner.findArchiveFiles(tempDir.resolve("does-not-exist").toString()).isEmpty());
	}
}
