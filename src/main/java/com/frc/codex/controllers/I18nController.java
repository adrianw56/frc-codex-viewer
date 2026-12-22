package com.frc.codex.controllers;

import java.util.concurrent.TimeUnit;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.frc.codex.i18n.MessageService;

@RestController
public class I18nController {
	private static final CacheControl CACHE_CONTROL = CacheControl.maxAge(1, TimeUnit.DAYS).cachePublic();
	private final MessageService messageService;

	public I18nController(MessageService messageService) {
		this.messageService = messageService;
	}

	@GetMapping(value = "/i18n/{language}.json", produces = MediaType.APPLICATION_JSON_VALUE)
	public ResponseEntity<byte[]> getLanguageTranslations(
			@PathVariable("language") String language,
			@RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch
	) {
		byte[] body = messageService.getLanguageJsonBytes(language);
		if (body == null) {
			return ResponseEntity.notFound().build();
		}
		String etag = messageService.getLanguageEtag(language);
		if (etag != null && etag.equals(ifNoneMatch)) {
			return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
					.cacheControl(CACHE_CONTROL)
					.eTag(etag)
					.build();
		}
		ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
				.cacheControl(CACHE_CONTROL)
				.contentType(MediaType.APPLICATION_JSON);
		if (etag != null) {
			builder.eTag(etag);
		}
		return builder.body(body);
	}
}
