package io.github.mattserra06.ai.toolresult.jdbc;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.mattserra06.ai.toolresult.ToolResultKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JdbcToolResultStoreTests {

	@Test
	void checksExpirationAfterBorrowingTheConnection() {
		var clock = mock(Clock.class);
		var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "") {
			@Override
			public Connection getConnection() throws SQLException {
				when(clock.millis()).thenReturn(200L);
				return super.getConnection();
			}
		};
		new ResourceDatabasePopulator(new DefaultResourceLoader().getResource(JdbcToolResultStore.SCHEMA))
			.execute(source);
		var store = new JdbcToolResultStore(new JdbcTemplate(source), clock);
		var key = ToolResultKey.of("scope", UUID.randomUUID());
		store.save(key, "expired", Instant.ofEpochMilli(200));
		when(clock.millis()).thenReturn(100L);
		assertThat(store.find(key)).isEmpty();
		when(clock.millis()).thenReturn(100L);
		assertThat(store.read(key, 0, 10)).isEmpty();
	}

	@Test
	void interruptionStopsCleanupBetweenCommittedBatches() {
		var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
		new ResourceDatabasePopulator(new DefaultResourceLoader().getResource(JdbcToolResultStore.SCHEMA))
			.execute(source);
		var store = new JdbcToolResultStore(source);
		for (int i = 0; i < 3; i++) {
			store.save(ToolResultKey.of("user/a", UUID.randomUUID()), "expired", Instant.EPOCH);
		}
		var jdbc = new JdbcTemplate(source) {

			@Override
			public int update(String sql, Object... args) {
				int deleted = super.update(sql, args);
				TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {

					@Override
					public void afterCommit() {
						Thread.currentThread().interrupt();
					}

				});
				return deleted;
			}

		};
		try {
			new JdbcToolResultStore(jdbc, Clock.systemUTC(), 2).deleteExpired();
			assertThat(Thread.currentThread().isInterrupted()).isTrue();
		}
		finally {
			Thread.interrupted();
		}
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM AI_TOOL_RESULT", Integer.class)).isEqualTo(1);
		store.deleteExpired();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM AI_TOOL_RESULT", Integer.class)).isZero();
	}

	@Test
	void interruptionStopsStreamingBeforeAnotherQuery() throws IOException {
		var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
		new ResourceDatabasePopulator(new DefaultResourceLoader().getResource(JdbcToolResultStore.SCHEMA))
			.execute(source);
		var jdbc = new CountingJdbcTemplate(source);
		var store = new JdbcToolResultStore(jdbc, Clock.systemUTC());
		var key = ToolResultKey.of("scope", UUID.randomUUID());
		store.save(key, "a".repeat(1024 * 1024), Instant.now().plusSeconds(60));
		try (var stream = store.openStream(key, 0).orElseThrow()) {
			assertThat(stream.readNBytes(64 * 1024)).hasSize(64 * 1024);
			try {
				Thread.currentThread().interrupt();
				assertThatThrownBy(stream::readAllBytes).isInstanceOf(InterruptedIOException.class);
				assertThat(Thread.currentThread().isInterrupted()).isTrue();
			}
			finally {
				Thread.interrupted();
			}
			assertThat(jdbc.queries).isEqualTo(1);
		}
	}

	@Test
	void growsSlicesLazilyAndStopsAtExactChunkBoundaries() throws IOException {
		var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
		new ResourceDatabasePopulator(new DefaultResourceLoader().getResource(JdbcToolResultStore.SCHEMA))
			.execute(source);
		var jdbc = new CountingJdbcTemplate(source);
		Instant now = Instant.parse("2026-01-01T10:00:00Z");
		var store = new JdbcToolResultStore(jdbc, Clock.fixed(now, ZoneOffset.UTC));
		var key = ToolResultKey.of("user/a", UUID.randomUUID());
		int initial = 64 * 1024;
		int scan = 256 * 1024;
		// Start at byte 2. Split the four-byte character across the first two slices.
		String data = "é" + "a".repeat(initial - 1) + "🚀" + "b".repeat(scan - 3) + "c".repeat(scan);
		store.save(key, data, now.plusSeconds(5));
		byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
		try (var stream = store.openStream(key, 2).orElseThrow()) {
			assertThat(stream.readNBytes(initial)).isEqualTo(Arrays.copyOfRange(bytes, 2, 2 + initial));
			assertThat(jdbc.queries).isEqualTo(1);
			assertThat(stream.readNBytes(scan)).isEqualTo(Arrays.copyOfRange(bytes, 2 + initial, 2 + initial + scan));
			assertThat(jdbc.queries).isEqualTo(2);
			assertThat(stream.readNBytes(scan)).isEqualTo(Arrays.copyOfRange(bytes, 2 + initial + scan, bytes.length));
			assertThat(jdbc.queries).isEqualTo(3);
			assertThat(stream.read()).isEqualTo(-1);
			assertThat(stream.read()).isEqualTo(-1);
			assertThat(jdbc.queries).isEqualTo(4);
		}
		try (var stream = store.openStream(key, bytes.length - initial).orElseThrow()) {
			assertThat(stream.readAllBytes()).hasSize(initial);
		}
		try (var stream = store.openStream(key, 2).orElseThrow()) {
			assertThat(stream.readNBytes(initial + scan)).hasSize(initial + scan);
			jdbc.update("UPDATE AI_TOOL_RESULT SET EXPIRES_AT = ? WHERE RESULT_KEY = ?", now.toEpochMilli(),
					key.value());
			assertThatThrownBy(stream::read).isInstanceOf(IOException.class);
		}
	}

	@Test
	void h2() throws IOException {
		verifyStore(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
	}

	@Test
	void nonAutoCommitConnections() throws IOException {
		verifyStore(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "") {
			@Override
			public Connection getConnection() throws SQLException {
				Connection connection = super.getConnection();
				connection.setAutoCommit(false);
				return connection;
			}
		});
	}

	@Test
	@EnabledIfEnvironmentVariable(named = "TOOL_RESULTS_TEST_POSTGRES_URL", matches = "jdbc:postgresql:.*")
	void postgres() throws IOException {
		verifyStore(new DriverManagerDataSource(System.getenv("TOOL_RESULTS_TEST_POSTGRES_URL"),
				System.getenv("TOOL_RESULTS_TEST_POSTGRES_USER"), System.getenv("TOOL_RESULTS_TEST_POSTGRES_PASSWORD")),
				new ClassPathResource("postgresql.sql", JdbcToolResultStore.class));
	}

	private void verifyStore(DataSource dataSource, Resource... extraScripts) throws IOException {
		var schema = new ResourceDatabasePopulator(new DefaultResourceLoader().getResource(JdbcToolResultStore.SCHEMA));
		schema.addScripts(extraScripts);
		schema.execute(dataSource);
		schema.execute(dataSource);
		Instant now = Instant.parse("2026-01-01T10:00:00Z");
		var jdbc = new JdbcTemplate(dataSource);
		var store = new JdbcToolResultStore(jdbc, Clock.fixed(now, ZoneOffset.UTC));
		UUID ref = UUID.randomUUID();
		var key = ToolResultKey.of("user/a", ref);
		String data = "texte\u0000\n🚀".repeat(60000);
		store.save(key, data, now.plusSeconds(5));
		assertThat(store.find(key)).contains(data);
		byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
		try (var stream = store.openStream(key, 7).orElseThrow()) {
			assertThat(stream.read()).isEqualTo(0xf0);
			assertThat(stream.readAllBytes()).isEqualTo(Arrays.copyOfRange(bytes, 8, bytes.length));
			assertThat(stream.read()).isEqualTo(-1);
		}
		try (var empty = store.openStream(key, Long.MAX_VALUE - Long.BYTES).orElseThrow()) {
			assertThat(empty.read()).isEqualTo(-1);
		}
		assertThat(store.openStream(ToolResultKey.of("user/b", ref), 0)).isEmpty();
		assertThat(store.read(key, 7, 4).orElseThrow()).isEqualTo("🚀".getBytes(StandardCharsets.UTF_8));
		assertThat(store.read(key, bytes.length, 10).orElseThrow()).isEmpty();
		assertThat(store.read(ToolResultKey.of("user/b", ref), 0, 10)).isEmpty();
		assertThat(store.find(ToolResultKey.of("user/b", ref))).isEmpty();
		var later = new JdbcToolResultStore(jdbc, Clock.fixed(now.plusSeconds(5), ZoneOffset.UTC));
		assertThat(later.find(key)).isEmpty();
		assertThat(later.openStream(key, 0)).isEmpty();
		assertThat(later.read(key, 0, 100)).isEmpty();
		assertThat(store.find(key)).isPresent();
		// The second slice is fetched lazily. Never report a truncated scan as EOF.
		var stream = store.openStream(key, 0).orElseThrow();
		try (stream) {
			later.deleteExpired();
			assertThat(stream.read()).isEqualTo('t');
			assertThatThrownBy(stream::readAllBytes).isInstanceOf(IOException.class);
		}
		assertThatThrownBy(stream::read).isInstanceOf(IOException.class);
		assertThat(store.find(key)).isEmpty();

		var supports = new TransactionTemplate(new JdbcTransactionManager(dataSource));
		supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);
		supports.executeWithoutResult(status -> {
			jdbc.queryForObject("SELECT 1", Integer.class);
			store.save(key, "persisted", now.plusSeconds(5));
		});
		assertThat(store.find(key)).contains("persisted");
		later.deleteExpired();

		// A caught storage failure must leave the caller's transaction usable. PostgreSQL
		// would reject the SELECT after a duplicate key without a savepoint rollback.
		new TransactionTemplate(new JdbcTransactionManager(dataSource)).executeWithoutResult(status -> {
			store.save(key, "first", now.plusSeconds(5));
			assertThatThrownBy(() -> store.save(key, "second", now.plusSeconds(5)))
				.isInstanceOf(DuplicateKeyException.class);
			assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
			assertThat(store.find(key)).contains("first");
			status.setRollbackOnly();
		});
		assertThat(store.find(key)).isEmpty();
		verifyBatchedCleanup(dataSource, now);
		later.deleteExpired();
	}

	private void verifyBatchedCleanup(DataSource source, Instant now) {
		var clock = Clock.fixed(now, ZoneOffset.UTC);
		var store = new JdbcToolResultStore(new JdbcTemplate(source), clock);
		var live = ToolResultKey.of("user/a", UUID.randomUUID());
		store.save(live, "live", now.plusMillis(1));
		for (int i = 0; i < 5; i++) {
			store.save(ToolResultKey.of("user/a", UUID.randomUUID()), "expired", now);
		}
		var batches = new ArrayList<Integer>();
		var jdbc = new JdbcTemplate(source) {

			@Override
			public int update(String sql, Object... args) {
				int deleted = super.update(sql, args);
				batches.add(deleted);
				return deleted;
			}

		};
		var cleaner = new JdbcToolResultStore(jdbc, clock, 2);
		String expired = "SELECT COUNT(*) FROM AI_TOOL_RESULT WHERE EXPIRES_AT <= ?";
		new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status -> {
			cleaner.deleteExpired();
			assertThat(batches).containsExactly(2, 2, 1);
			assertThat(jdbc.queryForObject(expired, Integer.class, clock.millis())).isZero();
			status.setRollbackOnly();
		});
		assertThat(jdbc.queryForObject(expired, Integer.class, clock.millis())).isEqualTo(5);
		batches.clear();
		cleaner.deleteExpired();
		assertThat(batches).containsExactly(2, 2, 1);
		assertThat(jdbc.queryForObject(expired, Integer.class, clock.millis())).isZero();
		assertThat(store.find(live)).contains("live");
	}

	private static final class CountingJdbcTemplate extends JdbcTemplate {

		private int queries;

		CountingJdbcTemplate(DataSource source) {
			super(source);
		}

		@Override
		public <T> List<T> query(String sql, PreparedStatementSetter setter, RowMapper<T> mapper) {
			this.queries++;
			return super.query(sql, setter, mapper);
		}

	}

}
