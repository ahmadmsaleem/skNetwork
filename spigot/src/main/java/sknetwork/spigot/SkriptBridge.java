package sknetwork.spigot;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;

import ch.njol.skript.registrations.Classes;
import sknetwork.common.Display;
import ch.njol.skript.variables.Variables;
import ch.njol.skript.variables.VariablesStorage;

/**
 * Puts an inbound delta into Skript's variable map without it bouncing straight
 * back out as a write.
 * Sets and deletes need different calls. Do not merge them: {@code variableLoaded}
 * skips the save queue but ignores null values, so a delete goes into the map itself.
 */
public final class SkriptBridge {

	private static final Method VARIABLE_LOADED = findVariableLoaded();
	/**
	 * How many deletes of each name Skript still has to hand back to us, used only when
	 * its map cannot be reached directly. The storage drops that many. It has to be a
	 * count: two clears of one list can both be applied before Skript's save thread sees
	 * the first, and the one nobody expected goes back to the proxy as a real delete,
	 * which empties the list on every server.
	 */
	private static final ConcurrentHashMap<String, Integer> pendingDeletes = new ConcurrentHashMap<>();

	/** Same idea for sets, used only when the reflective hook is missing. */
	private static final ConcurrentHashMap<String, Deque<byte[]>> pendingSets = new ConcurrentHashMap<>();

	private static Method findVariableLoaded() {
		try {
			Method method = Variables.class.getDeclaredMethod("variableLoaded",
					String.class, Object.class, VariablesStorage.class);
			method.setAccessible(true);
			return method;
		} catch (NoSuchMethodException | RuntimeException e) {
			return null;
		}
	}

	/**
	 * Skript's own map and the lock around it. In a class of its own so that nothing is
	 * looked up before the first delete arrives: reading these fields runs the static
	 * block of Skript's Variables, and doing that too early stops every script loading.
	 */
	private static final class SkriptMap {

		private static final Object MAP;
		private static final Method SET;
		/** Null if this Skript build keeps any of it somewhere else. */
		private static final Lock LOCK;

		static {
			Object map = null;
			Method set = null;
			Lock lock = null;
			try {
				Field variables = Variables.class.getDeclaredField("variables");
				variables.setAccessible(true);
				map = variables.get(null);
				set = map.getClass().getDeclaredMethod("setVariable", String.class, Object.class);
				set.setAccessible(true);
				Field guard = Variables.class.getDeclaredField("variablesLock");
				guard.setAccessible(true);
				lock = ((ReadWriteLock) guard.get(null)).writeLock();
			} catch (ReflectiveOperationException | RuntimeException e) {
				lock = null;
			}
			MAP = map;
			SET = set;
			LOCK = lock;
		}

		/** @return false if this Skript build keeps its map somewhere else */
		static boolean delete(String name) {
			if (LOCK == null)
				return false;
			LOCK.lock();
			try {
				SET.invoke(MAP, name, null);
				return true;
			} catch (ReflectiveOperationException e) {
				return false;
			} finally {
				LOCK.unlock();
			}
		}
	}

	/**
	 * A name no script writes. When it comes out of Skript's queues, everything before it
	 * has too. Shaped like a list entry, because that is what the pattern was checked with
	 * and one written by hand may take nothing else.
	 */
	private static final String MARKER = "sknetwork::lastwrite";
	private static volatile String marker;
	private static volatile CountDownLatch markerPassed;

	/**
	 * Waits until Skript has handed over every write scripts have already made. They go
	 * through up to three queues on two threads, so an empty queue proves nothing: a marker
	 * sent after them does.
	 *
	 * @param prefix what makes a name ours, so that the marker is routed to our storage
	 * @return false if they were not all through in time
	 */
	static boolean awaitSaves(String prefix, long mostMs) throws InterruptedException {
		long until = System.nanoTime() + mostMs * 1_000_000;
		markerPassed = new CountDownLatch(1);
		marker = normalize(prefix + MARKER);
		while (true) {
			long left = until - System.nanoTime();
			if (left <= 0 || !writeMarker(left))
				return false;
			// again now and then, for a Skript whose lock we cannot reach
			if (markerPassed.await(Math.min(left, 250_000_000), TimeUnit.NANOSECONDS))
				return true;
		}
	}

