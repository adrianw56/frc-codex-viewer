package com.frc.codex.clients.companieshouse;

import java.time.LocalDateTime;

public record CompaniesHouseFiling(
		LocalDateTime actionDate,
		String category,
		String companyNumber,
		LocalDateTime date,
		String eventType,
		String resourceId,
		String resourceKind,
		Long timepoint,
		String transactionId,
		String documentMetadataUrl
) {
	public CompaniesHouseFiling(
			LocalDateTime actionDate,
			String category,
			String companyNumber,
			LocalDateTime date,
			String eventType,
			String resourceId,
			String resourceKind,
			Long timepoint,
			String transactionId
	) {
		this(
				actionDate,
				category,
				companyNumber,
				date,
				eventType,
				resourceId,
				resourceKind,
				timepoint,
				transactionId,
				null
		);
	}
}
