package com.frc.codex.fulltext;

import java.util.List;
import java.util.UUID;

public record FullTextExportPage(List<UUID> filingIds, List<Object> nextSearchAfter) {
	public static FullTextExportPage empty() {
		return new FullTextExportPage(List.of(), null);
	}
}
