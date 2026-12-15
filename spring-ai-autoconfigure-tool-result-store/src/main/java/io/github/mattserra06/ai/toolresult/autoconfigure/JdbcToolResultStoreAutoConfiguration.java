package io.github.mattserra06.ai.toolresult.autoconfigure;

import javax.sql.DataSource;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.init.PropertiesBasedDataSourceScriptDatabaseInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.core.JdbcTemplate;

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

	static class JdbcSelected implements Condition {

		@Override
		public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
			return !"file"
				.equalsIgnoreCase(context.getEnvironment().getProperty(ToolResultStoreProperties.PREFIX + ".type"));
		}

	}

	@Bean
	PropertiesBasedDataSourceScriptDatabaseInitializer<JdbcToolResultStoreProperties> toolResultSchemaInitializer(
			DataSource dataSource, JdbcToolResultStoreProperties properties) {
		return new PropertiesBasedDataSourceScriptDatabaseInitializer<>(dataSource, properties);
	}

	@Bean
	JdbcToolResultStore jdbcToolResultStore(DataSource dataSource,
			PropertiesBasedDataSourceScriptDatabaseInitializer<JdbcToolResultStoreProperties> initializer) {
		return new JdbcToolResultStore(dataSource);
	}

}
