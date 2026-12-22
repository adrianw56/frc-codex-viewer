package com.frc.codex.model;

import java.util.List;

public record AdminFilingStats(
		List<IndexedFieldStats> indexedFieldStats,
		long fcaFilingsCount,
		long fullTextIndexedCount,
		long cutoffHiddenCount
) { }
