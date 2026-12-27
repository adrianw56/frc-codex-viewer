package com.frc.codex.model;

import java.util.UUID;

/**
 * Summary of existing non-deleted filing(s) matching a {@code (company_number, document_date)} key,
 * used during local archive ingestion to distinguish between skipping an existing local/ambiguous
 * filing versus upgrading a single remote API-sourced filing to serve from the local archive.
 */
public record ExistingFilingSource(
		UUID filingId,
		boolean localArchive,
		boolean needsMetadata,
		boolean needsFullText,
		boolean ambiguous
) {
	public boolean canUpgradeToLocal() {
		return !ambiguous && !localArchive && filingId != null;
	}
}
