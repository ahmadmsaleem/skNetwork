package sknetwork.spigot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import ch.njol.skript.variables.SerializedVariable;
import ch.njol.skript.variables.Variables;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SkriptBridgeTest {

	/** Skript needs its logger to load, and to save a variable it asks whether this is the main thread. */
	@BeforeAll
	static void standInForAServer() throws ReflectiveOperationException {
		server(Proxy.newProxyInstance(Server.class.getClassLoader(), new Class<?>[] {Server.class},
				(proxy, method, arguments) -> switch (method.getName()) {
					case "isPrimaryThread" -> true;
					case "getLogger" -> Logger.getAnonymousLogger();
					default -> throw new UnsupportedOperationException(method.getName());
				}));
	}

	@AfterAll
	static void removeIt() throws ReflectiveOperationException {
		server(null);
	}

	private static void server(Object server) throws ReflectiveOperationException {
		Field field = Bukkit.class.getDeclaredField("server");
		field.setAccessible(true);
		field.set(null, server);
	}

	/** Against Skript's own classes: nothing may come back to be saved, or it would be sent out again. */
	@Test
	void deletesFromSkriptsOwnMapWithoutAnythingComingBack() throws Exception {
		skript("setVariable", "?list::1", 1L);
		skript("setVariable", "?list::2::x", 2L);
		skript("setVariable", "?list", 3L);
		skript("setVariable", "?listed::1", 4L);

		SkriptBridge.applyDelete("?list::*");
		assertNull(skript("getVariable", "?list::1"));
		assertNull(skript("getVariable", "?list::2::x"));
		assertEquals(3L, skript("getVariable", "?list"));
		assertEquals(4L, skript("getVariable", "?listed::1"));

		SkriptBridge.applyDelete("?list");
		assertNull(skript("getVariable", "?list"));
		assertTrue(((Queue<?>) field("saveQueue")).isEmpty(), "Skript would hand these back as writes");
		assertFalse(SkriptBridge.isEcho("?list::*", null), "a script clearing the list next has to be heard");
	}

	/**
	 * Skript puts a delete off while another thread is reading a variable. The set that
	 * came right after it then went in first, and was deleted.
	 */
	@Test
	void doesNotLetALaterSetOvertakeADelete() throws Exception {
		skript("setVariable", "?queue::1", "old");
		ReadWriteLock lock = (ReadWriteLock) field("variablesLock");
		CountDownLatch reading = new CountDownLatch(1);
		Thread reader = new Thread(() -> {
			lock.readLock().lock();
			try {
				reading.countDown();
				Thread.sleep(200);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				lock.readLock().unlock();
			}
		});
		reader.start();
		reading.await();

		SkriptBridge.applyDelete("?queue::*");

		assertNull(skript("getVariable", "?queue::1"), "the delete was put off");
		assertTrue(((Queue<?>) field("changeQueue")).isEmpty());
		reader.join();
	}

	/**
	 * While other threads keep reading variables, Skript parks writes in a third queue that
	 * only the next write to get its lock empties. At a stop there may be no next write.
	 */
	@Test
	void waitsForWritesSkriptHasPutOff() throws Exception {
		Handover handover = new Handover();
		Readers readers = new Readers();
		try {
			Method putOff = Variables.class.getDeclaredMethod("queueVariableChange", String.class, Object.class);
			putOff.setAccessible(true);
			for (int i = 0; i < 1_000; i++)
				putOff.invoke(null, "?late::" + i, null);

			assertTrue(SkriptBridge.awaitSaves("?", 5_000), "gave up on them");
			assertEquals(1_000, handover.sent.size(), "said they were through when they were not");
			assertEquals("?late::999", handover.sent.get(999));
		} finally {
			readers.stop();
			handover.stop();
		}
	}

	/** Patterns are written by hand, and one that only takes lists is accepted at startup. */
	@Test
	void marksTheEndWithANameLikeTheOneThePatternWasCheckedWith() throws Exception {
		Handover handover = new Handover();
		handover.accepts = Pattern.compile("[?].*::.*");
		try {
			assertTrue(SkriptBridge.awaitSaves("?", 2_000), "the pattern turned the marker away");
			assertEquals(List.of(), handover.sent, "the marker must never reach the proxy");
		} finally {
			handover.stop();
		}
	}

	@Test
	void doesNotWaitForEverWhenNothingIsHandedOver() throws Exception {
		long started = System.nanoTime();
		assertFalse(SkriptBridge.awaitSaves("?", 300));
		assertTrue(System.nanoTime() - started < 3_000_000_000L);
		((Queue<?>) field("saveQueue")).clear();
	}

	/** Another plugin's thread can sit on Skript's lock, and the server still has to stop. */
	@Test
	void doesNotWaitForEverForSkriptsLock() throws Exception {
		ReadWriteLock lock = (ReadWriteLock) field("variablesLock");
		CountDownLatch held = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(1);
		Thread hog = new Thread(() -> {
			lock.readLock().lock();
			try {
				held.countDown();
				// not for good, or a stop that waits for ever would hang this test instead of failing it
				done.await(4, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				lock.readLock().unlock();
			}
		});
		hog.start();
		held.await();
		try {
			long started = System.nanoTime();
			assertFalse(SkriptBridge.awaitSaves("?", 300));
			assertTrue(System.nanoTime() - started < 3_000_000_000L);
		} finally {
			done.countDown();
			hog.join();
			((Queue<?>) field("changeQueue")).clear();
			((Queue<?>) field("saveQueue")).clear();
		}
	}

	/** Skript's save thread and our storage behind it. */
	private static final class Handover {

		private final List<String> sent = new CopyOnWriteArrayList<>();
		private volatile Pattern accepts = Pattern.compile(".*", Pattern.DOTALL);
		private final Thread thread;

		Handover() throws ReflectiveOperationException {
			BlockingQueue<?> saves = (BlockingQueue<?>) field("saveQueue");
			thread = new Thread(() -> {
				try {
					while (true) {
						String name = ((SerializedVariable) saves.take()).name;
						if (accepts.matcher(name).matches() && !SkriptBridge.isEcho(name, null))
							sent.add(name);
					}
				} catch (InterruptedException stopped) {
					Thread.currentThread().interrupt();
				}
			});
			thread.start();
		}

		void stop() throws InterruptedException {
			thread.interrupt();
			thread.join();
		}
	}

	/** Enough of them that at every moment somebody holds the read lock. */
	private static final class Readers {

		private final List<Thread> threads = new ArrayList<>();
		private volatile boolean stopped;

		Readers() throws Exception {
			ReadWriteLock lock = (ReadWriteLock) field("variablesLock");
			CountDownLatch reading = new CountDownLatch(4);
			for (int i = 0; i < 4; i++) {
				Thread thread = new Thread(() -> {
					while (!stopped) {
						lock.readLock().lock();
						try {
							reading.countDown();
							Thread.sleep(3);
						} catch (InterruptedException e) {
							return;
						} finally {
							lock.readLock().unlock();
						}
					}
				});
				threads.add(thread);
				thread.start();
			}
			reading.await();
		}

		void stop() throws InterruptedException {
			stopped = true;
			for (Thread thread : threads)
				thread.join();
		}
	}

	private static Object field(String name) throws ReflectiveOperationException {
		Field field = Variables.class.getDeclaredField(name);
		field.setAccessible(true);
		return field.get(null);
	}

	/** Calls Skript's map itself, since the way in through Variables needs a running server. */
	private static Object skript(String method, Object... arguments) throws ReflectiveOperationException {
		Object map = field("variables");
		Class<?>[] types = arguments.length == 1 ? new Class<?>[] {String.class}
				: new Class<?>[] {String.class, Object.class};
		Method found = map.getClass().getDeclaredMethod(method, types);
		found.setAccessible(true);
		return found.invoke(map, arguments);
	}

	@Test
	void recognisesEveryDeleteItAppliedNotJustTheFirst() {
		SkriptBridge.expectDelete("?q::*");
		SkriptBridge.expectDelete("?q::*");

		assertTrue(SkriptBridge.isEcho("?q::*", null));
		assertTrue(SkriptBridge.isEcho("?q::*", null));
		assertFalse(SkriptBridge.isEcho("?q::*", null), "a delete a script made has to be sent");
	}

	@Test
	void keepsDeletesOfDifferentNamesApart() {
		SkriptBridge.expectDelete("?a::*");

		assertFalse(SkriptBridge.isEcho("?a", null));
		assertFalse(SkriptBridge.isEcho("?b::*", null));
		assertTrue(SkriptBridge.isEcho("?a::*", null));
	}

	@Test
	void recognisesEverySetItAppliedAndNothingElse() {
		SkriptBridge.expectSet("?coins", new byte[] {1});
		SkriptBridge.expectSet("?coins", new byte[] {2});
		SkriptBridge.expectSet("?coins", new byte[] {1});

		assertFalse(SkriptBridge.isEcho("?coins", new byte[] {3}), "a script wrote 3 in between");
		assertTrue(SkriptBridge.isEcho("?coins", new byte[] {1}));
		assertTrue(SkriptBridge.isEcho("?coins", new byte[] {2}));
		assertTrue(SkriptBridge.isEcho("?coins", new byte[] {1}));
		assertFalse(SkriptBridge.isEcho("?coins", new byte[] {1}));
	}

	/** The server thread applies while Skript's save thread hands them back, as on a real server. */
	@Test
	void losesNoneOfThemBetweenTwoThreads() throws InterruptedException {
		int clears = 200_000;
		BlockingQueue<String> saves = new LinkedBlockingQueue<>();
		AtomicInteger sent = new AtomicInteger();
		Thread saving = new Thread(() -> {
			try {
				for (int i = 0; i < clears; i++)
					if (!SkriptBridge.isEcho(saves.take(), null))
						sent.incrementAndGet();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		saving.start();

		for (int i = 0; i < clears; i++) {
			String name = "?list::" + i % 3 + "::*";
			SkriptBridge.expectDelete(name);
			saves.add(name);
		}
		saving.join(30_000);

		assertFalse(saving.isAlive());
		assertEquals(0, sent.get(), "deletes that came from the network were sent back to it");
	}
}
