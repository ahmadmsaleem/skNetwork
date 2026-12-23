package sknetwork.spigot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TickBudgetTest {

	private static final long TICK = 50_000_000;

	/** Close enough to the end that it wraps around, which System.nanoTime is allowed to do. */
	private long now = Long.MAX_VALUE - 60 * TICK;
	private final TickBudget budget = new TickBudget(() -> now);

	@Test
	void staysSmallWhenEveryTickGetsThroughItsWork() {
		for (int tick = 0; tick < 100; tick++)
			assertEquals(TickBudget.LEAST_NANOS, tick(TICK, false, true));
	}

	@Test
	void takesMoreWhenNobodyIsOnline() {
		assertEquals(TickBudget.EMPTY_NANOS, tick(TICK, true, false));
	}

	@Test
	void growsWhileThereIsMoreToDoAndTheServerKeepsUp() {
		long before = 0;
		for (int tick = 0; tick < 100; tick++) {
			long allowed = tick(TICK, false, false);
			assertTrue(allowed >= before && allowed <= TickBudget.MOST_NANOS);
			before = allowed;
		}
		assertEquals(TickBudget.MOST_NANOS, before);

		tick(TICK, false, true);
		assertEquals(TickBudget.LEAST_NANOS, tick(TICK, false, true));
	}

	@Test
	void givesTimeBackAsSoonAsATickRunsLate() {
		for (int tick = 0; tick < 50; tick++)
			tick(TICK, false, false);
		assertEquals(TickBudget.MOST_NANOS, tick(TICK * 2, false, false));
		assertEquals(TickBudget.MOST_NANOS / 2, tick(TICK * 2, false, false));

	}

	/** Some servers never make their twenty ticks, and holding back for good left them ever further behind. */
	@Test
	void stopsHoldingBackOnAServerThatIsAlwaysLate() {
		for (int tick = 0; tick < 50; tick++)
			assertEquals(TickBudget.LEAST_NANOS, tick(TICK * 2, false, false));
		assertFalse(budget.farBehind());

		for (int tick = 0; tick < 100; tick++)
			tick(TICK * 2, false, false);
		assertTrue(budget.farBehind());
		assertEquals(TickBudget.MOST_NANOS, tick(TICK * 2, false, false));

		tick(TICK * 2, false, true);
		assertFalse(budget.farBehind());
		assertEquals(TickBudget.LEAST_NANOS, tick(TICK * 2, false, true));
	}

	/** @return how far the clock had to move before the budget said stop */
	private long tick(long sinceLast, boolean empty, boolean drained) {
		long start = now;
		budget.start(empty);
		while (budget.left())
			now += 500_000;
		long allowed = now - start;
		budget.end(drained);
		now = start + sinceLast;
		return allowed;
	}
}
