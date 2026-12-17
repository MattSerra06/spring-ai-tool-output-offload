package io.github.mattserra06.ai.toolresult;

import java.io.BufferedWriter;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.util.Assert;

/**
 * File system implementation of {@link ToolResultStore} that publishes each result with
 * an atomic move. Use a dedicated directory accessible only to the application account on
 * a file system that supports atomic moves.
 * <p>
 * Each file contains an expiry timestamp in epoch milliseconds followed by the
 * unencrypted UTF-8 result. Byte offsets are relative to the start of the result. The
 * store checks expiry when it opens the file.
 */
public final class FileSystemToolResultStore implements ToolResultStore {

	private static final Pattern RESULT = Pattern.compile("[0-9a-f]{64}\\.result");

	private static final Pattern TEMPORARY = Pattern.compile("writing-[0-9]+\\.tmp");

	// A crash can leave private staging files behind. Allow ongoing writes to finish.
	private static final Duration STALE_WRITE_AGE = Duration.ofHours(1);

	private final Path directory;

	private final Clock clock;

	/**
	 * Create a store using the system UTC clock.
	 * @param directory the private storage directory, created on the first write
	 */
	public FileSystemToolResultStore(Path directory) {
		this(directory, Clock.systemUTC());
	}

	/**
	 * Create a store with a clock for expiry checks and cleanup.
	 * @param directory the private storage directory, created on the first write
	 * @param clock the clock used to determine the current time
	 */
	public FileSystemToolResultStore(Path directory, Clock clock) {
		Assert.notNull(directory, "A directory is required");
		Assert.notNull(clock, "A clock is required");
		this.directory = directory.toAbsolutePath().normalize();
		this.clock = clock;
	}

	@Override
	public void save(ToolResultKey key, String content, Instant expiresAt) {
		try {
			if (this.directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
				Files.createDirectories(this.directory,
						PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
			}
			else {
				Files.createDirectories(this.directory);
			}
			Path temporary = Files.createTempFile(this.directory, "writing-", ".tmp");
			try {
				// Encode incrementally so a large result does not need a second, UTF-8
				// copy.
				try (var out = new DataOutputStream(Files.newOutputStream(temporary));
						var writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8))) {
					out.writeLong(expiresAt.toEpochMilli());
					writer.write(content);
				}
				Files.move(temporary, path(key), StandardCopyOption.ATOMIC_MOVE);
			}
			finally {
				Files.deleteIfExists(temporary);
			}
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

	@Override
	public Optional<String> find(ToolResultKey key) {
		return read(key, 0, Integer.MAX_VALUE).map(bytes -> new String(bytes, StandardCharsets.UTF_8));
	}

	@Override
	public Optional<byte[]> read(ToolResultKey key, long offset, int length) {
		ToolResultStore.checkRange(offset, length);
		try (var in = openStream(key, offset).orElse(null)) {
			return in == null ? Optional.empty() : Optional.of(in.readNBytes(length));
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

	@Override
	public Optional<InputStream> openStream(ToolResultKey key, long byteOffset) {
		ToolResultStore.checkRange(byteOffset, 0);
		try {
			var channel = Files.newByteChannel(path(key), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
			boolean opened = false;
			try {
				var in = new DataInputStream(Channels.newInputStream(channel));
				if (in.readLong() <= this.clock.millis()) {
					return Optional.empty();
				}
				if (byteOffset > 0) {
					channel.position(Math.min(Long.BYTES + byteOffset, channel.size()));
				}
				opened = true;
				return Optional.of(in);
			}
			finally {
				if (!opened) {
					channel.close();
				}
			}
		}
		catch (NoSuchFileException ex) {
			return Optional.empty();
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

	/**
	 * Remove expired results and staging files last modified over an hour ago. If an
	 * entry cannot be read or deleted, continue the sweep and report the first I/O
	 * failure afterwards. An interrupt stops the sweep between entries.
	 * @throws UncheckedIOException if an I/O error occurs during cleanup
	 */
	@Override
	public void deleteExpired() {
		if (!Files.isDirectory(this.directory)) {
			return;
		}
		Instant now = this.clock.instant();
		IOException failure = null;
		try (var entries = Files.newDirectoryStream(this.directory)) {
			for (Path entry : entries) {
				if (Thread.currentThread().isInterrupted()) {
					break;
				}
				try {
					if (expired(entry, now)) {
						Files.deleteIfExists(entry);
					}
				}
				catch (NoSuchFileException ex) {
					// Concurrent publication or cleanup.
				}
				catch (IOException ex) {
					// A corrupt or locked file must not prevent cleanup of later entries.
					if (failure == null) {
						failure = ex;
					}
				}
			}
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
		if (failure != null) {
			throw new UncheckedIOException(failure);
		}
	}

	private boolean expired(Path entry, Instant now) throws IOException {
		String name = entry.getFileName().toString();
		if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
			return false;
		}
		if (TEMPORARY.matcher(name).matches()) {
			return Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS)
				.toInstant()
				.isBefore(now.minus(STALE_WRITE_AGE));
		}
		if (!RESULT.matcher(name).matches()) {
			return false;
		}
		try (var in = open(entry)) {
			return in.readLong() <= now.toEpochMilli();
		}
	}

	private static DataInputStream open(Path path) throws IOException {
		return new DataInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS));
	}

	private Path path(ToolResultKey key) {
		return this.directory.resolve(key.value() + ".result");
	}

}
