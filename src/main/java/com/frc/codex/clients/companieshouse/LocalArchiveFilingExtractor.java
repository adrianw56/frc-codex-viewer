package com.frc.codex.clients.companieshouse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Fast, thread-safe in-process extractor for Companies House iXBRL filings stored in local ZIP archives.
 * Extracts company name, the 5 searchable taxonomy metadata fields, and (optionally) plain text
 * without invoking Arelle, Lambda, or any network calls.
 */
public final class LocalArchiveFilingExtractor {
	public static final int DEFAULT_MAX_TEXT_CHARS = 2_000_000;
	private static final int MAX_COMPANY_NAME_LENGTH = 500;
	private static final int MAX_METADATA_VALUE_LENGTH = 100;

	private static final Map<String, String> DIMENSION_TO_FIELD = Map.of(
			"AccountingStandardsDimension", "accounting_standards_applied",
			"AccountsStatusDimension", "accounts_status_audited_or_unaudited",
			"AccountsTypeDimension", "accounts_type",
			"LegalFormEntityDimension", "legal_form_entity"
	);

	private static final Map<String, String> CONCEPT_TO_FIELD = Map.of(
			"AccountingStandardsApplied", "accounting_standards_applied",
			"AccountsStatusAuditedOrUnaudited", "accounts_status_audited_or_unaudited",
			"AccountsType", "accounts_type",
			"LegalFormEntity", "legal_form_entity"
	);

	private static final String DORMANT_CONCEPT = "EntityDormantTruefalse";
	private static final String COMPANY_NAME_CONCEPT = "EntityCurrentLegalOrRegisteredName";

	private static final Set<String> TRUE_FORMATS = Set.of("fixed-true", "fixedtrue", "booleantrue");
	private static final Set<String> FALSE_FORMATS = Set.of("fixed-false", "fixedfalse", "booleanfalse");

	private static final Pattern RE_EXPLICIT_MEMBER = Pattern.compile(
			"<(?:[A-Za-z0-9_-]+:)?explicitMember\\b[^>]*\\bdimension\\s*=\\s*['\"]([^'\"]+)['\"][^>]*>\\s*([^<\\s]+)\\s*</(?:[A-Za-z0-9_-]+:)?explicitMember>",
			Pattern.CASE_INSENSITIVE
	);

	private static final Pattern RE_NON_NUMERIC = Pattern.compile(
			"<(?:[A-Za-z0-9_-]+:)?nonNumeric\\b([^>]*)>(.*?)</(?:[A-Za-z0-9_-]+:)?nonNumeric>",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL
	);

	private static final Pattern RE_ATTR_NAME = Pattern.compile(
			"\\bname\\s*=\\s*['\"]([^'\"]+)['\"]",
			Pattern.CASE_INSENSITIVE
	);

	private static final Pattern RE_ATTR_FORMAT = Pattern.compile(
			"\\bformat\\s*=\\s*['\"]([^'\"]+)['\"]",
			Pattern.CASE_INSENSITIVE
	);

	private static final Pattern RE_REMOVED_BLOCKS = Pattern.compile(
			"<!--.*?-->"
					+ "|<script\\b[^>]*>.*?</script>"
					+ "|<style\\b[^>]*>.*?</style>"
					+ "|<head\\b[^>]*>.*?</head>"
					+ "|<[a-zA-Z0-9_-]+:(?:header|hidden|resources|references|context|unit)\\b[^>]*>"
					+ ".*?</[a-zA-Z0-9_-]+:(?:header|hidden|resources|references|context|unit)>",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL
	);

	private static final Pattern RE_BLOCK_TAGS = Pattern.compile(
			"</?(?:p|div|tr|td|th|li|ul|ol|h[1-6]|br|hr|table|thead|tbody|tfoot|"
					+ "section|article|header|footer|aside|nav|main|blockquote|pre|dt|dd|caption)\\b[^>]*>",
			Pattern.CASE_INSENSITIVE
	);

	private static final Pattern RE_ANY_TAG = Pattern.compile("<[^>]+>");
	private static final Pattern RE_HORIZONTAL_WS = Pattern.compile("[ \\t\\r\\f\\u000B\\u00A0\\u200B]+");
	private static final Pattern RE_ALL_WS = Pattern.compile("\\s+");
	private static final Pattern RE_MULTI_NEWLINE = Pattern.compile("\\n{3,}");
	private static final Pattern RE_HTML_ENTITY = Pattern.compile("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);");

