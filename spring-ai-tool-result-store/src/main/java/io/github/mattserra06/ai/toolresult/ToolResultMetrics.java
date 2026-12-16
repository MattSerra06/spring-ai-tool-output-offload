package io.github.mattserra06.ai.toolresult;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.jspecify.annotations.Nullable;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/**
 * Fixed, low-cardinality meters for one processor. Registration and recording are best
 * effort. A failing registry must never hide a saved result or retry a tool.
 */
final class ToolResultMetrics {

	private static final Log logger = LogFactory.getLog(ToolResultMetrics.class);

	private final AtomicBoolean warned = new AtomicBoolean();

	private final Timer save;

	private final Timer read;

	private final Timer grep;

	private final Counter writeFailures;

	private final Counter readFailures;

	private final DistributionSummary storedChars;

	private final DistributionSummary reducedTokens;

	private ToolResultMetrics(MeterRegistry registry) {
		this.save = registry.timer("spring.ai.tool.result.duration", "operation", "save");
		this.read = registry.timer("spring.ai.tool.result.duration", "operation", "read");
		this.grep = registry.timer("spring.ai.tool.result.duration", "operation", "grep");
		this.writeFailures = registry.counter("spring.ai.tool.result.storage.failures", "operation", "save");
		this.readFailures = registry.counter("spring.ai.tool.result.storage.failures", "operation", "retrieve");
		this.storedChars = registry.summary("spring.ai.tool.result.stored.chars");
		this.reducedTokens = registry.summary("spring.ai.tool.result.reduced.tokens");
	}

	static @Nullable ToolResultMetrics create(@Nullable MeterRegistry registry) {
		try {
			return registry == null ? null : new ToolResultMetrics(registry);
		}
		catch (RuntimeException ex) {
			logger.warn("Cannot register tool result metrics (" + ex.getClass().getSimpleName() + ")");
			return null;
		}
	}

	void recordSave(long start, int chars, boolean success) {
		record(() -> {
			this.save.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
			if (success) {
				this.storedChars.record(chars);
			}
			else {
				this.writeFailures.increment();
			}
		});
	}

	void recordRetrieval(long start, boolean search) {
		record(() -> (search ? this.grep : this.read).record(System.nanoTime() - start, TimeUnit.NANOSECONDS));
	}

	void recordReadFailure() {
		record(this.readFailures::increment);
	}

	void recordReduction(int tokens) {
		record(() -> this.reducedTokens.record(tokens));
	}

	private void record(Runnable action) {
		try {
			action.run();
		}
		catch (RuntimeException ex) {
			if (this.warned.compareAndSet(false, true)) {
				logger.warn("Cannot record tool result metrics (" + ex.getClass().getSimpleName() + ")");
			}
		}
	}

}
