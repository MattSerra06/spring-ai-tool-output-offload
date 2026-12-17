package io.github.mattserra06.ai.toolresult.jdbc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.mattserra06.ai.toolresult.SearchableToolResultStore.Match;
import io.github.mattserra06.ai.toolresult.SearchableToolResultStore.SearchRequest;
import io.github.mattserra06.ai.toolresult.ToolResultKey;

/** Search uncompressed ASCII results in one round trip, including embedded NULs. */
final class PostgreSqlToolResultSearch {

	// Equal UTF-8 byte and UTF-16 unit counts guarantee ASCII for the saved result.
	// Compressed TOAST values can require decompressing the prefix on every step.
	// Scan 16 KiB of candidate starts plus lookahead, resuming after each hit.
	// OFFSET 0 keeps PostgreSQL from inlining and repeating POSITION.
	private static final String SEARCH = """
			WITH RECURSIVE source AS (
			    SELECT CONTENT, ?::bytea AS needle, LEAST(?, OCTET_LENGTH(CONTENT)) AS stop_at
			    FROM AI_TOOL_RESULT
			    WHERE RESULT_KEY = ? AND EXPIRES_AT > ? AND OCTET_LENGTH(CONTENT) = ?
			        AND pg_column_size(CONTENT) >= OCTET_LENGTH(CONTENT)
			), scan(found, cursor_at, hit) AS (
			    SELECT 0, ?::int, NULL::int
			    UNION ALL
			    SELECT found + (pos > 0)::int,
			        cursor_at + CASE WHEN pos > 0 THEN pos - 1 + OCTET_LENGTH(needle) ELSE 16384 END,
			        CASE WHEN pos > 0 THEN cursor_at + pos - 1 END
			    FROM scan CROSS JOIN source CROSS JOIN LATERAL (
			        SELECT POSITION(needle IN SUBSTRING(CONTENT FROM cursor_at + 1
			            FOR LEAST(16384, stop_at - cursor_at) + OCTET_LENGTH(needle) - 1)) AS pos
			        WHERE cursor_at < stop_at AND found < ?
			        OFFSET 0
			    ) step
			)
			SELECT hit, SUBSTRING(CONTENT FROM hit + 1 - ? FOR ?) AS excerpt
			FROM source LEFT JOIN scan ON hit IS NOT NULL ORDER BY hit
			""";

	private PostgreSqlToolResultSearch() {
	}

	static Optional<List<Match>> search(JdbcTemplate jdbc, ToolResultKey key, SearchRequest request, long nowMillis) {
		return search(jdbc, key, request, nowMillis, 0);
	}

	static Optional<List<Match>> search(JdbcTemplate jdbc, ToolResultKey key, SearchRequest request, long nowMillis,
			int precedingChars) {
		return jdbc.execute((ConnectionCallback<Optional<List<Match>>>) connection -> {
			if (!"PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())) {
				return Optional.empty();
			}
			try (var statement = connection.prepareStatement(SEARCH)) {
				// A lower JDBC row limit would silently discard matches before
				// pagination.
				int maxRows = statement.getMaxRows();
				if (maxRows > 0 && maxRows < request.maxMatches()) {
					return Optional.empty();
				}
				statement.setBytes(1, request.query().getBytes(StandardCharsets.UTF_8));
				statement.setInt(2, request.endExclusive());
				statement.setString(3, key.value());
				statement.setLong(4, nowMillis);
				statement.setInt(5, request.resultLength());
				statement.setInt(6, request.offset());
				statement.setInt(7, request.maxMatches());
				// PostgreSQL clips a start below one while keeping the end fixed.
				statement.setInt(8, precedingChars);
				statement.setInt(9, request.excerptLength() + precedingChars);
				try (var rows = statement.executeQuery()) {
					// The left join returns one null hit for a valid miss and no rows
					// when the source is missing, expired or requires the Java scanner.
					if (!rows.next()) {
						return Optional.empty();
					}
					var matches = new ArrayList<Match>();
					do {
						int offset = rows.getInt(1);
						if (!rows.wasNull()) {
							matches.add(new Match(offset, new String(rows.getBytes(2), StandardCharsets.UTF_8)));
						}
					}
					while (rows.next());
					return Optional.of(List.copyOf(matches));
				}
			}
		});
	}

}
