package io.github.mattserra06.ai.toolresult.jdbc;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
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

import io.github.mattserra06.ai.toolresult.ToolResultKey;
import io.github.mattserra06.ai.toolresult.ToolResultStore;

/**
 * JDBC storage for PostgreSQL and H2. Operations in a Spring-managed transaction
 * participate in its outcome. Rolling back that transaction also discards its new
 * references. JDBC savepoints protect the caller from ordinary statement failures.
 */
public final class JdbcToolResultStore implements ToolResultStore {

	public static final String SCHEMA = "classpath:io/github/mattserra06/ai/toolresult/jdbc/schema.sql";

	private static final int INITIAL_CHUNK_SIZE = 64 * 1024;

	private static final int SCAN_CHUNK_SIZE = 256 * 1024;

	private final JdbcTemplate jdbc;

	private final TransactionTemplate transactions;

	private final Clock clock;

	public JdbcToolResultStore(DataSource dataSource) {
		this(new JdbcTemplate(dataSource), Clock.systemUTC());
	}

	public JdbcToolResultStore(JdbcTemplate jdbc, Clock clock) {
		Assert.notNull(jdbc, "A JdbcTemplate is required");
		Assert.notNull(jdbc.getDataSource(), "A DataSource is required");
		Assert.notNull(clock, "A clock is required");
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));
		this.clock = clock;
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
		return execute(() -> this.jdbc
			.query("SELECT CONTENT FROM AI_TOOL_RESULT WHERE RESULT_KEY = ? AND EXPIRES_AT > ?",
					(rs, row) -> new String(rs.getBytes(1), StandardCharsets.UTF_8), key.value(), this.clock.millis())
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
		return execute(() -> this.jdbc
			.query("SELECT SUBSTRING(CONTENT FROM ? FOR ?) FROM AI_TOOL_RESULT WHERE RESULT_KEY = ? AND EXPIRES_AT > ?",
					(rs, row) -> rs.getBytes(1), start, count, key.value(), this.clock.millis())
			.stream()
			.findFirst());
	}

	@Override
	public Optional<InputStream> openStream(ToolResultKey key, long byteOffset) {
		// PostgreSQL's JDBC driver materializes bytea even with getBinaryStream().
		// Keep early matches cheap. Only longer scans fetch larger slices to reduce
		// transaction round trips without holding a connection between reads.
		return read(key, byteOffset, INITIAL_CHUNK_SIZE).map(bytes -> new ResultInputStream(key, byteOffset, bytes));
	}

	@Override
	public void deleteExpired() {
		execute(() -> this.jdbc.update("DELETE FROM AI_TOOL_RESULT WHERE EXPIRES_AT <= ?", this.clock.millis()));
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
