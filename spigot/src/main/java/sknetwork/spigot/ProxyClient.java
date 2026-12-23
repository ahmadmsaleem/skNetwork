package sknetwork.spigot;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import sknetwork.common.Frame;
import sknetwork.common.MutationMode;
import sknetwork.common.PacketIn;
import sknetwork.common.PacketOut;
import sknetwork.common.PingField;
import sknetwork.common.PlayerAction;
import sknetwork.common.PlayerProperties;
import sknetwork.common.Protocol;
import sknetwork.common.RemoteServer;

final class ProxyClient {

	/** The server this connection belongs to. */
	interface Host {

		Logger logger();

		String skriptVersion();

		long manifestVersion();

		boolean usePlayerUuids();

		boolean needsFullSnapshot();

		void requestFullSnapshot();

		/** This server holds something under that name which the network may never have had. */
		void unsynced(String wireName);

		/** A write was turned away. Whatever it changed on this server already is wrong now. */
		void refused(String wireName);

		void sessionEnded();

		void disconnected();
	}

	private static final long RETRY_MIN_MS = 1_000;
	private static final long RETRY_MAX_MS = 30_000;

	private static final int BUFFER_BYTES = 64 * 1024;

	private static final long LAST_WRITES_WAIT_MS = 5_000;

	/**
	 * Pings go out every five seconds, so this is half a minute of silence. A proxy
	 * that is gone without closing the socket, which is what a cable pull or a
	 * hard reboot looks like, otherwise stays "connected" for the fifteen minutes
	 * TCP takes to give up, and every write in that time is accepted and lost.
	 */
	private static final int PINGS_BEFORE_GIVING_UP = 6;

	/**
	 * Nothing pings until a sync is over, so this is what notices a link that died while
	 * one was arriving. Longer than the ping limit, since a busy proxy may take a while to
	 * get to us.
	 */
	private static final int SYNC_SILENCE_MS = 60_000;

	private final Host owner;
	private final String host;
	private final int port;
	private final String token;
	private final String serverName;

	private static final Frame POISON = new Frame((byte) 0, new byte[0]);

	/**
	 * Replaced on every connection, and that matters. Share it and a dead session's
	 * write thread picks up a frame, writes it to a closed socket, and tears down
	 * the live session instead.
	 */
	private volatile BlockingQueue<Frame> outbound;
	private final Queue<Frame> inbound = new ConcurrentLinkedQueue<>();
	private final AtomicLong requestIds = new AtomicLong();

	private volatile SyncState state = SyncState.DISCONNECTED;
	private volatile boolean running;
	private volatile Socket socket;
	private volatile String lastError;
	private volatile long latencyMs = -1;
	private volatile long syncedAt;

	/** Main thread only: ping() runs on the scheduler and PONG lands via the applier. */
	private int unansweredPings;

	private volatile Thread reader;
	private volatile Thread writer;

	/**
	 * Held to send or refuse a write, to start accepting them, and to end a session, so
	 * that every write is either sent in a session that knows about it or refused.
	 */
	private final Object gate = new Object();

	/**
	 * The names of writes the proxy has not confirmed yet, oldest first. If the session
	 * dies, any of them may have been lost, and a new name among them would otherwise be
	 * a variable only this server has, with nothing left to say so.
	 */
	private final Queue<String> unconfirmed = new ArrayDeque<>();
	private long sentWrites;
	private long confirmedWrites;

	/** When each unanswered ping went out, and how many writes were ahead of it. */
	private final Deque<long[]> pingsOut = new ArrayDeque<>();

	private int syncSilenceMs = SYNC_SILENCE_MS;
	private long retryMinMs = RETRY_MIN_MS;

	/** Sent in HELLO, so a brief disconnect costs a few deltas instead of the whole map. */
	private volatile long lastSeq;

	/**
	 * Grows while the proxy is unreachable. Reset it on a successful handshake, not
	 * at the end of a session: a session only ever ends by throwing, so resetting
	 * there is dead code and a server that saw a few blips waits the full backoff
	 * against a healthy proxy.
	 */
	private long retryDelay = RETRY_MIN_MS;

	ProxyClient(Host owner, String host, int port, String token, String serverName) {
		this.owner = owner;
		this.host = host;
		this.port = port;
		this.token = token;
		this.serverName = serverName;
	}

