package com.frc.codex.indexer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.frc.codex.clients.companieshouse.CompaniesHouseClient;
import com.frc.codex.clients.companieshouse.CompaniesHouseCompaniesIndexer;
import com.frc.codex.clients.companieshouse.CompaniesHouseHistoryClient;
import com.frc.codex.clients.companieshouse.CompaniesHouseStreamIndexer;
import com.frc.codex.clients.companieshouse.CompaniesHouseStreamListener;
import com.frc.codex.clients.fca.FcaClient;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.indexer.LambdaManager;
import com.frc.codex.indexer.MetricManager;
import com.frc.codex.indexer.QueueManager;
import com.frc.codex.indexer.UploadIndexer;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingPayload;
import com.frc.codex.model.FilingResultRequest;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.properties.FilingIndexProperties;

import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

@ExtendWith(MockitoExtension.class)
class IndexerImplTest {

	@Mock
	private CompaniesHouseClient companiesHouseClient;
	@Mock
	private CompaniesHouseCompaniesIndexer companiesHouseCompaniesIndexer;
	@Mock
	private CompaniesHouseHistoryClient companiesHouseHistoryClient;
	@Mock
	private CompaniesHouseStreamIndexer companiesHouseStreamIndexer;
	@Mock
	private CompaniesHouseStreamListener companiesHouseStreamListener;
	@Mock
	private DatabaseManager databaseManager;
	@Mock
	private FcaClient fcaClient;
	@Mock
	private FilingIndexProperties properties;
	@Mock
	private LambdaManager lambdaManager;
	@Mock
	private MetricManager metricManager;
	@Mock
	private QueueManager queueManager;
	@Mock
	private UploadIndexer uploadIndexer;

	private IndexerImpl indexer;

	@BeforeEach
	void setUp() {
		indexer = new IndexerImpl(
				companiesHouseClient,
				companiesHouseCompaniesIndexer,
				companiesHouseHistoryClient,
				companiesHouseStreamIndexer,
				companiesHouseStreamListener,
				databaseManager,
				fcaClient,
				properties,
				lambdaManager,
				metricManager,
				queueManager,
				uploadIndexer
		);
	}

	private Filing filing(String uuid, RegistryCode registry) {
		return Filing.builder()
				.filingId(uuid)
				.registryCode(registry.getCode())
				.downloadUrl("https://example.com/" + uuid)
				.format("xhtml")
				.build();
	}

	@Test
	void preprocessFcaViaLambda_doesNotSubmitDuplicatesAndTerminatesOnFailure() throws Exception {
		when(properties.lambdaPreprocessingConcurrency()).thenReturn(3);

		Filing ch1 = filing("00000000-0000-0000-0000-000000000001", RegistryCode.COMPANIES_HOUSE);
		Filing ch2 = filing("00000000-0000-0000-0000-000000000002", RegistryCode.COMPANIES_HOUSE);
		Filing fca1 = filing("00000000-0000-0000-0000-000000000003", RegistryCode.FCA);

		Set<UUID> indexed = ConcurrentHashMap.newKeySet();
		List<UUID> submittedOrder = new ArrayList<>();

		when(databaseManager.getFilingsNeedingMetadata(eq(RegistryCode.COMPANIES_HOUSE), anyInt()))
				.thenAnswer(inv -> List.of(ch1, ch2).stream()
						.filter(f -> !indexed.contains(f.getFilingId()))
						.toList());
		when(databaseManager.getFilingsNeedingMetadata(eq(RegistryCode.FCA), anyInt()))
				.thenAnswer(inv -> List.of(fca1).stream()
						.filter(f -> !indexed.contains(f.getFilingId()))
						.toList());

		InvokeResponse okCh1 = InvokeResponse.builder().statusCode(200).payload(SdkBytes.fromUtf8String("ch1")).build();
		InvokeResponse okFca1 = InvokeResponse.builder().statusCode(200).payload(SdkBytes.fromUtf8String("fca1")).build();

		when(lambdaManager.invokeAsync(any(FilingPayload.class))).thenAnswer(inv -> {
			FilingPayload payload = inv.getArgument(0);
			submittedOrder.add(payload.filingId());
			if (payload.filingId().equals(ch2.getFilingId())) {
				return CompletableFuture.failedFuture(new RuntimeException("lambda boom"));
			}
			if (payload.filingId().equals(ch1.getFilingId())) {
				return CompletableFuture.completedFuture(okCh1);
			}
			return CompletableFuture.completedFuture(okFca1);
		});

		when(lambdaManager.parseResult(okCh1)).thenReturn(
				FilingResultRequest.builder().filingId(ch1.getFilingId()).metadataOnly(true).success(true).build()
		);
		when(lambdaManager.parseResult(okFca1)).thenReturn(
				FilingResultRequest.builder().filingId(fca1.getFilingId()).metadataOnly(true).success(true).build()
		);

		doAnswer(inv -> {
			FilingResultRequest req = inv.getArgument(0);
			indexed.add(req.getFilingId());
			return null;
		}).when(databaseManager).applyFilingResult(any(FilingResultRequest.class));

		indexer.preprocessFcaViaLambda();

		// Each filing submitted exactly once; CH prioritized ahead of FCA; failure on ch2 does not infinite-loop.
		assertEquals(List.of(ch1.getFilingId(), ch2.getFilingId(), fca1.getFilingId()), submittedOrder);
		verify(lambdaManager, times(3)).invokeAsync(any(FilingPayload.class));
		verify(databaseManager, times(2)).applyFilingResult(any(FilingResultRequest.class));
	}

	@Test
	void preprocessFcaViaLambda_doesNotApplyUnsuccessfulMetadataResult() throws Exception {
		when(properties.lambdaPreprocessingConcurrency()).thenReturn(1);
		Filing ch1 = filing("00000000-0000-0000-0000-000000000010", RegistryCode.COMPANIES_HOUSE);

		when(databaseManager.getFilingsNeedingMetadata(eq(RegistryCode.COMPANIES_HOUSE), anyInt()))
				.thenReturn(List.of(ch1));
		when(databaseManager.getFilingsNeedingMetadata(eq(RegistryCode.FCA), anyInt()))
				.thenReturn(List.of());

		InvokeResponse failedResp = InvokeResponse.builder().statusCode(200).build();
		when(lambdaManager.invokeAsync(any(FilingPayload.class)))
				.thenReturn(CompletableFuture.completedFuture(failedResp));
		when(lambdaManager.parseResult(failedResp)).thenReturn(
				FilingResultRequest.builder()
						.filingId(ch1.getFilingId())
						.metadataOnly(true)
						.success(false)
						.error("429 Too Many Requests")
						.build()
		);

		indexer.preprocessFcaViaLambda();

		verify(lambdaManager, times(1)).invokeAsync(any(FilingPayload.class));
		verify(databaseManager, never()).applyFilingResult(any());
	}
}
