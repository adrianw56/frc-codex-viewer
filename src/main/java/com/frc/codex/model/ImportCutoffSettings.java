package com.frc.codex.model;

import java.time.LocalDate;
import java.time.LocalDateTime;

public record ImportCutoffSettings(LocalDate cutoffDate, boolean applyToDocumentDate) {
	public static ImportCutoffSettings disabled() {
		return new ImportCutoffSettings(null, false);
	}

	public boolean isActive() {
		return cutoffDate != null;
	}

	public LocalDateTime cutoffStartOfDay() {
		return cutoffDate == null ? null : cutoffDate.atStartOfDay();
	}

	public boolean isExcluded(LocalDateTime filingDate, LocalDateTime documentDate) {
		if (cutoffDate == null) {
			return false;
		}
		LocalDateTime cutoffStart = cutoffStartOfDay();
		if (filingDate != null && filingDate.isBefore(cutoffStart)) {
			return true;
		}
		if (applyToDocumentDate && documentDate != null && documentDate.isBefore(cutoffStart)) {
			return true;
		}
		return false;
	}

	public boolean isExcluded(Filing filing) {
		if (filing == null) {
			return false;
		}
		return isExcluded(filing.getFilingDate(), filing.getDocumentDate());
	}

	public boolean isExcluded(NewFilingRequest request) {
		if (request == null) {
			return false;
		}
		return isExcluded(request.getFilingDate(), request.getDocumentDate());
	}

	public boolean isDocumentDateExcluded(LocalDate documentDate) {
		return cutoffDate != null && applyToDocumentDate && documentDate != null && documentDate.isBefore(cutoffDate);
	}
}
