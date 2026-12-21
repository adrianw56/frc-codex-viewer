package com.frc.codex.model;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

public class FilingResultRequest {
	private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
	private final String companyName;
	private final String companyNumber;
	private final LocalDateTime documentDate;
	private final Boolean entityDormant;
	private final String accountingStandardsApplied;
	private final String accountsStatusAuditedOrUnaudited;
	private final String accountsType;
	private final String legalFormEntity;
	private final Double downloadTime;
	private final String error;
	private final UUID filingId;
	private final String logs;
	private final String filename;
	private final String oimDirectory;
	private final String stubViewerUrl;
	private final boolean metadataOnly;
	private final boolean fullTextOnly;
	private final String fullText;
	private final boolean success;
	private final Double totalProcessingTime;
	private final Long totalUploadedBytes;
	private final Double uploadTime;
	private final Double workerTime;
	private final GenerationVersioning generationVersioning;

	private FilingResultRequest(Builder builder) {
		this.companyName = builder.companyName;
		this.companyNumber = builder.companyNumber;
		this.documentDate = builder.documentDate;
		this.entityDormant = builder.entityDormant;
		this.accountingStandardsApplied = builder.accountingStandardsApplied;
		this.accountsStatusAuditedOrUnaudited = builder.accountsStatusAuditedOrUnaudited;
		this.accountsType = builder.accountsType;
		this.legalFormEntity = builder.legalFormEntity;
		this.downloadTime = builder.downloadTime;
		this.error = builder.error;
		this.filingId = builder.filingId;
		this.logs = builder.logs;
		this.filename = builder.filename;
		this.oimDirectory = builder.oimDirectory;
		this.stubViewerUrl = builder.stubViewerUrl;
		this.metadataOnly = builder.metadataOnly;
		this.fullTextOnly = builder.fullTextOnly;
		this.fullText = builder.fullText;
		this.success = builder.success;
		this.totalProcessingTime = builder.totalProcessingTime;
		this.totalUploadedBytes = builder.totalUploadedBytes;
		this.uploadTime = builder.uploadTime;
		this.workerTime = builder.workerTime;
		this.generationVersioning = builder.generationVersioning;
	}

	public static Builder builder() {
		return new Builder();
	}

	public String getCompanyName() {
		return companyName;
	}

	public String getCompanyNumber() {
		return companyNumber;
	}

	public LocalDateTime getDocumentDate() {
		return documentDate;
	}

	public Boolean getEntityDormant() {
		return entityDormant;
	}

	public String getAccountingStandardsApplied() {
		return accountingStandardsApplied;
	}

	public String getAccountsStatusAuditedOrUnaudited() {
		return accountsStatusAuditedOrUnaudited;
	}

	public String getAccountsType() {
		return accountsType;
	}

	public String getLegalFormEntity() {
		return legalFormEntity;
	}

	public Double getDownloadTime() {
		return downloadTime;
	}

	public String getError() {
		return error;
	}

	public UUID getFilingId() {
		return filingId;
	}

	public String getLogs() {
		return logs;
	}

	public String getFilename() {
		return filename;
	}

	public String getOimDirectory() {
		return oimDirectory;
	}

	public String getStubViewerUrl() {
		return stubViewerUrl;
	}

	public FilingStatus getStatus() {
		return success ? FilingStatus.COMPLETED : FilingStatus.FAILED;
	}

	public Double getTotalProcessingTime() {
		return totalProcessingTime;
	}

	public Long getTotalUploadedBytes() {
		return totalUploadedBytes;
	}

	public Double getUploadTime() {
		return uploadTime;
	}

	public Double getWorkerTime() {
		return workerTime;
	}

	public GenerationVersioning getGenerationVersioning() {
		return generationVersioning;
	}

	public boolean isMetadataOnly() {
		return metadataOnly;
	}

	public boolean isFullTextOnly() {
		return fullTextOnly;
	}

	public String getFullText() {
		return fullText;
	}

	public boolean isSuccess() {
		return success;
	}

