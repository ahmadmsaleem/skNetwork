package sknetwork.spigot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import sknetwork.common.Frame;
import sknetwork.common.PacketIn;
import sknetwork.common.PacketOut;
import sknetwork.common.VariableName;

class MirrorTest {

	/** What Skript holds on this server. */
	private final TreeMap<String, String> held = new TreeMap<>();
	private String unreadable;
	private final Mirror mirror = new Mirror(new Mirror.Target() {
		@Override
		public boolean set(String localName, String type, byte[] value) {
			if (localName.equals(unreadable))
				throw new IllegalStateException("cannot read " + localName);
			held.put(localName, new String(value));
			return true;
		}

		@Override
		public void delete(String localName) {
			remove(held, localName);
		}
	}, name -> "?" + name);

	@Test
	void takesASnapshotAndDropsWhatItLeftOut() throws IOException {
		sync(Map.of("a", "1", "b", "1", "c::1", "1"));
		int dropped = sync(Map.of("b", "2", "d", "2"));

		assertEquals(Map.of("?b", "2", "?d", "2"), held);
		assertEquals(2, mirror.size());
		assertEquals(2, dropped);
	}

	@Test
	void takesAnEmptySnapshotAsEverythingBeingGone() throws IOException {
		sync(Map.of("a", "1", "b", "1"));
		int dropped = sync(Map.of());

		assertTrue(held.isEmpty());
		assertEquals(0, mirror.size());
		assertEquals(2, dropped);
	}

