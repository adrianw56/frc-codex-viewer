package com.frc.codex.model;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;

import org.thymeleaf.util.StringUtils;

public class SearchFilingsRequest {
	public static final String UNKNOWN_VALUE = "__unknown__";
	public static final String OTHER_VALUE = "__other__";
	public static final String DORMANT_TRUE = "true";
	public static final String DORMANT_FALSE = "false";
	public static final String DORMANT_UNKNOWN = "unknown";
	public static final String FULL_TEXT_SORT_RELEVANCE = "relevance";
	public static final String FULL_TEXT_SORT_DATE = "date";

	private Boolean admin;
	private String searchText;
	private String fullTextQuery;
	private String fullTextSort;
	private Integer minDocumentDateDay;
	private Integer minDocumentDateMonth;
	private Integer minDocumentDateYear;
	private Integer maxDocumentDateDay;
	private Integer maxDocumentDateMonth;
	private Integer maxDocumentDateYear;
	private Integer minFilingDateDay;
	private Integer minFilingDateMonth;
	private Integer minFilingDateYear;
	private Integer maxFilingDateDay;
	private Integer maxFilingDateMonth;
	private Integer maxFilingDateYear;
	private int pageNumber;
	private int pageSize;
	private String registryCode;
	private String status;
	private List<String> entityDormant;
	private boolean entityDormantFilter;
	private List<String> accountingStandardsApplied;
	private boolean accountingStandardsAppliedFilter;
	private List<String> accountsStatusAuditedOrUnaudited;
	private boolean accountsStatusAuditedOrUnauditedFilter;
	private List<String> accountsType;
	private boolean accountsTypeFilter;
	private List<String> legalFormEntity;
	private boolean legalFormEntityFilter;

	public static LocalDateTime buildDate(Integer day, Integer month, Integer year, boolean end) {
		if (day == null && month == null && year == null) {
			return null;
		}
		if (year == null) {
			throw new DateTimeException("Year portion of date is required.");
		}
		if (month == null) {
			month = end ? 12 : 1;
		}
		if (day == null) {
			day = end ? YearMonth.of(year, month).lengthOfMonth() : 1;
		}
		return LocalDateTime.of(year, month, day, 0, 0);
	}

	public String getSearchText() {
		return searchText;
	}

	public String getFullTextQuery() {
		return fullTextQuery;
	}

	public void setFullTextQuery(String fullTextQuery) {
		this.fullTextQuery = fullTextQuery;
	}

	public boolean hasFullTextQuery() {
		return fullTextQuery != null && !fullTextQuery.isBlank();
	}

	public String getFullTextSort() {
		return fullTextSort;
	}

	public void setFullTextSort(String fullTextSort) {
		this.fullTextSort = fullTextSort;
	}

	public String getEffectiveFullTextSort() {
		if (FULL_TEXT_SORT_DATE.equalsIgnoreCase(fullTextSort)) {
			return FULL_TEXT_SORT_DATE;
		}
		return FULL_TEXT_SORT_RELEVANCE;
	}

	public long getLimit() {
		return pageSize;
	}

	public String getLink(int pageNumber) {
		return ("/?" + buildQueryParams(pageNumber));
	}

	public String getExportLink() {
		String query = buildQueryParams(null);
		if (query.endsWith("&")) {
			query = query.substring(0, query.length() - 1);
		}
		return query.isEmpty() ? "/export" : "/export?" + query;
	}

