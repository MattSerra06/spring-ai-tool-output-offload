package io.github.mattserra06.ai.toolresult;

import java.time.Instant;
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
				var store = ctx.getBean(ToolResultStore.class);
				assertThat(store).isInstanceOf(JdbcToolResultStore.class);
				var key = ToolResultKey.of("starter", UUID.randomUUID());
				store.save(key, "postgres", Instant.now().plusSeconds(60));
				assertThat(store.find(key)).contains("postgres");
			});
	}

}
