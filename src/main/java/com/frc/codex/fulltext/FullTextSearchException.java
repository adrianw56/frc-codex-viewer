package com.frc.codex.fulltext;

public class FullTextSearchException extends RuntimeException {
	public FullTextSearchException(String message) {
		super(message);
	}

	public FullTextSearchException(String message, Throwable cause) {
		super(message, cause);
	}
}
