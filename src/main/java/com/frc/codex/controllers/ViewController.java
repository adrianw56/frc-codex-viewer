package com.frc.codex.controllers;

import static java.util.Objects.requireNonNull;
import static org.springframework.http.HttpStatus.NOT_FOUND;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.zip.ZipOutputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.ResponseExtractor;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

import com.frc.codex.clients.companieshouse.FilingFormat;
import com.frc.codex.clients.companieshouse.LocalArchiveUri;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.fulltext.FullTextSearchService;
import com.frc.codex.indexer.LambdaManager;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingPayload;
import com.frc.codex.model.FilingResultRequest;
import com.frc.codex.model.FilingStatus;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.LocalArchiveSettings;
import com.frc.codex.model.OimFormat;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.oim.ReportPackageProvider;
import com.frc.codex.properties.FilingIndexProperties;
import com.frc.codex.tools.RateLimiter;

import jakarta.servlet.http.HttpServletResponse;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

@RestController
public class ViewController {
	private static final Logger LOG = LoggerFactory.getLogger(ViewController.class);

	private final DatabaseManager databaseManager;
	private final FullTextSearchService fullTextSearchService;
	private final LambdaManager lambdaManager;
	private final FilingIndexProperties properties;
	private final RestTemplate restTemplate;
	private final S3Client s3Client;
	private final ReportPackageProvider reportPackageProvider;
	private final ConcurrentHashMap<UUID, CompletableFuture<InvokeResponse>> invokeFutures;
	private final RateLimiter publicPageRateLimiter;

	public ViewController(
			FilingIndexProperties properties,
			DatabaseManager databaseManager,
			FullTextSearchService fullTextSearchService,
			LambdaManager lambdaManager,
			RestTemplate restTemplate,
			S3Client s3Client,
			ReportPackageProvider reportPackageProvider
	) {
		this.properties = requireNonNull(properties);
		this.databaseManager = requireNonNull(databaseManager);
		this.fullTextSearchService = fullTextSearchService;
		this.lambdaManager = requireNonNull(lambdaManager);
		this.restTemplate = requireNonNull(restTemplate);
		this.s3Client = requireNonNull(s3Client);
		this.reportPackageProvider = requireNonNull(reportPackageProvider);
		this.invokeFutures = new ConcurrentHashMap<>();
		this.publicPageRateLimiter = new RateLimiter(
				properties.companiesHouseRapidRateLimit(),
				properties.companiesHouseRapidRateWindow()
		);

	}

	public boolean isViewerUnavailable(Filing filing) {
		if (FilingStatus.DELETED.toString().equals(filing.getStatus())) {
			return true;
		}
		if (filing.getStatus().equals(FilingStatus.FAILED.toString())) {
			Timestamp resultTimestamp = filing.getResultTimestamp();
			if (resultTimestamp == null) {
				return false;
			}
			Instant resultInstant = resultTimestamp.toInstant();
			Instant now = Instant.now();
			Duration age = Duration.between(resultInstant, now);
			return age.toMinutes() < this.properties.allowRetryMinutes();
		}
		return false;
	}

	private ModelAndView loadingResult(Filing filing) {
		return new ModelAndView("redirect:/view/" + filing.getFilingId() + "/loading");
	}

	private ModelAndView onDemandViewer(Filing filing) {
		this.processFiling(filing);
		return loadingResult(filing);
	}

	private boolean isFcaFiling(Filing filing) {
		return filing != null && RegistryCode.FCA.getCode().equalsIgnoreCase(filing.getRegistryCode());
	}

	private boolean isHiddenByCutoff(Filing filing) {
		if (filing == null) {
			return false;
		}
		ImportCutoffSettings cutoffSettings = databaseManager.getImportCutoffSettings();
		return cutoffSettings != null && cutoffSettings.isExcluded(filing);
	}

	private Filing getAccessibleFiling(UUID filingUuid) {
		Filing filing = databaseManager.getFiling(filingUuid);
		if (filing == null) {
			throw new ResponseStatusException(NOT_FOUND, "Unable to find filing.");
		}
		if (isFcaFiling(filing) && !databaseManager.isFcaFilingsEnabled()) {
			throw new ResponseStatusException(NOT_FOUND, "Unable to find filing.");
		}
		if (isHiddenByCutoff(filing)) {
			throw new ResponseStatusException(NOT_FOUND, "Unable to find filing.");
		}
		return filing;
	}

