package io.github.mattserra06.ai.toolresult;

import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileSystemToolResultStoreTests {

	@Test
	@EnabledOnOs({ OS.LINUX, OS.MAC })
	void refusesSymlinkToAnotherScopesResult(@TempDir Path directory) throws Exception {
		var store = new FileSystemToolResultStore(directory);
		var ref = UUID.randomUUID();
		var first = ToolResultKey.of("user/a", ref);
		var second = ToolResultKey.of("user/b", ref);
		store.save(first, "private", Instant.now().plusSeconds(60));
		Files.createSymbolicLink(directory.resolve(second.value() + ".result"),
				directory.resolve(first.value() + ".result"));
		assertThatThrownBy(() -> store.openStream(second, 0)).isInstanceOf(UncheckedIOException.class);
		assertThatThrownBy(() -> store.read(second, 0, 10)).isInstanceOf(UncheckedIOException.class);
	}

	@Test
	void streamsOnlyContentFromTheRequestedByteOffset(@TempDir Path directory) throws Exception {
		var store = new FileSystemToolResultStore(directory);
		var key = ToolResultKey.of("user/a", UUID.randomUUID());
		assertThat(store.openStream(key, 0)).isEmpty();
		String suffix = "🚀\u0000\n世界".repeat(10000);
		store.save(key, "é" + suffix, Instant.now().plusSeconds(60));
		var stream = store.openStream(key, 2).orElseThrow();
		try (stream) {
			assertThat(stream.readAllBytes()).isEqualTo(suffix.getBytes(StandardCharsets.UTF_8));
		}
		assertThatThrownBy(stream::read).isInstanceOf(IOException.class);
		try (var empty = store.openStream(key, Long.MAX_VALUE - Long.BYTES).orElseThrow()) {
			assertThat(empty.read()).isEqualTo(-1);
		}
		assertThatThrownBy(() -> store.openStream(key, -1)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void preservesSurrogatePairsAcrossWriterBuffers(@TempDir Path directory) {
		var store = new FileSystemToolResultStore(directory);
		var key = ToolResultKey.of("user/a", UUID.randomUUID());
		String content = ("a".repeat(8191) + "🚀" + "界".repeat(8191)).repeat(8);
		store.save(key, content, Instant.now().plusSeconds(60));
		assertThat(store.find(key)).contains(content);
	}

	@Test
	void removesOnlyStaleStagingFiles(@TempDir Path directory) throws Exception {
		Instant now = Instant.parse("2026-01-01T10:00:00Z");
		var store = new FileSystemToolResultStore(directory, Clock.fixed(now, ZoneOffset.UTC));
		var stale = Files.createTempFile(directory, "writing-", ".tmp");
		var active = Files.createTempFile(directory, "writing-", ".tmp");
		var unrelated = Files.createFile(directory.resolve("writing-other.tmp"));
		Files.setLastModifiedTime(stale, FileTime.from(now.minusSeconds(7200)));
		Files.setLastModifiedTime(active, FileTime.from(now));
		Files.setLastModifiedTime(unrelated, FileTime.from(now.minusSeconds(7200)));
		store.deleteExpired();
		assertThat(stale).doesNotExist();
		assertThat(active).exists();
		assertThat(unrelated).exists();
	}

	@Test
	void interruptedCleanupLeavesExpiredFilesForAnotherInstance(@TempDir Path directory) throws IOException {
		var store = new FileSystemToolResultStore(directory);
		for (int i = 0; i < 3; i++) {
			store.save(ToolResultKey.of("user/a", UUID.randomUUID()), "expired", Instant.EPOCH);
		}
		try {
			Thread.currentThread().interrupt();
			store.deleteExpired();
			assertThat(Thread.currentThread().isInterrupted()).isTrue();
		}
		finally {
			Thread.interrupted();
		}
		try (var files = Files.list(directory)) {
			assertThat(files).hasSize(3);
		}
		new FileSystemToolResultStore(directory).deleteExpired();
		assertThat(directory).isEmptyDirectory();
	}

	@Test
	void corruptHeaderDoesNotPreventTheRestOfTheSweep(@TempDir Path directory) throws Exception {
		Instant now = Instant.parse("2026-01-01T10:00:00Z");
		var store = new FileSystemToolResultStore(directory, Clock.fixed(now, ZoneOffset.UTC));
		Files.createFile(directory.resolve("0".repeat(64) + ".result"));
		var expired = new ToolResultKey("1".repeat(64));
		store.save(expired, "expired", now);
		var live = new ToolResultKey("2".repeat(64));
		store.save(live, "live", now.plusSeconds(5));
		assertThatThrownBy(store::deleteExpired).isInstanceOf(UncheckedIOException.class)
			.hasCauseInstanceOf(EOFException.class);
		assertThat(directory.resolve(expired.value() + ".result")).doesNotExist();
		assertThat(store.find(live)).contains("live");
	}

	@Test
	void isolatesResultsAndExpiresBeforeTheSweep(@TempDir Path directory) throws Exception {
		Instant now = Instant.parse("2026-01-01T10:00:00Z");
		var store = new FileSystemToolResultStore(directory, Clock.fixed(now, ZoneOffset.UTC));
		UUID ref = UUID.randomUUID();
		var key = ToolResultKey.of("user/a", ref);
		store.save(key, "ok\u0000\n🚀", now.plusSeconds(5));
		assertThat(store.find(key)).contains("ok\u0000\n🚀");
		assertThat(store.find(ToolResultKey.of("user/b", ref))).isEmpty();
		var later = new FileSystemToolResultStore(directory, Clock.fixed(now.plusSeconds(5), ZoneOffset.UTC));
		assertThat(later.find(key)).isEmpty();
		assertThat(later.openStream(key, 0)).isEmpty();
		assertThat(later.read(key, 0, 100)).isEmpty();
		Files.writeString(directory.resolve("other.result"), "untouched");
		later.deleteExpired();
		assertThat(directory).isDirectoryContaining("glob:**other.result");
		assertThat(directory.resolve(key.value() + ".result")).doesNotExist();
		assertThatThrownBy(() -> new ToolResultKey("../outside")).isInstanceOf(IllegalArgumentException.class);
	}

}
