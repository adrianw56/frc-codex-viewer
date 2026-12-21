package com.frc.codex.model;

/**
 * A newly discovered filing whose searchable taxonomy metadata has already been extracted
 * (for example, directly from a local Companies House bulk archive) so it can be inserted
 * in a single batch with {@code metadata_indexed_at} already populated.
 */
public record PreIndexedFiling(
		NewFilingRequest request,
		Boolean entityDormant,
		String accountingStandardsApplied,
		String accountsStatusAuditedOrUnaudited,
		String accountsType,
		String legalFormEntity
) { }