	private void processFiling(Filing filing) {
		UUID filingId = filing.getFilingId();
		if (isFcaFiling(filing) && !databaseManager.isFcaFilingsEnabled()) {
			throw new ResponseStatusException(NOT_FOUND, "Unable to find filing.");
		}
		if (isHiddenByCutoff(filing)) {
			throw new ResponseStatusException(NOT_FOUND, "Unable to find filing.");
		}
		if (!FilingStatus.isProcessingAllowed(filing.getStatus())) {
			throw new ResponseStatusException(NOT_FOUND, "Filing has been deleted.");
		}
		try {
			LOG.info("Processing filing on demand: {}", filingId);
			CompletableFuture<InvokeResponse> invokeResponse = lambdaManager.invokeAsync(new FilingPayload(
					filingId,
					filing.getDownloadUrl(),
					filing.getFormat(),
					filing.getRegistryCode()
			));
			invokeFutures.put(filingId, invokeResponse);
		} catch (Exception e) {
			invokeFutures.remove(filingId);
			throw e;
		}
	}

	private ModelAndView viewerResult(UUID filingId, String stubViewerUrl) {
		return new ModelAndView("redirect:/view/" + filingId + "/" + stubViewerUrl);
	}

	@GetMapping("/view/{filingId}/loading")
	public ModelAndView loadingPage(
			@PathVariable("filingId") String filingId
	) {
		UUID filingUuid = UUID.fromString(filingId);
		getAccessibleFiling(filingUuid);
		ModelAndView model = new ModelAndView("view/loading");
		model.addObject("iframeSrc", "/view/" + filingId + "/public");
		return model;
	}

	@GetMapping("/download/{filingId}/ixbrl")
	@ResponseBody
	public void downloadIxbrl(
			HttpServletResponse response,
			@PathVariable("filingId") String filingId
	) throws IOException {
		UUID filingUuid = UUID.fromString(filingId);
		Filing filing = getAccessibleFiling(filingUuid);
		if (!filing.isLocalArchive()) {
			response.sendRedirect(filing.getDownloadUrl());
			return;
		}
		LocalArchiveSettings localSettings = databaseManager.getLocalArchiveSettings();
		if (localSettings == null || localSettings.directoryPath() == null || localSettings.directoryPath().isBlank()) {
			throw new ResponseStatusException(NOT_FOUND, "Local archive directory is not configured.");
		}
		LocalArchiveUri.Parsed parsed = LocalArchiveUri.parse(filing.getDownloadUrl());
		if (parsed == null) {
			throw new ResponseStatusException(NOT_FOUND, "Invalid local archive reference.");
		}
		String filename = parsed.entryBasename();
		String contentType = filename.toLowerCase().endsWith(".zip")
				? "application/zip"
				: MediaType.APPLICATION_XHTML_XML_VALUE;
		try {
			LocalArchiveUri.streamEntry(
					Path.of(localSettings.directoryPath().trim()),
					filing.getDownloadUrl(),
					uncompressedSize -> {
						response.setStatus(HttpStatus.OK.value());
						response.setContentType(contentType);
						response.setHeader(HttpHeaders.CACHE_CONTROL, "public, max-age=86400");
						response.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
						if (uncompressedSize >= 0) {
							response.setContentLengthLong(uncompressedSize);
						}
						return response.getOutputStream();
					}
			);
		} catch (IOException e) {
			LOG.warn("Unable to read local archive entry for filing {}: {}", filingId, e.getMessage());
			if (!response.isCommitted()) {
				throw new ResponseStatusException(NOT_FOUND, "Local archive filing not found.");
			}
		}
	}

