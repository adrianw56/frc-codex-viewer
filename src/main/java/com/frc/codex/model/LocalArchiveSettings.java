package com.frc.codex.model;

public record LocalArchiveSettings(boolean enabled, String directoryPath) {
	public LocalArchiveSettings {
		directoryPath = directoryPath == null ? "" : directoryPath.trim();
	}

	public static LocalArchiveSettings disabled() {
		return new LocalArchiveSettings(false, "");
	}

	public boolean isActive() {
		return enabled && !directoryPath.isBlank();
	}
}
