package com.frc.codex.model;

import java.util.UUID;

public record FilingPayload (
		UUID filingId,
		String filingUrl,
		String format,
		String registryCode,
		boolean metadataOnly,
		boolean includeFullText,
		boolean fullTextOnly) {

	public FilingPayload(UUID filingId, String filingUrl, String format, String registryCode) {
		this(filingId, filingUrl, format, registryCode, false, false, false);
	}

	public FilingPayload(UUID filingId, String filingUrl, String format, String registryCode, boolean metadataOnly) {
		this(filingId, filingUrl, format, registryCode, metadataOnly, false, false);
	}

	public String toString() {
		return String.format(
				"{\"filing_id\": \"%s\", \"filing_url\": \"%s\", \"format\": \"%s\", \"registry_code\": \"%s\", \"metadata_only\": %s, \"include_full_text\": %s, \"full_text_only\": %s}",
				filingId.toString(), filingUrl, format, registryCode, metadataOnly, includeFullText, fullTextOnly
		);
	}
}
