package com.frc.codex.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public enum SearchFieldKey {
	DOCUMENT_DATE("documentDate", "Document Date", "document_date", false, List.of()),
	ENTITY_DORMANT("entityDormant", "Entity Dormant", "entity_dormant", false, List.of(
			new SearchFieldOption(SearchFilingsRequest.DORMANT_TRUE, "Dormant"),
			new SearchFieldOption(SearchFilingsRequest.DORMANT_FALSE, "Not dormant")
	)),
	ACCOUNTING_STANDARDS_APPLIED("accountingStandardsApplied", "Accounting Standards Applied", "accounting_standards_applied", true, List.of(
			new SearchFieldOption("FRS101", "FRS 101"),
			new SearchFieldOption("FRS102", "FRS 102"),
			new SearchFieldOption("FRS103InsuranceContractsExtendingFRS102", "FRS 103 Insurance contracts extending FRS 102"),
			new SearchFieldOption("FullIFRS", "Full IFRS"),
			new SearchFieldOption("MediumEntities", "Medium entities"),
			new SearchFieldOption("SmallEntities", "Small entities"),
			new SearchFieldOption("Micro-entities", "Micro-entities"),
			new SearchFieldOption("OtherStandards", "Other standards")
	)),
	ACCOUNTS_STATUS_AUDITED_OR_UNAUDITED("accountsStatusAuditedOrUnaudited", "Accounts Status (Audited or Unaudited)", "accounts_status_audited_or_unaudited", true, List.of(
			new SearchFieldOption("Audited", "Audited"),
			new SearchFieldOption("AuditExempt-NoAccountantsReport", "Audit exempt - no accountants report"),
			new SearchFieldOption("AuditExemptWithAccountantsReport", "Audit exempt with accountants report"),
			new SearchFieldOption("IndependentExaminationCharity", "Independent examination (charity)"),
			new SearchFieldOption("OtherReportingRegime", "Other reporting regime")
	)),
	ACCOUNTS_TYPE("accountsType", "Accounts Type", "accounts_type", true, List.of(
			new SearchFieldOption("FullAccounts", "Full accounts"),
			new SearchFieldOption("FilletedAccounts", "Filleted accounts"),
			new SearchFieldOption("AbridgedAccounts", "Abridged accounts"),
			new SearchFieldOption("Branch", "Branch"),
			new SearchFieldOption("Foreign", "Foreign"),
			new SearchFieldOption("Subsidiary", "Subsidiary")
	)),
	LEGAL_FORM_ENTITY("legalFormEntity", "Legal Form Entity", "legal_form_entity", true, List.of(
			new SearchFieldOption("PrivateLimitedCompanyLtd", "Private limited company, Ltd"),
			new SearchFieldOption("PublicLimitedCompanyPLC", "Public limited company, PLC"),
			new SearchFieldOption("PublicLimitedCompanyPLCNotQuotedOnAnyExchange", "Public limited company, PLC, not quoted on any exchange"),
			new SearchFieldOption("UKSocietas", "UK Societas"),
			new SearchFieldOption("CompanyLimitedByGuarantee", "Company limited by guarantee"),
			new SearchFieldOption("CharitableCompanyLimitedByGuarantee", "Charitable company limited by guarantee"),
			new SearchFieldOption("UnlimitedCompany", "Unlimited company"),
			new SearchFieldOption("LimitedLiabilityPartnershipLLP", "Limited liability partnership, LLP"),
			new SearchFieldOption("CommunityInterestCompanyCIC", "Community interest company, CIC"),
			new SearchFieldOption("IndustrialProvidentSociety", "Industrial and provident society"),
			new SearchFieldOption("FriendlySociety", "Friendly society"),
			new SearchFieldOption("IncorporatedByActParliament", "Incorporated by Act of Parliament"),
			new SearchFieldOption("IncorporatedByRoyalCharter", "Incorporated by Royal Charter"),
			new SearchFieldOption("ScottishPartnership", "Scottish partnership"),
			new SearchFieldOption("OtherIncorporatedAssociation", "Other incorporated association"),
			new SearchFieldOption("BranchTradingInUK", "Branch trading in UK"),
			new SearchFieldOption("OtherUK", "Other UK"),
			new SearchFieldOption("OtherNon-UK", "Other non-UK")
	));

	private final String key;
	private final String label;
	private final String columnName;
	private final boolean textFacet;
	private final List<SearchFieldOption> standardOptions;
	private final Map<String, String> labelByValue;

	SearchFieldKey(
			String key,
			String label,
			String columnName,
			boolean textFacet,
			List<SearchFieldOption> standardOptions
	) {
		this.key = key;
		this.label = label;
		this.columnName = columnName;
		this.textFacet = textFacet;
		this.standardOptions = standardOptions;
		Map<String, String> map = new LinkedHashMap<>();
		for (SearchFieldOption option : standardOptions) {
			map.put(option.value(), option.label());
		}
		this.labelByValue = Map.copyOf(map);
	}

	public String getKey() {
		return key;
	}

	public String getLabel() {
		return label;
	}

	public String getColumnName() {
		return columnName;
	}

	public boolean isTextFacet() {
		return textFacet;
	}

	public List<SearchFieldOption> getStandardOptions() {
		return standardOptions;
	}

	/**
	 * Returns all standard taxonomy options followed by "Other" (matching any
	 * non-standard non-blank value) and "Unknown" (matching blank/NULL values).
	 */
	public List<SearchFieldOption> buildOptions(List<String> databaseValues) {
		List<SearchFieldOption> options = new ArrayList<>(standardOptions);
		if (this == ENTITY_DORMANT) {
			options.add(new SearchFieldOption(SearchFilingsRequest.DORMANT_UNKNOWN, "Unknown"));
			return options;
		}
		options.add(new SearchFieldOption(SearchFilingsRequest.OTHER_VALUE, "Other"));
		options.add(new SearchFieldOption(SearchFilingsRequest.UNKNOWN_VALUE, "Unknown"));
		return options;
	}

	public List<String> getStandardValues() {
		return standardOptions.stream().map(SearchFieldOption::value).toList();
	}

	public String displayValue(String value) {
		if (value == null || value.isEmpty()) {
			return "";
		}
		return labelByValue.getOrDefault(value, value);
	}
}
