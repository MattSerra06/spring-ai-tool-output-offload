package io.github.mattserra06.ai.toolresult.jdbc;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.mattserra06.ai.toolresult.ToolResultKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcToolResultStoreTests {

	@Test
	void h2() {
		verifyStore(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
	}

	@Test
	void nonAutoCommitConnections() {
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
	void postgres() {
		verifyStore(new DriverManagerDataSource(System.getenv("TOOL_RESULTS_TEST_POSTGRES_URL"),
				System.getenv("TOOL_RESULTS_TEST_POSTGRES_USER"),
				System.getenv("TOOL_RESULTS_TEST_POSTGRES_PASSWORD")));
	}

	private void verifyStore(DataSource dataSource) {
		var schema = new ResourceDatabasePopulator(new DefaultResourceLoader().getResource(JdbcToolResultStore.SCHEMA));
		schema.execute(dataSource);
		schema.execute(dataSource);
		Instant now = Instant.parse("2026-01-01T10:00:00Z");
		var jdbc = new JdbcTemplate(dataSource);
		var store = new JdbcToolResultStore(jdbc, Clock.fixed(now, ZoneOffset.UTC));
		UUID ref = UUID.randomUUID();
		var key = ToolResultKey.of("user/a", ref);
		String data = "texte\u0000\n🚀".repeat(20000);
		store.save(key, data, now.plusSeconds(5));
		assertThat(store.find(key)).contains(data);
		assertThat(store.read(key, 7, 4).orElseThrow()).isEqualTo("🚀".getBytes(StandardCharsets.UTF_8));
		assertThat(store.read(key, data.getBytes(StandardCharsets.UTF_8).length, 10).orElseThrow()).isEmpty();
		assertThat(store.read(ToolResultKey.of("user/b", ref), 0, 10)).isEmpty();
		assertThat(store.find(ToolResultKey.of("user/b", ref))).isEmpty();
		var later = new JdbcToolResultStore(jdbc, Clock.fixed(now.plusSeconds(5), ZoneOffset.UTC));
		assertThat(later.find(key)).isEmpty();
		assertThat(later.read(key, 0, 100)).isEmpty();
		assertThat(store.find(key)).isPresent();
		later.deleteExpired();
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
	}

}
