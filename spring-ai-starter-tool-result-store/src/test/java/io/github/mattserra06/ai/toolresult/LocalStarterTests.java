package io.github.mattserra06.ai.toolresult;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class LocalStarterTests {

	@Configuration(proxyBeanMethods = false)
	@EnableAutoConfiguration
	static class Application {

	}

	@Test
	void loadsFromTheStarterAlone(@TempDir Path directory) {
		new ApplicationContextRunner().withUserConfiguration(Application.class)
			.withBean(ChatModel.class, () -> prompt -> {
				throw new UnsupportedOperationException();
			})
			.withPropertyValues("spring.ai.tool-result-store.max-result-tokens=256",
					"spring.ai.tool-result-store.directory=" + directory)
			.run(ctx -> {
				assertThat(ctx).hasSingleBean(ToolResultStore.class).hasSingleBean(ChatClient.Builder.class);
				assertThat(ctx.getBean(ToolCallingManager.class)).isNotInstanceOf(ToolResultStoringManager.class);
				assertThat(ctx).hasSingleBean(ToolResultAdvisor.Builder.class);
				var store = ctx.getBean(ToolResultStore.class);
				assertThat(store).isInstanceOf(FileSystemToolResultStore.class);
			});
	}

}
