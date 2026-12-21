package com.frc.codex.fulltext.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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

import com.frc.codex.database.DatabaseManager;
import com.frc.codex.fulltext.FullTextSearchService;
import com.frc.codex.indexer.LambdaManager;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingPayload;
import com.frc.codex.model.FilingResultRequest;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.properties.FilingIndexProperties;

import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

@ExtendWith(MockitoExtension.class)
class FullTextIndexerImplTest {

	@Mock
	private DatabaseManager databaseManager;
	@Mock
	private FullTextSearchService fullTextSearchService;
	@Mock
	private LambdaManager lambdaManager;
	@Mock
	private FilingIndexProperties properties;

	private FullTextIndexerImpl fullTextIndexer;

	@BeforeEach
	void setUp() {
		fullTextIndexer = new FullTextIndexerImpl(
				databaseManager,
				fullTextSearchService,
				lambdaManager,
				properties,
				0L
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
	void backfillSkipsWhenDisabled() throws Exception {
		when(fullTextSearchService.isEnabled()).thenReturn(false);

		fullTextIndexer.backfillFullTextViaLambda();

		verifyNoInteractions(databaseManager, lambdaManager);
	}

	@Test
	void backfillIndexesPendingFilingsAndRespectsFcaDisabled() throws Exception {
		when(fullTextSearchService.isEnabled()).thenReturn(true);
		when(fullTextSearchService.isHealthy()).thenReturn(true);
		when(properties.lambdaPreprocessingConcurrency()).thenReturn(2);
		when(databaseManager.isFcaFilingsEnabled()).thenReturn(false);

		Filing ch1 = filing("00000000-0000-0000-0000-000000000101", RegistryCode.COMPANIES_HOUSE);
		Set<UUID> indexed = ConcurrentHashMap.newKeySet();

		when(databaseManager.getFilingsNeedingFullText(eq(RegistryCode.COMPANIES_HOUSE), anyInt()))
				.thenAnswer(inv -> List.of(ch1).stream()
						.filter(f -> !indexed.contains(f.getFilingId()))
						.toList());
		when(databaseManager.getFiling(ch1.getFilingId())).thenReturn(ch1);

		InvokeResponse resp = InvokeResponse.builder().statusCode(200).payload(SdkBytes.fromUtf8String("ok")).build();
		when(lambdaManager.invokeAsync(any(FilingPayload.class)))
				.thenReturn(CompletableFuture.completedFuture(resp));
		when(lambdaManager.parseResult(resp)).thenReturn(
				FilingResultRequest.builder()
						.filingId(ch1.getFilingId())
						.fullTextOnly(true)
						.fullText("Annual report going concern disclosure")
						.success(true)
						.build()
		);
		doAnswer(inv -> {
			indexed.add(inv.getArgument(0));
			return null;
		}).when(databaseManager).markFullTextIndexed(ch1.getFilingId());

		fullTextIndexer.backfillFullTextViaLambda();

		verify(fullTextSearchService, times(1)).indexFiling(ch1, "Annual report going concern disclosure");
		verify(databaseManager, times(1)).markFullTextIndexed(ch1.getFilingId());
		verify(databaseManager, never()).getFilingsNeedingFullText(eq(RegistryCode.FCA), anyInt());
	}

	@Test
	void backfillEntersCooldownImmediatelyOn403Forbidden() throws Exception {
		when(fullTextSearchService.isEnabled()).thenReturn(true);
		when(fullTextSearchService.isHealthy()).thenReturn(true);
		when(properties.lambdaPreprocessingConcurrency()).thenReturn(1);
		when(databaseManager.isFcaFilingsEnabled()).thenReturn(false);

		Filing ch1 = filing("00000000-0000-0000-0000-000000000201", RegistryCode.COMPANIES_HOUSE);
		Filing ch2 = filing("00000000-0000-0000-0000-000000000202", RegistryCode.COMPANIES_HOUSE);

		when(databaseManager.getFilingsNeedingFullText(eq(RegistryCode.COMPANIES_HOUSE), anyInt()))
				.thenReturn(List.of(ch1, ch2));

		InvokeResponse resp = InvokeResponse.builder().statusCode(200).payload(SdkBytes.fromUtf8String("err")).build();
		when(lambdaManager.invokeAsync(any(FilingPayload.class)))
				.thenReturn(CompletableFuture.completedFuture(resp));
		when(lambdaManager.parseResult(resp)).thenReturn(
				FilingResultRequest.builder()
						.filingId(ch1.getFilingId())
						.fullTextOnly(true)
						.success(false)
						.error("403 Client Error: Forbidden for url: https://find-and-update.company-information.service.gov.uk/...")
						.build()
		);

		fullTextIndexer.backfillFullTextViaLambda();

		// Stops immediately after first 403 instead of hammering CH with ch2.
		verify(lambdaManager, times(1)).invokeAsync(any(FilingPayload.class));
		verify(fullTextSearchService, never()).indexFiling(any(), any());
	}
}
