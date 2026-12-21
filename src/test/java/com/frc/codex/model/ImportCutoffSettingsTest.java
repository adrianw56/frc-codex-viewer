package com.frc.codex.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;

class ImportCutoffSettingsTest {

	private static final LocalDate CUTOFF = LocalDate.of(2024, 1, 1);

	@Test
	void disabledSettingsExcludeNothing() {
		ImportCutoffSettings settings = ImportCutoffSettings.disabled();
		assertThat(settings.isActive()).isFalse();
		assertThat(settings.cutoffStartOfDay()).isNull();
		assertThat(settings.isExcluded(
				LocalDateTime.of(2015, 1, 1, 0, 0),
				LocalDateTime.of(2014, 12, 31, 0, 0)
		)).isFalse();
		assertThat(settings.isDocumentDateExcluded(LocalDate.of(2015, 1, 1))).isFalse();
	}

	@Test
	void filingDateOnlyModeChecksOnlyFilingDate() {
		ImportCutoffSettings settings = new ImportCutoffSettings(CUTOFF, false);
		assertThat(settings.isActive()).isTrue();
		assertThat(settings.cutoffStartOfDay()).isEqualTo(LocalDateTime.of(2024, 1, 1, 0, 0));

		// Before cutoff by filing date -> excluded
		assertThat(settings.isExcluded(
				LocalDateTime.of(2023, 12, 31, 23, 59, 59),
				LocalDateTime.of(2024, 6, 30, 0, 0)
		)).isTrue();

		// On cutoff date -> included
		assertThat(settings.isExcluded(
				LocalDateTime.of(2024, 1, 1, 0, 0),
				LocalDateTime.of(2023, 3, 31, 0, 0)
		)).isFalse();

		// Filing date on/after cutoff with earlier document date -> included because document date is not checked
		assertThat(settings.isExcluded(
				LocalDateTime.of(2024, 6, 15, 0, 0),
				LocalDateTime.of(2023, 12, 31, 0, 0)
		)).isFalse();

		assertThat(settings.isDocumentDateExcluded(LocalDate.of(2023, 12, 31))).isFalse();
	}

	@Test
	void bothDatesModeChecksFilingAndDocumentDateWhileAllowingNullDocumentDate() {
		ImportCutoffSettings settings = new ImportCutoffSettings(CUTOFF, true);

		// Filing date before cutoff, document date null -> excluded
		assertThat(settings.isExcluded(
				LocalDateTime.of(2023, 12, 31, 0, 0),
				null
		)).isTrue();

		// Filing date after cutoff, document date before cutoff -> excluded
		assertThat(settings.isExcluded(
				LocalDateTime.of(2024, 6, 15, 0, 0),
				LocalDateTime.of(2023, 12, 31, 0, 0)
		)).isTrue();

		// Filing date after cutoff, document date null -> included (checked by filing date only)
		assertThat(settings.isExcluded(
				LocalDateTime.of(2024, 6, 15, 0, 0),
				null
		)).isFalse();

		// Both on cutoff date -> included
		assertThat(settings.isExcluded(
				LocalDateTime.of(2024, 1, 1, 0, 0),
				LocalDateTime.of(2024, 1, 1, 0, 0)
		)).isFalse();

		// Document date helper for archive filenames
		assertThat(settings.isDocumentDateExcluded(LocalDate.of(2023, 12, 31))).isTrue();
		assertThat(settings.isDocumentDateExcluded(LocalDate.of(2024, 1, 1))).isFalse();
		assertThat(settings.isDocumentDateExcluded(null)).isFalse();
	}
}
