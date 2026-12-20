package com.frc.codex.model;

public record IndexedFieldStats(
		String fieldKey,
		String label,
		long populatedCount,
		long totalCount
) {
	public long blankCount() {
		return Math.max(0, totalCount - populatedCount);
	}

	public double percentPopulated() {
		if (totalCount == 0) {
			return 0.0;
		}
		return (populatedCount * 100.0) / totalCount;
	}

	public String formattedPercentPopulated() {
		return String.format("%.1f%%", percentPopulated());
	}
}
