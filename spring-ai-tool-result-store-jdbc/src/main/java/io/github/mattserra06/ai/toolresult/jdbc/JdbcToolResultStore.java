package io.github.mattserra06.ai.toolresult.jdbc;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.support.SqlBinaryValue;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;

import io.github.mattserra06.ai.toolresult.SearchableToolResultStore;
import io.github.mattserra06.ai.toolresult.ToolResultKey;
import io.github.mattserra06.ai.toolresult.ToolResultStore;

/**
 * JDBC storage for PostgreSQL and H2. Operations in a Spring-managed transaction
 * participate in its outcome. Rolling back that transaction also discards its new
 * references. JDBC savepoints protect the caller from ordinary statement failures.
 */
public final class JdbcToolResultStore implements SearchableToolResultStore {

	/** Classpath location of the portable JDBC table and expiration index. */
	public static final String SCHEMA = "classpath:io/github/mattserra06/ai/toolresult/jdbc/schema.sql";

	/** Maximum rows per cleanup statement unless overridden. */
	public static final int DEFAULT_CLEANUP_BATCH_SIZE = 1000;

	// FOR UPDATE SKIP LOCKED would require an extra UPDATE grant on PostgreSQL.
	// Check expiry again on delete in case another instance reused a selected key.
	private static final String DELETE_EXPIRED_BATCH = """
			DELETE FROM AI_TOOL_RESULT WHERE EXPIRES_AT <= ? AND RESULT_KEY IN (
			    SELECT RESULT_KEY FROM AI_TOOL_RESULT WHERE EXPIRES_AT <= ?
			    ORDER BY EXPIRES_AT FETCH FIRST ? ROWS ONLY
			)
			""";

	private static final int INITIAL_CHUNK_SIZE = 64 * 1024;

	private static final int SCAN_CHUNK_SIZE = 256 * 1024;

	private final JdbcTemplate jdbc;

	private final TransactionTemplate transactions;

	private final Clock clock;

	private final int cleanupBatchSize;

	private final boolean nativeSearch;

	/**
	 * Create a store with default retention cleanup and automatic search selection.
	 * @param dataSource data source for the result table
	 */
	public JdbcToolResultStore(DataSource dataSource) {
		this(dataSource, DEFAULT_CLEANUP_BATCH_SIZE);
	}

	/**
	 * Create a store with a custom cleanup batch size.
	 * @param dataSource data source for the result table
	 * @param cleanupBatchSize positive maximum rows per cleanup statement
	 */
	public JdbcToolResultStore(DataSource dataSource, int cleanupBatchSize) {
		this(dataSource, cleanupBatchSize, true);
	}

	/**
	 * Configure how the store searches and removes expired results.
	 * @param dataSource data source for the result table
	 * @param cleanupBatchSize positive maximum rows per cleanup statement
	 * @param nativeSearch whether to allow PostgreSQL literal search
	 */
	public JdbcToolResultStore(DataSource dataSource, int cleanupBatchSize, boolean nativeSearch) {
		this(new JdbcTemplate(dataSource), Clock.systemUTC(), cleanupBatchSize, nativeSearch);
	}

	/**
	 * Create a store with a custom clock for expiration checks.
	 * @param jdbc template for result operations
	 * @param clock clock used for expiration checks
	 */
	public JdbcToolResultStore(JdbcTemplate jdbc, Clock clock) {
		this(jdbc, clock, DEFAULT_CLEANUP_BATCH_SIZE);
	}

	/**
	 * Create a store with a custom clock and cleanup batch size.
	 * @param jdbc template for result operations
	 * @param clock clock used for expiration checks
	 * @param cleanupBatchSize positive maximum rows per cleanup statement
	 */
	public JdbcToolResultStore(JdbcTemplate jdbc, Clock clock, int cleanupBatchSize) {
		this(jdbc, clock, cleanupBatchSize, true);
	}

