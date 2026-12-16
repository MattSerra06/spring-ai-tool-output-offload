package io.github.mattserra06.ai.toolresult;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import io.github.mattserra06.ai.toolresult.jdbc.JdbcToolResultStore;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresStarterTests {

	@Configuration(proxyBeanMethods = false)
	@EnableAutoConfiguration
	static class Application {

	}

	@Test
	@EnabledIfEnvironmentVariable(named = "TOOL_RESULTS_TEST_POSTGRES_URL", matches = "jdbc:postgresql:.*")
	void loadsFromTheStarterAlone() {
		String url = System.getenv("TOOL_RESULTS_TEST_POSTGRES_URL");
		String user = System.getenv("TOOL_RESULTS_TEST_POSTGRES_USER");
		String password = System.getenv("TOOL_RESULTS_TEST_POSTGRES_PASSWORD");
		var jdbc = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
		// The store's own integration test may already have populated the default schema.
		String schema = "starter_" + UUID.randomUUID().toString().replace("-", "");
		jdbc.execute("CREATE SCHEMA " + schema);
		try {
			verifyStarter(url, user, password, schema);
		}
		finally {
			jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
		}
	}

	private void verifyStarter(String url, String user, String password, String schema) {
		new ApplicationContextRunner().withUserConfiguration(Application.class)
			.withBean(ChatModel.class, () -> prompt -> {
				throw new UnsupportedOperationException();
			})
			.withPropertyValues("spring.datasource.url=" + url, "spring.datasource.username=" + user,
					"spring.datasource.password=" + password, "spring.datasource.hikari.schema=" + schema,
					"spring.ai.tool-result-store.jdbc.initialize-schema=always")
			.run(ctx -> {
				assertThat(ctx).hasSingleBean(ToolResultStore.class).hasSingleBean(ChatClient.Builder.class);
				assertThat(ctx).hasSingleBean(ToolResultAdvisor.Builder.class);
				assertThat(ctx.getBean(ToolCallingManager.class)).isNotInstanceOf(ToolResultStoringManager.class);
				assertThat(ctx.getBean(JdbcTemplate.class).queryForObject("SELECT current_schema()", String.class))
					.isEqualTo(schema);
				assertThat(ctx.getBean(JdbcTemplate.class).queryForObject("""
						SELECT attstorage FROM pg_attribute
						WHERE attrelid = 'ai_tool_result'::regclass AND attname = 'content'
						""", String.class)).isEqualTo("e");
				var store = ctx.getBean(ToolResultStore.class);
				assertThat(store).isInstanceOf(JdbcToolResultStore.class);
				verifySearch(store, ctx.getBean(ToolResultProcessor.class));
			});
	}

	// The first code point of the literal spans two 64 KiB JDBC fetches.
	private void verifySearch(ToolResultStore store, ToolResultProcessor processor) {
		var reader = processor.reader("starter");
		var ref = UUID.randomUUID();
		String prefix = "界".repeat(21845);
		String content = prefix + "🚀\u0000found" + prefix;
		store.save(reader.key(ref), content, Instant.now().plusSeconds(60));
		String request = ToolResultText.JSON.writeValueAsString(Map.of("ref", ref, "query", "🚀\u0000"));
		var result = ToolResultText.JSON.readTree(processor.grep(reader).call(request));
		int offset = result.at("/matches/0/offset").asInt(-1);
		assertThat(offset).isEqualTo(prefix.length());
		var page = reader.call(ToolResultText.JSON.writeValueAsString(Map.of("ref", ref, "offset", offset)));
		assertThat(ToolResultText.JSON.readTree(page).get("content").asString()).startsWith("🚀\u0000found");
		assertThat(processor.grep(processor.reader("another")).call(request)).contains("Unknown or expired");
	}

}
