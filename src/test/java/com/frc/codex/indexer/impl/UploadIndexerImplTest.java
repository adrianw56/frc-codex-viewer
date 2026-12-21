package com.frc.codex.indexer.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.frc.codex.database.DatabaseManager;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.NewFilingRequest;
import com.frc.codex.properties.FilingIndexProperties;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsResponse;
import software.amazon.awssdk.services.s3.model.S3Object;

@ExtendWith(MockitoExtension.class)
class UploadIndexerImplTest {

	@Mock
	private DatabaseManager databaseManager;
	@Mock
	private FilingIndexProperties properties;
	@Mock
	private S3Client s3Client;

	private UploadIndexerImpl uploadIndexer;

	@BeforeEach
	void setUp() {
		uploadIndexer = new UploadIndexerImpl(databaseManager, properties, s3Client);
	}

	@Test
	void run_skipsFcaRowsWhenFcaFilingsDisabled() throws Exception {
		String csv = "FCA,https://data.fca.org.uk/1.zip,FCA CORP,5493001KJTIIGC8Y1R12,fcaseq1,https://data.fca.org.uk/info/1,2025-05-01,2024-12-31\n";
		when(properties.s3IndexerUploadsBucketName()).thenReturn("uploads-bucket");
		when(s3Client.listObjects(any(ListObjectsRequest.class))).thenReturn(
				ListObjectsResponse.builder()
						.contents(List.of(S3Object.builder().key("batch.csv").build()))
						.build(),
				ListObjectsResponse.builder().contents(List.of()).build()
		);
		when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(
				new ResponseInputStream<>(
						GetObjectResponse.builder().build(),
						new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8))
				)
		);
		when(databaseManager.isFcaFilingsEnabled()).thenReturn(false);

		uploadIndexer.run(() -> true);

		verify(databaseManager, never()).filingExists(any(), any());
		verify(databaseManager, never()).createFiling(any(NewFilingRequest.class));
		verify(s3Client, times(1)).deleteObject(any(DeleteObjectRequest.class));
	}

	@Test
	void run_skipsRowsBeforeImportCutoffDate() throws Exception {
		String csv = ""
				+ "https://example.com/old-fd.html,OLD FD LTD,01234567,tx1,https://example.com/old-fd.html,2023-12-31,2023-09-30\n"
				+ "https://example.com/old-dd.html,OLD DD LTD,01234568,tx2,https://example.com/old-dd.html,2024-05-01,2023-12-31\n"
				+ "https://example.com/valid.html,VALID LTD,01234569,tx3,https://example.com/valid.html,2024-06-01,2024-03-31\n";
		when(properties.s3IndexerUploadsBucketName()).thenReturn("uploads-bucket");
		when(s3Client.listObjects(any(ListObjectsRequest.class))).thenReturn(
				ListObjectsResponse.builder()
						.contents(List.of(S3Object.builder().key("batch.csv").build()))
						.build(),
				ListObjectsResponse.builder().contents(List.of()).build()
		);
		when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(
				new ResponseInputStream<>(
						GetObjectResponse.builder().build(),
						new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8))
				)
		);
		when(databaseManager.getImportCutoffSettings())
				.thenReturn(new ImportCutoffSettings(LocalDate.of(2024, 1, 1), true));
		when(databaseManager.filingExists("CH", "tx3")).thenReturn(false);
		when(databaseManager.createFiling(any(NewFilingRequest.class))).thenReturn(UUID.randomUUID());

		uploadIndexer.run(() -> true);

		verify(databaseManager, never()).filingExists("CH", "tx1");
		verify(databaseManager, never()).filingExists("CH", "tx2");
		verify(databaseManager, times(1)).filingExists("CH", "tx3");
		verify(databaseManager, times(1)).createFiling(any(NewFilingRequest.class));
		verify(s3Client, times(1)).deleteObject(any(DeleteObjectRequest.class));
	}
}