	private String buildQueryParams(Integer pageNumber) {
		return buildQuery("searchText", getSearchText()) +
				buildQuery("fullTextQuery", getFullTextQuery()) +
				(hasFullTextQuery() ? buildQuery("fullTextSort", getFullTextSort()) : "") +
				(pageNumber != null ? buildQuery("pageNumber", pageNumber) : "") +
				buildQuery("minDocumentDateDay", getMinDocumentDateDay()) +
				buildQuery("minDocumentDateMonth", getMinDocumentDateMonth()) +
				buildQuery("minDocumentDateYear", getMinDocumentDateYear()) +
				buildQuery("maxDocumentDateDay", getMaxDocumentDateDay()) +
				buildQuery("maxDocumentDateMonth", getMaxDocumentDateMonth()) +
				buildQuery("maxDocumentDateYear", getMaxDocumentDateYear()) +
				buildQuery("minFilingDateDay", getMinFilingDateDay()) +
				buildQuery("minFilingDateMonth", getMinFilingDateMonth()) +
				buildQuery("minFilingDateYear", getMinFilingDateYear()) +
				buildQuery("maxFilingDateDay", getMaxFilingDateDay()) +
				buildQuery("maxFilingDateMonth", getMaxFilingDateMonth()) +
				buildQuery("maxFilingDateYear", getMaxFilingDateYear()) +
				buildQuery("registryCode", getRegistryCode()) +
				buildQuery("admin", getAdmin()) +
				buildFacetQuery("entityDormantFilter", "entityDormant", isEntityDormantFilter(), getEntityDormant()) +
				buildFacetQuery("accountingStandardsAppliedFilter", "accountingStandardsApplied", isAccountingStandardsAppliedFilter(), getAccountingStandardsApplied()) +
				buildFacetQuery("accountsStatusAuditedOrUnauditedFilter", "accountsStatusAuditedOrUnaudited", isAccountsStatusAuditedOrUnauditedFilter(), getAccountsStatusAuditedOrUnaudited()) +
				buildFacetQuery("accountsTypeFilter", "accountsType", isAccountsTypeFilter(), getAccountsType()) +
				buildFacetQuery("legalFormEntityFilter", "legalFormEntity", isLegalFormEntityFilter(), getLegalFormEntity());
	}

	public long getOffset() {
		return (long) (pageNumber - 1) * pageSize;
	}

	private String buildQuery(String paramName, Object paramValue) {
		if (paramValue != null && !paramValue.toString().isEmpty()) {
			return paramName + "=" + URLEncoder.encode(paramValue.toString(), StandardCharsets.UTF_8) + "&";
		}
		return "";
	}

	private String buildFacetQuery(String filterParamName, String valueParamName, boolean enabled, List<String> values) {
		if (!enabled) {
			return "";
		}
		return filterParamName + "=true&" + buildListQuery(valueParamName, values);
	}

