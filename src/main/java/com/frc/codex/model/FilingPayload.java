package com.frc.codex.model;

import java.util.UUID;

public record FilingPayload (
		UUID filingId,
		String filingUrl,
		String format,
		String registryCode,
		boolean metadataOnly) {

	public FilingPayload(UUID filingId, String filingUrl, String format, String registryCode) {
		this(filingId, filingUrl, format, registryCode, false);
	}

	public String toString() {
		return String.format(
				"{\"filing_id\": \"%s\", \"filing_url\": \"%s\", \"format\": \"%s\", \"registry_code\": \"%s\", \"metadata_only\": %s}",
				filingId.toString(), filingUrl, format, registryCode, metadataOnly
		);
	}
}
