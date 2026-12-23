package sknetwork.proxy.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import sknetwork.common.VariableEntry;
import sknetwork.common.VariableName;

class VariableStoreTest {

	private VariableStore store;

	@BeforeEach
	void setUp() {
		store = new VariableStore();
	}

	@Test
	void handsBackWhatItWasGiven() {
		store.set("coins::eult", "long", new byte[] {1, 2}, "100", 7);
		VariableEntry entry = store.get("coins::eult");

		assertNotNull(entry);
		assertEquals("long", entry.type);
		assertEquals("100", entry.display);
		assertEquals(7, entry.seq);
	}

	@Test
	void hasNothingForAKeyNobodyWrote() {
		assertNull(store.get("missing"));
		assertEquals(0, store.size());
	}

	@Test
	void overwritesRatherThanAppends() {
		store.set("coins", "long", new byte[] {1}, "1", 1);
		store.set("coins", "long", new byte[] {2}, "2", 2);

		assertEquals(1, store.size());
		assertEquals("2", store.get("coins").display);
	}

	@Test
	void deletesOneKey() {
		store.set("a", "long", new byte[] {1}, "1", 1);
		store.set("a::b", "long", new byte[] {1}, "1", 2);
		store.delete("a");

		assertNull(store.get("a"));
		assertNotNull(store.get("a::b"));
	}

	@Test
	void deletesAWholeListButNotTheVariableItIsNamedAfter() {
		store.set("coins", "long", new byte[] {1}, "1", 1);
		store.set("coins::eult", "long", new byte[] {1}, "1", 2);
		store.set("coins::eult::gold", "long", new byte[] {1}, "1", 3);
		store.set("coinsplitter", "long", new byte[] {1}, "1", 4);
		store.set("party::5", "long", new byte[] {1}, "1", 5);

		store.delete("coins::*");

		assertNotNull(store.get("coins"));
		assertNull(store.get("coins::eult"));
		assertNull(store.get("coins::eult::gold"));
		assertNotNull(store.get("coinsplitter"));
		assertNotNull(store.get("party::5"));
	}

	@Test
	void keepsEverythingElseWhenAListWithNoNameIsDeleted() {
		store.set("a", "long", new byte[] {1}, "1", 1);
		store.set("b::c", "long", new byte[] {1}, "1", 2);
		store.set("::d", "long", new byte[] {1}, "1", 3);

		// what 'delete {?::*}' is once the prefix is gone. one script used to empty the network with it
		store.delete("::*");

		assertEquals(Set.of("a", "b::c"), names(store));
	}

	@Test
	void saysWhetherADeleteChangedAnything() {
		store.set("coins::eult", "long", new byte[] {1}, "1", 1);
		store.set("coins::njol", "long", new byte[] {2}, "2", 2);

		assertFalse(store.delete("coins"));
		assertFalse(store.delete("party::*"));
		assertFalse(store.delete("missing"));
		assertTrue(store.delete("coins::eult"));
		assertTrue(store.delete("coins::*"));
		assertFalse(store.delete("coins::*"));
		assertEquals(0, store.size());
	}

	@Test
	void matchesEverythingWithABareStar() {
		store.set("a", "long", new byte[] {1}, "1", 1);
		store.set("b::c", "long", new byte[] {1}, "1", 2);

		assertEquals(2, store.matching("*").size());
	}

	@Test
	void matchesAWholeBranchByGlob() {
		store.set("coins::eult", "long", new byte[] {1}, "1", 1);
		store.set("coins::njol", "long", new byte[] {1}, "1", 2);
		store.set("party::5", "long", new byte[] {1}, "1", 3);

		List<Map.Entry<String, VariableEntry>> matched = store.matching("coins::*");

		assertEquals(2, matched.size());
		assertEquals("coins::eult", matched.get(0).getKey());
		assertEquals("coins::njol", matched.get(1).getKey());
	}

	@Test
	void needsAnExactMatchWithoutAStar() {
		store.set("coins", "long", new byte[] {1}, "1", 1);
		store.set("coins::eult", "long", new byte[] {1}, "1", 2);

		assertEquals(1, store.matching("coins").size());
	}

	@Test
	void matchesAStarInTheMiddle() {
		store.set("online::lobby::1", "long", new byte[] {1}, "1", 1);
		store.set("online::survival::1", "long", new byte[] {1}, "1", 2);
		store.set("online::lobby::2", "long", new byte[] {1}, "1", 3);

		assertEquals(2, store.matching("online::*::1").size());
	}