	private JdbcToolResultStore(JdbcTemplate jdbc, Clock clock, int cleanupBatchSize, boolean nativeSearch) {
		Assert.notNull(jdbc, "A JdbcTemplate is required");
		Assert.notNull(jdbc.getDataSource(), "A DataSource is required");
		Assert.notNull(clock, "A clock is required");
		Assert.isTrue(cleanupBatchSize > 0, "cleanup-batch-size must be positive");
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));
		this.clock = clock;
		this.cleanupBatchSize = cleanupBatchSize;
		this.nativeSearch = nativeSearch;
	}

	@Override
	public void save(ToolResultKey key, String content, Instant expiresAt) {
		// Encode before borrowing a connection. Binding a stream of known length
		// avoids the defensive copy made by PostgreSQL's setBytes implementation.
		byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
		var value = new SqlBinaryValue(new ByteArrayInputStream(bytes), bytes.length);
		execute(() -> this.jdbc.update("INSERT INTO AI_TOOL_RESULT (RESULT_KEY, CONTENT, EXPIRES_AT) VALUES (?, ?, ?)",
				key.value(), value, expiresAt.toEpochMilli()));
	}

	@Override
	public Optional<String> find(ToolResultKey key) {
		return executeRead(() -> this.jdbc
			.query("SELECT CONTENT FROM AI_TOOL_RESULT WHERE RESULT_KEY = ? AND EXPIRES_AT > ?", statement -> {
				statement.setString(1, key.value());
				statement.setLong(2, this.clock.millis());
			}, (rs, row) -> new String(rs.getBytes(1), StandardCharsets.UTF_8))
			.stream()
			.findFirst());
	}

	@Override
	public Optional<byte[]> read(ToolResultKey key, long offset, int length) {
		ToolResultStore.checkRange(offset, length);
		// PostgreSQL bytea has an integer substring position. The stored value
		// cannot reach the end of that range, even before its size limit.
		int start = (int) Math.min(Integer.MAX_VALUE, offset + 1);
		int count = Math.min(length, Integer.MAX_VALUE - start);
		return executeRead(() -> this.jdbc
			.query("SELECT SUBSTRING(CONTENT FROM ? FOR ?) FROM AI_TOOL_RESULT WHERE RESULT_KEY = ? AND EXPIRES_AT > ?",
					statement -> {
						statement.setInt(1, start);
						statement.setInt(2, count);
						statement.setString(3, key.value());
						statement.setLong(4, this.clock.millis());
					}, (rs, row) -> rs.getBytes(1))
			.stream()
			.findFirst());
	}

	/**
	 * Search eligible raw results with PostgreSQL bytea operations. For small results,
	 * compressed or multibyte data and other databases, the caller resumes with
	 * {@link #openStream(ToolResultKey, long)}.
	 */
	@Override
	public Optional<List<Match>> search(ToolResultKey key, SearchRequest request) {
		return searchWithContext(key, request, 0);
	}

	@Override
	public Optional<List<Match>> searchWithContext(ToolResultKey key, SearchRequest request, int precedingChars) {
		// A short result fits in one ordinary read. A short suffix of a large
		// result can still require a long seek without a byte checkpoint.
		// Bound the recursive query independently of application overrides.
		if (!this.nativeSearch || request.resultLength() <= INITIAL_CHUNK_SIZE
				|| request.maxScanChars() > 4 * 1024 * 1024 || request.query().length() > 32
				|| request.maxMatches() > 20 || precedingChars < 0
				|| precedingChars > INITIAL_CHUNK_SIZE - request.excerptLength()
				|| !StandardCharsets.UTF_8.newEncoder().canEncode(request.query())) {
			return Optional.empty();
		}
		return executeRead(
				() -> PostgreSqlToolResultSearch.search(this.jdbc, key, request, this.clock, precedingChars));
	}

	/**
	 * Fetch additional slices lazily. An interrupted reader throws
	 * {@link InterruptedIOException} before fetching another slice.
	 */
	@Override
	public Optional<InputStream> openStream(ToolResultKey key, long byteOffset) {
		// PostgreSQL's JDBC driver materializes bytea even with getBinaryStream().
		// Keep early matches cheap. Only longer scans fetch larger slices to reduce
		// transaction round trips without holding a connection between reads.
		return read(key, byteOffset, INITIAL_CHUNK_SIZE).map(bytes -> new ResultInputStream(key, byteOffset, bytes));
	}

	/**
	 * Delete results expired at the start of this sweep. Each batch commits separately
	 * unless the caller has an active transaction. Concurrent sweeps can finish early
	 * when another instance has already deleted some of the selected rows.
	 */
	@Override
	public void deleteExpired() {
		long cutoff = this.clock.millis();
		while (!Thread.currentThread().isInterrupted()) {
			int deleted = execute(() -> this.jdbc.update(DELETE_EXPIRED_BATCH, cutoff, cutoff, this.cleanupBatchSize));
			if (deleted < this.cleanupBatchSize) {
				break;
			}
		}
	}

	// Bind the expiration cutoff after waiting for a connection from the pool.
	// A standalone SELECT needs only JdbcTemplate's normal connection lifecycle.
	// Keep savepoint protection when participating in the caller's transaction.
	private <T> T executeRead(Supplier<T> operation) {
		if (TransactionSynchronizationManager.isActualTransactionActive()
				|| TransactionSynchronizationManager.isSynchronizationActive()) {
			return execute(operation);
		}
		return operation.get();
	}

	private <T> T execute(Supplier<T> operation) {
		if (!TransactionSynchronizationManager.isActualTransactionActive()
				|| !TransactionSynchronizationManager.hasResource(this.jdbc.getDataSource())) {
			// Manage our own transaction, including pools with auto-commit disabled.
			return this.transactions.execute(status -> operation.get());
		}
		// Reuse the caller's connection, including when a JPA transaction bound it.
		// PostgreSQL aborts a transaction on statement failure until rolled back.
		return this.jdbc.execute((ConnectionCallback<T>) connection -> {
			if (connection.getAutoCommit()) {
				return operation.get();
			}
			var savepoint = connection.setSavepoint();
			try {
				return operation.get();
			}
			catch (RuntimeException ex) {
				connection.rollback(savepoint);
				throw ex;
			}
			finally {
				connection.releaseSavepoint(savepoint);
			}
		});
	}

	private final class ResultInputStream extends InputStream {

		private final ToolResultKey key;

		private long nextOffset;

		private boolean mayHaveMore;

		private byte[] chunk;

		private int position;

		private ResultInputStream(ToolResultKey key, long offset, byte[] chunk) {
			this.key = key;
			this.nextOffset = offset + chunk.length;
			this.mayHaveMore = chunk.length == INITIAL_CHUNK_SIZE;
			this.chunk = chunk;
		}

		@Override
		public int read() throws IOException {
			return ensureAvailable() ? Byte.toUnsignedInt(this.chunk[this.position++]) : -1;
		}

		@Override
		public int read(byte[] target, int start, int length) throws IOException {
			Objects.checkFromIndexSize(start, length, target.length);
			if (length == 0) {
				return 0;
			}
			if (!ensureAvailable()) {
				return -1;
			}
			int count = Math.min(length, this.chunk.length - this.position);
			System.arraycopy(this.chunk, this.position, target, start, count);
			this.position += count;
			return count;
		}

		private boolean ensureAvailable() throws IOException {
			if (this.chunk == null) {
				throw new IOException("Stream closed");
			}
			if (this.position == this.chunk.length && this.mayHaveMore) {
				if (Thread.currentThread().isInterrupted()) {
					throw new InterruptedIOException("Tool result read interrupted");
				}
				this.chunk = JdbcToolResultStore.this.read(this.key, this.nextOffset, SCAN_CHUNK_SIZE)
					.orElseThrow(() -> new IOException("Tool result expired or removed during read"));
				this.nextOffset += this.chunk.length;
				this.mayHaveMore = this.chunk.length == SCAN_CHUNK_SIZE;
				this.position = 0;
			}
			return this.position < this.chunk.length;
		}

		@Override
		public void close() {
			this.chunk = null;
		}

	}

}
