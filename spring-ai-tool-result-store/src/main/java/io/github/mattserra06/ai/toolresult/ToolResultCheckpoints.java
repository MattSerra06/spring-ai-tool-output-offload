package io.github.mattserra06.ai.toolresult;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.jspecify.annotations.Nullable;

/**
 * Bounded, request-local hints for immutable results. Parallel tool callbacks can publish
 * positions independently. Missing or evicted hints only affect seek cost. Every lookup
 * must still check the scoped key and expiry in the store.
 */
final class ToolResultCheckpoints {

	static final int CAPACITY = 256;

	// A pointer can contain up to 4096 UTF-16 units. Bound retained paths per request.
	private static final int MAX_SELECTIONS = 8;

	private final History<Checkpoint> positions = new History<>(CAPACITY);

	private final History<Length> lengths = new History<>(CAPACITY);

	private final History<Selection> selections = new History<>(MAX_SELECTIONS);

	void rememberSelection(ToolResultKey key, String pointer, long byteOffset) {
		this.selections.add(new Selection(key, pointer, byteOffset));
	}

	long selection(ToolResultKey key, String pointer) {
		int cursor = this.selections.cursor.get();
		for (int i = 1; i <= MAX_SELECTIONS; i++) {
			var hint = this.selections.get(cursor - i);
			if (hint == null) {
				break;
			}
			if (hint.key().equals(key) && hint.pointer().equals(pointer)) {
				return hint.byteOffset();
			}
		}
		return 0;
	}

	void rememberLength(ToolResultKey key, int length) {
		this.lengths.add(new Length(key, length));
	}

	void rememberAscii(ToolResultKey key) {
		var hint = lookup(key);
		if (hint != null) {
			hint.ascii = true;
		}
	}

	int length(ToolResultKey key) {
		var hint = lookup(key);
		return hint == null ? -1 : hint.length;
	}

	boolean isAscii(ToolResultKey key, int offset) {
		var hint = lookup(key);
		return hint != null && hint.ascii && offset <= hint.length;
	}

	private @Nullable Length lookup(ToolResultKey key) {
		int cursor = this.lengths.cursor.get();
		for (int i = 1; i <= CAPACITY; i++) {
			var hint = this.lengths.get(cursor - i);
			if (hint == null || hint.key.equals(key)) {
				return hint;
			}
		}
		return null;
	}

	void remember(ToolResultKey key, int offset, long byteOffset) {
		this.positions.add(new Checkpoint(key, offset, byteOffset));
	}

	Checkpoint floor(ToolResultKey key, int target) {
		Checkpoint nearest = new Checkpoint(key, 0, 0);
		int cursor = this.positions.cursor.get();
		for (int i = 1; i <= CAPACITY; i++) {
			var point = this.positions.get(cursor - i);
			if (point == null) {
				break;
			}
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

	private record Selection(ToolResultKey key, String pointer, long byteOffset) {
	}

	private static final class Length {

		private final ToolResultKey key;

		private final int length;

		private volatile boolean ascii;

		Length(ToolResultKey key, int length) {
			this.key = key;
			this.length = length;
		}

	}

	// Allocate the ring only when a result needs hints. A concurrent reader may
	// miss a pending write but can never observe a partially initialized entry.
	private static final class History<T> {

		private final AtomicReference<AtomicReferenceArray<T>> entries = new AtomicReference<>();

		private final AtomicInteger cursor = new AtomicInteger();

		private final int capacity;

		History(int capacity) {
			this.capacity = capacity;
		}

		void add(T value) {
			var buffer = this.entries.get();
			if (buffer == null) {
				this.entries.compareAndSet(null, new AtomicReferenceArray<>(this.capacity));
				buffer = this.entries.get();
			}
			buffer.set(Math.floorMod(this.cursor.getAndIncrement(), this.capacity), value);
		}

		@Nullable T get(int index) {
			var buffer = this.entries.get();
			return buffer == null ? null : buffer.get(Math.floorMod(index, this.capacity));
		}

	}

}