	public static class Builder {
		private String companyName;
		private String companyNumber;
		private LocalDateTime documentDate;
		private Boolean entityDormant;
		private String accountingStandardsApplied;
		private String accountsStatusAuditedOrUnaudited;
		private String accountsType;
		private String legalFormEntity;
		private Double downloadTime;
		private String error;
		private UUID filingId;
		private String logs;
		private String filename;
		private String oimDirectory;
		private String stubViewerUrl;
		private boolean metadataOnly;
		private boolean fullTextOnly;
		private String fullText;
		private boolean success;
		private Double totalProcessingTime;
		private Long totalUploadedBytes;
		private Double uploadTime;
		private Double workerTime;
		private GenerationVersioning generationVersioning;

		public Builder companyName(String companyName) {
			this.companyName = companyName;
			return this;
		}

		public Builder companyNumber(String companyNumber) {
			this.companyNumber = companyNumber;
			return this;
		}

		public Builder documentDate(LocalDateTime documentDate) {
			this.documentDate = documentDate;
			return this;
		}

		public Builder documentDate(String documentDate) {
			if (documentDate == null) {
				this.documentDate = null;
			} else {
				this.documentDate = LocalDate.parse(documentDate, DATE_FORMAT).atStartOfDay();
			}
			return this;
		}

		public Builder entityDormant(Boolean entityDormant) {
			this.entityDormant = entityDormant;
			return this;
		}

		public Builder accountingStandardsApplied(String accountingStandardsApplied) {
			this.accountingStandardsApplied = accountingStandardsApplied;
			return this;
		}

		public Builder accountsStatusAuditedOrUnaudited(String accountsStatusAuditedOrUnaudited) {
			this.accountsStatusAuditedOrUnaudited = accountsStatusAuditedOrUnaudited;
			return this;
		}

		public Builder accountsType(String accountsType) {
			this.accountsType = accountsType;
			return this;
		}

		public Builder legalFormEntity(String legalFormEntity) {
			this.legalFormEntity = legalFormEntity;
			return this;
		}

		public Builder error(String error) {
			this.error = error;
			return this;
		}

		public Builder filingId(UUID filingId) {
			this.filingId = filingId;
			return this;
		}

		private Long getLong(JsonNode jsonNode, String key) {
			return jsonNode.has(key) ? jsonNode.get(key).asLong() : null;
		}

		private Double getDouble(JsonNode jsonNode, String key) {
			return jsonNode.has(key) ? jsonNode.get(key).asDouble() : null;
		}

		private String getNullableString(JsonNode jsonNode, String key) {
			if (!jsonNode.has(key) || jsonNode.get(key).isNull()) {
				return null;
			}
			String value = jsonNode.get(key).asText(null);
			if (value == null) {
				return null;
			}
			String trimmed = value.trim();
			return trimmed.isEmpty() ? null : trimmed;
		}

		private Boolean getNullableBoolean(JsonNode jsonNode, String key) {
			if (!jsonNode.has(key) || jsonNode.get(key).isNull()) {
				return null;
			}
			JsonNode node = jsonNode.get(key);
			if (node.isBoolean()) {
				return node.asBoolean();
			}
			String value = node.asText("").trim().toLowerCase();
			if ("true".equals(value) || "1".equals(value)) {
				return Boolean.TRUE;
			}
			if ("false".equals(value) || "0".equals(value)) {
				return Boolean.FALSE;
			}
			return null;
		}

