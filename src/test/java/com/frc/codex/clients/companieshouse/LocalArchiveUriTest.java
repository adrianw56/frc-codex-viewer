package com.frc.codex.clients.companieshouse;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalArchiveUriTest {

	@TempDir
	Path tempDir;

	@AfterEach
	void clearCache() {
		LocalArchiveUri.clearZipCache();
	}

	@Test
	void buildsParsesAndReadsEntryFromLocalZip() throws Exception {
		Path subDir = Files.createDirectories(tempDir.resolve("archive"));
		Path zipPath = subDir.resolve("Accounts_Monthly_Data-December2025.zip");
		byte[] expected = "<html>hello</html>".getBytes(StandardCharsets.UTF_8);
		try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
			zos.putNextEntry(new ZipEntry("Prod224_2512_00001452_20250331.html"));
			zos.write(expected);
			zos.closeEntry();
		}

		String uri = LocalArchiveUri.build(tempDir, zipPath, "Prod224_2512_00001452_20250331.html");
		assertTrue(LocalArchiveUri.isLocalArchiveUri(uri));
		assertEquals("local-archive://archive/Accounts_Monthly_Data-December2025.zip#Prod224_2512_00001452_20250331.html", uri);

		byte[] read = LocalArchiveUri.readEntryBytes(tempDir, uri);
		assertArrayEquals(expected, read);

		// Verify streaming and repeated cached reads
		ByteArrayOutputStream streamed = new ByteArrayOutputStream();
		long written = LocalArchiveUri.streamEntry(tempDir, uri, size -> streamed);
		assertEquals(expected.length, written);
		assertArrayEquals(expected, streamed.toByteArray());
	}

	@Test
	void rejectsPathTraversal() {
		assertThrows(IOException.class, () ->
				LocalArchiveUri.resolveZipPath(tempDir, "../../etc/passwd")
		);
	}

	@Test
	void derivesEndOfMonthFilingDateFromMonthlyFilename() {
		LocalDateTime fallback = LocalDateTime.of(2026, 1, 1, 0, 0);
		assertEquals(
				LocalDateTime.of(2025, 12, 31, 0, 0),
				LocalArchiveUri.deriveArchiveFilingDate("Accounts_Monthly_Data-December2025.zip", fallback)
		);
		assertEquals(
				LocalDateTime.of(2024, 2, 29, 0, 0),
				LocalArchiveUri.deriveArchiveFilingDate("Accounts_Monthly_Data-February2024.zip", fallback)
		);
		assertEquals(
				fallback,
				LocalArchiveUri.deriveArchiveFilingDate("Unexpected_Name.zip", fallback)
		);
	}
}
