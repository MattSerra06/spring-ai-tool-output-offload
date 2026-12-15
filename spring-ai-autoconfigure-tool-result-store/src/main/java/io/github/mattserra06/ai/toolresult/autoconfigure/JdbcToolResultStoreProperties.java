package io.github.mattserra06.ai.toolresult.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.jdbc.init.DatabaseInitializationProperties;

import io.github.mattserra06.ai.toolresult.jdbc.JdbcToolResultStore;

/** Uses Spring Boot's embedded/always/never schema initialization policy. */
@ConfigurationProperties(ToolResultStoreProperties.PREFIX + ".jdbc")
public class JdbcToolResultStoreProperties extends DatabaseInitializationProperties {

	public JdbcToolResultStoreProperties() {
		setContinueOnError(false);
	}

	@Override
	public String getDefaultSchemaLocation() {
		return JdbcToolResultStore.SCHEMA;
	}

}
