package com.frc.codex.model;

import java.time.LocalDate;

public record LiveEntityXbrlStats(
		LocalDate latestSnapshotDate,
		long totalLiveEntities,
		long liveEntitiesWithAccounts,
		long liveEntitiesWithinCutoff,
		long liveEntitiesWithXbrlWithinCutoff
) {
	public static LiveEntityXbrlStats empty() {
		return new LiveEntityXbrlStats(null, 0L, 0L, 0L, 0L);
	}

	public boolean hasSnapshot() {
		return latestSnapshotDate != null && totalLiveEntities > 0;
	}

	public long liveEntitiesWithoutXbrlWithinCutoff() {
		return Math.max(0L, liveEntitiesWithinCutoff - liveEntitiesWithXbrlWithinCutoff);
	}

	public double percentWithXbrlWithinCutoff() {
		if (liveEntitiesWithinCutoff <= 0) {
			return 0.0;
		}
		return Math.min(100.0, (liveEntitiesWithXbrlWithinCutoff * 100.0) / liveEntitiesWithinCutoff);
	}

	public String formattedPercentWithXbrlWithinCutoff() {
		return String.format("%.1f%%", percentWithXbrlWithinCutoff());
	}

	public double percentWithXbrlOfAllLive() {
		if (totalLiveEntities <= 0) {
			return 0.0;
		}
		return Math.min(100.0, (liveEntitiesWithXbrlWithinCutoff * 100.0) / totalLiveEntities);
	}

	public String formattedPercentWithXbrlOfAllLive() {
		return String.format("%.1f%%", percentWithXbrlOfAllLive());
	}
}