	private String buildListQuery(String paramName, List<String> values) {
		if (values == null || values.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (String value : values) {
			if (value != null) {
				sb.append(paramName)
						.append("=")
						.append(URLEncoder.encode(value, StandardCharsets.UTF_8))
						.append("&");
			}
		}
		return sb.toString();
	}

	public Boolean getAdmin() {
		return admin;
	}

	public LocalDateTime getMinDocumentDate() {
		return buildDate(minDocumentDateDay, minDocumentDateMonth, minDocumentDateYear, false);
	}

	public Integer getMinDocumentDateDay() {
		return minDocumentDateDay;
	}

	public Integer getMinDocumentDateMonth() {
		return minDocumentDateMonth;
	}

	public Integer getMinDocumentDateYear() {
		return minDocumentDateYear;
	}

	public LocalDateTime getMaxDocumentDate() {
		return buildDate(maxDocumentDateDay, maxDocumentDateMonth, maxDocumentDateYear, true);
	}

	public Integer getMaxDocumentDateDay() {
		return maxDocumentDateDay;
	}

	public Integer getMaxDocumentDateMonth() {
		return maxDocumentDateMonth;
	}

	public Integer getMaxDocumentDateYear() {
		return maxDocumentDateYear;
	}

	public LocalDateTime getMinFilingDate() {
		return buildDate(minFilingDateDay, minFilingDateMonth, minFilingDateYear, false);
	}

	public Integer getMinFilingDateDay() {
		return minFilingDateDay;
	}

	public Integer getMinFilingDateMonth() {
		return minFilingDateMonth;
	}

	public Integer getMinFilingDateYear() {
		return minFilingDateYear;
	}

	public LocalDateTime getMaxFilingDate() {
		return buildDate(maxFilingDateDay, maxFilingDateMonth, maxFilingDateYear, true);
	}

	public Integer getMaxFilingDateDay() {
		return maxFilingDateDay;
	}

	public Integer getMaxFilingDateMonth() {
		return maxFilingDateMonth;
	}

	public Integer getMaxFilingDateYear() {
		return maxFilingDateYear;
	}

	public int getPageNumber() {
		return pageNumber;
	}

	public String getRegistryCode() {
		return registryCode;
	}

	public String getStatus() {
		return status;
	}

	public void setAdmin(Boolean admin) {
		this.admin = admin;
	}

	public void setSearchText(String searchText) {
		this.searchText = searchText;
	}

	public void setPageNumber(int pageNumber) {
		this.pageNumber = pageNumber;
	}

	public void setPageSize(int pageSize) {
		this.pageSize = pageSize;
	}

	public void setMinDocumentDateDay(Integer day) {
		this.minDocumentDateDay = day;
	}

	public void setMinDocumentDateMonth(Integer month) {
		this.minDocumentDateMonth = month;
	}

	public void setMinDocumentDateYear(Integer year) {
		this.minDocumentDateYear = year;
	}

	public void setMaxDocumentDateDay(Integer day) {
		this.maxDocumentDateDay = day;
	}

	public void setMaxDocumentDateMonth(Integer month) {
		this.maxDocumentDateMonth = month;
	}

	public void setMaxDocumentDateYear(Integer year) {
		this.maxDocumentDateYear = year;
	}

	public void setMinFilingDateDay(Integer day) {
		this.minFilingDateDay = day;
	}

	public void setMinFilingDateMonth(Integer month) {
		this.minFilingDateMonth = month;
	}

	public void setMinFilingDateYear(Integer year) {
		this.minFilingDateYear = year;
	}

	public void setMaxFilingDateDay(Integer day) {
		this.maxFilingDateDay = day;
	}

	public void setMaxFilingDateMonth(Integer month) {
		this.maxFilingDateMonth = month;
	}

	public void setMaxFilingDateYear(Integer year) {
		this.maxFilingDateYear = year;
	}

	public void setRegistryCode(String registryCode) {
		this.registryCode = registryCode;
	}

	public void setStatus(String status) {
		this.status = status;
	}

	public List<String> getEntityDormant() {
		return entityDormant;
	}

	public void setEntityDormant(List<String> entityDormant) {
		this.entityDormant = entityDormant;
	}

	public boolean isEntityDormantFilter() {
		return entityDormantFilter;
	}

	public void setEntityDormantFilter(boolean entityDormantFilter) {
		this.entityDormantFilter = entityDormantFilter;
	}

	public List<String> getAccountingStandardsApplied() {
		return accountingStandardsApplied;
	}

	public void setAccountingStandardsApplied(List<String> accountingStandardsApplied) {
		this.accountingStandardsApplied = accountingStandardsApplied;
	}

	public boolean isAccountingStandardsAppliedFilter() {
		return accountingStandardsAppliedFilter;
	}

	public void setAccountingStandardsAppliedFilter(boolean accountingStandardsAppliedFilter) {
		this.accountingStandardsAppliedFilter = accountingStandardsAppliedFilter;
	}

	public List<String> getAccountsStatusAuditedOrUnaudited() {
		return accountsStatusAuditedOrUnaudited;
	}

	public void setAccountsStatusAuditedOrUnaudited(List<String> accountsStatusAuditedOrUnaudited) {
		this.accountsStatusAuditedOrUnaudited = accountsStatusAuditedOrUnaudited;
	}

	public boolean isAccountsStatusAuditedOrUnauditedFilter() {
		return accountsStatusAuditedOrUnauditedFilter;
	}

	public void setAccountsStatusAuditedOrUnauditedFilter(boolean accountsStatusAuditedOrUnauditedFilter) {
		this.accountsStatusAuditedOrUnauditedFilter = accountsStatusAuditedOrUnauditedFilter;
	}

	public List<String> getAccountsType() {
		return accountsType;
	}

	public void setAccountsType(List<String> accountsType) {
		this.accountsType = accountsType;
	}

	public boolean isAccountsTypeFilter() {
		return accountsTypeFilter;
	}

	public void setAccountsTypeFilter(boolean accountsTypeFilter) {
		this.accountsTypeFilter = accountsTypeFilter;
	}

	public List<String> getLegalFormEntity() {
		return legalFormEntity;
	}

	public void setLegalFormEntity(List<String> legalFormEntity) {
		this.legalFormEntity = legalFormEntity;
	}

	public boolean isLegalFormEntityFilter() {
		return legalFormEntityFilter;
	}

	public void setLegalFormEntityFilter(boolean legalFormEntityFilter) {
		this.legalFormEntityFilter = legalFormEntityFilter;
	}
}
