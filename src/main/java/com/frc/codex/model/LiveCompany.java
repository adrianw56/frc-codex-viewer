package com.frc.codex.model;

import java.time.LocalDate;

public record LiveCompany(
		String companyNumber,
		String companyName,
		String companyStatus,
		String companyCategory,
		String accountsCategory,
		LocalDate accountsLastMadeUpDate,
		LocalDate incorporationDate,
		LocalDate snapshotDate
) { }
