package io.github.mattserra06.ai.toolresult.autoconfigure;

import java.nio.file.Path;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.DefaultToolCallingManager;

import io.github.mattserra06.ai.toolresult.ToolResultAdvisor;
import io.github.mattserra06.ai.toolresult.FileSystemToolResultStore;
import io.github.mattserra06.ai.toolresult.ToolResultStore;
import io.github.mattserra06.ai.toolresult.jdbc.JdbcToolResultStore;

import static org.assertj.core.api.Assertions.assertThat;

class ToolResultStoreAutoConfigurationTests {

	private final ApplicationContextRunner context = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(ToolResultStoreAutoConfiguration.class,
				JdbcToolResultStoreAutoConfiguration.class))
		.withBean(ToolCallingManager.class, () -> ToolCallingManager.builder().build());

	@TempDir
	Path directory;

	private DataSource dataSource() {
		return new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
	}

	@Test
	void fileStarterNeedsNoJdbc() {
		this.context
			.withClassLoader(
					new FilteredClassLoader("org.springframework.jdbc", "io.github.mattserra06.ai.toolresult.jdbc"))
			.run(ctx -> {
				assertThat(ctx).hasSingleBean(FileSystemToolResultStore.class);
				assertThat(ctx.getBean(ToolCallingManager.class)).isInstanceOf(DefaultToolCallingManager.class);
				assertThat(ctx).hasSingleBean(ToolResultAdvisor.Builder.class);
			});
	}

	@Test
	void disablingToolCallingDoesNotInstallTheAdvisor() {
		this.context.withPropertyValues("spring.ai.chat.client.tool-calling.enabled=false")
			.run(ctx -> assertThat(ctx).doesNotHaveBean(ToolResultAdvisor.Builder.class));
	}

	@Test
	void failsStartupWhenTheRequiredSchemaCannotBeCreated() {
		var source = dataSource();
		new org.springframework.jdbc.core.JdbcTemplate(source).execute("CREATE TABLE AI_TOOL_RESULT (ID INT)");
		this.context.withBean(DataSource.class, () -> source)
			.withPropertyValues("spring.ai.tool-result-store.jdbc.initialize-schema=always")
			.run(ctx -> {
				assertThat(ctx).hasFailed();
				assertThat(ctx.getStartupFailure()).hasStackTraceContaining("AI_TOOL_RESULT_EXPIRY");
			});
	}

	@Test
	void prefersJdbcAndInitializesEmbeddedDatabase() {
		this.context.withBean(DataSource.class, this::dataSource).run(ctx -> {
			assertThat(ctx).hasSingleBean(ToolResultStore.class).hasSingleBean(JdbcToolResultStore.class);
			ctx.getBean(ToolResultStore.class).deleteExpired();
		});
	}

	@Test
	void fileOverrideAndCustomStoreTakePrecedence() {
		this.context.withBean(DataSource.class, this::dataSource)
			.withPropertyValues("spring.ai.tool-result-store.type=file")
			.run(ctx -> assertThat(ctx).hasSingleBean(FileSystemToolResultStore.class)
				.doesNotHaveBean("toolResultSchemaInitializer"));
		var custom = new FileSystemToolResultStore(this.directory);
		this.context.withBean(DataSource.class, this::dataSource)
			.withBean(ToolResultStore.class, () -> custom)
			.run(ctx -> {
				assertThat(ctx.getBean(ToolResultStore.class)).isSameAs(custom);
				assertThat(ctx).doesNotHaveBean("toolResultSchemaInitializer");
			});
	}

	@Test
	void preservesConcreteManagerAndCustomAdvisor() {
		var manager = ToolCallingManager.builder().build();
		var custom = ToolCallingAdvisor.builder().toolCallingManager(manager);
		new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(ToolResultStoreAutoConfiguration.class))
			.withBean(DefaultToolCallingManager.class, () -> manager)
			.withBean(ToolCallingAdvisor.Builder.class, () -> custom)
			.run(ctx -> {
				assertThat(ctx.getBean(DefaultToolCallingManager.class)).isSameAs(manager);
				assertThat(ctx.getBean(ToolCallingAdvisor.Builder.class)).isSameAs(custom);
				assertThat(ctx).doesNotHaveBean(ToolResultAdvisor.Builder.class);
			});
	}

	@Test
	void disabledLeavesManagerUntouched() {
		this.context.withPropertyValues("spring.ai.tool-result-store.enabled=false").run(ctx -> {
			assertThat(ctx).doesNotHaveBean(ToolResultStore.class);
			assertThat(ctx.getBean(ToolCallingManager.class)).isInstanceOf(DefaultToolCallingManager.class);
		});
	}

	@Test
	void missingRequiredDataSourceFailsFast() {
		this.context.withPropertyValues("spring.ai.tool-result-store.type=jdbc")
			.run(ctx -> assertThat(ctx).hasFailed());
	}

}
