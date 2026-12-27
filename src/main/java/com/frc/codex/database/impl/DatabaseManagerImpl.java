package com.frc.codex.database.impl;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.function.Consumer;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.thymeleaf.util.StringUtils;

import com.frc.codex.clients.companieshouse.LocalArchiveUri;
import com.frc.codex.database.DatabaseManager;
import com.frc.codex.model.AdminFilingStats;
import com.frc.codex.model.Company;
import com.frc.codex.model.ExistingFilingSource;
import com.frc.codex.model.Filing;
import com.frc.codex.model.FilingResultRequest;
import com.frc.codex.model.FilingStatus;
import com.frc.codex.model.GenerationVersioning;
import com.frc.codex.model.ImportCutoffSettings;
import com.frc.codex.model.IndexedFieldStats;
import com.frc.codex.model.LiveCompany;
import com.frc.codex.model.LiveEntityXbrlStats;
import com.frc.codex.model.LocalArchiveFilingUpgrade;
import com.frc.codex.model.LocalArchiveSettings;
import com.frc.codex.model.NewFilingRequest;
import com.frc.codex.model.PreIndexedFiling;
import com.frc.codex.model.RegistryCode;
import com.frc.codex.model.SearchFieldKey;
import com.frc.codex.model.SearchFilingsRequest;
import com.frc.codex.model.StreamEvent;
import com.frc.codex.model.StreamEventsStats;
import com.frc.codex.model.companieshouse.CompaniesHouseArchive;
import com.frc.codex.properties.FilingIndexProperties;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.zaxxer.hikari.HikariDataSource;

import jakarta.annotation.PostConstruct;

@Component
@Profile("application")
public class DatabaseManagerImpl implements AutoCloseable, DatabaseManager {
	private static final int COMPANY_NUMBER_CACHE_SIZE = 1_000;
	private static final long SETTINGS_CACHE_TTL_NANOS = 5_000_000_000L; // 5 seconds
	private static final int STREAM_FETCH_SIZE = 500;
	private static final Logger LOG = LoggerFactory.getLogger(DatabaseManagerImpl.class);
	private static final int MIN_COMPANY_NUMBER_LENGTH = 8; // CRN is 8 characters, LEI is 20 characters
	public static final Calendar TIMEZONE_UTC = Calendar.getInstance(TimeZone.getTimeZone("UTC"));

	private record CachedValue<T>(T value, long expiresAtNanos) {
		boolean isFresh() {
			return System.nanoTime() < expiresAtNanos;
		}
	}

	private final FilingIndexProperties properties;
	private final DataSource readDataSource;
	private final DataSource writeDataSource;
	private final LinkedHashSet<String> companyNumberCache;
	private volatile CachedValue<Boolean> fcaFilingsEnabledCache;
	private volatile CachedValue<Boolean> fullTextSearchEnabledCache;
	private volatile CachedValue<Map<String, Boolean>> searchFieldSettingsCache;
	private volatile CachedValue<LocalArchiveSettings> localArchiveSettingsCache;
	private volatile CachedValue<ImportCutoffSettings> importCutoffSettingsCache;

	public DatabaseManagerImpl(FilingIndexProperties properties) {
		this.properties = properties;
		this.readDataSource = new HikariDataSource(properties.getDatabaseConfig("read"));
		this.writeDataSource = new HikariDataSource(properties.getDatabaseConfig("write"));
		companyNumberCache = new LinkedHashSet<>();
	}

