package io.github.mattserra06.ai.toolresult;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;

/**
 * Request-local hints for immutable raw results. Positions and lengths have separate
 * bounds. Only metadata is retained, and callers must still open the scoped result on
 * every read.
 */
final class ToolResultCheckpoints {

	static final int CAPACITY = 256;

	private final LinkedHashSet<Checkpoint> entries = new LinkedHashSet<>();

	private final LinkedHashMap<ToolResultKey, Integer> lengths = new LinkedHashMap<>();

	synchronized void rememberLength(ToolResultKey key, int length) {
		this.lengths.put(key, length);
		if (this.lengths.size() > CAPACITY) {
			this.lengths.pollFirstEntry();
		}
	}

	synchronized int length(ToolResultKey key) {
		return this.lengths.getOrDefault(key, -1);
	}

	synchronized void remember(ToolResultKey key, int offset, long byteOffset) {
		this.entries.addLast(new Checkpoint(key, offset, byteOffset));
		if (this.entries.size() > CAPACITY) {
			this.entries.removeFirst();
		}
	}

	synchronized Checkpoint floor(ToolResultKey key, int target) {
		Checkpoint nearest = new Checkpoint(key, 0, 0);
		for (var point : this.entries.reversed()) {
			if (point.offset() <= target && point.offset() > nearest.offset() && point.key().equals(key)) {
				nearest = point;
				if (point.offset() == target) {
					break;
				}
			}
		}
		return nearest;
	}

	record Checkpoint(ToolResultKey key, int offset, long byteOffset) {
	}

}