	/** The report this all started with: every cleared list read every name on the network. */
	@Test
	void forgettingAListDoesNotReadEveryOtherName() {
		for (int i = 0; i < 200_000; i++)
			mirror.add("?coins::player" + i);

		// about 14ms each when it reads all of them, so over a minute
		assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
			for (int i = 0; i < 5_000; i++) {
				mirror.add("?queue::" + i + "::1");
				mirror.forget("?queue::" + i + "::*");
			}
		});
		assertEquals(200_000, mirror.size());
	}

	/** Skript keeps it on this server, so if the network has lost it the next sync has to notice. */
	@Test
	void stillKnowsTheVariableAListIsNamedAfter() throws IOException {
		sync(Map.of("party", "1", "party::a", "2"));
		mirror.forget("?party::*");
		assertEquals(1, mirror.size());

		held.remove("?party::a");
		sync(Map.of());
		assertEquals(Map.of(), held);
	}

	/** The server said it was synced while holding a value no other server had. */
	@Test
	void putsBackAWriteThatWasRefusedAfterItsEntryWentIn() throws IOException {
		receive(Map.of("coins", "100"));
		drain();
		write("?coins", "5");
		mirror.settle();
		drain();
		mirror.finish();

		assertEquals(Map.of("?coins", "100"), held);
		assertFalse(mirror.hasUnsynced());
	}

	@Test
	void dropsAWriteThatWasRefusedForANameTheNetworkDoesNotHave() throws IOException {
		receive(Map.of("coins", "100"));
		drain();
		write("?made::up", "5");
		mirror.settle();
		drain();
		mirror.finish();

		assertEquals(Map.of("?coins", "100"), held);
	}

	/** The refused clear used to be replayed after the snapshot, on this server alone. */
	@Test
	void bringsBackAListWhoseClearWasRefusedWhileAway() throws IOException {
		sync(Map.of("q::1", "a", "q::2", "b", "other", "c"));
		write("?q::*", null);
		sync(Map.of("q::1", "a", "q::2", "b", "other", "c"));

		assertEquals(Map.of("?q::1", "a", "?q::2", "b", "?other", "c"), held);
		assertFalse(mirror.hasUnsynced());
	}

	@Test
	void bringsBackAListWhoseClearWasRefusedHalfwayThrough() throws IOException {
		receive(Map.of("q::1", "a", "q::2", "b"));
		drain();
		write("?q::*", null);
		assertTrue(held.isEmpty());
		mirror.settle();
		drain();
		mirror.finish();

		assertEquals(Map.of("?q::1", "a", "?q::2", "b"), held);
	}

	@Test
	void carriesOnPastAnEntryItCannotApply() throws IOException {
		unreadable = "?b";
		Map<String, String> network = new TreeMap<>(Map.of("a", "1", "b", "1", "c", "1"));
		receive(network);
		int failures = 0;
		while (mirror.busy())
			try {
				mirror.step();
			} catch (IllegalStateException e) {
				failures++;
			}
		mirror.settle();
		drain();

		assertEquals(1, failures);
		assertEquals(Map.of("?a", "1", "?c", "1"), held);
	}

	@Test
	void givesUpOnAFrameItCannotReadInsteadOfReadingItForEver() {
		Frame broken = new Frame((byte) 1, new byte[] {120, 'a'});
		mirror.receive(broken, new PacketIn(broken.payload), 50);

		assertThrows(IOException.class, mirror::step);
		assertFalse(mirror.busy());
	}

	@Test
	void keepsWhatItHeldWhenTheSessionDiesHalfway() throws IOException {
		sync(Map.of("a", "1", "b", "1", "c", "1"));
		receive(Map.of("a", "2", "b", "2"));
		mirror.step();
		mirror.abandon();

		assertFalse(mirror.busy());
		assertFalse(mirror.receiving());
		assertEquals(3, mirror.size());
		sync(Map.of("a", "3"));
		assertEquals(Map.of("?a", "3"), held);
	}

	/**
	 * Everything at once, thousands of times over: scripts writing at any moment, their
	 * writes noticed late, sessions dying anywhere, and the network moving on meanwhile.
	 * Whatever happens, a server that says it is synced holds what the network holds.
	 */
	@Test
	void alwaysEndsUpHoldingWhatTheNetworkHolds() throws IOException {
		for (int seed = 0; seed < 20_000; seed++) {
			held.clear();
			mirror.abandon();
			new Storm(new Random(seed), seed).run();
		}
	}

	private final class Storm {

		private final Random random;
		private final int seed;
		private final TreeMap<String, String> network = new TreeMap<>();

		/** Written by a script, not yet seen by the thread that sends it. */
		private final Deque<String[]> saves = new ArrayDeque<>();

		/** Sent by the proxy behind the snapshot. */
		private final Deque<String[]> deltas = new ArrayDeque<>();
		private boolean ready;
		private int values;

		Storm(Random random, int seed) {
			this.random = random;
			this.seed = seed;
		}

		void run() throws IOException {
			for (int i = random.nextInt(30); i > 0; i--)
				network.put(leaf(), "n" + values++);

			for (int session = 1 + random.nextInt(4); session > 0; session--) {
				ready = false;
				boolean dies = session > 1;
				snapshot(dies);
				if (dies) {
					mirror.abandon();
					deltas.clear();
					ready = false;
					meanwhile(3);
				}
			}

			meanwhile(5);
			while (!saves.isEmpty())
				save();
			while (!deltas.isEmpty())
				delta();

			TreeMap<String, String> expected = new TreeMap<>();
			network.forEach((name, value) -> expected.put("?" + name, value));
			assertEquals(expected, held, "seed " + seed);
			assertEquals(expected.size(), mirror.size(), "seed " + seed);
		}

		private void snapshot(boolean dies) throws IOException {
			List<Map.Entry<String, String>> entries = new ArrayList<>(network.entrySet());
			Collections.shuffle(entries, random);
			int diesAfter = dies ? random.nextInt(entries.size() * 3 + 5) : Integer.MAX_VALUE;

			for (int from = 0; from < entries.size();) {
				int to = Math.min(entries.size(), from + 1 + random.nextInt(5));
				Frame frame = frame(entries.subList(from, to));
				PacketIn packet = frame.reader();
				mirror.receive(frame, packet, packet.varInt());
				from = to;
				while (mirror.busy()) {
					if (diesAfter-- <= 0)
						return;
					mirror.step();
					meanwhile(1);
				}
			}

			mirror.settle();
			while (mirror.busy()) {
				if (diesAfter-- <= 0)
					return;
				mirror.step();
				meanwhile(1);
			}
			// a tick can end right here, before the sync is declared over
			meanwhile(3);
			ready = true;
			mirror.mend();
			drain();
			mirror.finish();
		}

		/** What scripts, the save thread and other servers get up to between two steps. */
		private void meanwhile(int most) throws IOException {
			for (int i = random.nextInt(most + 1); i > 0; i--)
				switch (random.nextInt(4)) {
					case 0 -> script();
					case 1 -> save();
					case 2 -> {
						String name = random.nextInt(4) == 0 ? tree() : leaf();
						change(name, VariableName.isTree(name) || random.nextInt(4) == 0 ? null : "o" + values++);
					}
					default -> {
						if (ready)
							delta();
					}
				}
		}

		private void script() {
			String name = "?" + (random.nextInt(3) == 0 ? tree() : leaf());
			String value = VariableName.isTree(name) || random.nextInt(4) == 0 ? null : "s" + values++;
			put(held, name, value);
			saves.add(new String[] {name, value});
		}

		private void save() {
			String[] saved = saves.poll();
			if (saved == null)
				return;
			if (ready)
				change(saved[0].substring(1), saved[1]);
			else
				mirror.markUnsynced(saved[0]);
		}

		private void change(String name, String value) {
			put(network, name, value);
			deltas.add(new String[] {"?" + name, value});
		}

		private void delta() {
			String[] delta = deltas.poll();
			if (delta == null)
				return;
			put(held, delta[0], delta[1]);
			if (delta[1] == null)
				mirror.forget(delta[0]);
			else
				mirror.add(delta[0]);
		}

		private String leaf() {
			return (char) ('a' + random.nextInt(2)) + "::" + random.nextInt(3) + "::" + random.nextInt(3);
		}

		private String tree() {
			return random.nextBoolean() ? (char) ('a' + random.nextInt(2)) + "::*"
					: (char) ('a' + random.nextInt(2)) + "::" + random.nextInt(3) + "::*";
		}
	}

	private void write(String localName, String value) {
		put(held, localName, value);
		mirror.markUnsynced(localName);
	}

	private int sync(Map<String, String> network) throws IOException {
		receive(network);
		drain();
		mirror.settle();
		drain();
		return mirror.finish();
	}

	private void receive(Map<String, String> network) throws IOException {
		Frame frame = frame(List.copyOf(new TreeMap<>(network).entrySet()));
		PacketIn packet = frame.reader();
		mirror.receive(frame, packet, packet.varInt());
	}

	private void drain() throws IOException {
		while (mirror.busy())
			mirror.step();
	}

	private static Frame frame(List<Map.Entry<String, String>> entries) {
		PacketOut out = new PacketOut((byte) 1).varInt(entries.size());
		for (Map.Entry<String, String> entry : entries)
			out.string(entry.getKey()).nullableString("string").nullableBytes(entry.getValue().getBytes());
		return out.frame();
	}

	private static void put(TreeMap<String, String> map, String name, String value) {
		if (value == null)
			remove(map, name);
		else
			map.put(name, value);
	}

	private static void remove(TreeMap<String, String> map, String name) {
		if (VariableName.isTree(name))
			VariableName.beneath(map, VariableName.treeBase(name)).clear();
		else
			map.remove(name);
	}
}