	public void applyFilingResult(FilingResultRequest filingResultRequest) {
		if (filingResultRequest.isMetadataOnly()) {
			applyMetadataOnlyResult(filingResultRequest);
			return;
		}
		try (Connection connection = getInitializedConnection(false)) {
			boolean success = filingResultRequest.isSuccess();
			StringBuilder sqlBuilder = new StringBuilder("UPDATE filings SET " +
					"error = ?, " +
					"logs = ?, " +
					"status = ?, " +
					"filename = ?, " +
					"oim_directory = ?, " +
					"stub_viewer_url = ?, " +
					"company_name = COALESCE(company_name, ?), " +
					"company_number = COALESCE(company_number, ?), " +
					"document_date = COALESCE(document_date, ?), ");
			if (success) {
				sqlBuilder.append("entity_dormant = ?, " +
						"accounting_standards_applied = ?, " +
						"accounts_status_audited_or_unaudited = ?, " +
						"accounts_type = ?, " +
						"legal_form_entity = ?, ");
			}
			sqlBuilder.append("download_time = ?, " +
					"upload_time = ?, " +
					"worker_time = ?, " +
					"generation_arelle_version = ?," +
					"generation_ixbrl_viewer_version = ?," +
					"generation_service_version = ?," +
					"total_processing_time = ?, " +
					"total_uploaded_bytes = ?, " +
					"result_timestamp = CURRENT_TIMESTAMP");
			if (success) {
				sqlBuilder.append(", metadata_indexed_at = CURRENT_TIMESTAMP");
			}
			sqlBuilder.append(" WHERE filing_id = ?");
			PreparedStatement statement = connection.prepareStatement(sqlBuilder.toString());
			int i = 0;
			statement.setString(++i, filingResultRequest.getError());
			statement.setString(++i, filingResultRequest.getLogs());
			statement.setString(++i, filingResultRequest.getStatus().toString());
			statement.setString(++i, filingResultRequest.getFilename());
			if (filingResultRequest.getOimDirectory() == null) {
				statement.setNull(++i, java.sql.Types.VARCHAR);
			} else {
				statement.setString(++i, filingResultRequest.getOimDirectory());
			}
			statement.setString(++i, filingResultRequest.getStubViewerUrl());
			statement.setString(++i, filingResultRequest.getCompanyName());
			statement.setString(++i, filingResultRequest.getCompanyNumber());
			statement.setTimestamp(++i, getTimestamp(filingResultRequest.getDocumentDate()), TIMEZONE_UTC);
			if (success) {
				if (filingResultRequest.getEntityDormant() == null) {
					statement.setNull(++i, java.sql.Types.BOOLEAN);
				} else {
					statement.setBoolean(++i, filingResultRequest.getEntityDormant());
				}
				setNullableString(statement, ++i, filingResultRequest.getAccountingStandardsApplied());
				setNullableString(statement, ++i, filingResultRequest.getAccountsStatusAuditedOrUnaudited());
				setNullableString(statement, ++i, filingResultRequest.getAccountsType());
				setNullableString(statement, ++i, filingResultRequest.getLegalFormEntity());
			}
			statement.setDouble(++i, filingResultRequest.getDownloadTime());
			statement.setDouble(++i, filingResultRequest.getUploadTime());
			statement.setDouble(++i, filingResultRequest.getWorkerTime());
			if (filingResultRequest.getGenerationVersioning() == null) {
				statement.setNull(++i, java.sql.Types.VARCHAR);
				statement.setNull(++i, java.sql.Types.VARCHAR);
				statement.setNull(++i, java.sql.Types.VARCHAR);
			} else {
				statement.setString(++i, filingResultRequest.getGenerationVersioning().getArelleVersion());
				statement.setString(++i, filingResultRequest.getGenerationVersioning().getViewerVersion());
				statement.setString(++i, filingResultRequest.getGenerationVersioning().getServiceVersion());
			}
			statement.setDouble(++i, filingResultRequest.getTotalProcessingTime());
			statement.setLong(++i, filingResultRequest.getTotalUploadedBytes());
			statement.setObject(++i, filingResultRequest.getFilingId());

			int affectedRows = statement.executeUpdate();
			if (affectedRows == 0) {
				throw new SQLException("Updating filing result failed, no rows affected.");
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public boolean checkCompaniesLimit(int limit) {
		if (limit >= 0 && getIncompleteCompaniesCount() >= limit) {
			LOG.info("Reached limit of {} incomplete companies.", limit);
			return true;
		}
		return false;
	}

	public boolean checkRegistryLimit(RegistryCode registryCode, int limit) {
		if (limit >= 0 && getRegistryCount(registryCode) >= limit) {
			LOG.info("Reached limit of {} filings for registry {}.", limit, registryCode);
			return true;
		}
		return false;
	}

	public boolean companiesHouseArchiveExists(String filename) {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT filename FROM ch_archives " +
					"WHERE filename = ? " +
					"LIMIT 1";
			PreparedStatement statement = connection.prepareStatement(sql);
			statement.setObject(1, filename);
			ResultSet resultSet = statement.executeQuery();
			return resultSet.next();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public String createCompaniesHouseArchive(CompaniesHouseArchive archive) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "INSERT INTO ch_archives " +
					"(filename, uri, archive_type) " +
					"VALUES (?, ?, ?)";
			PreparedStatement statement = connection.prepareStatement(sql);
			int i = 0;
			statement.setString(++i, archive.getFilename());
			statement.setString(++i, archive.getUri().toString());
			statement.setString(++i, archive.getArchiveType());
			int affectedRows = statement.executeUpdate();
			if (affectedRows == 0) {
				throw new SQLException("Creating filing failed, no rows affected.");
			}
			connection.commit();
			return archive.getFilename();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public UUID createFiling(NewFilingRequest newFilingRequest) {
		UUID filingId;
		try (Connection connection = getInitializedConnection(false)) {
			if (RegistryCode.FCA.getCode().equalsIgnoreCase(newFilingRequest.getRegistryCode())
					&& !isFcaFilingsEnabled(connection)) {
				throw new IllegalStateException("Cannot create FCA filing while FCA filings are disabled.");
			}
			ImportCutoffSettings cutoffSettings = getImportCutoffSettings(connection);
			if (cutoffSettings.isExcluded(newFilingRequest)) {
				throw new IllegalStateException("Cannot create filing before the configured import cutoff date.");
			}
			String sql = "INSERT INTO filings " +
					"(status, registry_code, format, download_url, external_filing_id, external_view_url, document_date, filing_date, stream_timepoint, company_name, company_number) " +
					"VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ? ,?)";
			PreparedStatement statement = connection.prepareStatement(sql, PreparedStatement.RETURN_GENERATED_KEYS);
			int i = 0;
			statement.setString(++i, FilingStatus.PENDING.toString());
			statement.setString(++i, newFilingRequest.getRegistryCode());
			statement.setString(++i, newFilingRequest.getFormat());
			statement.setString(++i, newFilingRequest.getDownloadUrl());
			statement.setString(++i, newFilingRequest.getExternalFilingId());
			statement.setString(++i, newFilingRequest.getExternalViewUrl());
			statement.setTimestamp(++i, getTimestamp(newFilingRequest.getDocumentDate()), TIMEZONE_UTC);
			statement.setTimestamp(++i, getTimestamp(newFilingRequest.getFilingDate()), TIMEZONE_UTC);
			if (newFilingRequest.getStreamTimepoint() == null) {
				statement.setNull(++i, java.sql.Types.BIGINT);
			} else {
				statement.setLong(++i, newFilingRequest.getStreamTimepoint());
			}
			statement.setString(++i, newFilingRequest.getCompanyName());
			statement.setString(++i, newFilingRequest.getCompanyNumber());

			int affectedRows = statement.executeUpdate();
			if (affectedRows == 0) {
				throw new SQLException("Creating filing failed, no rows affected.");
			}
			connection.commit();
			try (ResultSet generatedKeys = statement.getGeneratedKeys()) {
				if (generatedKeys.next()) {
					filingId = UUID.fromString(generatedKeys.getString("filing_id"));
				} else {
					throw new SQLException("Creating filing failed, no ID obtained.");
				}
			}
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
		return filingId;
	}

	public Set<String> findExistingFilingCompanyDocumentKeys(
			RegistryCode registryCode,
			Collection<String> companyNumbers
	) {
		return findExistingFilingSourcesByCompanyDocumentKey(registryCode, companyNumbers).keySet();
	}

	public Map<String, ExistingFilingSource> findExistingFilingSourcesByCompanyDocumentKey(
			RegistryCode registryCode,
			Collection<String> companyNumbers
	) {
		if (registryCode == null || companyNumbers == null || companyNumbers.isEmpty()) {
			return Map.of();
		}
		Map<String, ExistingFilingSource> sources = new HashMap<>();
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT filing_id, company_number, document_date, download_url, " +
					"metadata_indexed_at, full_text_indexed_at " +
					"FROM filings " +
					"WHERE registry_code = ? " +
					"AND company_number = ANY(?) " +
					"AND document_date IS NOT NULL " +
					"AND status != ?";
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				statement.setString(1, registryCode.getCode());
				java.sql.Array pgArray = connection.createArrayOf("varchar", companyNumbers.toArray(new String[0]));
				statement.setArray(2, pgArray);
				statement.setString(3, FilingStatus.DELETED.toString());
				try (ResultSet rs = statement.executeQuery()) {
					while (rs.next()) {
						String companyNumber = rs.getString("company_number");
						Timestamp docTs = rs.getTimestamp("document_date", TIMEZONE_UTC);
						if (companyNumber == null || docTs == null) {
							continue;
						}
						LocalDate docDate = docTs.toInstant().atZone(ZoneOffset.UTC).toLocalDate();
						String key = companyNumber + "|" + docDate;
						boolean isLocal = LocalArchiveUri.isLocalArchiveUri(rs.getString("download_url"));
						ExistingFilingSource previous = sources.get(key);
						if (previous != null) {
							sources.put(key, new ExistingFilingSource(
									null,
									previous.localArchive() || isLocal,
									false,
									false,
									true
							));
						} else {
							UUID filingId = UUID.fromString(rs.getString("filing_id"));
							boolean needsMetadata = rs.getTimestamp("metadata_indexed_at") == null;
							boolean needsFullText = rs.getTimestamp("full_text_indexed_at") == null;
							sources.put(key, new ExistingFilingSource(
									filingId,
									isLocal,
									needsMetadata,
									needsFullText,
									false
							));
						}
					}
				}
			}
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
		return sources;
	}

	public int upgradeFilingsToLocalArchive(List<LocalArchiveFilingUpgrade> upgrades) {
		if (upgrades == null || upgrades.isEmpty()) {
			return 0;
		}
		List<LocalArchiveFilingUpgrade> simpleUpgrades = new ArrayList<>();
		List<LocalArchiveFilingUpgrade> metadataUpgrades = new ArrayList<>();
		for (LocalArchiveFilingUpgrade upgrade : upgrades) {
			if (upgrade == null || upgrade.filingId() == null) {
				continue;
			}
			if (upgrade.backfillMetadata()) {
				metadataUpgrades.add(upgrade);
			} else {
				simpleUpgrades.add(upgrade);
			}
		}
		if (simpleUpgrades.isEmpty() && metadataUpgrades.isEmpty()) {
			return 0;
		}
		int updatedTotal = 0;
		try (Connection connection = getInitializedConnection(false)) {
			if (!simpleUpgrades.isEmpty()) {
				String sql = "UPDATE filings SET " +
						"download_url = ?, " +
						"external_view_url = ?, " +
						"format = ?, " +
						"company_name = COALESCE(NULLIF(company_name, ''), ?) " +
						"WHERE filing_id = ? " +
						"AND status != ? " +
						"AND download_url NOT LIKE 'local-archive://%'";
				try (PreparedStatement statement = connection.prepareStatement(sql)) {
					for (LocalArchiveFilingUpgrade u : simpleUpgrades) {
						int i = 0;
						statement.setString(++i, u.downloadUrl());
						statement.setString(++i, u.externalViewUrl());
						statement.setString(++i, u.format());
						setNullableString(statement, ++i, u.companyName());
						statement.setObject(++i, u.filingId());
						statement.setString(++i, FilingStatus.DELETED.toString());
						statement.addBatch();
					}
					updatedTotal += sumBatchUpdateCounts(statement.executeBatch());
				}
			}
			if (!metadataUpgrades.isEmpty()) {
				String sql = "UPDATE filings SET " +
						"download_url = ?, " +
						"external_view_url = ?, " +
						"format = ?, " +
						"company_name = COALESCE(NULLIF(company_name, ''), ?), " +
						"entity_dormant = CASE WHEN metadata_indexed_at IS NULL THEN ? ELSE entity_dormant END, " +
						"accounting_standards_applied = CASE WHEN metadata_indexed_at IS NULL THEN ? ELSE accounting_standards_applied END, " +
						"accounts_status_audited_or_unaudited = CASE WHEN metadata_indexed_at IS NULL THEN ? ELSE accounts_status_audited_or_unaudited END, " +
						"accounts_type = CASE WHEN metadata_indexed_at IS NULL THEN ? ELSE accounts_type END, " +
						"legal_form_entity = CASE WHEN metadata_indexed_at IS NULL THEN ? ELSE legal_form_entity END, " +
						"metadata_indexed_at = COALESCE(metadata_indexed_at, CURRENT_TIMESTAMP) " +
						"WHERE filing_id = ? " +
						"AND status != ? " +
						"AND download_url NOT LIKE 'local-archive://%'";
				try (PreparedStatement statement = connection.prepareStatement(sql)) {
					for (LocalArchiveFilingUpgrade u : metadataUpgrades) {
						int i = 0;
						statement.setString(++i, u.downloadUrl());
						statement.setString(++i, u.externalViewUrl());
						statement.setString(++i, u.format());
						setNullableString(statement, ++i, u.companyName());
						if (u.entityDormant() == null) {
							statement.setNull(++i, java.sql.Types.BOOLEAN);
						} else {
							statement.setBoolean(++i, u.entityDormant());
						}
						setNullableString(statement, ++i, u.accountingStandardsApplied());
						setNullableString(statement, ++i, u.accountsStatusAuditedOrUnaudited());
						setNullableString(statement, ++i, u.accountsType());
						setNullableString(statement, ++i, u.legalFormEntity());
						statement.setObject(++i, u.filingId());
						statement.setString(++i, FilingStatus.DELETED.toString());
						statement.addBatch();
					}
					updatedTotal += sumBatchUpdateCounts(statement.executeBatch());
				}
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
		return updatedTotal;
	}

	private static int sumBatchUpdateCounts(int[] counts) {
		int total = 0;
		for (int count : counts) {
			if (count > 0) {
				total += count;
			} else if (count == java.sql.Statement.SUCCESS_NO_INFO) {
				total += 1;
			}
		}
		return total;
	}

	public List<Filing> createPreIndexedFilings(List<PreIndexedFiling> filings) {
		if (filings == null || filings.isEmpty()) {
			return List.of();
		}
		List<Filing> created = new ArrayList<>(filings.size());
		try (Connection connection = getInitializedConnection(false)) {
			ImportCutoffSettings cutoffSettings = getImportCutoffSettings(connection);
			boolean fcaEnabled = isFcaFilingsEnabled(connection);
			String sql = "INSERT INTO filings " +
					"(filing_id, status, registry_code, format, download_url, external_filing_id, external_view_url, " +
					"document_date, filing_date, stream_timepoint, company_name, company_number, " +
					"entity_dormant, accounting_standards_applied, accounts_status_audited_or_unaudited, " +
					"accounts_type, legal_form_entity, metadata_indexed_at) " +
					"VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)";
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				for (PreIndexedFiling item : filings) {
					NewFilingRequest req = item.request();
					if (RegistryCode.FCA.getCode().equalsIgnoreCase(req.getRegistryCode()) && !fcaEnabled) {
						continue;
					}
					if (cutoffSettings != null && cutoffSettings.isExcluded(req)) {
						continue;
					}
					UUID filingId = UUID.randomUUID();
					int i = 0;
					statement.setObject(++i, filingId);
					statement.setString(++i, FilingStatus.PENDING.toString());
					statement.setString(++i, req.getRegistryCode());
					statement.setString(++i, req.getFormat());
					statement.setString(++i, req.getDownloadUrl());
					statement.setString(++i, req.getExternalFilingId());
					statement.setString(++i, req.getExternalViewUrl());
					statement.setTimestamp(++i, getTimestamp(req.getDocumentDate()), TIMEZONE_UTC);
					statement.setTimestamp(++i, getTimestamp(req.getFilingDate()), TIMEZONE_UTC);
					if (req.getStreamTimepoint() == null) {
						statement.setNull(++i, java.sql.Types.BIGINT);
					} else {
						statement.setLong(++i, req.getStreamTimepoint());
					}
					statement.setString(++i, req.getCompanyName());
					statement.setString(++i, req.getCompanyNumber());
					if (item.entityDormant() == null) {
						statement.setNull(++i, java.sql.Types.BOOLEAN);
					} else {
						statement.setBoolean(++i, item.entityDormant());
					}
					statement.setString(++i, item.accountingStandardsApplied());
					statement.setString(++i, item.accountsStatusAuditedOrUnaudited());
					statement.setString(++i, item.accountsType());
					statement.setString(++i, item.legalFormEntity());
					statement.addBatch();

					created.add(Filing.builder()
							.filingId(filingId.toString())
							.status(FilingStatus.PENDING.toString())
							.registryCode(req.getRegistryCode())
							.format(req.getFormat())
							.downloadUrl(req.getDownloadUrl())
							.externalFilingId(req.getExternalFilingId())
							.externalViewUrl(req.getExternalViewUrl())
							.documentDate(req.getDocumentDate())
							.filingDate(req.getFilingDate())
							.streamTimepoint(req.getStreamTimepoint())
							.companyName(req.getCompanyName())
							.companyNumber(req.getCompanyNumber())
							.entityDormant(item.entityDormant())
							.accountingStandardsApplied(item.accountingStandardsApplied())
							.accountsStatusAuditedOrUnaudited(item.accountsStatusAuditedOrUnaudited())
							.accountsType(item.accountsType())
							.legalFormEntity(item.legalFormEntity())
							.build());
				}
				if (!created.isEmpty()) {
					statement.executeBatch();
				}
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
		return created;
	}

	public UUID createStreamEvent(long timepoint, String json) {
		UUID streamEventId = null;
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "INSERT INTO stream_events (timepoint, json) VALUES (?, ?) " +
					"ON CONFLICT (timepoint) DO NOTHING " +
					"RETURNING stream_event_id;";
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				int i = 0;
				statement.setLong(++i, timepoint);
				statement.setObject(++i, json);
				try (ResultSet resultSet = statement.executeQuery()) {
					if (resultSet.next()) {
						streamEventId = UUID.fromString(resultSet.getString("stream_event_id"));
					}
				}
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
		return streamEventId;
	}

	@Override
	public void createStreamEvents(List<Map.Entry<Long, String>> events) {
		if (events == null || events.isEmpty()) {
			return;
		}
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "INSERT INTO stream_events (timepoint, json) VALUES (?, ?) " +
					"ON CONFLICT (timepoint) DO NOTHING";
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				for (Map.Entry<Long, String> event : events) {
					statement.setLong(1, event.getKey());
					statement.setString(2, event.getValue());
					statement.addBatch();
				}
				statement.executeBatch();
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public void deleteStreamEvent(UUID streamEventId) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "DELETE FROM stream_events WHERE stream_event_id = ?;";
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				statement.setObject(1, streamEventId);
				int affectedRows = statement.executeUpdate();
				if (affectedRows == 0) {
					throw new SQLException("Deleting stream event failed, no rows affected.");
				}
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public void deleteStreamEvents(Collection<UUID> streamEventIds) {
		if (streamEventIds == null || streamEventIds.isEmpty()) {
			return;
		}
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "DELETE FROM stream_events WHERE stream_event_id = ANY(?)";
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				java.sql.Array pgArray = connection.createArrayOf("uuid", streamEventIds.toArray(new UUID[0]));
				statement.setArray(1, pgArray);
				statement.executeUpdate();
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public boolean filingExists(String registryCode, String externalFilingId) {
		return getFilingId(registryCode, externalFilingId) != null;
	}

	public UUID getFilingId(String registryCode, String externalFilingId) {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT filing_id FROM filings " +
					"WHERE registry_code = ? " +
					"AND external_filing_id = ? " +
					"LIMIT 1";
			PreparedStatement statement = connection.prepareStatement(sql);
			int i = 0;
			statement.setObject(++i, registryCode);
			statement.setObject(++i, externalFilingId);
			ResultSet resultSet = statement.executeQuery();
			UUID filingId = null;
			if (resultSet.next()) {
				filingId = UUID.fromString(resultSet.getString(1));
			}
			return filingId;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public Filing getFiling(UUID filingId) {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT * FROM filings WHERE filing_id = ?";
			PreparedStatement statement = connection.prepareStatement(sql);
			statement.setObject(1, filingId);
			ResultSet resultSet = statement.executeQuery();
			List<Filing> filings = getFilings(resultSet);
			if (filings.isEmpty()) {
				return null;
			}
			return filings.get(0);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public Filing getFiling(String companyNumber, LocalDate filingDate) {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT * FROM filings " +
					"WHERE company_number = ? " +
					"AND document_date = ? " +
					"ORDER BY filing_date DESC " +
					"LIMIT 1";
			PreparedStatement statement = connection.prepareStatement(sql);
			int i = 0;
			statement.setObject(++i, companyNumber);
			statement.setObject(++i, filingDate);
			ResultSet resultSet = statement.executeQuery();
			List<Filing> filings = getFilings(resultSet);
			if (filings.isEmpty()) {
				return null;
			}
			return filings.get(0);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public Instant getLastStreamEventReceivedDate() {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT last_received_date FROM stream_receipts WHERE id = 1";
			PreparedStatement statement = connection.prepareStatement(sql);
			ResultSet resultSet = statement.executeQuery();
			if (!resultSet.next()) {
				return null;
			}
			Timestamp lastReceivedDate = resultSet.getTimestamp(1);
			return lastReceivedDate == null ? null : lastReceivedDate.toInstant();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public LocalDateTime getLatestFcaFilingDate(LocalDateTime defaultDate) {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT MAX(filing_date) FROM filings WHERE registry_code = 'FCA'";
			PreparedStatement statement = connection.prepareStatement(sql);
			ResultSet resultSet = statement.executeQuery();
			LocalDateTime result = null;
			if (resultSet.next()) {
				result = getLocalDateTime(resultSet.getTimestamp(1));
			}
			if (result == null) {
				return defaultDate;
			}
			return result;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public LocalDateTime getLatestStreamDiscoveredDate() {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT MAX(discovered_date) FROM filings WHERE stream_timepoint IS NOT NULL";
			PreparedStatement statement = connection.prepareStatement(sql);
			ResultSet resultSet = statement.executeQuery();
			LocalDateTime result = null;
			if (resultSet.next()) {
				result = getLocalDateTime(resultSet.getTimestamp(1));
			}
			return result;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	private Long getLatestFilingTimepoint() {
		try (Connection connection = getInitializedConnection(true)) {
			PreparedStatement statement = connection.prepareStatement(
					"SELECT MAX(stream_timepoint) FROM filings"
			);
			ResultSet resultSet = statement.executeQuery();
			if (resultSet.next()) {
				long timepoint = resultSet.getLong(1);
				if (!resultSet.wasNull()) {
					return timepoint;
				}
			}
			return null;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	private Long getLatestStreamEventTimepoint() {
		try (Connection connection = getInitializedConnection(true)) {
			PreparedStatement statement = connection.prepareStatement(
					"SELECT MAX(timepoint) FROM stream_events"
			);
			ResultSet resultSet = statement.executeQuery();
			if (resultSet.next()) {
				long timepoint = resultSet.getLong(1);
				if (!resultSet.wasNull()) {
					return timepoint;
				}
			}
			return null;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public Long getLatestStreamTimepoint(Long defaultTimepoint) {
		Long streamEventTimepoint = getLatestStreamEventTimepoint();
		Long filingTimepoint = getLatestFilingTimepoint();
		if (streamEventTimepoint != null && (filingTimepoint == null || streamEventTimepoint >= filingTimepoint)) {
			LOG.info("Using latest stream event timepoint: {}", streamEventTimepoint);
			return streamEventTimepoint;
		}
		if (filingTimepoint != null) {
			LOG.info("Using latest filing timepoint: {}", filingTimepoint);
			return filingTimepoint;
		}
		return defaultTimepoint;
	}

	public List<Filing> getFilingsByStatus(FilingStatus status) {
		return getFilingsByStatusInternal(status, null, null);
	}

	@Override
	public List<Filing> getFilingsByStatus(FilingStatus status, int limit) {
		if (limit <= 0) {
			return List.of();
		}
		return getFilingsByStatusInternal(status, null, limit);
	}

	public List<Filing> getFilingsByStatus(FilingStatus status, RegistryCode registryCode) {
		return getFilingsByStatusInternal(status, registryCode, null);
	}

	@Override
	public List<Filing> getFilingsByStatus(FilingStatus status, RegistryCode registryCode, int limit) {
		if (limit <= 0) {
			return List.of();
		}
		return getFilingsByStatusInternal(status, registryCode, limit);
	}

	private List<Filing> getFilingsByStatusInternal(FilingStatus status, RegistryCode registryCode, Integer limit) {
		try (Connection connection = getInitializedConnection(true)) {
			List<String> conditions = new ArrayList<>();
			List<Object> parameters = new ArrayList<>();
			conditions.add("status = ?");
			parameters.add(status.toString());
			if (registryCode != null) {
				conditions.add("registry_code = ?");
				parameters.add(registryCode.getCode());
			} else if (!isFcaFilingsEnabled(connection)) {
				conditions.add("registry_code != ?");
				parameters.add(RegistryCode.FCA.getCode());
			}
			appendCutoffConditions(getImportCutoffSettings(connection), conditions, parameters);
			StringBuilder sql = new StringBuilder("SELECT * FROM filings WHERE ")
					.append(String.join(" AND ", conditions));
			if (limit != null) {
				sql.append(" LIMIT ?");
				parameters.add(limit);
			}
			PreparedStatement statement = connection.prepareStatement(sql.toString());
			bindParameters(statement, parameters);
			ResultSet resultSet = statement.executeQuery();
			return getFilings(resultSet);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public Map<FilingStatus, Long> getFilingCountsByStatus() {
		Map<FilingStatus, Long> counts = new EnumMap<>(FilingStatus.class);
		for (FilingStatus status : FilingStatus.values()) {
			counts.put(status, 0L);
		}
		try (Connection connection = getInitializedConnection(true)) {
			List<String> conditions = new ArrayList<>();
			List<Object> parameters = new ArrayList<>();
			if (!isFcaFilingsEnabled(connection)) {
				conditions.add("registry_code != ?");
				parameters.add(RegistryCode.FCA.getCode());
			}
			appendCutoffConditions(getImportCutoffSettings(connection), conditions, parameters);
			StringBuilder sql = new StringBuilder("SELECT status, COUNT(*) AS filing_count FROM filings");
			if (!conditions.isEmpty()) {
				sql.append(" WHERE ").append(String.join(" AND ", conditions));
			}
			sql.append(" GROUP BY status");
			PreparedStatement statement = connection.prepareStatement(sql.toString());
			bindParameters(statement, parameters);
			ResultSet resultSet = statement.executeQuery();
			while (resultSet.next()) {
				String rawStatus = resultSet.getString("status");
				long count = resultSet.getLong("filing_count");
				for (FilingStatus status : FilingStatus.values()) {
					if (status.toString().equalsIgnoreCase(rawStatus)) {
						counts.put(status, count);
						break;
					}
				}
			}
			return counts;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public List<Filing> getFilingsByIds(List<UUID> filingIds) {
		if (filingIds == null || filingIds.isEmpty()) {
			return List.of();
		}
		try (Connection connection = getInitializedConnection(true)) {
			String placeholders = String.join(", ", filingIds.stream().map(id -> "?").toList());
			List<String> conditions = new ArrayList<>();
			List<Object> parameters = new ArrayList<>();
			conditions.add("filing_id IN (" + placeholders + ")");
			parameters.addAll(filingIds);
			if (!isFcaFilingsEnabled(connection)) {
				conditions.add("registry_code != ?");
				parameters.add(RegistryCode.FCA.getCode());
			}
			appendCutoffConditions(getImportCutoffSettings(connection), conditions, parameters);
			String sql = "SELECT * FROM filings WHERE " + String.join(" AND ", conditions);
			PreparedStatement statement = connection.prepareStatement(sql);
			bindParameters(statement, parameters);
			ResultSet resultSet = statement.executeQuery();
			List<Filing> fetched = getFilings(resultSet);
			Map<UUID, Filing> byId = new LinkedHashMap<>();
			for (Filing filing : fetched) {
				byId.put(filing.getFilingId(), filing);
			}
			List<Filing> ordered = new ArrayList<>(filingIds.size());
			for (UUID id : filingIds) {
				Filing filing = byId.get(id);
				if (filing != null) {
					ordered.add(filing);
				}
			}
			return ordered;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public long getIncompleteCompaniesCount() {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT COUNT(*) FROM companies WHERE completed_date IS NULL";
			PreparedStatement statement = connection.prepareStatement(sql);
			ResultSet resultSet = statement.executeQuery();
			resultSet.next();
			return resultSet.getLong(1);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public long getRegistryCount(RegistryCode registryCode) {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT COUNT(*) FROM filings WHERE registry_code = ?";
			PreparedStatement statement = connection.prepareStatement(sql);
			statement.setString(1, registryCode.getCode());
			ResultSet resultSet = statement.executeQuery();
			resultSet.next();
			return resultSet.getLong(1);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public List<StreamEvent> getStreamEvents(long limit) {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT * FROM stream_events ORDER BY timepoint LIMIT ?;";
			PreparedStatement statement = connection.prepareStatement(sql);
			statement.setLong(1, limit);
			ResultSet resultSet = statement.executeQuery();
			return getStreamEvents(resultSet);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public StreamEventsStats getStreamEventsStats() {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = """
					SELECT
						COUNT(*),
						COALESCE(EXTRACT(EPOCH FROM (CURRENT_TIMESTAMP - MIN(created_date)))::BIGINT, 0)
					FROM stream_events;""";
			PreparedStatement statement = connection.prepareStatement(sql);
			ResultSet resultSet = statement.executeQuery();
			resultSet.next();
			return new StreamEventsStats(
					resultSet.getLong(1),
					resultSet.getLong(2)
			);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	@PostConstruct
	public void postConstruct() {
		migrate();
		String seedScriptPath = properties.dbSeedScriptPath();
		if (seedScriptPath != null) {
			LOG.info("Seeding database with script: {}", seedScriptPath);
			try (Connection connection = getInitializedConnection(false)) {
				String sql = Files.readString(Path.of(seedScriptPath));
				PreparedStatement statement = connection.prepareStatement(sql);
				statement.execute();
				connection.commit();
			} catch (IOException | SQLException e) {
				throw new RuntimeException(e);
			}
		}
	}

	private Connection getInitializedConnection(boolean readOnly) throws SQLException {
		DataSource dataSource = readOnly ? readDataSource : writeDataSource;
		return dataSource.getConnection();
	}

	public void updateLastStreamEventReceivedDate(Instant receivedDate) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = """
					INSERT INTO stream_receipts (id, last_received_date) VALUES (1, ?)
					ON CONFLICT (id) DO UPDATE SET last_received_date = EXCLUDED.last_received_date;""";
			PreparedStatement statement = connection.prepareStatement(sql);
			statement.setTimestamp(1, Timestamp.from(receivedDate));
			statement.executeUpdate();
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public void updateFilingStatus(UUID filingId, String status) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "UPDATE filings SET status = ? WHERE filing_id = ?";
			PreparedStatement statement = connection.prepareStatement(sql);
			statement.setString(1, status);
			statement.setObject(2, filingId);

			int affectedRows = statement.executeUpdate();
			if (affectedRows == 0) {
				throw new SQLException("Updating filing status failed, no rows affected.");
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public ImmutableSet<String> getCompaniesCompanyNumbers() {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT company_number FROM companies";
			PreparedStatement statement = connection.prepareStatement(sql);
			ResultSet resultSet = statement.executeQuery();
			ImmutableSet.Builder<String> results = ImmutableSet.builder();
			while (resultSet.next()) {
				results.add(resultSet.getString("company_number"));
			}
			return results.build();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public void createCompany(Company company) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "INSERT INTO companies " +
					"(company_number, completed_date, company_name) " +
					"VALUES (?, ?, ?)";
			PreparedStatement statement = connection.prepareStatement(sql);
			int i = 0;
			statement.setString(++i, company.getCompanyNumber());
			statement.setTimestamp(++i, company.getCompletedDate());
			statement.setString(++i, company.getCompanyName());

			int affectedRows = statement.executeUpdate();
			if (affectedRows == 0) {
				throw new SQLException("Creating filing failed, no rows affected.");
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public void updateCompany(Company company) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "UPDATE companies " +
					"SET completed_date = COALESCE(?, completed_date), " +
					"company_name = COALESCE(?, company_name) " +
					"WHERE company_number = ?";
			PreparedStatement statement = connection.prepareStatement(sql);
			int i = 0;
			statement.setTimestamp(++i, company.getCompletedDate());
			statement.setString(++i, company.getCompanyName());
			statement.setString(++i, company.getCompanyNumber());

			int affectedRows = statement.executeUpdate();
			if (affectedRows == 0) {
				throw new SQLException("Creating filing failed, no rows affected.");
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public void upsertLiveCompanies(List<LiveCompany> companies) {
		if (companies == null || companies.isEmpty()) {
			return;
		}
		String sql = "INSERT INTO ch_live_companies (" +
				"company_number, company_name, company_status, company_category, " +
				"accounts_category, accounts_last_made_up_date, incorporation_date, snapshot_date" +
				") VALUES (?, ?, ?, ?, ?, ?, ?, ?) " +
				"ON CONFLICT (company_number) DO UPDATE SET " +
				"company_name = EXCLUDED.company_name, " +
				"company_status = EXCLUDED.company_status, " +
				"company_category = EXCLUDED.company_category, " +
				"accounts_category = EXCLUDED.accounts_category, " +
				"accounts_last_made_up_date = EXCLUDED.accounts_last_made_up_date, " +
				"incorporation_date = EXCLUDED.incorporation_date, " +
				"snapshot_date = EXCLUDED.snapshot_date";
		try (Connection connection = getInitializedConnection(false);
				PreparedStatement statement = connection.prepareStatement(sql)) {
			for (LiveCompany company : companies) {
				int i = 0;
				statement.setString(++i, company.companyNumber());
				statement.setString(++i, company.companyName());
				statement.setString(++i, company.companyStatus());
				statement.setString(++i, company.companyCategory());
				statement.setString(++i, company.accountsCategory());
				if (company.accountsLastMadeUpDate() != null) {
					statement.setDate(++i, java.sql.Date.valueOf(company.accountsLastMadeUpDate()));
				} else {
					statement.setNull(++i, java.sql.Types.DATE);
				}
				if (company.incorporationDate() != null) {
					statement.setDate(++i, java.sql.Date.valueOf(company.incorporationDate()));
				} else {
					statement.setNull(++i, java.sql.Types.DATE);
				}
				statement.setDate(++i, java.sql.Date.valueOf(company.snapshotDate()));
				statement.addBatch();
			}
			statement.executeBatch();
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public int queueLiveCompaniesForIndexing(int maxToQueue, ImportCutoffSettings cutoffSettings) {
		if (maxToQueue <= 0) {
			return 0;
		}
		boolean cutoffActive = cutoffSettings != null && cutoffSettings.isActive();
		StringBuilder sql = new StringBuilder(
				"WITH latest AS (SELECT MAX(snapshot_date) AS snapshot_date FROM ch_live_companies) " +
				"INSERT INTO companies (company_number, company_name) " +
				"SELECT l.company_number, l.company_name " +
				"FROM ch_live_companies l " +
				"JOIN latest ON l.snapshot_date = latest.snapshot_date " +
				"WHERE l.accounts_last_made_up_date IS NOT NULL "
		);
		if (cutoffActive) {
			sql.append("AND l.accounts_last_made_up_date >= ? ");
		}
		sql.append(
				"AND NOT EXISTS (SELECT 1 FROM companies c WHERE c.company_number = l.company_number) " +
				"ORDER BY l.accounts_last_made_up_date DESC, l.company_number ASC " +
				"LIMIT ? " +
				"ON CONFLICT (company_number) DO NOTHING"
		);
		try (Connection connection = getInitializedConnection(false);
				PreparedStatement statement = connection.prepareStatement(sql.toString())) {
			int i = 0;
			if (cutoffActive) {
				statement.setDate(++i, java.sql.Date.valueOf(cutoffSettings.cutoffDate()));
			}
			statement.setInt(++i, maxToQueue);
			int inserted = statement.executeUpdate();
			connection.commit();
			return inserted;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public LiveEntityXbrlStats getLiveEntityXbrlStats() {
		try (Connection connection = getInitializedConnection(true)) {
			ImportCutoffSettings cutoffSettings = getImportCutoffSettings(connection);
			boolean cutoffActive = cutoffSettings != null && cutoffSettings.isActive();

			StringBuilder filingCutoffClause = new StringBuilder();
			if (cutoffActive) {
				if (cutoffSettings.applyToDocumentDate()) {
					filingCutoffClause.append(" AND (filing_date IS NULL OR filing_date >= ?) AND (document_date IS NULL OR document_date >= ?) ");
				} else {
					filingCutoffClause.append(" AND (filing_date IS NULL OR filing_date >= ?) ");
				}
			}

			String liveWithinCutoffExpr = cutoffActive
					? "l.accounts_last_made_up_date >= ?"
					: "l.accounts_last_made_up_date IS NOT NULL";

			String sql = "WITH latest AS (SELECT MAX(snapshot_date) AS snapshot_date FROM ch_live_companies), " +
					"xbrl_companies AS (" +
					"SELECT DISTINCT company_number FROM filings " +
					"WHERE registry_code = ? AND status != ? AND company_number IS NOT NULL" +
					filingCutoffClause +
					") " +
					"SELECT " +
					"latest.snapshot_date AS latest_snapshot_date, " +
					"COUNT(*) AS total_live, " +
					"COUNT(*) FILTER (WHERE l.accounts_last_made_up_date IS NOT NULL) AS with_accounts, " +
					"COUNT(*) FILTER (WHERE " + liveWithinCutoffExpr + ") AS within_cutoff, " +
					"COUNT(*) FILTER (WHERE " + liveWithinCutoffExpr + " AND x.company_number IS NOT NULL) AS with_xbrl_within_cutoff " +
					"FROM latest " +
					"JOIN ch_live_companies l ON l.snapshot_date = latest.snapshot_date " +
					"LEFT JOIN xbrl_companies x ON x.company_number = l.company_number " +
					"GROUP BY latest.snapshot_date";

			List<Object> params = new ArrayList<>();
			params.add(RegistryCode.COMPANIES_HOUSE.getCode());
			params.add(FilingStatus.DELETED.toString());
			if (cutoffActive) {
				LocalDateTime cutoffStart = cutoffSettings.cutoffStartOfDay();
				params.add(cutoffStart);
				if (cutoffSettings.applyToDocumentDate()) {
					params.add(cutoffStart);
				}
				java.sql.Date cutoffSqlDate = java.sql.Date.valueOf(cutoffSettings.cutoffDate());
				params.add(cutoffSqlDate);
				params.add(cutoffSqlDate);
			}

			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				bindParameters(statement, params);
				try (ResultSet rs = statement.executeQuery()) {
					if (!rs.next()) {
						return LiveEntityXbrlStats.empty();
					}
					java.sql.Date snapshotSqlDate = rs.getDate("latest_snapshot_date");
					return new LiveEntityXbrlStats(
							snapshotSqlDate != null ? snapshotSqlDate.toLocalDate() : null,
							rs.getLong("total_live"),
							rs.getLong("with_accounts"),
							rs.getLong("within_cutoff"),
							rs.getLong("with_xbrl_within_cutoff")
					);
				}
			}
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public String getCompanyName(String companyNumber) {
		if (companyNumber == null || companyNumber.isEmpty()) {
			return null;
		}
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT company_name FROM companies " +
					"WHERE company_number = ? " +
					"AND company_name IS NOT NULL " +
					"LIMIT 1";
			PreparedStatement statement = connection.prepareStatement(sql);
			statement.setString(1, companyNumber);
			try (ResultSet resultSet = statement.executeQuery()) {
				if (resultSet.next()) {
					return resultSet.getString(1);
				}
			}
			return null;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public List<Company> getIncompleteCompanies(int limit) {
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT * FROM companies " +
					"WHERE completed_date IS NULL " +
					"ORDER BY discovered_date " +
					"LIMIT ?";
			PreparedStatement statement = connection.prepareStatement(sql);
			statement.setInt(1, limit);
			ResultSet resultSet = statement.executeQuery();
			ImmutableList.Builder<Company> results = ImmutableList.builder();
			while (resultSet.next()) {
				results.add(Company.builder()
						.companyNumber(resultSet.getString("company_number"))
						.discoveredDate(resultSet.getTimestamp("discovered_date"))
						.completedDate(resultSet.getTimestamp("completed_date"))
						.companyName(resultSet.getString("company_name"))
						.build());
			}
			return results.build();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	private LocalDateTime getLocalDateTime(Timestamp timestamp) {
		if (timestamp == null) {
			return null;
		}
		return LocalDateTime.ofInstant(Instant.ofEpochMilli(timestamp.getTime()), ZoneOffset.UTC);
	}

	private Timestamp getTimestamp(LocalDateTime localDateTime) {
		if (localDateTime == null) {
			return null;
		}
		return new Timestamp(localDateTime.toInstant(ZoneOffset.UTC).toEpochMilli());
	}

	private Filing mapFiling(ResultSet resultSet) throws SQLException {
		return Filing.builder()
				.filingId(resultSet.getString("filing_id"))
				.discoveredDate(resultSet.getTimestamp("discovered_date"))
				.status(resultSet.getString("status"))
				.registryCode(resultSet.getString("registry_code"))
				.downloadUrl(resultSet.getString("download_url"))
				.companyNumber(resultSet.getString("company_number"))
				.companyName(resultSet.getString("company_name"))
				.externalFilingId(resultSet.getString("external_filing_id"))
				.externalViewUrl(resultSet.getString("external_view_url"))
				.filename(resultSet.getString("filename"))
				.filingType(resultSet.getString("filing_type"))
				.filingDate(getLocalDateTime(
						resultSet.getTimestamp("filing_date", TIMEZONE_UTC)
				))
				.format(resultSet.getString("format"))
				.documentDate(getLocalDateTime(
						resultSet.getTimestamp("document_date", TIMEZONE_UTC)
				))
				.entityDormant(getNullableBoolean(resultSet, "entity_dormant"))
				.accountingStandardsApplied(resultSet.getString("accounting_standards_applied"))
				.accountsStatusAuditedOrUnaudited(resultSet.getString("accounts_status_audited_or_unaudited"))
				.accountsType(resultSet.getString("accounts_type"))
				.legalFormEntity(resultSet.getString("legal_form_entity"))
				.resultTimestamp(resultSet.getTimestamp("result_timestamp"))
				.streamTimepoint(resultSet.getLong("stream_timepoint"))
				.oimDirectory(resultSet.getString("oim_directory"))
				.stubViewerUrl(resultSet.getString("stub_viewer_url"))
				.generationVersioning(GenerationVersioning.builder()
					.arelleVersion(resultSet.getString("generation_arelle_version"))
					.viewerVersion(resultSet.getString("generation_ixbrl_viewer_version"))
					.serviceVersion(resultSet.getString("generation_service_version"))
					.build())
				.build();
	}

	private List<Filing> getFilings(ResultSet resultSet) throws SQLException {
		ImmutableList.Builder<Filing> results = ImmutableList.builder();
		while (resultSet.next()) {
			results.add(mapFiling(resultSet));
		}
		return results.build();
	}

	private List<StreamEvent> getStreamEvents(ResultSet resultSet) throws SQLException {
		ImmutableList.Builder<StreamEvent> results = ImmutableList.builder();
		while (resultSet.next()) {
			results.add(StreamEvent.builder()
					.streamEventId(resultSet.getString("stream_event_id"))
					.createdDate(resultSet.getTimestamp("created_date"))
					.json(resultSet.getString("json"))
					.build());
		}
		return results.build();
	}

	public void migrate() {
		if (properties.isDbMigrateAsync()) {
			new Thread(this::migrateImpl, "db-migrate").start();
		} else {
			migrateImpl();
		}
	}

	private void migrateImpl() {
		LOG.info("Starting database migrations.");
		Flyway flyway = Flyway.configure()
				.dataSource(writeDataSource)
				.load();
		flyway.migrate();
		LOG.info("Finished database migrations.");
	}

	public void close() throws Exception {
		try (AutoCloseable ignored = ((Closeable) writeDataSource)) {
			((Closeable) readDataSource).close();
		}
	}

	public void resetCompany(String companyNumber) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "UPDATE companies SET completed_date = NULL " +
					"WHERE company_number = ?";
			PreparedStatement statement = connection.prepareStatement(sql);
			statement.setObject(1, companyNumber);
			int affectedRows = statement.executeUpdate();
			if (affectedRows == 0) {
				throw new SQLException("Resetting company failed, no rows affected.");
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	private void setNullableString(PreparedStatement statement, int index, String value) throws SQLException {
		if (value == null || value.isEmpty()) {
			statement.setNull(index, java.sql.Types.VARCHAR);
		} else {
			statement.setString(index, value);
		}
	}

	private Boolean getNullableBoolean(ResultSet resultSet, String columnName) throws SQLException {
		boolean value = resultSet.getBoolean(columnName);
		return resultSet.wasNull() ? null : value;
	}

	private void applyMetadataOnlyResult(FilingResultRequest filingResultRequest) {
		if (!filingResultRequest.isSuccess()) {
			LOG.warn(
					"Metadata-only indexing failed for filing {}: {}",
					filingResultRequest.getFilingId(),
					filingResultRequest.getError()
			);
			return;
		}
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "UPDATE filings SET " +
					"entity_dormant = COALESCE(?, entity_dormant), " +
					"accounting_standards_applied = COALESCE(?, accounting_standards_applied), " +
					"accounts_status_audited_or_unaudited = COALESCE(?, accounts_status_audited_or_unaudited), " +
					"accounts_type = COALESCE(?, accounts_type), " +
					"legal_form_entity = COALESCE(?, legal_form_entity), " +
					"metadata_indexed_at = CURRENT_TIMESTAMP " +
					"WHERE filing_id = ?";
			PreparedStatement statement = connection.prepareStatement(sql);
			int i = 0;
			if (filingResultRequest.getEntityDormant() == null) {
				statement.setNull(++i, java.sql.Types.BOOLEAN);
			} else {
				statement.setBoolean(++i, filingResultRequest.getEntityDormant());
			}
			setNullableString(statement, ++i, filingResultRequest.getAccountingStandardsApplied());
			setNullableString(statement, ++i, filingResultRequest.getAccountsStatusAuditedOrUnaudited());
			setNullableString(statement, ++i, filingResultRequest.getAccountsType());
			setNullableString(statement, ++i, filingResultRequest.getLegalFormEntity());
			statement.setObject(++i, filingResultRequest.getFilingId());
			statement.executeUpdate();
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public List<Filing> getFilingsNeedingMetadata(RegistryCode registryCode, int limit) {
		try (Connection connection = getInitializedConnection(true)) {
			if (registryCode == RegistryCode.FCA && !isFcaFilingsEnabled(connection)) {
				return List.of();
			}
			List<String> conditions = new ArrayList<>();
			List<Object> parameters = new ArrayList<>();
			conditions.add("registry_code = ?");
			parameters.add(registryCode.getCode());
			conditions.add("status != ?");
			parameters.add(FilingStatus.DELETED.toString());
			conditions.add("status != ?");
			parameters.add(FilingStatus.COMPLETED.toString());
			conditions.add("metadata_indexed_at IS NULL");
			appendCutoffConditions(getImportCutoffSettings(connection), conditions, parameters);
			String sql = "SELECT * FROM filings " +
					"WHERE " + String.join(" AND ", conditions) + " " +
					"ORDER BY filing_date DESC " +
					"LIMIT ?";
			parameters.add(Math.max(1, limit));
			PreparedStatement statement = connection.prepareStatement(sql);
			bindParameters(statement, parameters);
			ResultSet resultSet = statement.executeQuery();
			return getFilings(resultSet);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public List<Filing> getFilingsNeedingFullText(RegistryCode registryCode, int limit) {
		try (Connection connection = getInitializedConnection(true)) {
			if (registryCode == RegistryCode.FCA && !isFcaFilingsEnabled(connection)) {
				return List.of();
			}
			List<String> conditions = new ArrayList<>();
			List<Object> parameters = new ArrayList<>();
			conditions.add("registry_code = ?");
			parameters.add(registryCode.getCode());
			conditions.add("status != ?");
			parameters.add(FilingStatus.DELETED.toString());
			conditions.add("full_text_indexed_at IS NULL");
			conditions.add("(metadata_indexed_at IS NOT NULL OR status = ?)");
			parameters.add(FilingStatus.COMPLETED.toString());
			appendCutoffConditions(getImportCutoffSettings(connection), conditions, parameters);
			String sql = "SELECT * FROM filings " +
					"WHERE " + String.join(" AND ", conditions) + " " +
					"ORDER BY filing_date DESC NULLS LAST, filing_id DESC " +
					"LIMIT ?";
			parameters.add(Math.max(1, limit));
			PreparedStatement statement = connection.prepareStatement(sql);
			bindParameters(statement, parameters);
			ResultSet resultSet = statement.executeQuery();
			return getFilings(resultSet);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public long getFullTextIndexedCount() {
		try (Connection connection = getInitializedConnection(true)) {
			List<String> conditions = new ArrayList<>();
			List<Object> parameters = new ArrayList<>();
			conditions.add("status != ?");
			parameters.add(FilingStatus.DELETED.toString());
			conditions.add("full_text_indexed_at IS NOT NULL");
			if (!isFcaFilingsEnabled(connection)) {
				conditions.add("registry_code != ?");
				parameters.add(RegistryCode.FCA.getCode());
			}
			appendCutoffConditions(getImportCutoffSettings(connection), conditions, parameters);
			String sql = "SELECT COUNT(*) FROM filings WHERE " + String.join(" AND ", conditions);
			PreparedStatement statement = connection.prepareStatement(sql);
			bindParameters(statement, parameters);
			ResultSet resultSet = statement.executeQuery();
			resultSet.next();
			return resultSet.getLong(1);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public void markFullTextIndexed(UUID filingId) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "UPDATE filings SET full_text_indexed_at = CURRENT_TIMESTAMP WHERE filing_id = ?";
			PreparedStatement statement = connection.prepareStatement(sql);
			statement.setObject(1, filingId);
			statement.executeUpdate();
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public void markFullTextIndexedBatch(Collection<UUID> filingIds) {
		if (filingIds == null || filingIds.isEmpty()) {
			return;
		}
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "UPDATE filings SET full_text_indexed_at = CURRENT_TIMESTAMP WHERE filing_id = ANY(?)";
			PreparedStatement statement = connection.prepareStatement(sql);
			java.sql.Array pgArray = connection.createArrayOf("uuid", filingIds.toArray(new UUID[0]));
			statement.setArray(1, pgArray);
			statement.executeUpdate();
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public int resetFullTextIndex() {
		try (Connection connection = getInitializedConnection(false)) {
			List<String> conditions = new ArrayList<>();
			List<Object> parameters = new ArrayList<>();
			conditions.add("status != ?");
			parameters.add(FilingStatus.DELETED.toString());
			conditions.add("full_text_indexed_at IS NOT NULL");
			if (!isFcaFilingsEnabled(connection)) {
				conditions.add("registry_code != ?");
				parameters.add(RegistryCode.FCA.getCode());
			}
			appendCutoffConditions(getImportCutoffSettings(connection), conditions, parameters);
			String sql = "UPDATE filings SET full_text_indexed_at = NULL WHERE " + String.join(" AND ", conditions);
			PreparedStatement statement = connection.prepareStatement(sql);
			bindParameters(statement, parameters);
			int affectedRows = statement.executeUpdate();
			connection.commit();
			return affectedRows;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public void resetFiling(UUID filingId) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "UPDATE filings SET " +
					"status = 'pending', error = NULL, logs = NULL, " +
					"stub_viewer_url = NULL, oim_directory = NULL, " +
					"entity_dormant = NULL, accounting_standards_applied = NULL, " +
					"accounts_status_audited_or_unaudited = NULL, accounts_type = NULL, " +
					"legal_form_entity = NULL, metadata_indexed_at = NULL " +
					"WHERE filing_id = ?";
			PreparedStatement statement = connection.prepareStatement(sql);
			statement.setObject(1, filingId);
			int affectedRows = statement.executeUpdate();
			if (affectedRows == 0) {
				throw new SQLException("Resetting filing failed, no rows affected.");
			}
			connection.commit();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public int resetAllFilings() {
		try (Connection connection = getInitializedConnection(false)) {
			List<String> conditions = new ArrayList<>();
			List<Object> parameters = new ArrayList<>();
			conditions.add("status != ?");
			parameters.add(FilingStatus.DELETED.toString());
			if (!isFcaFilingsEnabled(connection)) {
				conditions.add("registry_code != ?");
				parameters.add(RegistryCode.FCA.getCode());
			}
			appendCutoffConditions(getImportCutoffSettings(connection), conditions, parameters);
			String sql = "UPDATE filings SET " +
					"status = 'pending', error = NULL, logs = NULL, " +
					"stub_viewer_url = NULL, oim_directory = NULL, " +
					"entity_dormant = NULL, accounting_standards_applied = NULL, " +
					"accounts_status_audited_or_unaudited = NULL, accounts_type = NULL, " +
					"legal_form_entity = NULL, metadata_indexed_at = NULL " +
					"WHERE " + String.join(" AND ", conditions);
			PreparedStatement statement = connection.prepareStatement(sql);
			bindParameters(statement, parameters);
			int affectedRows = statement.executeUpdate();
			connection.commit();
			return affectedRows;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public boolean queueCompany(String companyNumber) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "INSERT INTO companies (company_number, completed_date) " +
					"VALUES (?, NULL) " +
					"ON CONFLICT (company_number) DO UPDATE SET completed_date = NULL " +
					"RETURNING (xmax = 0) AS inserted";
			boolean inserted = false;
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				statement.setString(1, companyNumber);
				try (ResultSet resultSet = statement.executeQuery()) {
					if (resultSet.next()) {
						inserted = resultSet.getBoolean("inserted");
					}
				}
			}
			connection.commit();
			return inserted;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public List<IndexedFieldStats> getIndexedFieldStats() {
		try (Connection connection = getInitializedConnection(true)) {
			List<String> conditions = new ArrayList<>();
			List<Object> parameters = new ArrayList<>();
			conditions.add("status != ?");
			parameters.add(FilingStatus.DELETED.toString());
			if (!isFcaFilingsEnabled(connection)) {
				conditions.add("registry_code != ?");
				parameters.add(RegistryCode.FCA.getCode());
			}
			appendCutoffConditions(getImportCutoffSettings(connection), conditions, parameters);
			String sql = "SELECT " +
					"COUNT(*) AS total_count, " +
					"COUNT(filing_date) AS filing_date_count, " +
					"COUNT(document_date) AS document_date_count, " +
					"COUNT(entity_dormant) AS entity_dormant_count, " +
					"COUNT(NULLIF(accounting_standards_applied, '')) AS accounting_standards_applied_count, " +
					"COUNT(NULLIF(accounts_status_audited_or_unaudited, '')) AS accounts_status_audited_or_unaudited_count, " +
					"COUNT(NULLIF(accounts_type, '')) AS accounts_type_count, " +
					"COUNT(NULLIF(legal_form_entity, '')) AS legal_form_entity_count " +
					"FROM filings WHERE " + String.join(" AND ", conditions);
			PreparedStatement statement = connection.prepareStatement(sql);
			bindParameters(statement, parameters);
			ResultSet resultSet = statement.executeQuery();
			if (!resultSet.next()) {
				return List.of();
			}
			long total = resultSet.getLong("total_count");
			List<IndexedFieldStats> stats = new ArrayList<>();
			stats.add(new IndexedFieldStats("filingDate", "Filing Date", resultSet.getLong("filing_date_count"), total));
			for (SearchFieldKey field : SearchFieldKey.values()) {
				long populated = resultSet.getLong(field.getColumnName() + "_count");
				stats.add(new IndexedFieldStats(field.getKey(), field.getLabel(), populated, total));
			}
			return stats;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public AdminFilingStats getAdminFilingStats() {
		try (Connection connection = getInitializedConnection(true)) {
			boolean fcaEnabled = isFcaFilingsEnabled(connection);
			ImportCutoffSettings cutoffSettings = getImportCutoffSettings(connection);
			boolean cutoffActive = cutoffSettings != null && cutoffSettings.isActive();

			String nonDeletedVisibleRegistry = fcaEnabled
					? "status != ?"
					: "status != ? AND registry_code != ?";

			String cutoffExcludedExpr = "FALSE";
			String cutoffIncludedExpr = "TRUE";
			if (cutoffActive) {
				if (cutoffSettings.applyToDocumentDate()) {
					cutoffExcludedExpr = "(filing_date < ? OR document_date < ?)";
					cutoffIncludedExpr = "((filing_date IS NULL OR filing_date >= ?) AND (document_date IS NULL OR document_date >= ?))";
				} else {
					cutoffExcludedExpr = "(filing_date < ?)";
					cutoffIncludedExpr = "(filing_date IS NULL OR filing_date >= ?)";
				}
			}

			String query = "SELECT " +
					"COUNT(*) FILTER (WHERE is_active) AS total_count, " +
					"COUNT(filing_date) FILTER (WHERE is_active) AS filing_date_count, " +
					"COUNT(document_date) FILTER (WHERE is_active) AS document_date_count, " +
					"COUNT(entity_dormant) FILTER (WHERE is_active) AS entity_dormant_count, " +
					"COUNT(NULLIF(accounting_standards_applied, '')) FILTER (WHERE is_active) AS accounting_standards_applied_count, " +
					"COUNT(NULLIF(accounts_status_audited_or_unaudited, '')) FILTER (WHERE is_active) AS accounts_status_audited_or_unaudited_count, " +
					"COUNT(NULLIF(accounts_type, '')) FILTER (WHERE is_active) AS accounts_type_count, " +
					"COUNT(NULLIF(legal_form_entity, '')) FILTER (WHERE is_active) AS legal_form_entity_count, " +
					"COUNT(full_text_indexed_at) FILTER (WHERE is_active) AS full_text_count, " +
					"COUNT(*) FILTER (WHERE is_cutoff_hidden) AS cutoff_hidden_count, " +
					"COUNT(*) FILTER (WHERE is_fca) AS fca_count " +
					"FROM (" +
					"SELECT filing_date, document_date, entity_dormant, accounting_standards_applied, " +
					"accounts_status_audited_or_unaudited, accounts_type, legal_form_entity, full_text_indexed_at, " +
					"(" + nonDeletedVisibleRegistry + " AND " + cutoffIncludedExpr + ") AS is_active, " +
					"(" + nonDeletedVisibleRegistry + " AND " + cutoffExcludedExpr + ") AS is_cutoff_hidden, " +
					"(registry_code = ?) AS is_fca " +
					"FROM filings" +
					") t";

			List<Object> finalParams = new ArrayList<>();
			// For is_active: nonDeletedVisibleRegistry + cutoffIncludedExpr
			finalParams.add(FilingStatus.DELETED.toString());
			if (!fcaEnabled) {
				finalParams.add(RegistryCode.FCA.getCode());
			}
			if (cutoffActive) {
				LocalDateTime cutoffStart = cutoffSettings.cutoffStartOfDay();
				finalParams.add(cutoffStart);
				if (cutoffSettings.applyToDocumentDate()) {
					finalParams.add(cutoffStart);
				}
			}
			// For is_cutoff_hidden: nonDeletedVisibleRegistry + cutoffExcludedExpr
			finalParams.add(FilingStatus.DELETED.toString());
			if (!fcaEnabled) {
				finalParams.add(RegistryCode.FCA.getCode());
			}
			if (cutoffActive) {
				LocalDateTime cutoffStart = cutoffSettings.cutoffStartOfDay();
				finalParams.add(cutoffStart);
				if (cutoffSettings.applyToDocumentDate()) {
					finalParams.add(cutoffStart);
				}
			}
			// For is_fca
			finalParams.add(RegistryCode.FCA.getCode());

			try (PreparedStatement statement = connection.prepareStatement(query)) {
				bindParameters(statement, finalParams);
				try (ResultSet resultSet = statement.executeQuery()) {
					if (!resultSet.next()) {
						return new AdminFilingStats(List.of(), 0L, 0L, 0L);
					}
					long total = resultSet.getLong("total_count");
					List<IndexedFieldStats> stats = new ArrayList<>();
					stats.add(new IndexedFieldStats("filingDate", "Filing Date", resultSet.getLong("filing_date_count"), total));
					for (SearchFieldKey field : SearchFieldKey.values()) {
						long populated = resultSet.getLong(field.getColumnName() + "_count");
						stats.add(new IndexedFieldStats(field.getKey(), field.getLabel(), populated, total));
					}
					return new AdminFilingStats(
							stats,
							resultSet.getLong("fca_count"),
							resultSet.getLong("full_text_count"),
							resultSet.getLong("cutoff_hidden_count")
					);
				}
			}
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public Map<String, Boolean> getSearchFieldSettings() {
		CachedValue<Map<String, Boolean>> cached = searchFieldSettingsCache;
		if (cached != null && cached.isFresh()) {
			return cached.value();
		}
		try (Connection connection = getInitializedConnection(true)) {
			return getSearchFieldSettings(connection);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	private Map<String, Boolean> getSearchFieldSettings(Connection connection) throws SQLException {
		CachedValue<Map<String, Boolean>> cached = searchFieldSettingsCache;
		if (cached != null && cached.isFresh()) {
			return cached.value();
		}
		Map<String, Boolean> settings = new LinkedHashMap<>();
		for (SearchFieldKey field : SearchFieldKey.values()) {
			settings.put(field.getKey(), Boolean.TRUE);
		}
		String sql = "SELECT field_key, enabled FROM search_field_settings";
		try (PreparedStatement statement = connection.prepareStatement(sql);
				ResultSet resultSet = statement.executeQuery()) {
			while (resultSet.next()) {
				String key = resultSet.getString("field_key");
				if (settings.containsKey(key)) {
					settings.put(key, resultSet.getBoolean("enabled"));
				}
			}
		}
		Map<String, Boolean> immutable = java.util.Collections.unmodifiableMap(settings);
		searchFieldSettingsCache = new CachedValue<>(immutable, System.nanoTime() + SETTINGS_CACHE_TTL_NANOS);
		return immutable;
	}

	public void updateSearchFieldSettings(Map<String, Boolean> settings) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "INSERT INTO search_field_settings (field_key, enabled) VALUES (?, ?) " +
					"ON CONFLICT (field_key) DO UPDATE SET enabled = EXCLUDED.enabled";
			Map<String, Boolean> normalized = new LinkedHashMap<>();
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				for (SearchFieldKey field : SearchFieldKey.values()) {
					boolean enabled = Boolean.TRUE.equals(settings.get(field.getKey()));
					normalized.put(field.getKey(), enabled);
					statement.setString(1, field.getKey());
					statement.setBoolean(2, enabled);
					statement.addBatch();
				}
				statement.executeBatch();
			}
			connection.commit();
			searchFieldSettingsCache = new CachedValue<>(
					java.util.Collections.unmodifiableMap(normalized),
					System.nanoTime() + SETTINGS_CACHE_TTL_NANOS
			);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public LocalArchiveSettings getLocalArchiveSettings() {
		CachedValue<LocalArchiveSettings> cached = localArchiveSettingsCache;
		if (cached != null && cached.isFresh()) {
			return cached.value();
		}
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT enabled, directory_path FROM local_archive_settings WHERE id = 1";
			LocalArchiveSettings result = LocalArchiveSettings.disabled();
			try (PreparedStatement statement = connection.prepareStatement(sql);
					ResultSet resultSet = statement.executeQuery()) {
				if (resultSet.next()) {
					result = new LocalArchiveSettings(
							resultSet.getBoolean("enabled"),
							resultSet.getString("directory_path")
					);
				}
			}
			localArchiveSettingsCache = new CachedValue<>(result, System.nanoTime() + SETTINGS_CACHE_TTL_NANOS);
			return result;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public void updateLocalArchiveSettings(LocalArchiveSettings settings) {
		LocalArchiveSettings toSave = settings == null ? LocalArchiveSettings.disabled() : settings;
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "INSERT INTO local_archive_settings (id, enabled, directory_path) VALUES (1, ?, ?) " +
					"ON CONFLICT (id) DO UPDATE SET enabled = EXCLUDED.enabled, directory_path = EXCLUDED.directory_path";
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				statement.setBoolean(1, toSave.enabled());
				statement.setString(2, toSave.directoryPath());
				statement.executeUpdate();
			}
			connection.commit();
			localArchiveSettingsCache = new CachedValue<>(toSave, System.nanoTime() + SETTINGS_CACHE_TTL_NANOS);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public ImportCutoffSettings getImportCutoffSettings() {
		CachedValue<ImportCutoffSettings> cached = importCutoffSettingsCache;
		if (cached != null && cached.isFresh()) {
			return cached.value();
		}
		try (Connection connection = getInitializedConnection(true)) {
			return getImportCutoffSettings(connection);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	private ImportCutoffSettings getImportCutoffSettings(Connection connection) throws SQLException {
		CachedValue<ImportCutoffSettings> cached = importCutoffSettingsCache;
		if (cached != null && cached.isFresh()) {
			return cached.value();
		}
		String sql = "SELECT cutoff_date, apply_to_document_date FROM import_cutoff_settings WHERE id = 1";
		ImportCutoffSettings result = ImportCutoffSettings.disabled();
		try (PreparedStatement statement = connection.prepareStatement(sql);
				ResultSet resultSet = statement.executeQuery()) {
			if (resultSet.next()) {
				java.sql.Date sqlDate = resultSet.getDate("cutoff_date");
				LocalDate cutoffDate = sqlDate == null ? null : sqlDate.toLocalDate();
				boolean applyToDocumentDate = resultSet.getBoolean("apply_to_document_date");
				result = new ImportCutoffSettings(cutoffDate, applyToDocumentDate);
			}
		}
		importCutoffSettingsCache = new CachedValue<>(result, System.nanoTime() + SETTINGS_CACHE_TTL_NANOS);
		return result;
	}

	public void updateImportCutoffSettings(ImportCutoffSettings settings) {
		ImportCutoffSettings toSave = settings == null ? ImportCutoffSettings.disabled() : settings;
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "INSERT INTO import_cutoff_settings (id, cutoff_date, apply_to_document_date) VALUES (1, ?, ?) " +
					"ON CONFLICT (id) DO UPDATE SET cutoff_date = EXCLUDED.cutoff_date, " +
					"apply_to_document_date = EXCLUDED.apply_to_document_date";
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				if (toSave.cutoffDate() == null) {
					statement.setNull(1, java.sql.Types.DATE);
				} else {
					statement.setObject(1, toSave.cutoffDate());
				}
				statement.setBoolean(2, toSave.applyToDocumentDate());
				statement.executeUpdate();
			}
			connection.commit();
			importCutoffSettingsCache = new CachedValue<>(toSave, System.nanoTime() + SETTINGS_CACHE_TTL_NANOS);
			clearCompanyNumberCache();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public long getCutoffHiddenCount() {
		try (Connection connection = getInitializedConnection(true)) {
			ImportCutoffSettings cutoffSettings = getImportCutoffSettings(connection);
			if (!cutoffSettings.isActive()) {
				return 0L;
			}
			List<String> conditions = new ArrayList<>();
			List<Object> parameters = new ArrayList<>();
			conditions.add("status != ?");
			parameters.add(FilingStatus.DELETED.toString());
			if (!isFcaFilingsEnabled(connection)) {
				conditions.add("registry_code != ?");
				parameters.add(RegistryCode.FCA.getCode());
			}
			LocalDateTime cutoffStart = cutoffSettings.cutoffStartOfDay();
			if (cutoffSettings.applyToDocumentDate()) {
				conditions.add("(filing_date < ? OR document_date < ?)");
				parameters.add(cutoffStart);
				parameters.add(cutoffStart);
			} else {
				conditions.add("filing_date < ?");
				parameters.add(cutoffStart);
			}
			String sql = "SELECT COUNT(*) FROM filings WHERE " + String.join(" AND ", conditions);
			PreparedStatement statement = connection.prepareStatement(sql);
			bindParameters(statement, parameters);
			ResultSet resultSet = statement.executeQuery();
			resultSet.next();
			return resultSet.getLong(1);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	private void appendCutoffConditions(
			ImportCutoffSettings cutoffSettings,
			List<String> conditions,
			List<Object> parameters
	) {
		if (cutoffSettings == null || !cutoffSettings.isActive()) {
			return;
		}
		LocalDateTime cutoffStart = cutoffSettings.cutoffStartOfDay();
		conditions.add("(filing_date IS NULL OR filing_date >= ?)");
		parameters.add(cutoffStart);
		if (cutoffSettings.applyToDocumentDate()) {
			conditions.add("(document_date IS NULL OR document_date >= ?)");
			parameters.add(cutoffStart);
		}
	}

	private void bindParameters(PreparedStatement statement, List<Object> parameters) throws SQLException {
		for (int i = 0; i < parameters.size(); i++) {
			statement.setObject(i + 1, parameters.get(i));
		}
	}

	public boolean isFcaFilingsEnabled() {
		CachedValue<Boolean> cached = fcaFilingsEnabledCache;
		if (cached != null && cached.isFresh()) {
			return cached.value();
		}
		try (Connection connection = getInitializedConnection(true)) {
			return isFcaFilingsEnabled(connection);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	private boolean isFcaFilingsEnabled(Connection connection) throws SQLException {
		CachedValue<Boolean> cached = fcaFilingsEnabledCache;
		if (cached != null && cached.isFresh()) {
			return cached.value();
		}
		String sql = "SELECT enabled FROM fca_settings WHERE id = 1";
		boolean enabled = true;
		try (PreparedStatement statement = connection.prepareStatement(sql);
				ResultSet resultSet = statement.executeQuery()) {
			if (resultSet.next()) {
				enabled = resultSet.getBoolean("enabled");
			}
		}
		fcaFilingsEnabledCache = new CachedValue<>(enabled, System.nanoTime() + SETTINGS_CACHE_TTL_NANOS);
		return enabled;
	}

	public void setFcaFilingsEnabled(boolean enabled) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "INSERT INTO fca_settings (id, enabled) VALUES (1, ?) " +
					"ON CONFLICT (id) DO UPDATE SET enabled = EXCLUDED.enabled";
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				statement.setBoolean(1, enabled);
				statement.executeUpdate();
			}
			connection.commit();
			fcaFilingsEnabledCache = new CachedValue<>(enabled, System.nanoTime() + SETTINGS_CACHE_TTL_NANOS);
			clearCompanyNumberCache();
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public boolean isFullTextSearchEnabled() {
		CachedValue<Boolean> cached = fullTextSearchEnabledCache;
		if (cached != null && cached.isFresh()) {
			return cached.value();
		}
		try (Connection connection = getInitializedConnection(true)) {
			String sql = "SELECT enabled FROM full_text_search_settings WHERE id = 1";
			boolean enabled = false;
			try (PreparedStatement statement = connection.prepareStatement(sql);
					ResultSet resultSet = statement.executeQuery()) {
				if (resultSet.next()) {
					enabled = resultSet.getBoolean("enabled");
				}
			}
			fullTextSearchEnabledCache = new CachedValue<>(enabled, System.nanoTime() + SETTINGS_CACHE_TTL_NANOS);
			return enabled;
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public void setFullTextSearchEnabled(boolean enabled) {
		try (Connection connection = getInitializedConnection(false)) {
			String sql = "INSERT INTO full_text_search_settings (id, enabled) VALUES (1, ?) " +
					"ON CONFLICT (id) DO UPDATE SET enabled = EXCLUDED.enabled";
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				statement.setBoolean(1, enabled);
				statement.executeUpdate();
			}
			connection.commit();
			fullTextSearchEnabledCache = new CachedValue<>(enabled, System.nanoTime() + SETTINGS_CACHE_TTL_NANOS);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public boolean companyNumberExists(String companyNumber) {
		if (companyNumber == null) {
			return false;
		}
		if (companyNumber.length() < MIN_COMPANY_NUMBER_LENGTH) {
			// Too short to be company number
			return false;
		}
		if (!companyNumber.matches("^(?=.*\\d)[^\\s]+$")) {
			// Contains a space or does not contain a numeric digit
			return false;
		}
		if (isInCompanyNumberCache(companyNumber)) {
			// Cached set of known company numbers contains the company number
			return true;
		}
		// Could be a company number that is not in the cache, check the database
		// and add it to the cache if it exists.
		try (Connection connection = getInitializedConnection(true)) {
			List<String> conditions = new ArrayList<>();
			List<Object> parameters = new ArrayList<>();
			conditions.add("company_number = ?");
			parameters.add(companyNumber);
			if (!isFcaFilingsEnabled(connection)) {
				conditions.add("registry_code != ?");
				parameters.add(RegistryCode.FCA.getCode());
			}
			appendCutoffConditions(getImportCutoffSettings(connection), conditions, parameters);
			String sql = "SELECT EXISTS (SELECT 1 FROM filings WHERE " + String.join(" AND ", conditions) + ");";
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				bindParameters(statement, parameters);
				try (ResultSet resultSet = statement.executeQuery()) {
					if (resultSet.next()) {
						if (resultSet.getBoolean(1)) {
							addToCompanyNumberCache(companyNumber);
							return true;
						}
					}
				}
			}
		} catch (SQLException e) {
			LOG.error("Error checking if company number exists: {}", companyNumber, e);
			return false;
		}
		return false;
	}

	private synchronized boolean isInCompanyNumberCache(String companyNumber) {
		return companyNumberCache.contains(companyNumber);
	}

	private synchronized void clearCompanyNumberCache() {
		companyNumberCache.clear();
	}

	private synchronized void addToCompanyNumberCache(String companyNumber) {

		while (companyNumberCache.size() >= COMPANY_NUMBER_CACHE_SIZE) {
			companyNumberCache.removeFirst();
		}
		companyNumberCache.add(companyNumber);
	}

	private PreparedStatement buildFilingsSearchQuery(
			Connection connection,
			SearchFilingsRequest searchFilingsRequest,
			boolean count,
			Long overrideOffset,
			Long overrideLimit
	) throws SQLException {
		String searchText = searchFilingsRequest.getSearchText();
		String companyName = null;
		String companyNumber = null;
		if (companyNumberExists(searchText)) {
			companyNumber = searchText;
		} else {
			companyName = searchText;
		}

		List<String> selects = new ArrayList<>();
		List<String> queries = new ArrayList<>();
		List<String> conditions = new ArrayList<>();
		List<Object> parameters = new ArrayList<>();
		List<String> orderBys = new ArrayList<>() {
			{
				add("filing_date DESC");
				add("filing_id");
			}
		};
		if (!StringUtils.isEmpty(companyName)) {
			if (!count) {
				selects.add("ts_rank(company_name_tsv, query) as rank");
				orderBys.add(0, "rank DESC");
			}
			queries.add("websearch_to_tsquery('english', ?) query");
			conditions.add("company_name_tsv @@ query");
			parameters.add(companyName);
		}
		if (!StringUtils.isEmpty(companyNumber)) {
			conditions.add("company_number = ?");
			parameters.add(companyNumber);
		}
		Map<String, Boolean> enabledSettings = getSearchFieldSettings(connection);
		if (Boolean.TRUE.equals(enabledSettings.get(SearchFieldKey.DOCUMENT_DATE.getKey()))) {
			if (searchFilingsRequest.getMinDocumentDate() != null) {
				conditions.add("document_date >= ?");
				parameters.add(searchFilingsRequest.getMinDocumentDate());
			}
			if (searchFilingsRequest.getMaxDocumentDate() != null) {
				conditions.add("document_date <= ?");
				parameters.add(searchFilingsRequest.getMaxDocumentDate());
			}
		}
		if (searchFilingsRequest.getMinFilingDate() != null) {
			conditions.add("filing_date >= ?");
			parameters.add(searchFilingsRequest.getMinFilingDate());
		}
		if (searchFilingsRequest.getMaxFilingDate() != null) {
			conditions.add("filing_date <= ?");
			parameters.add(searchFilingsRequest.getMaxFilingDate());
		}
		if (Boolean.TRUE.equals(enabledSettings.get(SearchFieldKey.ENTITY_DORMANT.getKey()))
				&& searchFilingsRequest.isEntityDormantFilter()) {
			addDormantCondition(searchFilingsRequest.getEntityDormant(), conditions);
		}
		if (Boolean.TRUE.equals(enabledSettings.get(SearchFieldKey.ACCOUNTING_STANDARDS_APPLIED.getKey()))
				&& searchFilingsRequest.isAccountingStandardsAppliedFilter()) {
			addTextFacetCondition(SearchFieldKey.ACCOUNTING_STANDARDS_APPLIED, searchFilingsRequest.getAccountingStandardsApplied(), conditions, parameters);
		}
		if (Boolean.TRUE.equals(enabledSettings.get(SearchFieldKey.ACCOUNTS_STATUS_AUDITED_OR_UNAUDITED.getKey()))
				&& searchFilingsRequest.isAccountsStatusAuditedOrUnauditedFilter()) {
			addTextFacetCondition(SearchFieldKey.ACCOUNTS_STATUS_AUDITED_OR_UNAUDITED, searchFilingsRequest.getAccountsStatusAuditedOrUnaudited(), conditions, parameters);
		}
		if (Boolean.TRUE.equals(enabledSettings.get(SearchFieldKey.ACCOUNTS_TYPE.getKey()))
				&& searchFilingsRequest.isAccountsTypeFilter()) {
			addTextFacetCondition(SearchFieldKey.ACCOUNTS_TYPE, searchFilingsRequest.getAccountsType(), conditions, parameters);
		}
		if (Boolean.TRUE.equals(enabledSettings.get(SearchFieldKey.LEGAL_FORM_ENTITY.getKey()))
				&& searchFilingsRequest.isLegalFormEntityFilter()) {
			addTextFacetCondition(SearchFieldKey.LEGAL_FORM_ENTITY, searchFilingsRequest.getLegalFormEntity(), conditions, parameters);
		}
		if (!StringUtils.isEmpty(searchFilingsRequest.getStatus())) {
			conditions.add("status = ?");
			parameters.add(searchFilingsRequest.getStatus());
		} else {
			conditions.add("status != ?");
			parameters.add(FilingStatus.DELETED.toString());
		}
		if (!isFcaFilingsEnabled(connection)) {
			conditions.add("registry_code != ?");
			parameters.add(RegistryCode.FCA.getCode());
		}
		appendCutoffConditions(getImportCutoffSettings(connection), conditions, parameters);
		if (!StringUtils.isEmpty(searchFilingsRequest.getRegistryCode())) {
			conditions.add("registry_code = ?");
			parameters.add(searchFilingsRequest.getRegistryCode());
		}
		StringBuilder sqlBuilder = new StringBuilder();
		if (count) {
			sqlBuilder.append("SELECT COUNT(*) ");
		} else {
			sqlBuilder.append("SELECT * ");
		}
		if (selects.size() > 0) {
			sqlBuilder.append(", ");
			sqlBuilder.append(String.join(", ", selects));
		}
		sqlBuilder.append(" FROM filings ");
		if (queries.size() > 0) {
			sqlBuilder.append(", ");
			sqlBuilder.append(String.join(", ", queries));
		}
		if (conditions.size() > 0) {
			sqlBuilder.append(" WHERE ");
			sqlBuilder.append(String.join(" AND ", conditions));
		}
		if (!count) {
			sqlBuilder.append(" ORDER BY ");
			sqlBuilder.append(String.join(", ", orderBys));
			long offset = overrideOffset != null ? overrideOffset : Math.max(0, searchFilingsRequest.getOffset());
			long limit = overrideLimit != null ? overrideLimit : Math.max(1, searchFilingsRequest.getLimit());
			if (offset > 0) {
				sqlBuilder.append(" OFFSET ?");
				parameters.add(offset);
			}
			sqlBuilder.append(" LIMIT ?;");
			parameters.add(limit);
		}
		String sql = sqlBuilder.toString();
		PreparedStatement statement = connection.prepareStatement(sql);
		for (int i = 0; i < parameters.size(); i++) {
			statement.setObject(i + 1, parameters.get(i));
		}
		return statement;
	}

	private void addDormantCondition(List<String> selectedValues, List<String> conditions) {
		if (selectedValues == null || selectedValues.isEmpty()) {
			conditions.add("1 = 0");
			return;
		}
		boolean includeTrue = selectedValues.contains(SearchFilingsRequest.DORMANT_TRUE);
		boolean includeFalse = selectedValues.contains(SearchFilingsRequest.DORMANT_FALSE);
		boolean includeUnknown = selectedValues.contains(SearchFilingsRequest.DORMANT_UNKNOWN);
		if (includeTrue && includeFalse && includeUnknown) {
			return;
		}
		List<String> clauses = new ArrayList<>();
		if (includeTrue) {
			clauses.add("entity_dormant = TRUE");
		}
		if (includeFalse) {
			clauses.add("entity_dormant = FALSE");
		}
		if (includeUnknown) {
			clauses.add("entity_dormant IS NULL");
		}
		if (clauses.isEmpty()) {
			conditions.add("1 = 0");
		} else {
			conditions.add("(" + String.join(" OR ", clauses) + ")");
		}
	}

	private void addTextFacetCondition(
			SearchFieldKey field,
			List<String> selectedValues,
			List<String> conditions,
			List<Object> parameters
	) {
		if (selectedValues == null || selectedValues.isEmpty()) {
			conditions.add("1 = 0");
			return;
		}
		String columnName = field.getColumnName();
		List<String> standardValues = field.getStandardValues();
		boolean includeUnknown = false;
		boolean includeOther = false;
		List<String> exactValues = new ArrayList<>();
		for (String value : selectedValues) {
			if (SearchFilingsRequest.UNKNOWN_VALUE.equals(value)) {
				includeUnknown = true;
			} else if (SearchFilingsRequest.OTHER_VALUE.equals(value)) {
				includeOther = true;
			} else if (value != null && !value.isEmpty()) {
				exactValues.add(value);
			}
		}
		if (includeUnknown && includeOther && exactValues.containsAll(standardValues)) {
			return;
		}
		List<String> clauses = new ArrayList<>();
		if (!exactValues.isEmpty()) {
			String placeholders = String.join(", ", exactValues.stream().map(v -> "?").toList());
			clauses.add(columnName + " IN (" + placeholders + ")");
			parameters.addAll(exactValues);
		}
		if (includeOther) {
			if (standardValues.isEmpty()) {
				clauses.add("(" + columnName + " IS NOT NULL AND " + columnName + " <> '')");
			} else {
				String placeholders = String.join(", ", standardValues.stream().map(v -> "?").toList());
				clauses.add("(" + columnName + " IS NOT NULL AND " + columnName + " <> '' AND " + columnName + " NOT IN (" + placeholders + "))");
				parameters.addAll(standardValues);
			}
		}
		if (includeUnknown) {
			clauses.add("(" + columnName + " IS NULL OR " + columnName + " = '')");
		}
		if (clauses.isEmpty()) {
			conditions.add("1 = 0");
		} else {
			conditions.add("(" + String.join(" OR ", clauses) + ")");
		}
	}

	public List<Filing> searchFilings(SearchFilingsRequest searchFilingsRequest) {
		try (Connection connection = getInitializedConnection(true);
				PreparedStatement statement = buildFilingsSearchQuery(connection, searchFilingsRequest, false, null, null);
				ResultSet resultSet = statement.executeQuery()) {
			return getFilings(resultSet);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public void streamSearchFilings(
			SearchFilingsRequest searchFilingsRequest,
			int maxRows,
			Consumer<Filing> consumer
	) {
		if (maxRows <= 0) {
			return;
		}
		try (Connection connection = getInitializedConnection(true);
				PreparedStatement statement = buildFilingsSearchQuery(connection, searchFilingsRequest, false, 0L, (long) maxRows)) {
			// Auto-commit is false on Hikari connections, so PostgreSQL uses a server-side portal cursor.
			statement.setFetchSize(STREAM_FETCH_SIZE);
			try (ResultSet resultSet = statement.executeQuery()) {
				while (resultSet.next()) {
					consumer.accept(mapFiling(resultSet));
				}
			}
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public long getFilingsCount(SearchFilingsRequest searchFilingsRequest) {
		try (Connection connection = getInitializedConnection(true);
				PreparedStatement statement = buildFilingsSearchQuery(connection, searchFilingsRequest, true, null, null);
				ResultSet resultSet = statement.executeQuery()) {
			resultSet.next();
			return resultSet.getLong(1);
		} catch (SQLException e) {
			throw new RuntimeException(e);
		}
	}

	public boolean isHealthy() {
		try (Connection connection = getInitializedConnection(true)) {
			boolean isValid = connection.isValid(properties.dbHealthCheckTimeout());
			if (!isValid) {
				LOG.error("Database health check failed");
			}
			return isValid;
		} catch (SQLException e) {
			LOG.error("Database health check failed", e);
			return false;
		}
	}
}
