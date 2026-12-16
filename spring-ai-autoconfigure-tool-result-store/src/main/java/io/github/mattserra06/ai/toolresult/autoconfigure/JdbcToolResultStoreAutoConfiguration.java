package io.github.mattserra06.ai.toolresult.autoconfigure;

import javax.sql.DataSource;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.jdbc.init.PropertiesBasedDataSourceScriptDatabaseInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import io.github.mattserra06.ai.toolresult.ToolResultStore;
import io.github.mattserra06.ai.toolresult.jdbc.JdbcToolResultStore;

/** Backs off for a custom store or explicit file storage. */
@AutoConfiguration(afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
		before = ToolResultStoreAutoConfiguration.class)
@ConditionalOnClass({ JdbcToolResultStore.class, JdbcTemplate.class,
		PropertiesBasedDataSourceScriptDatabaseInitializer.class })
@ConditionalOnSingleCandidate(DataSource.class)
@ConditionalOnMissingBean(ToolResultStore.class)
@ConditionalOnProperty(prefix = ToolResultStoreProperties.PREFIX, name = "enabled", havingValue = "true",
		matchIfMissing = true)
@Conditional(JdbcToolResultStoreAutoConfiguration.JdbcSelected.class)
@EnableConfigurationProperties(JdbcToolResultStoreProperties.class)
public class JdbcToolResultStoreAutoConfiguration {

	/** Create the auto-configuration used by Spring Boot. */
	public JdbcToolResultStoreAutoConfiguration() {
	}

	static class JdbcSelected implements Condition {

		@Override
		public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
			return Binder.get(context.getEnvironment())
				.bind(ToolResultStoreProperties.PREFIX + ".type", ToolResultStoreProperties.Type.class)
				.orElse(ToolResultStoreProperties.Type.AUTO) != ToolResultStoreProperties.Type.FILE;
		}

	}

	@Bean
	PropertiesBasedDataSourceScriptDatabaseInitializer<JdbcToolResultStoreProperties> toolResultSchemaInitializer(
			DataSource dataSource, JdbcToolResultStoreProperties properties) {
		return new PropertiesBasedDataSourceScriptDatabaseInitializer<>(dataSource, properties) {

			@Override
			protected void customize(ResourceDatabasePopulator populator) {
				// Only customize the bundled schema when Boot actually initializes it.
				if (JdbcToolResultStore.SCHEMA.equals(properties.getSchema())) {
					String database = new JdbcTemplate(dataSource)
						.execute((ConnectionCallback<String>) connection -> connection.getMetaData()
							.getDatabaseProductName());
					if ("PostgreSQL".equals(database)) {
						populator.addScript(new ClassPathResource("postgresql.sql", JdbcToolResultStore.class));
					}
				}
			}

		};
	}

	@Bean
	JdbcToolResultStore jdbcToolResultStore(DataSource dataSource, JdbcToolResultStoreProperties properties,
			PropertiesBasedDataSourceScriptDatabaseInitializer<JdbcToolResultStoreProperties> initializer) {
		return new JdbcToolResultStore(dataSource, properties.getCleanupBatchSize(), properties.isNativeSearch());
	}

}