	private static final Map<String, String> NAMED_ENTITIES = Map.ofEntries(
			Map.entry("amp", "&"),
			Map.entry("lt", "<"),
			Map.entry("gt", ">"),
			Map.entry("quot", "\""),
			Map.entry("apos", "'"),
			Map.entry("nbsp", " "),
			Map.entry("pound", "\u00A3"),
			Map.entry("euro", "\u20AC"),
			Map.entry("copy", "\u00A9"),
			Map.entry("reg", "\u00AE"),
			Map.entry("ndash", "\u2013"),
			Map.entry("mdash", "\u2014"),
			Map.entry("lsquo", "\u2018"),
			Map.entry("rsquo", "\u2019"),
			Map.entry("ldquo", "\u201C"),
			Map.entry("rdquo", "\u201D"),
			Map.entry("bull", "\u2022"),
			Map.entry("hellip", "\u2026")
	);

	public record ExtractedFilingData(
			String companyName,
			Boolean entityDormant,
			String accountingStandardsApplied,
			String accountsStatusAuditedOrUnaudited,
			String accountsType,
			String legalFormEntity,
			String plainText
	) { }

	private static final class MutableResult {
		String companyName;
		Boolean entityDormant;
		String accountingStandardsApplied;
		String accountsStatusAuditedOrUnaudited;
		String accountsType;
		String legalFormEntity;

		String getField(String field) {
			return switch (field) {
				case "accounting_standards_applied" -> accountingStandardsApplied;
				case "accounts_status_audited_or_unaudited" -> accountsStatusAuditedOrUnaudited;
				case "accounts_type" -> accountsType;
				case "legal_form_entity" -> legalFormEntity;
				default -> null;
			};
		}

		void setFieldIfAbsent(String field, String value) {
			if (value == null) {
				return;
			}
			switch (field) {
				case "accounting_standards_applied" -> {
					if (accountingStandardsApplied == null) accountingStandardsApplied = value;
				}
				case "accounts_status_audited_or_unaudited" -> {
					if (accountsStatusAuditedOrUnaudited == null) accountsStatusAuditedOrUnaudited = value;
				}
				case "accounts_type" -> {
					if (accountsType == null) accountsType = value;
				}
				case "legal_form_entity" -> {
					if (legalFormEntity == null) legalFormEntity = value;
				}
				default -> { }
			}
		}

		boolean hasAllMetadata() {
			return companyName != null
					&& entityDormant != null
					&& accountingStandardsApplied != null
					&& accountsStatusAuditedOrUnaudited != null
					&& accountsType != null
					&& legalFormEntity != null;
		}
	}

	private LocalArchiveFilingExtractor() { }

	public static ExtractedFilingData extract(byte[] content, String filename, boolean includeFullText) {
		return extract(content, filename, includeFullText, DEFAULT_MAX_TEXT_CHARS);
	}

	public static ExtractedFilingData extract(byte[] content, String filename, boolean includeFullText, int maxTextChars) {
		if (content == null || content.length == 0) {
			return new ExtractedFilingData(null, null, null, null, null, null, includeFullText ? "" : null);
		}
		MutableResult meta = new MutableResult();
		StringBuilder plainTextBuilder = includeFullText ? new StringBuilder() : null;

		boolean isZip = isZipContent(content, filename);
		if (isZip) {
			extractFromNestedZip(content, meta, plainTextBuilder, maxTextChars);
		} else {
			String decoded = decodeBytes(content);
			extractMetadataFromText(decoded, meta);
			if (includeFullText) {
				String text = extractPlainTextFromDecoded(decoded);
				if (!text.isEmpty()) {
					plainTextBuilder.append(text);
				}
			}
		}

		String plainText = null;
		if (includeFullText) {
			String combined = plainTextBuilder.toString().trim();
			if (maxTextChars > 0 && combined.length() > maxTextChars) {
				combined = combined.substring(0, maxTextChars).stripTrailing();
			}
			plainText = combined;
		}

		return new ExtractedFilingData(
				meta.companyName,
				meta.entityDormant,
				meta.accountingStandardsApplied,
				meta.accountsStatusAuditedOrUnaudited,
				meta.accountsType,
				meta.legalFormEntity,
				plainText
		);
	}

	private static boolean isZipContent(byte[] content, String filename) {
		if (filename != null && filename.toLowerCase(Locale.ROOT).endsWith(".zip")) {
			return true;
		}
		return content.length >= 4
				&& content[0] == 'P'
				&& content[1] == 'K'
				&& content[2] == 3
				&& content[3] == 4;
	}