	SyncState state() {
		return state;
	}

	String lastError() {
		return lastError;
	}

	long syncedAt() {
		return syncedAt;
	}

	String describeTarget() {
		return host + ":" + port;
	}

	Queue<Frame> inboundQueue() {
		return inbound;
	}

	/** For tests, which cannot wait a second for every reconnect. Before {@link #start}. */
	void timing(long retryMs, int syncSilenceMs) {
		this.retryMinMs = retryMs;
		this.retryDelay = retryMs;
		this.syncSilenceMs = syncSilenceMs;
	}

	/** @return false when the session that finished syncing has already gone away */
	boolean markReady() {
		synchronized (gate) {
			if (outbound == null)
				return false;
			state = SyncState.READY;
			syncedAt = System.currentTimeMillis();
			unansweredPings = 0;
			pingsOut.clear();
			confirmedWrites = sentWrites;
			return true;
		}
	}

	/** Anything at all from the proxy shows it is there, even while a ping waits its turn behind a backlog. */
	void heard() {
		unansweredPings = 0;
	}

	/** @return round trip to the proxy in ms, or -1 before the first reply */
	long latencyMs() {
		return latencyMs;
	}

	void recordPong(long sentAt) {
		latencyMs = Math.max(0, (System.nanoTime() - sentAt) / 1_000_000);
		unansweredPings = 0;

		synchronized (gate) {
			// the proxy answers in turn, so it is done with every write that was ahead of this
			while (!pingsOut.isEmpty()) {
				long[] ping = pingsOut.poll();
				if (ping[0] != sentAt)
					continue;
				for (; confirmedWrites < ping[1]; confirmedWrites++)
					unconfirmed.poll();
				return;
			}
		}
	}

	void ping() {
		BlockingQueue<Frame> queue = outbound;
		if (state != SyncState.READY || queue == null) {
			unansweredPings = 0;
			return;
		}

		if (unansweredPings >= PINGS_BEFORE_GIVING_UP) {
			unansweredPings = 0;
			lastError = "no answer to " + PINGS_BEFORE_GIVING_UP + " pings";
			owner.logger().warning("the proxy has not answered the last " + PINGS_BEFORE_GIVING_UP
					+ " pings, dropping the connection. Writes since the last answer may never have "
					+ "arrived, so the next sync pulls everything rather than resuming.");
			// resuming would keep whatever was written into the void as this server's truth
			owner.requestFullSnapshot();
			dropConnection();
			return;
		}

		unansweredPings++;
		long now = System.nanoTime();
		synchronized (gate) {
			pingsOut.add(new long[] {now, sentWrites});
			queue.add(new PacketOut(Protocol.PING).int64(now).frame());
		}
	}

	long lastSeq() {
		return lastSeq;
	}

	void setLastSeq(long seq) {
		lastSeq = seq;
	}

	void start() {
		running = true;
		Thread thread = new Thread(this::connectLoop, "skNetwork-client");
		thread.setDaemon(true);
		reader = thread;
		thread.start();
	}

