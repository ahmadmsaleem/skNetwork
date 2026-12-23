package sknetwork.spigot;

import java.io.IOException;
import java.util.Queue;
import java.util.logging.Logger;

import sknetwork.common.Frame;
import sknetwork.common.MutationMode;
import sknetwork.common.PacketIn;
import sknetwork.common.Protocol;
import sknetwork.common.Throttle;

/**
 * Works through what the proxy sent, a tick's share at a time, and decides when this
 * server is in step with the network. Knows nothing of Bukkit or Skript, so that the tests
 * run this one and not a copy of it.
 *
 * Main thread only, apart from {@link #markUnsynced}, {@link #requestFullSnapshot},
 * {@link #needsFullSnapshot} and {@link #sessionEnded}.
 */
final class SyncLoop {

	/** The server this runs on. */
	interface Host {

		Logger logger();

		ProxyClient client();

		boolean nobodyOnline();

		/** The name a script here would use, prefix included. */
		String localName(String wireName);

		/** @return false if this server cannot hold the value */
		boolean set(String localName, String type, byte[] value);

		/** @return false if nothing was deleted, because this server holds no network variables */
		boolean delete(String localName);

		/** A change made while this server was in step, so scripts may want to hear of it. */
		void changed(String wireName, String type, byte[] value, String wasType, byte[] wasValue);

		/** Anything the proxy sends that is not about variables. */
		void handle(Frame frame) throws IOException;

		void synced();
	}

	private final Host host;
	private final Queue<Frame> inbound;

	private final Mirror mirror;
	private final TickBudget budget = new TickBudget();

	private volatile boolean forceFull;

	private volatile boolean sessionEnded;

	/** The end of a full snapshot, held back until the mirror has worked through all of it. */
	private Long settlingAt;

	private int snapshotEntries;
	private final Throttle backlogWarnings = new Throttle(60_000);

	SyncLoop(Host host, Queue<Frame> inbound) {
		this.host = host;
		this.inbound = inbound;
		mirror = new Mirror(new Mirror.Target() {
			@Override
			public boolean set(String localName, String type, byte[] value) {
				return host.set(localName, type, value);
			}

			@Override
			public void delete(String localName) {
				host.delete(localName);
			}
		}, host::localName);
	}

	int mirroredCount() {
		return mirror.size();
	}

	void markUnsynced(String localName) {
		mirror.markUnsynced(localName);
	}

	void requestFullSnapshot() {
		forceFull = true;
	}

	boolean needsFullSnapshot() {
		return forceFull || mirror.hasUnsynced();
	}

	void sessionEnded() {
		sessionEnded = true;
	}

	void tick() {
		if (sessionEnded) {
			sessionEnded = false;
			mirror.abandon();
			settlingAt = null;
			snapshotEntries = 0;
		}

		budget.start(host.nobodyOnline());
		boolean drained = false;
		while (!drained && budget.left())
			drained = !advance();
		budget.end(drained);
		if (budget.farBehind() && !mirror.receiving() && backlogWarnings.allow())
			host.logger().warning("changes from the network arrive faster than this server can "
					+ "apply them: " + inbound.size() + " are waiting, and until they are through "
					+ "scripts here read values that are out of date.");
	}

	/** @return false once there is nothing left to do */
	private boolean advance() {
		Frame frame = null;
		try {
			if (mirror.busy()) {
				mirror.step();
			} else if (settlingAt != null) {
				long seq = settlingAt;
				settlingAt = null;
				finishSnapshot(seq);
			} else {
				frame = inbound.poll();
				if (frame == null)
					return false;
				host.client().heard();
				handle(frame);
			}
		} catch (IOException e) {
			host.logger().warning("malformed frame from the proxy (opcode 0x"
					+ Integer.toHexString((frame == null ? Protocol.SNAPSHOT : frame.opcode) & 0xFF)
					+ "): " + e.getMessage());
		} catch (RuntimeException e) {
			// one unreadable change must not abandon the rest of the tick
			host.logger().warning("failed to apply a change from the proxy: " + e);
		}
		return true;
	}

	/** Not spread over ticks: a script running in the middle of this could write something it would undo. */
	private void finishSnapshot(long seq) {
		// before anything else, so that a session dying from here on can still ask for another
		forceFull = false;
		boolean ready = host.client().markReady();
		mirror.mend();
		while (mirror.busy())
			try {
				mirror.step();
			} catch (IOException | RuntimeException e) {
				host.logger().warning("failed to put back a refused write: " + e);
			}

		int removed = mirror.finish();
		int received = snapshotEntries;
		snapshotEntries = 0;
		host.client().setLastSeq(seq);
		if (!ready)
			return;

		host.logger().info("synced at seq " + seq + ": " + received + " variable(s) received"
				+ (removed == 0 ? "" : ", " + removed + " stale one(s) dropped"));
		host.synced();
	}

	private void finishResume(long seq) {
		host.client().setLastSeq(seq);
		if (!host.client().markReady())
			return;
		// a resume only brings what changed, so nothing in it can put a refused write back.
		// asked once nothing can be refused any more, or the last one would be missed
		if (mirror.hasUnsynced()) {
			host.logger().info("a write was refused while resuming, so pulling everything instead");
			host.client().dropConnection();
			return;
		}
		host.logger().info("resynced at seq " + seq + ", mirror kept");
		host.synced();
	}

	private void handle(Frame frame) throws IOException {
		switch (frame.opcode) {
			case Protocol.SNAPSHOT -> {
				PacketIn packet = frame.reader();
				int count = packet.varInt();
				mirror.receive(frame, packet, count);
				snapshotEntries += count;
			}
			case Protocol.SYNCED -> {
				PacketIn packet = frame.reader();
				long seq = packet.int64();
				if (packet.bool()) {
					settlingAt = seq;
					mirror.settle();
				} else {
					finishResume(seq);
				}
			}
			case Protocol.DELTA -> {
				PacketIn packet = frame.reader();
				long seq = packet.int64();
				MutationMode mode = MutationMode.byId((byte) packet.varInt());
				String name = packet.string();
				String type = packet.nullableString();
				byte[] value = packet.nullableBytes();
				String wasType = packet.nullableString();
				byte[] wasValue = packet.nullableBytes();

				try {
					apply(mode, name, type, value, wasType, wasValue);
				} finally {
					host.client().setLastSeq(seq);
				}
			}
			case Protocol.PONG -> host.client().recordPong(frame.reader().int64());
			default -> host.handle(frame);
		}
	}

	private void apply(MutationMode mode, String wireName, String type, byte[] value,
			String wasType, byte[] wasValue) {
		String localName = host.localName(wireName);
		boolean deleted = mode == MutationMode.DELETE || value == null;

		if (deleted) {
			if (!host.delete(localName))
				return;
			mirror.forget(localName);
		} else {
			if (!host.set(localName, type, value))
				return;
			mirror.add(localName);
		}

		// what a resume brings is old news, and a snapshot does not come through here at all
		if (host.client().state() == SyncState.READY)
			host.changed(wireName, deleted ? null : type, deleted ? null : value, wasType, wasValue);
	}
}