	@GetMapping("/download/{filingId}/{format}")
	@ResponseBody
	public ModelAndView download(
			HttpServletResponse response,
			@PathVariable("filingId") String filingId,
			@PathVariable("format") String format) throws IOException, InterruptedException {
		OimFormat oimFormat = OimFormat.fromFormat(format);
		if (oimFormat == null) {
			response.setStatus(HttpStatus.BAD_REQUEST.value());
			return null;
		}
		LOG.info("[ANALYTICS] DOWNLOAD (filingId=\"{}\",format=\"{}\")", filingId, oimFormat.getFormat());
		UUID filingUuid = UUID.fromString(filingId);
		Filing filing = getAccessibleFiling(filingUuid);
		boolean internalError = false;
		if (filing.getStatus().equals(FilingStatus.PENDING.toString()) || filing.getStatus().equals(FilingStatus.QUEUED.toString())) {
			CompletableFuture<InvokeResponse> future = invokeFutures.get(filingUuid);
			if (future == null) {
				// No request in progress. We'll start one.
				this.processFiling(filing);
			}
			internalError = !waitForFiling(filingUuid);
			if (!internalError) {
				// Reload the filing object from the database now with processed filename details.
				filing = getAccessibleFiling(filingUuid);
			}
		}
		if (
				isViewerUnavailable(filing) ||
				filing.getFilename() == null ||
				filing.getOimDirectory() == null
		) {
			internalError = true;
		}
		if (internalError) {
			return unavailableResult("Download unavailable. The requested filing could not be converted to " + oimFormat.getFormat() + " OIM format.");
		}
		response.setContentType("application/zip");
		response.setStatus(HttpStatus.OK.value());
		String filename = String.format("%s.%s.zip", filing.getFilenameStem(), oimFormat.getFormat().toLowerCase());
		response.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
		try (ZipOutputStream zipOutputStream = new ZipOutputStream(response.getOutputStream())) {
			reportPackageProvider.writeReportPackage(filing, oimFormat, zipOutputStream);
			return null;
		}
	}

	private boolean filingSupportsPreview(Filing filing) {
		if (Objects.equals(filing.getRegistryCode(), RegistryCode.FCA.getCode())) {
			return true;
		}
		return !filing.getFormat().equals(FilingFormat.ZIP.getFormat());
	}

	@GetMapping("/view/{filingId}/public")
	public void publicPage(
			HttpServletResponse response,
			@PathVariable("filingId") String filingId
	) throws InterruptedException {

		UUID filingUuid = UUID.fromString(filingId);
		Filing filing = getAccessibleFiling(filingUuid);
		if (!filingSupportsPreview(filing)) {
			return;
		}
		if (filing.isLocalArchive()) {
			LocalArchiveSettings localSettings = databaseManager.getLocalArchiveSettings();
			if (localSettings == null || localSettings.directoryPath() == null || localSettings.directoryPath().isBlank()) {
				response.setStatus(HttpStatus.NOT_FOUND.value());
				return;
			}
			try {
				LocalArchiveUri.streamEntry(
						Path.of(localSettings.directoryPath().trim()),
						filing.getDownloadUrl(),
						uncompressedSize -> {
							response.setStatus(HttpStatus.OK.value());
							response.setContentType(MediaType.APPLICATION_XHTML_XML_VALUE);
							response.setHeader(HttpHeaders.CACHE_CONTROL, "public, max-age=3600");
							if (uncompressedSize >= 0) {
								response.setContentLengthLong(uncompressedSize);
							}
							return response.getOutputStream();
						}
				);
			} catch (IOException e) {
				LOG.warn("Unable to serve local archive preview for filing {}: {}", filingId, e.getMessage());
				if (!response.isCommitted()) {
					response.setStatus(HttpStatus.NOT_FOUND.value());
				}
			}
			return;
		}
		String filingUrl = filing.getExternalViewUrl();

		response.setStatus(HttpStatus.OK.value());
		ResponseExtractor<Void> responseExtractor = resp -> {
			try (
					InputStream inputStream = resp.getBody();
					OutputStream outputStream = response.getOutputStream()
			) {
				MediaType contentType = resp.getHeaders().getContentType();
				if (contentType == null) {
					contentType = MediaType.APPLICATION_XHTML_XML; // application/xhtml+xml
				}
				response.setContentType(contentType.toString());
				inputStream.transferTo(outputStream);
			} catch (IOException e) {
				LOG.warn("Unable to write response body.", e);
				response.setStatus(HttpStatus.NOT_FOUND.value());
			}
			return null;
		};

		// Wait for rate limiting
		publicPageRateLimiter.waitForRapidRateLimit();

		// Register timestamp for rate limiting
		publicPageRateLimiter.registerTimestamp();

		restTemplate.execute(
				filingUrl,
				HttpMethod.GET,
				null,
				responseExtractor
		);

		// Register another timestamp for rate limiting, so long-running requests
		// aren't ignored.
		publicPageRateLimiter.registerTimestamp();
	}

	/**
	 * This endpoint is an alternative entry point for the viewer, using the external filing ID.
	 */
	@RequestMapping("/view/{registryCode}/{externalFilingId}/viewer")
	public ModelAndView viewerPageByExternalFilingId(
			@PathVariable("registryCode") String registryCode,
			@PathVariable("externalFilingId") String externalFilingId
	) {
		if (RegistryCode.FCA.getCode().equalsIgnoreCase(registryCode) && !databaseManager.isFcaFilingsEnabled()) {
			throw new ResponseStatusException(NOT_FOUND, "Unable to find filing.");
		}
		UUID filingId = databaseManager.getFilingId(registryCode, externalFilingId);
		if (filingId == null) {
			throw new ResponseStatusException(NOT_FOUND, "Unable to find filing.");
		}
		return viewerPage(filingId.toString());
	}

