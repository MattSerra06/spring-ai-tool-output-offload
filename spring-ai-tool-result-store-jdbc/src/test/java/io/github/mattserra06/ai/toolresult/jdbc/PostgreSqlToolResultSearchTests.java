package io.github.mattserra06.ai.toolresult.jdbc;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.mattserra06.ai.toolresult.SearchableToolResultStore.Match;
import io.github.mattserra06.ai.toolresult.SearchableToolResultStore.SearchRequest;
import io.github.mattserra06.ai.toolresult.ToolResultKey;

import static org.assertj.core.api.Assertions.assertThat;

class PostgreSqlToolResultSearchTests {

	private static final int SIZE = 128 * 1024;

	private static final Instant EXPIRY = Instant.ofEpochMilli(Long.MAX_VALUE);

	private static final Clock NOW = Clock.fixed(EXPIRY.minusMillis(1), ZoneOffset.UTC);

	@Test
	void skipsOtherDatabasesBeforeExecutingSql() {
		var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID(), "sa", ""));
		var request = new SearchRequest("a", 0, SIZE, SIZE, 20, 96);
		var key = ToolResultKey.of("user/a", UUID.randomUUID());
		assertThat(PostgreSqlToolResultSearch.search(jdbc, key, request, NOW, 0)).isEmpty();
	}

	@Test
	@EnabledIfEnvironmentVariable(named = "TOOL_RESULTS_TEST_POSTGRES_URL", matches = "jdbc:postgresql:.*")
	void searchesInTheCallersTransaction() {
		var source = new DriverManagerDataSource(System.getenv("TOOL_RESULTS_TEST_POSTGRES_URL"),
				System.getenv("TOOL_RESULTS_TEST_POSTGRES_USER"), System.getenv("TOOL_RESULTS_TEST_POSTGRES_PASSWORD"));
		var jdbc = new JdbcTemplate(source);
		var store = new JdbcToolResultStore(jdbc, NOW);
		new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status -> {
			// A temporary table isolates both the rows and the TOAST storage settings.
			jdbc.execute("""
					CREATE TEMPORARY TABLE AI_TOOL_RESULT (
					    RESULT_KEY VARCHAR(64) PRIMARY KEY, CONTENT BYTEA NOT NULL, EXPIRES_AT BIGINT NOT NULL
					) ON COMMIT DROP
					""");
			var compressed = ToolResultKey.of("user/a", UUID.randomUUID());
			store.save(compressed, "a".repeat(SIZE), EXPIRY);
			var request = new SearchRequest("a", 0, SIZE, SIZE, 20, 96);
			assertThat(store.search(compressed, request)).isEmpty();
			jdbc.execute("ALTER TABLE AI_TOOL_RESULT ALTER COLUMN CONTENT SET STORAGE EXTERNAL");
			verifyFallbacks(jdbc, store);
			verifyMatches(jdbc, store);
		});
	}

	private void verifyFallbacks(JdbcTemplate jdbc, JdbcToolResultStore store) {
		UUID ref = UUID.randomUUID();
		var key = ToolResultKey.of("user/a", ref);
		store.save(key, "a".repeat(SIZE), EXPIRY);
		var request = new SearchRequest("a", 0, SIZE, SIZE, 20, 96);
		assertThat(PostgreSqlToolResultSearch.search(jdbc, ToolResultKey.of("user/b", ref), request, NOW, 0)).isEmpty();
		assertThat(PostgreSqlToolResultSearch.search(jdbc, key, request, Clock.fixed(EXPIRY, ZoneOffset.UTC), 0))
			.isEmpty();
		var unicode = ToolResultKey.of("user/a", UUID.randomUUID());
		store.save(unicode, "é🚀" + "a".repeat(SIZE - 3), EXPIRY);
		assertThat(store.search(unicode, request)).isEmpty();
		var miss = new SearchRequest("🚀", 0, SIZE, SIZE, 20, 96);
		assertThat(store.search(key, miss)).contains(List.of());
		var disabled = new JdbcToolResultStore(jdbc.getDataSource(), JdbcToolResultStore.DEFAULT_CLEANUP_BATCH_SIZE,
				false);
		assertThat(disabled.search(key, miss)).isEmpty();
	}

	private void verifyMatches(JdbcTemplate jdbc, JdbcToolResultStore store) {
		var key = ToolResultKey.of("user/a", UUID.randomUUID());
		int start = 10;
		int boundary = start + 16384;
		String data = "x".repeat(boundary - 1) + "a\u0000bc" + "x".repeat(SIZE - boundary - 7) + "aaaa";
		store.save(key, data, EXPIRY);
		var exact = new SearchRequest("a\u0000b", start, SIZE, 16384, 20, 4);
		assertThat(store.search(key, exact)).contains(List.of(new Match(boundary - 1, "a\u0000bc")));
		var before = new SearchRequest("a\u0000b", start, SIZE, 16383, 20, 4);
		assertThat(store.search(key, before)).contains(List.of());
		var fromZero = new SearchRequest("xx", 0, SIZE, SIZE, 2, 3);
		assertThat(PostgreSqlToolResultSearch.search(jdbc, key, fromZero, NOW, 0))
			.contains(List.of(new Match(0, "xxx"), new Match(2, "xxx")));
		var tail = new SearchRequest("aa", 0, SIZE, SIZE, 20, 96);
		assertThat(store.search(key, tail)).contains(List.of(new Match(SIZE - 4, "aaaa"), new Match(SIZE - 2, "aa")));
		assertThat(store.searchWithContext(key, fromZero, 512))
			.contains(List.of(new Match(0, "xxx"), new Match(2, "xxxxx")));
		assertThat(store.searchWithContext(key, exact, 4)).contains(List.of(new Match(boundary - 1, "xxxxa\u0000bc")));
		assertThat(store.searchWithContext(key, tail, 2))
			.contains(List.of(new Match(SIZE - 4, "xxaaaa"), new Match(SIZE - 2, "aaaa")));
		assertThat(store.searchWithContext(key, exact, Integer.MAX_VALUE)).isEmpty();
		assertThat(store.searchWithContext(key, exact, -1)).isEmpty();
		var late = new SearchRequest("aa", SIZE - 1024, SIZE, 1024, 20, 96);
		assertThat(store.search(key, late)).isEqualTo(store.search(key, tail));
		var miss = new SearchRequest("missing", SIZE - 1024, SIZE, 1024, 20, 96);
		assertThat(store.search(key, miss)).contains(List.of());
		jdbc.setMaxRows(1);
		assertThat(store.search(key, tail)).isEmpty();
	}

}