	@Test
	void quotesTheRestOfThePattern() {
		store.set("a.b", "long", new byte[] {1}, "1", 1);
		store.set("axb", "long", new byte[] {1}, "1", 2);

		assertEquals(1, store.matching("a.b").size());
		assertEquals("a.b", store.matching("a.b").get(0).getKey());
	}

	@Test
	void sortsAMatchByName() {
		store.set("c", "long", new byte[] {1}, "1", 1);
		store.set("a", "long", new byte[] {1}, "1", 2);
		store.set("b", "long", new byte[] {1}, "1", 3);

		assertEquals(List.of("a", "b", "c"), store.matching("*").stream().map(Map.Entry::getKey).toList());
	}

	@Test
	void handsOutACopyOfTheEntries() {
		store.set("a", "long", new byte[] {1}, "1", 1);
		List<Map.Entry<String, VariableEntry>> entries = store.entries();
		store.set("b", "long", new byte[] {1}, "1", 2);

		assertEquals(1, entries.size());
		assertEquals(2, store.size());
	}

	@Test
	void deletesATreeExactlyAsTheNamingRuleSaysItShould() {
		String[] parts = {":", "::", ";", ":;", "*", "a", "b", "aa", "\uD83D\uDE00", "\uFFFF", " "};
		Random random = new Random(11);

		for (int round = 0; round < 2_000; round++) {
			VariableStore fresh = new VariableStore();
			Set<String> expected = new HashSet<>();
			for (int i = 0; i < 40; i++) {
				StringBuilder built = new StringBuilder();
				for (int part = random.nextInt(4); part >= 0; part--)
					built.append(parts[random.nextInt(parts.length)]);
				String name = built.toString();

				if (random.nextInt(4) != 0) {
					fresh.set(name, "long", new byte[] {1}, "1", i);
					expected.add(name);
					continue;
				}
				String tree = name + "::*";
				boolean removed = expected.removeIf(held -> VariableName.inTree(held, name));
				assertEquals(removed, fresh.delete(tree), "deleting " + tree);
				assertEquals(expected, names(fresh), "after deleting " + tree);
			}
		}
	}

	/** Against Skript's own variable map: a server and the proxy must never disagree about what a delete took. */
	@Test
	void deletesExactlyWhatSkriptDeletes() throws ReflectiveOperationException {
		Class<?> type = Class.forName("ch.njol.skript.variables.VariablesMap");
		Constructor<?> make = type.getDeclaredConstructor();
		make.setAccessible(true);
		Method set = type.getDeclaredMethod("setVariable", String.class, Object.class);
		set.setAccessible(true);
		Field held = type.getDeclaredField("hashMap");
		held.setAccessible(true);
		Random random = new Random(3);

		for (int round = 0; round < 2_000; round++) {
			VariableStore ours = new VariableStore();
			Object skripts = make.newInstance();
			for (int i = 0; i < 60; i++) {
				StringBuilder built = new StringBuilder("v" + random.nextInt(2));
				for (int depth = random.nextInt(4); depth > 0; depth--)
					built.append("::").append(random.nextBoolean() ? "k" + random.nextInt(3) : random.nextInt(3));
				String name = built.toString();

				int kind = random.nextInt(8);
				if (kind == 0)
					name += "::*";
				if (kind < 3)
					ours.delete(name);
				else
					ours.set(name, "long", new byte[] {1}, "1", i);
				set.invoke(skripts, name, kind < 3 ? null : 1);
				assertEquals(((Map<?, ?>) held.get(skripts)).keySet(), names(ours),
						(kind < 3 ? "after deleting " : "after setting ") + name);
			}
		}
	}

	@Test
	void clearingAListDoesNotReadEveryOtherVariable() {
		for (int i = 0; i < 200_000; i++)
			store.set("coins::player" + i, "long", new byte[] {1}, "1", i);

		// a scan costs about 15ms each at this size, so these would take over a minute
		assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
			for (int i = 0; i < 5_000; i++) {
				store.set("queue::" + i + "::1", "long", new byte[] {1}, "1", i);
				assertTrue(store.delete("queue::" + i + "::*"));
			}
		});
		assertEquals(200_000, store.size());
	}

	private static Set<String> names(VariableStore store) {
		return store.entries().stream().map(Map.Entry::getKey).collect(Collectors.toSet());
	}
}
