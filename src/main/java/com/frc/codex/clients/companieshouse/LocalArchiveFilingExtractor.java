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

	private static final Set<String> SKIPPED_SIMPLE_TAGS = Set.of("script", "style", "head");
	private static final Set<String> SKIPPED_NAMESPACED_LOCAL_TAGS = Set.of(
			"header", "hidden", "resources", "references", "context", "unit"
	);
	private static final Set<String> BLOCK_TAG_NAMES = Set.of(
			"p", "div", "tr", "td", "th", "li", "ul", "ol",
			"h1", "h2", "h3", "h4", "h5", "h6",
			"br", "hr", "table", "thead", "tbody", "tfoot",
			"section", "article", "header", "footer", "aside", "nav", "main",
			"blockquote", "pre", "dt", "dd", "caption"
	);

	private static final Pattern RE_ANY_TAG = Pattern.compile("<[^>]+>");
	private static final Pattern RE_ALL_WS = Pattern.compile("\\s+");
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

	/**
	 * Single-pass streaming plain-text extractor that strips comments, scripts, styles,
	 * document head, and namespaced XBRL metadata blocks while decoding HTML entities
	 * and normalizing whitespace without multi-pass full-document regex allocations.
	 */
	static String extractPlainTextFromDecoded(String raw) {
		if (raw == null || raw.isEmpty()) {
			return "";
		}
		int len = raw.length();
		StringBuilder out = new StringBuilder(Math.min(len / 2 + 32, DEFAULT_MAX_TEXT_CHARS));
		boolean pendingSpace = false;
		boolean lineHasContent = false;
		int i = 0;

		while (i < len) {
			char ch = raw.charAt(i);
			if (ch == '<') {
				// Comment: <!-- ... -->
				if (i + 3 < len && raw.charAt(i + 1) == '!' && raw.charAt(i + 2) == '-' && raw.charAt(i + 3) == '-') {
					int endComment = raw.indexOf("-->", i + 4);
					i = endComment >= 0 ? endComment + 3 : len;
					if (lineHasContent) {
						pendingSpace = true;
					}
					continue;
				}
				// Find closing '>'
				int tagEnd = raw.indexOf('>', i + 1);
				if (tagEnd < 0) {
					break;
				}
				int nameStart = i + 1;
				boolean closing = false;
				if (nameStart < tagEnd && raw.charAt(nameStart) == '/') {
					closing = true;
					nameStart++;
				}
				int nameEnd = nameStart;
				while (nameEnd < tagEnd) {
					char nc = raw.charAt(nameEnd);
					if (Character.isWhitespace(nc) || nc == '/' || nc == '>') {
						break;
					}
					nameEnd++;
				}
				boolean selfClosing = tagEnd > i + 1 && raw.charAt(tagEnd - 1) == '/';
				String rawTagName = raw.substring(nameStart, nameEnd).toLowerCase(Locale.ROOT);

				if (!closing && !selfClosing && isSkippedBlockTag(rawTagName)) {
					int closeEnd = findClosingTagEnd(raw, rawTagName, tagEnd + 1);
					i = closeEnd >= 0 ? closeEnd : len;
					if (lineHasContent) {
						pendingSpace = true;
					}
					continue;
				}

				if (BLOCK_TAG_NAMES.contains(rawTagName)) {
					if (lineHasContent) {
						out.append('\n');
						lineHasContent = false;
					}
					pendingSpace = false;
				}
				i = tagEnd + 1;
				continue;
			}

			if (ch == '&') {
				int semi = findEntityEnd(raw, i + 1, len);
				if (semi > i + 1) {
					String decoded = decodeEntity(raw.substring(i + 1, semi));
					if (decoded != null) {
						for (int k = 0; k < decoded.length(); k++) {
							char dc = decoded.charAt(k);
							if (dc == '\n' || dc == '\r') {
								if (lineHasContent) {
									out.append('\n');
									lineHasContent = false;
								}
								pendingSpace = false;
							} else if (isHorizontalWhitespace(dc)) {
								if (lineHasContent) {
									pendingSpace = true;
								}
							} else {
								if (pendingSpace) {
									out.append(' ');
									pendingSpace = false;
								}
								out.append(dc);
								lineHasContent = true;
							}
						}
						i = semi + 1;
						continue;
					}
				}
			}

			if (ch == '\n' || ch == '\r') {
				if (lineHasContent) {
					out.append('\n');
					lineHasContent = false;
				}
				pendingSpace = false;
				i++;
				continue;
			}
			if (isHorizontalWhitespace(ch)) {
				if (lineHasContent) {
					pendingSpace = true;
				}
				i++;
				continue;
			}

			if (pendingSpace) {
				out.append(' ');
				pendingSpace = false;
			}
			out.append(ch);
			lineHasContent = true;
			i++;
		}

		// Trim trailing newline if present
		int end = out.length();
		while (end > 0 && (out.charAt(end - 1) == '\n' || out.charAt(end - 1) == ' ')) {
			end--;
		}
		return out.substring(0, end);
	}

	private static boolean isSkippedBlockTag(String lowerTagName) {
		if (SKIPPED_SIMPLE_TAGS.contains(lowerTagName)) {
			return true;
		}
		int colon = lowerTagName.indexOf(':');
		if (colon > 0 && colon < lowerTagName.length() - 1) {
			return SKIPPED_NAMESPACED_LOCAL_TAGS.contains(lowerTagName.substring(colon + 1));
		}
		return false;
	}

	private static int findClosingTagEnd(String raw, String lowerTagName, int fromIndex) {
		int len = raw.length();
		int tagLen = lowerTagName.length();
		int pos = fromIndex;
		while (pos < len) {
			int lt = raw.indexOf('<', pos);
			if (lt < 0 || lt + 2 + tagLen > len) {
				return -1;
			}
			if (raw.charAt(lt + 1) == '/'
					&& raw.regionMatches(true, lt + 2, lowerTagName, 0, tagLen)) {
				int afterName = lt + 2 + tagLen;
				if (afterName < len) {
					char boundary = raw.charAt(afterName);
					if (boundary == '>' || Character.isWhitespace(boundary)) {
						int gt = raw.indexOf('>', afterName);
						return gt >= 0 ? gt + 1 : len;
					}
				}
			}
			pos = lt + 1;
		}
		return -1;
	}

	private static int findEntityEnd(String raw, int start, int len) {
		int maxEnd = Math.min(len, start + 12);
		for (int p = start; p < maxEnd; p++) {
			char c = raw.charAt(p);
			if (c == ';') {
				return p;
			}
			if (!(c == '#' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))) {
				return -1;
			}
		}
		return -1;
	}

	private static boolean isHorizontalWhitespace(char ch) {
		return ch == ' ' || ch == '\t' || ch == '\f' || ch == '\u000B' || ch == '\u00A0' || ch == '\u200B';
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
