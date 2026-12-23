package sknetwork.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentSkipListSet;

import org.junit.jupiter.api.Test;

class VariableNameTest {

	@Test
	void recognisesATree() {
		assertTrue(VariableName.isTree("coins::*"));
		assertTrue(VariableName.isTree("::*"));
		assertFalse(VariableName.isTree("coins"));
		assertFalse(VariableName.isTree("coins::a"));
		assertFalse(VariableName.isTree("coins*"));
	}

	@Test
	void stripsTheTreeSuffix() {
		assertEquals("coins", VariableName.treeBase("coins::*"));
		assertEquals("a::b", VariableName.treeBase("a::b::*"));
		assertEquals("", VariableName.treeBase("::*"));
	}

	@Test
	void leavesAPlainNameAlone() {
		assertEquals("coins", VariableName.treeBase("coins"));
	}

	/** {@code delete {coins::*}} leaves {@code {coins}} alone in Skript, so it has to here as well. */
	@Test
	void leavesOutTheVariableTheListIsNamedAfter() {
		assertFalse(VariableName.inTree("coins", "coins"));
		assertFalse(VariableName.inTree("", ""));
	}

	@Test
	void countsEveryDescendant() {
		assertTrue(VariableName.inTree("coins::eult", "coins"));
		assertTrue(VariableName.inTree("coins::eult::gold", "coins"));
		assertTrue(VariableName.inTree("coins::eult::gold", "coins::eult"));
	}

	@Test
	void doesNotMatchOnAPrefixAlone() {
		assertFalse(VariableName.inTree("coinsplitter", "coins"));
		assertFalse(VariableName.inTree("coins2::eult", "coins"));
	}

	@Test
	void anEmptyBaseIsAListLikeAnyOther() {
		assertTrue(VariableName.inTree("::a", ""));
		assertTrue(VariableName.inTree("::a::b", ""));
		assertFalse(VariableName.inTree("anything", ""));
		assertFalse(VariableName.inTree("a::b::c", ""));
	}

	@Test
	void aSiblingIsNotInTheTree() {
		assertFalse(VariableName.inTree("party::5", "coins"));
	}

	@Test
	void removesExactlyWhatTheRuleSaysIsInTheTree() {
		String[] parts = {":", "::", ";", ":;", ":9", "*", "a", "b", "\uD83D\uDE00", "\uFFFF", "\u0000", " "};
		Random random = new Random(5);

		for (int round = 0; round < 5_000; round++) {
			Set<String> expected = new HashSet<>();
			NavigableSet<String> names = new TreeSet<>();
			NavigableSet<String> shared = new ConcurrentSkipListSet<>();
			for (int i = 0; i < 40; i++) {
				String name = name(random, parts);
				expected.add(name);
				names.add(name);
				shared.add(name);
			}
			for (int i = 0; i < 10; i++) {
				String base = random.nextInt(10) == 0 ? "" : name(random, parts);
				boolean removed = expected.removeIf(held -> VariableName.inTree(held, base));

				assertEquals(removed, VariableName.removeTree(names, base), "removing '" + base + "'");
				assertEquals(removed, VariableName.removeTree(shared, base));
				assertEquals(expected, names);
				assertEquals(expected, shared);
			}
		}
	}

	@Test
	void findsWhatIsBeneathAListWithoutTheListItself() {
		TreeMap<String, Integer> held = new TreeMap<>(Map.of("a", 1, "a::1", 2, "a::1::x", 3, "a:;", 4,
				"ab::1", 5, "a:", 6));

		assertEquals(Set.of("a::1", "a::1::x"), VariableName.beneath(held, "a").keySet());
		assertEquals(Set.of("a::1::x"), VariableName.beneath(held, "a::1").keySet());
		assertTrue(VariableName.beneath(held, "").isEmpty());
	}

	private static String name(Random random, String[] parts) {
		StringBuilder built = new StringBuilder();
		for (int part = random.nextInt(4); part >= 0; part--)
			built.append(parts[random.nextInt(parts.length)]);
		return built.toString();
	}
}
