package io.github.mattserra06.ai.toolresult.autoconfigure;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import io.github.mattserra06.ai.toolresult.FileSystemToolResultStore;
import io.github.mattserra06.ai.toolresult.ToolResultAdvisor;
import io.github.mattserra06.ai.toolresult.ToolResultKey;
import io.github.mattserra06.ai.toolresult.ToolResultLimits;
import io.github.mattserra06.ai.toolresult.ToolResultProcessor;
import io.github.mattserra06.ai.toolresult.ToolResultStore;
import io.github.mattserra06.ai.toolresult.jdbc.JdbcToolResultStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ToolResultStoreAutoConfigurationTests {

	@TempDir
	Path directory;

	private ApplicationContextRunner context() {
		return new ApplicationContextRunner()
			.withPropertyValues("spring.ai.tool-result-store.directory=" + this.directory)
			.withConfiguration(AutoConfigurations.of(ToolResultStoreAutoConfiguration.class,
					JdbcToolResultStoreAutoConfiguration.class))
			.withBean(ToolCallingManager.class, () -> ToolCallingManager.builder().build());
	}

	private DataSource dataSource() {
		return new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
	}

	@Test
	void usesTheSameTokenBudgetsAsManualWiring() {
		context().run(ctx -> {
			var limits = ctx.getBean(ToolResultStoreProperties.class).limits();
			assertThat(limits).isEqualTo(ToolResultLimits.defaults());
			assertThat(limits.maxResultTokens()).isEqualTo(8192);
			assertThat(limits.maxBatchTokens()).isEqualTo(16384);
			assertThat(limits.previewTokens()).isEqualTo(128);
			assertThat(limits.pageTokens()).isEqualTo(2048);
		});
	}

	@Test
	void supportsExplicitLowerThresholds() {
		context()
			.withPropertyValues("spring.ai.tool-result-store.max-result-tokens=4096",
					"spring.ai.tool-result-store.max-batch-tokens=8192")
			.run(ctx -> {
				var limits = ctx.getBean(ToolResultStoreProperties.class).limits();
				assertThat(limits.maxResultTokens()).isEqualTo(4096);
				assertThat(limits.maxBatchTokens()).isEqualTo(8192);
			});
	}

	@ParameterizedTest
	@CsvSource({ "6000, 6000, 2048", "1024, 1024, 1024", "12000, 8192, 2048" })
	void derivesDefaultResultAndPageBudgetsWhenOnlyTheBatchIsConfigured(int batch, int result, int page) {
		context().withPropertyValues("spring.ai.tool-result-store.max-batch-tokens=" + batch).run(ctx -> {
			var limits = ctx.getBean(ToolResultStoreProperties.class).limits();
			assertThat(limits.maxBatchTokens()).isEqualTo(batch);
			assertThat(limits.maxResultTokens()).isEqualTo(result);
			assertThat(limits.pageTokens()).isEqualTo(page);
		});
	}

	@Test
	void rejectsAnExplicitResultLimitAboveTheBatchLimitEvenWhenItEqualsTheDefault() {
		context()
			.withPropertyValues("spring.ai.tool-result-store.max-result-tokens=8192",
					"spring.ai.tool-result-store.max-batch-tokens=6000")
			.run(ctx -> {
				assertThat(ctx).hasFailed();
				assertThat(ctx.getStartupFailure()).hasRootCauseMessage("max-batch-tokens must cover one result");
			});
	}

	@Test
	void allowsALargerPreviewWithoutChangingThePageBudget() {
		context().withPropertyValues("spring.ai.tool-result-store.preview-tokens=512").run(ctx -> {
			var limits = ctx.getBean(ToolResultStoreProperties.class).limits();
			assertThat(limits.previewTokens()).isEqualTo(512);
			assertThat(limits.pageTokens()).isEqualTo(2048);
		});
	}

	@Test
	void canDelegateCleanupToAnotherInstanceWithoutDisablingTheStore() {
		context().withPropertyValues("spring.ai.tool-result-store.cleanup-enabled=false").run(ctx -> {
			assertThat(ctx).hasSingleBean(ToolResultStore.class)
				.hasSingleBean(ToolResultProcessor.class)
				.doesNotHaveBean(ToolResultStoreAutoConfiguration.Cleanup.class);
		});
	}

	@Test
	void fileStarterNeedsNoJdbc() {
		context()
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
		context().withPropertyValues("spring.ai.chat.client.tool-calling.enabled=false")
			.run(ctx -> assertThat(ctx).doesNotHaveBean(ToolResultAdvisor.Builder.class));
	}

	@Test
	void failsStartupWhenTheRequiredSchemaCannotBeCreated() {
		var source = dataSource();
		new JdbcTemplate(source).execute("CREATE TABLE AI_TOOL_RESULT (ID INT)");
		context().withBean(DataSource.class, () -> source)
			.withPropertyValues("spring.ai.tool-result-store.jdbc.initialize-schema=always")
			.run(ctx -> {
				assertThat(ctx).hasFailed();
				assertThat(ctx.getStartupFailure()).hasStackTraceContaining("AI_TOOL_RESULT_EXPIRY");
			});
	}

	@Test
	void prefersJdbcAndInitializesEmbeddedDatabase() {
		context().withBean(DataSource.class, this::dataSource).run(ctx -> {
			assertThat(ctx).hasSingleBean(ToolResultStore.class).hasSingleBean(JdbcToolResultStore.class);
			assertThat(ctx.getBean(JdbcToolResultStoreProperties.class).getCleanupBatchSize())
				.isEqualTo(JdbcToolResultStore.DEFAULT_CLEANUP_BATCH_SIZE);
			ctx.getBean(ToolResultStore.class).deleteExpired();
		});
	}

	@Test
	void rejectsNonPositiveJdbcCleanupBatchSize() {
		context().withBean(DataSource.class, this::dataSource)
			.withPropertyValues("spring.ai.tool-result-store.jdbc.cleanup-batch-size=0")
			.run(ctx -> {
				assertThat(ctx).hasFailed();
				assertThat(ctx.getStartupFailure()).hasRootCauseMessage("cleanup-batch-size must be positive");
			});
	}

	@Test
	void sweepsExpiredRowsOnEveryRestartBeforeTheFirstInterval() {
		var source = dataSource();
		var jdbc = new JdbcTemplate(source);
		var application = context().withBean(DataSource.class, () -> source)
			.withPropertyValues("spring.ai.tool-result-store.cleanup-interval=1d",
					"spring.ai.tool-result-store.jdbc.cleanup-batch-size=2");
		var schema = new DefaultResourceLoader().getResource(JdbcToolResultStore.SCHEMA);
		new ResourceDatabasePopulator(schema).execute(source);
		var store = new JdbcToolResultStore(source);
		var live = ToolResultKey.of("scope", UUID.randomUUID());
		store.save(live, "live", Instant.now().plusSeconds(600));
		for (int restart = 0; restart < 2; restart++) {
			for (int i = 0; i < 5; i++) {
				store.save(ToolResultKey.of("scope", UUID.randomUUID()), "expired", Instant.EPOCH);
			}
			assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM AI_TOOL_RESULT", Integer.class)).isEqualTo(6);
			application.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx.getBean(JdbcToolResultStoreProperties.class).getCleanupBatchSize()).isEqualTo(2);
				await().untilAsserted(
						() -> assertThat(jdbc.queryForList("SELECT RESULT_KEY FROM AI_TOOL_RESULT", String.class))
							.containsExactly(live.value()));
			});
		}
	}

	@Test
	void jdbcSelectionUsesTheSameEnumBindingAsTheStoreProperties() {
		context().withBean(DataSource.class, this::dataSource)
			.withInitializer(ctx -> ctx.getEnvironment()
				.getPropertySources()
				.addFirst(new MapPropertySource("raw", Map.of("spring.ai.tool-result-store.type", " file "))))
			.run(ctx -> assertThat(ctx).hasSingleBean(FileSystemToolResultStore.class)
				.doesNotHaveBean("toolResultSchemaInitializer"));
		context().withBean(DataSource.class, this::dataSource)
			.withPropertyValues("spring.ai.tool-result-store.type=invalid")
			.run(ctx -> {
				assertThat(ctx).hasFailed();
				assertThat(ctx.getStartupFailure()).hasStackTraceContaining("spring.ai.tool-result-store.type")
					.hasStackTraceContaining("invalid");
			});
	}

	@Test
	void fileOverrideAndCustomStoreTakePrecedence() {
		context().withBean(DataSource.class, this::dataSource)
			.withPropertyValues("spring.ai.tool-result-store.type=file")
			.run(ctx -> assertThat(ctx).hasSingleBean(FileSystemToolResultStore.class)
				.doesNotHaveBean("toolResultSchemaInitializer"));
		var custom = new FileSystemToolResultStore(this.directory);
		context().withBean(DataSource.class, this::dataSource)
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
			.withPropertyValues("spring.ai.tool-result-store.directory=" + this.directory)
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
		context().withPropertyValues("spring.ai.tool-result-store.enabled=false").run(ctx -> {
			assertThat(ctx).doesNotHaveBean(ToolResultStore.class);
			assertThat(ctx.getBean(ToolCallingManager.class)).isInstanceOf(DefaultToolCallingManager.class);
		});
	}

	@Test
	void missingRequiredDataSourceFailsFast() {
		context().withPropertyValues("spring.ai.tool-result-store.type=jdbc").run(ctx -> assertThat(ctx).hasFailed());
	}

}