	private static void extractFromNestedZip(
			byte[] zipBytes,
			MutableResult meta,
			StringBuilder plainTextBuilder,
			int maxTextChars
	) {
		record NamedBytes(String name, byte[] bytes) { }
		List<NamedBytes> htmlEntries = new ArrayList<>();
		try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
			ZipEntry entry;
			while ((entry = zis.getNextEntry()) != null) {
				if (entry.isDirectory()) {
					continue;
				}
				String name = entry.getName();
				String lower = name.toLowerCase(Locale.ROOT);
				if (lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")) {
					htmlEntries.add(new NamedBytes(name, zis.readAllBytes()));
				}
			}
		} catch (IOException ignored) {
			// Return whatever was extracted before encountering corrupt data
		}
		htmlEntries.sort(Comparator.comparing(NamedBytes::name));
		for (NamedBytes entry : htmlEntries) {
			String decoded = decodeBytes(entry.bytes());
			if (!meta.hasAllMetadata()) {
				extractMetadataFromText(decoded, meta);
			}
			if (plainTextBuilder != null && (maxTextChars <= 0 || plainTextBuilder.length() < maxTextChars)) {
				String text = extractPlainTextFromDecoded(decoded);
				if (!text.isEmpty()) {
					if (!plainTextBuilder.isEmpty()) {
						plainTextBuilder.append("\n\n");
					}
					plainTextBuilder.append(text);
				}
			}
			if (meta.hasAllMetadata() && (plainTextBuilder == null || (maxTextChars > 0 && plainTextBuilder.length() >= maxTextChars))) {
				break;
			}
		}
	}

	private static void extractMetadataFromText(String text, MutableResult result) {
		Matcher explicitMatcher = RE_EXPLICIT_MEMBER.matcher(text);
		while (explicitMatcher.find()) {
			String dimLocal = localName(explicitMatcher.group(1));
			String field = DIMENSION_TO_FIELD.get(dimLocal);
			if (field != null && result.getField(field) == null) {
				String memberLocal = cleanMetadataValue(localName(explicitMatcher.group(2)));
				result.setFieldIfAbsent(field, memberLocal);
			}
		}

		Map<String, String> inlineCandidates = new HashMap<>();
		Matcher nonNumericMatcher = RE_NON_NUMERIC.matcher(text);
		while (nonNumericMatcher.find()) {
			String attrs = nonNumericMatcher.group(1);
			Matcher nameMatcher = RE_ATTR_NAME.matcher(attrs);
			if (!nameMatcher.find()) {
				continue;
			}
			String concept = localName(nameMatcher.group(1));
			String innerRaw = nonNumericMatcher.group(2);
			if (COMPANY_NAME_CONCEPT.equals(concept) && result.companyName == null) {
				String cleanedName = cleanCompanyName(innerRaw);
				if (cleanedName != null) {
					result.companyName = cleanedName;
				}
			} else if (DORMANT_CONCEPT.equals(concept) && result.entityDormant == null) {
				Matcher formatMatcher = RE_ATTR_FORMAT.matcher(attrs);
				Boolean parsed = formatMatcher.find() ? parseBoolFromFormat(formatMatcher.group(1)) : null;
				if (parsed == null) {
					String stripped = RE_ANY_TAG.matcher(innerRaw).replaceAll("").trim();
					parsed = parseBool(unescapeHtml(stripped));
				}
				if (parsed != null) {
					result.entityDormant = parsed;
				}
			} else if (CONCEPT_TO_FIELD.containsKey(concept)) {
				String field = CONCEPT_TO_FIELD.get(concept);
				if (result.getField(field) == null && !inlineCandidates.containsKey(field)) {
					String cleaned = cleanMetadataValue(innerRaw.trim());
					if (cleaned != null) {
						inlineCandidates.put(field, cleaned);
					}
				}
			}
		}

		for (Map.Entry<String, String> candidate : inlineCandidates.entrySet()) {
			result.setFieldIfAbsent(candidate.getKey(), candidate.getValue());
		}
	}

	static String extractPlainTextFromDecoded(String raw) {
		String cleaned = RE_REMOVED_BLOCKS.matcher(raw).replaceAll(" ");
		cleaned = RE_BLOCK_TAGS.matcher(cleaned).replaceAll("\n");
		cleaned = RE_ANY_TAG.matcher(cleaned).replaceAll("");
		cleaned = unescapeHtml(cleaned);
		cleaned = cleaned.replace("\r\n", "\n").replace("\r", "\n");
		String[] rawLines = cleaned.split("\n", -1);
		StringBuilder out = new StringBuilder(cleaned.length() / 2 + 16);
		for (String line : rawLines) {
			String normalized = RE_HORIZONTAL_WS.matcher(line).replaceAll(" ").trim();
			if (!normalized.isEmpty()) {
				if (!out.isEmpty()) {
					out.append('\n');
				}
				out.append(normalized);
			}
		}
		return RE_MULTI_NEWLINE.matcher(out.toString()).replaceAll("\n\n").trim();
	}

	private static String decodeBytes(byte[] data) {
		if (data.length >= 2) {
			int b0 = data[0] & 0xFF;
			int b1 = data[1] & 0xFF;
			if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF)) {
				return new String(data, StandardCharsets.UTF_16);
			}
		}
		if (data.length >= 3
				&& (data[0] & 0xFF) == 0xEF
				&& (data[1] & 0xFF) == 0xBB
				&& (data[2] & 0xFF) == 0xBF) {
			return new String(data, 3, data.length - 3, StandardCharsets.UTF_8);
		}
		return new String(data, StandardCharsets.UTF_8);
	}

	private static String localName(String qname) {
		if (qname == null) {
			return "";
		}
		int brace = qname.lastIndexOf('}');
		if (brace >= 0) {
			return qname.substring(brace + 1).trim();
		}
		int colon = qname.lastIndexOf(':');
		if (colon >= 0) {
			return qname.substring(colon + 1).trim();
		}
		return qname.trim();
	}

	private static Boolean parseBoolFromFormat(String fmt) {
		if (fmt == null) {
			return null;
		}
		String local = localName(fmt).toLowerCase(Locale.ROOT);
		if (TRUE_FORMATS.contains(local)) {
			return Boolean.TRUE;
		}
		if (FALSE_FORMATS.contains(local)) {
			return Boolean.FALSE;
		}
		return null;
	}

	private static Boolean parseBool(String raw) {
		if (raw == null) {
			return null;
		}
		String lower = raw.trim().toLowerCase(Locale.ROOT);
		return switch (lower) {
			case "true", "1", "yes" -> Boolean.TRUE;
			case "false", "0", "no" -> Boolean.FALSE;
			default -> null;
		};
	}

	private static String cleanMetadataValue(String raw) {
		if (raw == null) {
			return null;
		}
		String trimmed = raw.trim();
		if (trimmed.isEmpty() || trimmed.indexOf('<') >= 0 || trimmed.indexOf('>') >= 0
				|| trimmed.length() > MAX_METADATA_VALUE_LENGTH) {
			return null;
		}
		return trimmed;
	}

	private static String cleanCompanyName(String raw) {
		if (raw == null) {
			return null;
		}
		String stripped = RE_ANY_TAG.matcher(raw).replaceAll(" ");
		String unescaped = unescapeHtml(stripped);
		String normalized = RE_ALL_WS.matcher(unescaped).replaceAll(" ").trim();
		if (normalized.isEmpty()) {
			return null;
		}
		if (normalized.length() > MAX_COMPANY_NAME_LENGTH) {
			normalized = normalized.substring(0, MAX_COMPANY_NAME_LENGTH).trim();
		}
		return normalized;
	}

	static String unescapeHtml(String input) {
		if (input == null || input.indexOf('&') < 0) {
			return input == null ? "" : input;
		}
		Matcher matcher = RE_HTML_ENTITY.matcher(input);
		StringBuilder sb = new StringBuilder(input.length());
		int lastEnd = 0;
		while (matcher.find()) {
			sb.append(input, lastEnd, matcher.start());
			String entity = matcher.group(1);
			String replacement = decodeEntity(entity);
			if (replacement != null) {
				sb.append(replacement);
			} else {
				sb.append(matcher.group(0));
			}
			lastEnd = matcher.end();
		}
		sb.append(input, lastEnd, input.length());
		return sb.toString();
	}

	private static String decodeEntity(String entity) {
		if (entity.startsWith("#x") || entity.startsWith("#X")) {
			try {
				int codePoint = Integer.parseInt(entity.substring(2), 16);
				if (Character.isValidCodePoint(codePoint)) {
					return new String(Character.toChars(codePoint));
				}
			} catch (NumberFormatException ignored) {
				return null;
			}
		} else if (entity.startsWith("#")) {
			try {
				int codePoint = Integer.parseInt(entity.substring(1));
				if (Character.isValidCodePoint(codePoint)) {
					return new String(Character.toChars(codePoint));
				}
			} catch (NumberFormatException ignored) {
				return null;
			}
		} else {
			return NAMED_ENTITIES.get(entity.toLowerCase(Locale.ROOT));
		}
		return null;
	}
}