	/**
	 * This endpoint serves as a proxy to the S3 bucket hosting the stub viewer.
	 */
	@RequestMapping("/view/{filingId}/viewer")
	public ModelAndView viewerPage(
			@PathVariable("filingId") String filingId
	) {
		UUID filingUuid = UUID.fromString(filingId);
		Filing filing = getAccessibleFiling(filingUuid);
		LOG.info("[ANALYTICS] VIEWER (filingId=\"{}\",companyNumber=\"{}\")", filingId, filing.getCompanyNumber());
		if (filing.getStatus().equals(FilingStatus.COMPLETED.toString())) {
			// Already completed, redirect directly to viewer.
			return viewerResult(filing.getFilingId(), filing.getStubViewerUrl());
		}
		if (isViewerUnavailable(filing)) {
			// Generation failed, show error message.
			return unavailableResult("Sorry, this viewer is currently unavailable.");
		}
		CompletableFuture<InvokeResponse> future = invokeFutures.get(filingUuid);
		if (future == null) {
			// No request in progress. We'll start one.
			return onDemandViewer(filing);
		} else {
			// A request is already in progress, we'll redirect to the loading page to wait.
			return loadingResult(filing);
		}
	}

	/**
	 * This endpoint serves as a proxy to the S3 bucket hosting the stub viewer.
	 */
	@RequestMapping("/view/{jobId}/{assetKey}")
	@ResponseBody
	public void viewerAssetPage(
			HttpServletResponse response,
			@PathVariable("jobId") String jobId,
			@PathVariable("assetKey") String assetKey,
			@RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch
	) throws IOException {
		boolean fcaEnabled = databaseManager.isFcaFilingsEnabled();
		ImportCutoffSettings cutoffSettings = databaseManager.getImportCutoffSettings();
		boolean cutoffActive = cutoffSettings != null && cutoffSettings.isActive();
		if (!fcaEnabled || cutoffActive) {
			try {
				UUID filingUuid = UUID.fromString(jobId);
				Filing filing = databaseManager.getFiling(filingUuid);
				if ((!fcaEnabled && isFcaFiling(filing)) || (cutoffActive && cutoffSettings.isExcluded(filing))) {
					throw new ResponseStatusException(NOT_FOUND, "Filing asset not found.");
				}
			} catch (IllegalArgumentException ignored) {
				// Non-UUID jobId cannot match a filing record
			}
		}
		String key = jobId + "/" + assetKey;
		GetObjectRequest.Builder getRequestBuilder = GetObjectRequest.builder()
				.bucket(properties.s3ResultsBucketName())
				.key(key);
		if (ifNoneMatch != null && !ifNoneMatch.isBlank()) {
			getRequestBuilder.ifNoneMatch(ifNoneMatch);
		}
		try (
				ResponseInputStream<GetObjectResponse> responseInputStream = s3Client.getObject(getRequestBuilder.build());
				OutputStream outputStream = response.getOutputStream()
		) {
			GetObjectResponse s3Meta = responseInputStream.response();
			String contentType = resolveViewerAssetContentType(assetKey, s3Meta.contentType());
			response.setContentType(contentType);
			response.setHeader(HttpHeaders.CACHE_CONTROL, "public, max-age=86400");
			if (s3Meta.eTag() != null && !s3Meta.eTag().isBlank()) {
				response.setHeader(HttpHeaders.ETAG, s3Meta.eTag());
			}
			if (s3Meta.contentLength() != null && s3Meta.contentLength() >= 0) {
				response.setContentLengthLong(s3Meta.contentLength());
			}
			response.setStatus(HttpStatus.OK.value());
			responseInputStream.transferTo(outputStream);
		} catch (NoSuchKeyException e) {
			throw new ResponseStatusException(NOT_FOUND, "Filing asset not found.");
		} catch (S3Exception e) {
			if (e.statusCode() == HttpStatus.NOT_MODIFIED.value()) {
				response.setHeader(HttpHeaders.CACHE_CONTROL, "public, max-age=86400");
				if (ifNoneMatch != null && !ifNoneMatch.isBlank()) {
					response.setHeader(HttpHeaders.ETAG, ifNoneMatch);
				}
				response.setStatus(HttpStatus.NOT_MODIFIED.value());
				return;
			}
			throw e;
		}
	}

