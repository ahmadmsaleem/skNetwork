package sknetwork.spigot;

import java.util.function.LongSupplier;

/**
 * How long one tick may spend applying what the proxy sent. It used to be a number of
 * changes, but a number costs a few microseconds and an item can cost a hundred, so the
 * same count was nothing on one server and a lag spike on another.
 *
 * It takes more while there is more to do, for as long as the server keeps its twenty
 * ticks a second, and gives time back when one runs late. Every write a script makes
 * during a sync is refused, so a sync that is over sooner is worth using spare time for.
 */
final class TickBudget {

	static final long LEAST_NANOS = 12_000_000;
	static final long MOST_NANOS = 25_000_000;

	/** With nobody online there is nobody to lag. */
	static final long EMPTY_NANOS = 40_000_000;

	private static final long STEP_NANOS = 1_000_000;

	/** A tick is fifty milliseconds. Timers wander a little, so only clearly more than that counts as late. */
	private static final long LATE_NANOS = 55_000_000;

	/**
	 * Some servers never make their twenty ticks. After five seconds of not getting through
	 * the work, holding back costs more than it saves: scripts read old values, or have
	 * every write refused, for as long as it lasts.
	 */
	private static final int FAR_BEHIND_TICKS = 100;

	private final LongSupplier clock;
	private long allowed = LEAST_NANOS;
	private long started;
	private long deadline;
	private int ticksBehind;

	TickBudget() {
		this(System::nanoTime);
	}

	TickBudget(LongSupplier clock) {
		this.clock = clock;
	}

	/** @param empty whether nobody is online */
	void start(boolean empty) {
		long now = clock.getAsLong();
		if (ticksBehind == 0)
			allowed = LEAST_NANOS;
		else if (now - started > LATE_NANOS)
			allowed = farBehind() ? MOST_NANOS : Math.max(allowed / 2, LEAST_NANOS);
		else
			allowed = Math.min(allowed + STEP_NANOS, MOST_NANOS);

		started = now;
		deadline = now + (empty ? EMPTY_NANOS : allowed);
	}

	boolean left() {
		return clock.getAsLong() - deadline < 0;
	}

	/** @param drained whether the tick got through everything that was waiting */
	void end(boolean drained) {
		ticksBehind = drained ? 0 : ticksBehind + 1;
	}

	boolean farBehind() {
		return ticksBehind > FAR_BEHIND_TICKS;
	}
}