	/** Sends what is still queued and lets the proxy read all of it before hanging up. */
	void stop() {
		running = false;
		BlockingQueue<Frame> queue = outbound;
		Thread sending = writer;
		Socket open = socket;
		if (state == SyncState.READY && queue != null && sending != null && open != null)
			try {
				queue.add(POISON);
				sending.join(LAST_WRITES_WAIT_MS);
				reader.join(1_000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		closeSocket();
	}

	/**
	 * Drops the connection but keeps {@link #lastSeq}, so the reconnect resumes
	 * instead of pulling everything. {@code /sknet reconnect} uses it.
	 */
	void dropConnection() {
		closeSocket();
	}


	/**
	 * Something under that name changed on this server that must not change on the network.
	 * Only a full copy brings it back, so this connects again for one, after sending what
	 * was already waiting.
	 */
	void startOver(String wireName) {
		synchronized (gate) {
			BlockingQueue<Frame> queue = outbound;
			if (state != SyncState.READY || queue == null) {
				// the sync that is running or on its way can still put this right
				owner.refused(wireName);
				return;
			}
			owner.requestFullSnapshot();
			queue.add(POISON);
		}
	}

	/** Queues a frame if there is a live session. Used by the script sync. */
	boolean send(Frame frame) {
		BlockingQueue<Frame> queue = outbound;
		if (queue == null)
			return false;
		queue.add(frame);
		return true;
	}

	/** Tells the proxy what this server is and who is on it. */
	boolean sendServerInfo(RemoteServer info) {
		PacketOut out = new PacketOut(Protocol.SERVER_INFO);
		info.write(out);
		return send(out.frame());
	}

	/** @param targets empty means every player on the network */
	boolean sendPlayerProperties(List<PlayerProperties> rows) {
		PacketOut out = new PacketOut(Protocol.PLAYER_PROPERTIES).varInt(rows.size());
		for (PlayerProperties row : rows)
			row.write(out);
		return send(out.frame());
	}

	boolean sendPingSetting(PingField field, String value) {
		return send(new PacketOut(Protocol.PING_SET)
				.varInt(field.id())
				.nullableString(value)
				.frame());
	}

	boolean sendPlayerAction(PlayerAction action, boolean everyone, List<String> targets,
			byte[] body) {
		PacketOut out = new PacketOut(Protocol.PLAYER_ACTION)
				.varInt(action.id())
				.bool(everyone)
				.varInt(targets.size());
		targets.forEach(out::string);
		return send(out.nullableBytes(body).frame());
	}

	/** @param servers empty means every server on the network */
	boolean sendConsoleCommand(List<String> servers, String command) {
		PacketOut out = new PacketOut(Protocol.CONSOLE_COMMAND).varInt(servers.size());
		servers.forEach(out::string);
		return send(out.string(command).frame());
	}

	/** Sends a set or delete that Skript has already made on this server. */
	void write(MutationMode mode, String name, String type, byte[] value, String display) {
		synchronized (gate) {
			if (sendMutation(mode, name, type, value, null, null, display, false) == 0) {
				owner.refused(name);
				return;
			}
			unconfirmed.add(name);
			sentWrites++;
		}
	}

	/**
	 * @param returnable whether the proxy should answer with a RESULT
	 * @return the request id the reply will carry, or 0 when there was no live
	 *         session. Ids start at 1, so 0 is never a real one.
	 */
	long sendMutation(MutationMode mode, String name, String type, byte[] value,
			String expectedType, byte[] expectedValue, String display, boolean returnable) {
		BlockingQueue<Frame> queue = outbound;
		if (state != SyncState.READY || queue == null)
			return 0;

		long requestId = requestIds.incrementAndGet();
		queue.add(new PacketOut(Protocol.MUTATE)
				.int64(requestId)
				.varInt(mode.id())
				.string(name)
				.nullableString(type)
				.nullableBytes(value)
				.nullableString(expectedType)
				.nullableBytes(expectedValue)
				.bool(returnable)
				.nullableString(display)
				.frame());
		return requestId;
	}

	private void connectLoop() {
		while (running) {
			try {
				session();
			} catch (IOException e) {
				lastError = describe(e);
				if (!running)
					owner.logger().info("disconnected from the proxy");
				else if (state == SyncState.READY || state == SyncState.SYNCING)
					owner.logger().warning("lost the proxy: " + describe(e)
							+ " - reads still work from the mirror, writes are refused until it is back");
				else
					owner.logger().info("proxy at " + describeTarget() + " unreachable ("
							+ describe(e) + "), retrying in " + (retryDelay / 1000) + "s");
			} catch (RuntimeException e) {
				lastError = e.toString();
				owner.logger().severe("connection failed: " + e);
			} finally {
				boolean wasReady = state == SyncState.READY;
				state = SyncState.DISCONNECTED;
				if (wasReady)
					owner.disconnected();
				// whatever is queued belongs to the dead session, and the reconnect
				// brings a fresh snapshot anyway
				inbound.clear();
				owner.sessionEnded();
				closeSocket();
			}

			if (!running)
				return;
			try {
				Thread.sleep(retryDelay);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
			retryDelay = Math.min(retryDelay * 2, RETRY_MAX_MS);
		}
	}

	private void session() throws IOException {
		state = SyncState.CONNECTING;

		Socket connection = new Socket();
		connection.setTcpNoDelay(true);
		connection.connect(new InetSocketAddress(host, port), 5_000);
		connection.setSoTimeout(syncSilenceMs);
		socket = connection;
		// stop() had no socket to close while we were still connecting
		if (!running) {
			connection.close();
			throw new IOException("stopped while connecting");
		}

		DataInputStream in = new DataInputStream(
				new BufferedInputStream(connection.getInputStream(), BUFFER_BYTES));
		DataOutputStream out = new DataOutputStream(
				new BufferedOutputStream(connection.getOutputStream(), BUFFER_BYTES));

		// asking to resume would keep writes the proxy refused while we were away.
		// only a full snapshot puts those right.
		long resumeFrom = owner.needsFullSnapshot() ? 0 : lastSeq;

		new PacketOut(Protocol.HELLO)
				.string(serverName)
				.string(token)
				.varInt(Protocol.VERSION)
				.string(owner.skriptVersion())
				.int64(resumeFrom)
				.int64(owner.manifestVersion())
				.bool(owner.usePlayerUuids())
				.frame()
				.write(out);

		Frame reply = Frame.read(in);
		if (reply.opcode == Protocol.REJECT) {
			String reason = reply.reader().string();
			lastError = reason;
			owner.logger().severe("proxy rejected this server: " + reason);
			throw new IOException("rejected: " + reason);
		}
		if (reply.opcode != Protocol.WELCOME)
			throw new IOException("expected WELCOME, got opcode 0x" + Integer.toHexString(reply.opcode & 0xFF));

		BlockingQueue<Frame> queue = new LinkedBlockingQueue<>();
		outbound = queue;
		retryDelay = retryMinMs;

		PacketIn welcome = reply.reader();
		long proxySeq = welcome.int64();
		boolean resuming = welcome.bool();

		// if this one is cut short, some values are new and some are not, and resuming
		// from before it would never put that right
		if (!resuming)
			owner.requestFullSnapshot();

		state = SyncState.SYNCING;
		owner.logger().info("connected to the proxy at " + describeTarget() + ", "
				+ (resuming ? "resuming from seq " + resumeFrom : "pulling a full snapshot")
				+ " (proxy is at seq " + proxySeq + ")");

		Thread sending = new Thread(() -> writerLoop(queue, out, connection), "skNetwork-client-writer");
		sending.setDaemon(true);
		writer = sending;
		sending.start();

		try {
			// ends when the socket does, and stop() still wants it read until then
			while (true) {
				Frame frame = Frame.read(in);
				inbound.add(frame);
				// all of it is here, so silence means nothing now: applying it can take longer
				// than any limit, and after that it is the pings that notice a dead link
				if (frame.opcode == Protocol.SYNCED)
					connection.setSoTimeout(0);
			}
		} finally {
			synchronized (gate) {
				outbound = null;
				// Skript already has these, and whether the proxy ever did is anyone's guess
				unconfirmed.forEach(owner::unsynced);
				unconfirmed.clear();
				confirmedWrites = sentWrites;
			}
			queue.add(POISON);
		}
	}

	private void writerLoop(BlockingQueue<Frame> queue, DataOutputStream out, Socket connection) {
		try {
			FrameWriter.run(queue, out, POISON);
			sayGoodbye(connection);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (IOException e) {
			lastError = describe(e);
			// this session's socket, never whichever one happens to be current. the reader
			// then ends the session, which is what deals with the writes that were lost
			try {
				connection.close();
			} catch (IOException ignored) {
			}
		}
	}

	/**
	 * Closing outright while the proxy is still sending resets the connection, and a reset
	 * throws away what the proxy had not read yet. This way it reads all of it, then hangs up.
	 */
	private static void sayGoodbye(Socket connection) {
		try {
			connection.shutdownOutput();
		} catch (IOException ignored) {
			// already gone, and whoever closed it knows why better than this does
		}
	}

	/** A socket closed under us throws with no message, which used to read as "null". */
	private static String describe(IOException e) {
		if (e instanceof SocketTimeoutException && e.getMessage() != null && e.getMessage().startsWith("Read"))
			return "the proxy went quiet during the sync";
		if (e instanceof UnknownHostException)
			return "unknown host " + e.getMessage();
		String message = e.getMessage();
		return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
	}

	private void closeSocket() {
		Socket open = socket;
		socket = null;
		if (open != null) {
			try {
				open.close();
			} catch (IOException ignored) {
			}
		}
	}

}