		public Builder json(JsonNode jsonNode) {
			boolean metadataOnly = jsonNode.has("MetadataOnly") && jsonNode.get("MetadataOnly").asBoolean(false);
			boolean fullTextOnly = jsonNode.has("FullTextOnly") && jsonNode.get("FullTextOnly").asBoolean(false);
			boolean lightweight = metadataOnly || fullTextOnly;
			boolean success = Objects.equals(jsonNode.get("Success").asText(), "true");
			String error = null;
			String filename = null;
			String oimDirectory = null;
			String viewerEntrypoint = null;
			GenerationVersioning generationVersioning = null;
			String companyName = null;
			String companyNumber = null;
			String documentDate = null;
			if (!success) {
				error = jsonNode.get("Error").asText();
			} else if (!lightweight) {
				filename = jsonNode.get("Filename").asText();
				oimDirectory = jsonNode.get("OimDirectory").asText(null);
				viewerEntrypoint = jsonNode.get("ViewerEntrypoint").asText();
				generationVersioning = GenerationVersioning.builder()
						.arelleVersion(jsonNode.get("ArelleVersion").asText(null))
						.viewerVersion(jsonNode.get("ArelleViewerVersion").asText(null))
						.serviceVersion(jsonNode.get("ServiceVersion").asText(null))
						.build();
			}
			if (!lightweight) {
				companyName = jsonNode.get("CompanyName").asText();
				companyName = companyName == null ? null : companyName.toUpperCase();
				companyNumber = jsonNode.get("CompanyNumber").asText();
				if (jsonNode.has("DocumentDate")) {
					documentDate = jsonNode.get("DocumentDate").asText();
				}
			}
			UUID filingId = UUID.fromString(Objects.requireNonNull(jsonNode.get("FilingId").asText()));
			String logs = jsonNode.has("Logs") && !jsonNode.get("Logs").isNull() ? jsonNode.get("Logs").asText() : "";
			String fullText = jsonNode.has("FullText") && !jsonNode.get("FullText").isNull()
					? jsonNode.get("FullText").asText()
					: null;
			downloadTime = getDouble(jsonNode, "DownloadTime");
			totalProcessingTime = getDouble(jsonNode, "TotalProcessingTime");
			totalUploadedBytes = getLong(jsonNode, "TotalUploadedBytes");
			uploadTime = getDouble(jsonNode, "UploadTime");
			workerTime = getDouble(jsonNode, "WorkerTime");

			return this
					.companyName(companyName)
					.companyNumber(companyNumber)
					.documentDate(documentDate)
					.entityDormant(getNullableBoolean(jsonNode, "EntityDormantTruefalse"))
					.accountingStandardsApplied(getNullableString(jsonNode, "AccountingStandardsApplied"))
					.accountsStatusAuditedOrUnaudited(getNullableString(jsonNode, "AccountsStatusAuditedOrUnaudited"))
					.accountsType(getNullableString(jsonNode, "AccountsType"))
					.legalFormEntity(getNullableString(jsonNode, "LegalFormEntity"))
					.error(error)
					.filingId(filingId)
					.logs(logs)
					.filename(filename)
					.oimDirectory(oimDirectory)
					.stubViewerUrl(viewerEntrypoint)
					.generationVersioning(generationVersioning)
					.metadataOnly(metadataOnly)
					.fullTextOnly(fullTextOnly)
					.fullText(fullText)
					.success(success);
		}

		public Builder logs(String logs) {
			this.logs = logs;
			return this;
		}

		public Builder filename(String filename) {
			this.filename = filename;
			return this;
		}

		public Builder oimDirectory(String oimDirectory) {
			this.oimDirectory = oimDirectory;
			return this;
		}

		public Builder stubViewerUrl(String stubViewerUrl) {
			this.stubViewerUrl = stubViewerUrl;
			return this;
		}

		public Builder generationVersioning(GenerationVersioning generationVersioning) {
			this.generationVersioning = generationVersioning;
			return this;
		}

		public Builder metadataOnly(boolean metadataOnly) {
			this.metadataOnly = metadataOnly;
			return this;
		}

		public Builder fullTextOnly(boolean fullTextOnly) {
			this.fullTextOnly = fullTextOnly;
			return this;
		}

		public Builder fullText(String fullText) {
			this.fullText = fullText;
			return this;
		}

		public Builder success(boolean success) {
			this.success = success;
			return this;
		}

		public FilingResultRequest build() {
			return new FilingResultRequest(this);
		}
	}
}
