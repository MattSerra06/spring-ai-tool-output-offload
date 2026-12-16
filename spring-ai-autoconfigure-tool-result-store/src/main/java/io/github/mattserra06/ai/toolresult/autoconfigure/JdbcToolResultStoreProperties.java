package io.github.mattserra06.ai.toolresult.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.jdbc.init.DatabaseInitializationProperties;

import io.github.mattserra06.ai.toolresult.jdbc.JdbcToolResultStore;

/** Uses Spring Boot's embedded/always/never schema initialization policy. */
@ConfigurationProperties(ToolResultStoreProperties.PREFIX + ".jdbc")
public class JdbcToolResultStoreProperties extends DatabaseInitializationProperties {

	/** Maximum number of expired results deleted per JDBC statement. */
	private int cleanupBatchSize = JdbcToolResultStore.DEFAULT_CLEANUP_BATCH_SIZE;

	/** Allow PostgreSQL to search eligible uncompressed ASCII results. */
	private boolean nativeSearch = true;

	/** Fail startup if an enabled schema initialization script fails. */
	public JdbcToolResultStoreProperties() {
		setContinueOnError(false);
	}

	@Override
	public String getDefaultSchemaLocation() {
		return JdbcToolResultStore.SCHEMA;
	}

	/**
	 * Return the size limit of one cleanup statement.
	 * @return maximum rows to delete per batch
	 */
	public int getCleanupBatchSize() {
		return this.cleanupBatchSize;
	}

	/**
	 * Limit each cleanup statement without changing result retention.
	 * @param cleanupBatchSize positive number of rows per batch
	 */
	public void setCleanupBatchSize(int cleanupBatchSize) {
		this.cleanupBatchSize = cleanupBatchSize;
	}

	/**
	 * Determine whether eligible searches may run in PostgreSQL.
	 * @return whether native lookup is enabled
	 */
	public boolean isNativeSearch() {
		return this.nativeSearch;
	}

	/**
	 * Select automatic or streaming-only search.
	 * @param nativeSearch whether to allow native lookup
	 */
	public void setNativeSearch(boolean nativeSearch) {
		this.nativeSearch = nativeSearch;
	}

}
