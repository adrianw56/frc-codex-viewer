package com.frc.codex.fulltext;

import java.util.List;

public record FullTextSearchResult(long totalHits, List<FullTextHit> hits) {
	public static FullTextSearchResult empty() {
		return new FullTextSearchResult(0, List.of());
	}
}
