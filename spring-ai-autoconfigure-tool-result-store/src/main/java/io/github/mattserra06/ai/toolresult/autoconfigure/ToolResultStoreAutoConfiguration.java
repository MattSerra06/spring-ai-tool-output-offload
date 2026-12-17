package io.github.mattserra06.ai.toolresult.autoconfigure;

import java.nio.file.Path;
import java.time.Clock;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;

import org.apache.commons.logging.LogFactory;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientBuilderProperties;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionEligibilityChecker;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.tokenizer.TokenCountEstimator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.util.Assert;

import io.github.mattserra06.ai.toolresult.FileSystemToolResultStore;
import io.github.mattserra06.ai.toolresult.ToolResultAdvisor;
import io.github.mattserra06.ai.toolresult.ToolResultProcessor;
import io.github.mattserra06.ai.toolresult.ToolResultScopeResolver;
import io.github.mattserra06.ai.toolresult.ToolResultStore;

/** Contributes a tool loop builder at Spring AI's standard extension point. */
@AutoConfiguration(after = ToolCallingAutoConfiguration.class, before = ChatClientAutoConfiguration.class,
		afterName = "org.springframework.ai.chat.client.advisor.toolsearch.autoconfigure.ToolSearchAdvisorAutoConfiguration")
@ConditionalOnProperty(prefix = ToolResultStoreProperties.PREFIX, name = "enabled", havingValue = "true",
		matchIfMissing = true)
@EnableConfigurationProperties({ ToolResultStoreProperties.class, ChatClientBuilderProperties.class })
public class ToolResultStoreAutoConfiguration {

	/** Create the auto-configuration used by Spring Boot. */
	public ToolResultStoreAutoConfiguration() {
	}

	@Bean
	@ConditionalOnMissingBean(ToolResultStore.class)
	FileSystemToolResultStore fileSystemToolResultStore(ToolResultStoreProperties properties) {
		Assert.state(properties.type() != ToolResultStoreProperties.Type.JDBC,
				"JDBC tool result storage requires the JDBC starter and a single or primary DataSource");
		Path directory = properties.directory();
		return new FileSystemToolResultStore(
				directory != null ? directory : Path.of(System.getProperty("user.home"), ".spring-ai", "tool-results"));
	}

	@Bean
	@ConditionalOnMissingBean
	ToolResultProcessor toolResultProcessor(ToolResultStore store, ObjectProvider<TokenCountEstimator> estimator,
			ToolResultStoreProperties properties, ObjectProvider<MeterRegistry> registries) {
		return new ToolResultProcessor(store, estimator.getIfAvailable(JTokkitTokenCountEstimator::new),
				properties.limits(), Clock.systemUTC(), registries.getIfUnique());
	}

	@Bean
	@ConditionalOnBean(ToolCallingManager.class)
	@ConditionalOnMissingBean(ToolCallingAdvisor.Builder.class)
	@ConditionalOnBooleanProperty(prefix = "spring.ai.chat.client", name = { "enabled", "tool-calling.enabled" },
			matchIfMissing = true)
	ToolResultAdvisor.Builder toolResultAdvisorBuilder(ToolCallingManager manager, ToolResultProcessor processor,
			ChatClientBuilderProperties properties, ObjectProvider<ToolResultScopeResolver> scopeResolver,
			ObjectProvider<ToolExecutionEligibilityChecker> checker) {
		var builder = ToolResultAdvisor.builder(processor)
			.toolCallingManager(manager)
			.advisorOrder(properties.getToolCalling().getAdvisorOrder());
		checker.ifAvailable(builder::toolExecutionEligibilityChecker);
		scopeResolver.ifAvailable(builder::scopeResolver);
		return builder;
	}

	@Bean(destroyMethod = "close")
	@ConditionalOnBooleanProperty(prefix = ToolResultStoreProperties.PREFIX, name = "cleanup-enabled",
			matchIfMissing = true)
	Cleanup toolResultCleanup(ToolResultStore store, ToolResultStoreProperties properties) {
		long delay = properties.cleanupInterval().toMillis();
		Assert.isTrue(delay > 0, "cleanup-interval must be at least 1ms");
		return new Cleanup(store, delay);
	}

	static final class Cleanup implements SmartInitializingSingleton, AutoCloseable {

		private final ScheduledExecutorService executor = Executors
			.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("tool-result-cleanup").factory());

		private final ToolResultStore store;

		private final long delayMillis;

		Cleanup(ToolResultStore store, long delayMillis) {
			this.store = store;
			this.delayMillis = delayMillis;
		}

		@Override
		public void afterSingletonsInstantiated() {
			// Wait for schema initialization, then sweep even on short-lived deployments.
			this.executor.scheduleWithFixedDelay(this::deleteExpired, 0, this.delayMillis, TimeUnit.MILLISECONDS);
		}

		private void deleteExpired() {
			try {
				this.store.deleteExpired();
			}
			catch (RuntimeException ex) {
				LogFactory.getLog(ToolResultStoreAutoConfiguration.class)
					.warn("Tool result cleanup failed (" + ex.getClass().getSimpleName() + ")");
			}
		}

		@Override
		public void close() {
			this.executor.shutdownNow();
		}

	}

}