	/**
	 * Skript puts a write off while another thread is reading a variable, and only the next
	 * write that is not put off brings it in. Holding the lock makes this that write.
	 *
	 * @return false if the lock was not free in time
	 */
	private static boolean writeMarker(long mostNanos) throws InterruptedException {
		Lock lock = SkriptMap.LOCK;
		if (lock != null && !lock.tryLock(mostNanos, TimeUnit.NANOSECONDS))
			return false;
		try {
			Variables.setVariable(marker, null, null, false);
			return true;
		} finally {
			if (lock != null)
				lock.unlock();
		}
	}

	static boolean hasFastPath() {
		return VARIABLE_LOADED != null;
	}

	public static String normalize(String name) {
		return Variables.caseInsensitiveVariables ? name.toLowerCase(Locale.ENGLISH) : name;
	}

	static boolean applySet(String name, String type, byte[] value, VariablesStorage source) {
		if (source == null)
			return false;

		Object deserialized;
		try {
			deserialized = Classes.deserialize(type, value);
		} catch (RuntimeException | LinkageError e) {
			return false;
		}
		if (deserialized == null)
			return false;

		if (VARIABLE_LOADED != null) {
			try {
				VARIABLE_LOADED.invoke(null, name, deserialized, source);
				return true;
			} catch (ReflectiveOperationException | RuntimeException ignored) {
			}
		}

		expectSet(name, value);
		try {
			Variables.setVariable(name, deserialized, null, false);
			return true;
		} catch (RuntimeException e) {
			takeSet(name, value);
			return false;
		}
	}

	/** @return null if the value will not deserialise on this server */
	static Object read(String type, byte[] value) {
		if (type == null || value == null)
			return null;
		try {
			return Classes.deserialize(type, value);
		} catch (RuntimeException | LinkageError e) {
			return null;
		}
	}

	/** How a value reads, for the proxy's admin commands. */
	static String describe(String type, byte[] value) {
		if (value == null || value.length > Display.MAX_VALUE_BYTES)
			return null;
		return describe(read(type, value));
	}

	static String describe(Object value) {
		if (value == null)
			return null;
		try {
			return Display.shorten(Classes.toString(value));
		} catch (RuntimeException | LinkageError e) {
			return null;
		}
	}

	/**
	 * Straight into Skript's map, the way sets go. Through {@code setVariable} the delete
	 * is put off whenever another thread happens to be reading a variable, and the set
	 * that follows it then goes in first and is deleted. It would also come back to us to
	 * be saved, where it cannot be told from a script clearing the same list.
	 */
	static void applyDelete(String name) {
		if (SkriptMap.delete(name))
			return;

		expectDelete(name);
		try {
			Variables.setVariable(name, null, null, false);
		} catch (RuntimeException e) {
			takeDelete(name);
			throw e;
		}
	}

	static boolean isEcho(String name, byte[] value) {
		if (value == null && name.equals(marker)) {
			markerPassed.countDown();
			return true;
		}
		return value == null ? takeDelete(name) : takeSet(name, value);
	}

	static void expectDelete(String name) {
		pendingDeletes.merge(name, 1, Integer::sum);
	}

	private static boolean takeDelete(String name) {
		boolean[] expected = new boolean[1];
		pendingDeletes.computeIfPresent(name, (key, count) -> {
			expected[0] = true;
			return count == 1 ? null : count - 1;
		});
		return expected[0];
	}

	static void expectSet(String name, byte[] value) {
		pendingSets.compute(name, (key, waiting) -> {
			Deque<byte[]> values = waiting == null ? new ArrayDeque<>() : waiting;
			values.add(value);
			return values;
		});
	}

	/** Matches the bytes too, so a real local write racing an inbound delta still sends. */
	private static boolean takeSet(String name, byte[] value) {
		boolean[] expected = new boolean[1];
		pendingSets.computeIfPresent(name, (key, waiting) -> {
			for (byte[] candidate : waiting) {
				if (!Arrays.equals(candidate, value))
					continue;
				// the very array that was found, since equals on an array is identity
				waiting.remove(candidate);
				expected[0] = true;
				break;
			}
			return waiting.isEmpty() ? null : waiting;
		});
		return expected[0];
	}

	private SkriptBridge() {
	}
}
