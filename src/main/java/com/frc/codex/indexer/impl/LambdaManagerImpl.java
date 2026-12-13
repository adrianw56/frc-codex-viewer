package com.frc.codex.indexer.impl;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.frc.codex.properties.FilingIndexProperties;
import com.frc.codex.indexer.LambdaManager;
import com.frc.codex.model.FilingPayload;
import com.frc.codex.model.FilingResultRequest;

import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.services.lambda.LambdaAsyncClient;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

@Component
public class LambdaManagerImpl implements LambdaManager {
	private static final Logger LOG = LoggerFactory.getLogger(LambdaManagerImpl.class);
	private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
	private final LambdaAsyncClient client;
	private final FilingIndexProperties properties;
	private CompletableFuture<?> localInvokeTail = CompletableFuture.completedFuture(null);

	@Autowired
	public LambdaManagerImpl(FilingIndexProperties properties) {
		this(properties, LambdaAsyncClient.builder()
				.httpClientBuilder(NettyNioAsyncHttpClient.builder()
						.maxConcurrency(100)
						.readTimeout(Duration.ofSeconds(properties.awsLambdaTimeoutSeconds()))
						.writeTimeout(Duration.ofSeconds(properties.awsLambdaTimeoutSeconds()))
						.connectionTimeout(Duration.ofSeconds(properties.awsLambdaTimeoutSeconds()))
				)
				.overrideConfiguration(ClientOverrideConfiguration.builder()
						.apiCallAttemptTimeout(Duration.ofSeconds(properties.awsLambdaTimeoutSeconds()))
						.apiCallTimeout(Duration.ofSeconds(properties.awsLambdaTimeoutSeconds()))
						.build())
				.build());
	}

	LambdaManagerImpl(FilingIndexProperties properties, LambdaAsyncClient client) {
		this.properties = properties;
		this.client = client;
	}

	private SdkBytes serializePayload(FilingPayload payload) {
		return SdkBytes.fromString(payload.toString(), StandardCharsets.UTF_8);
	}

	public CompletableFuture<InvokeResponse> invokeAsync(FilingPayload payload) {
		InvokeRequest request = InvokeRequest.builder()
				.functionName(properties.awsLambdaFunctionName())
				.payload(serializePayload(payload))
				.build();
		if (properties.isAws()) {
			return client.invoke(request);
		}
		// Local Lambda container can't currently handle concurrent requests (as it's meant to emulate
		// a single Lambda container which is never tasked with concurrent requests).
		// This may be improved upon in the future:
		// https://github.com/aws/aws-lambda-runtime-interface-emulator/issues/97
		synchronized (this) {
			CompletableFuture<InvokeResponse> next = localInvokeTail
					.handle((ignored, err) -> null)
					.thenCompose(ignored -> {
						LOG.info("Invoking local lambda function...");
						return client.invoke(request).whenComplete((res, err) ->
								LOG.info("Completed local lambda function invocation.")
						);
					});
			localInvokeTail = next;
			return next;
		}
	}

	public InvokeResponse invokeSync(FilingPayload payload) throws ExecutionException, InterruptedException {
		return invokeAsync(payload).get();
	}

	public FilingResultRequest parseResult(InvokeResponse invokeResponse) {
		JsonNode root;
		byte[] byteArray;
		byteArray = invokeResponse.payload().asByteArray();
		root = OBJECT_MAPPER.readTree(byteArray);
		try {
			return FilingResultRequest.builder()
					.json(root)
					.build();
		} catch (Exception e) {
			String str = new String(byteArray, StandardCharsets.UTF_8);
			LOG.error("Failed to parse result: {}", str, e);
			return null;
		}
	}
}