	private String resolveViewerAssetContentType(String assetKey, String s3ContentType) {
		if (assetKey != null) {
			String lower = assetKey.toLowerCase();
			if (lower.endsWith(".html") || lower.endsWith(".htm")) {
				return MediaType.TEXT_HTML_VALUE;
			}
			if (lower.endsWith(".xhtml")) {
				return MediaType.APPLICATION_XHTML_XML_VALUE;
			}
			if (lower.endsWith(".js")) {
				return "text/javascript; charset=UTF-8";
			}
			if (lower.endsWith(".css")) {
				return "text/css; charset=UTF-8";
			}
			if (lower.endsWith(".json")) {
				return MediaType.APPLICATION_JSON_VALUE;
			}
			if (lower.endsWith(".svg")) {
				return "image/svg+xml";
			}
			if (lower.endsWith(".png")) {
				return MediaType.IMAGE_PNG_VALUE;
			}
			if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
				return MediaType.IMAGE_JPEG_VALUE;
			}
		}
		if (s3ContentType != null && !s3ContentType.isBlank() && !"binary/octet-stream".equalsIgnoreCase(s3ContentType)) {
			return s3ContentType;
		}
		return MediaType.TEXT_HTML_VALUE;
	}

	private ModelAndView unavailableResult(String msg) {
		ModelAndView modelAndView = new ModelAndView("view/unavailable");
		modelAndView.addObject("message", msg);
		return modelAndView;
	}

	@GetMapping("/view/{filingId}/wait")
	public CompletableFuture<ModelAndView> waitPage(
			@PathVariable("filingId") String filingId
	) {
		LOG.info("[ANALYTICS] LOADING (filingId=\"{}\")", filingId);
		UUID filingUuid = UUID.fromString(filingId);
		Filing filing = getAccessibleFiling(filingUuid);
		if (!invokeFutures.containsKey(filingUuid)) {
			// We want to invoke on-demand processing here, but not actually return the /loading result.
			onDemandViewer(filing);
		}
		return waitForFilingAsync(filingUuid).thenApply(success -> {
			if (Boolean.TRUE.equals(success)) {
				return new ModelAndView("redirect:/view/" + filingId + "/viewer");
			} else {
				return unavailableResult("Processing failed. Please try again later.");
			}
		});
	}

	private boolean waitForFiling(UUID filingUuid) {
		try {
			return Boolean.TRUE.equals(waitForFilingAsync(filingUuid).get());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			LOG.error("Interrupted while awaiting Lambda result for filing: {}", filingUuid, e);
			return false;
		} catch (ExecutionException e) {
			LOG.error("Encountered exception while awaiting Lambda result for filing: {}", filingUuid, e);
			return false;
		}
	}

	private CompletableFuture<Boolean> waitForFilingAsync(UUID filingUuid) {
		CompletableFuture<InvokeResponse> future = invokeFutures.get(filingUuid);
		if (future == null) {
			return CompletableFuture.completedFuture(true);
		}
		LOG.info("Awaiting Lambda result for filing: {}", filingUuid);
		return future.handle((invokeResponse, error) -> {
			synchronized (future) {
				if (error != null) {
					invokeFutures.remove(filingUuid, future);
					LOG.error("Encountered exception while awaiting Lambda result for filing: {}", filingUuid, error);
					return false;
				}
				if (invokeFutures.containsKey(filingUuid)) {
					FilingResultRequest result = lambdaManager.parseResult(invokeResponse);
					if (result == null) {
						invokeFutures.remove(filingUuid, future);
						return false;
					}
					// Apply the result before we remove from the map to ensure that no requests
					// occur after a future is removed but before the result is applied.
					databaseManager.applyFilingResult(result);
					if (fullTextSearchService != null && fullTextSearchService.isConfigured()) {
						Filing updatedFiling = databaseManager.getFiling(filingUuid);
						if (updatedFiling != null) {
							fullTextSearchService.syncFilingMetadata(updatedFiling);
						}
					}
					invokeFutures.remove(filingUuid, future);
					if (result.isSuccess()) {
						LOG.info("[ANALYTICS] PROCESSING_COMPLETED (filingId=\"{}\")", filingUuid);
					} else {
						LOG.info("[ANALYTICS] PROCESSING_FAILED (filingId=\"{}\")", filingUuid);
					}
					return result.isSuccess();
				}
			}
			return true;
		});
	}
}
