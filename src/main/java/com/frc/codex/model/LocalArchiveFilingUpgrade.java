package com.frc.codex.model;

import java.util.UUID;

/**
 * Batch update payload for repointing an existing remote/API-sourced Companies House filing
 * to its corresponding entry inside a mounted local bulk ZIP archive, optionally backfilling
 * missing company name and taxonomy metadata extracted in-process.
 */
public record LocalArchiveFilingUpgrade(
		UUID filingId,
		String downloadUrl,
		String externalViewUrl,
		String format,
		String companyName,
		boolean backfillMetadata,
		Boolean entityDormant,
		String accountingStandardsApplied,
		String accountsStatusAuditedOrUnaudited,
		String accountsType,
		String legalFormEntity
) { }
