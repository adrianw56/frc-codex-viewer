package com.frc.codex.indexer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.frc.codex.model.FilingPayload;
import com.frc.codex.properties.FilingIndexProperties;

import software.amazon.awssdk.services.lambda.LambdaAsyncClient;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

@ExtendWith(MockitoExtension.class)
public class LambdaManagerImplTest {

	@Mock
	private FilingIndexProperties properties;

	@Mock
	private LambdaAsyncClient client;

	private LambdaManagerImpl lambdaManager;

	private FilingPayload samplePayload() {
		return new FilingPayload(
				UUID.fromString("00000000-0000-0000-0000-000000000001"),
				"https://example.com/filing.zip",
				"zip",
				"FCA"
		);
	}

	@BeforeEach
	public void setUp() {
		when(properties.awsLambdaFunctionName()).thenReturn("function");
		lambdaManager = new LambdaManagerImpl(properties, client);
	}

	@Test
	public void invokeAsync_serializesLocalInvocations() throws Exception {
		when(properties.isAws()).thenReturn(false);
		CompletableFuture<InvokeResponse> firstUpstream = new CompletableFuture<>();
		CompletableFuture<InvokeResponse> secondUpstream = new CompletableFuture<>();
		when(client.invoke(any(InvokeRequest.class))).thenReturn(firstUpstream, secondUpstream);

		CompletableFuture<InvokeResponse> first = lambdaManager.invokeAsync(samplePayload());
		CompletableFuture<InvokeResponse> second = lambdaManager.invokeAsync(samplePayload());

		// Only the first request should have been dispatched while it is still in flight.
		verify(client, times(1)).invoke(any(InvokeRequest.class));
		assertFalse(first.isDone());
		assertFalse(second.isDone());

		InvokeResponse r1 = InvokeResponse.builder().statusCode(200).build();
		firstUpstream.complete(r1);
		assertSame(r1, first.get());

		// After the first completes, the second should be dispatched.
		verify(client, times(2)).invoke(any(InvokeRequest.class));
		InvokeResponse r2 = InvokeResponse.builder().statusCode(200).build();
		secondUpstream.complete(r2);
		assertSame(r2, second.get());
	}

	@Test
	public void invokeAsync_continuesLocalQueueAfterFailure() throws Exception {
		when(properties.isAws()).thenReturn(false);
		CompletableFuture<InvokeResponse> firstUpstream = new CompletableFuture<>();
		CompletableFuture<InvokeResponse> secondUpstream = new CompletableFuture<>();
		when(client.invoke(any(InvokeRequest.class))).thenReturn(firstUpstream, secondUpstream);

		CompletableFuture<InvokeResponse> first = lambdaManager.invokeAsync(samplePayload());
		CompletableFuture<InvokeResponse> second = lambdaManager.invokeAsync(samplePayload());

		firstUpstream.completeExceptionally(new RuntimeException("boom"));
		ExecutionException ex = assertThrows(ExecutionException.class, first::get);
		assertEquals("boom", ex.getCause().getMessage());

		verify(client, times(2)).invoke(any(InvokeRequest.class));
		InvokeResponse r2 = InvokeResponse.builder().statusCode(200).build();
		secondUpstream.complete(r2);
		assertSame(r2, second.get());
	}

	@Test
	public void invokeAsync_allowsConcurrentInvocationsInAws() {
		when(properties.isAws()).thenReturn(true);
		CompletableFuture<InvokeResponse> firstUpstream = new CompletableFuture<>();
		CompletableFuture<InvokeResponse> secondUpstream = new CompletableFuture<>();
		when(client.invoke(any(InvokeRequest.class))).thenReturn(firstUpstream, secondUpstream);

		CompletableFuture<InvokeResponse> first = lambdaManager.invokeAsync(samplePayload());
		CompletableFuture<InvokeResponse> second = lambdaManager.invokeAsync(samplePayload());

		verify(client, times(2)).invoke(any(InvokeRequest.class));
		assertTrue(!first.isDone() && !second.isDone());
	}
}
