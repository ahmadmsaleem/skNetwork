package sknetwork.spigot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import sknetwork.common.Frame;
import sknetwork.common.Log;
import sknetwork.common.MutationMode;
import sknetwork.common.PacketIn;
import sknetwork.common.PacketOut;
import sknetwork.common.Protocol;
import sknetwork.common.VariableName;
import sknetwork.proxy.core.NetworkServer;

/** The real connection, tick loop and mirror, against a real proxy or one that misbehaves on purpose. */
class ProxyClientTest {

	private static final String TOKEN = "a-test-token";

	@TempDir
	File folder;

	private final List<AutoCloseable> open = new CopyOnWriteArrayList<>();

	@AfterEach
	void tearDown() throws Exception {
		for (AutoCloseable each : open)
			each.close();
	}

	@Test
	void distrustsOnlyTheWritesTheProxyNeverConfirmed() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session session = proxy.next();
		session.sync(true);
		backend.awaitReady();

		backend.write("a", "1");
		backend.write("list::*", null);
		backend.ping();
		session.answerPing();
		backend.awaitConfirmed();
		backend.write("b", "2");
		backend.write("other::*", null);
		backend.write("b", "3");
		session.close();
		backend.await(() -> backend.client.state() == SyncState.DISCONNECTED, "never noticed");

		assertEquals(List.of("b", "other::*", "b"), List.copyOf(backend.distrusted));
		assertEquals(0, proxy.next().lastSeq, "asked to resume with writes nobody confirmed");
	}

	/** The answer only speaks for what was sent before the question. */
	@Test
	void doesNotTakeAPingToConfirmWritesMadeAfterIt() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session session = proxy.next();
		session.sync(true);
		backend.awaitReady();

		backend.write("before", "1");
		backend.ping();
		backend.write("after", "2");
		session.answerPing();
		backend.awaitConfirmed();
		session.close();
		backend.await(() -> backend.client.state() == SyncState.DISCONNECTED, "never noticed");

		assertEquals(List.of("after"), List.copyOf(backend.distrusted));
	}

	@Test
	void resumesWhenEveryWriteWasConfirmed() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session session = proxy.next();
		session.sync(true);
		backend.awaitReady();
		backend.write("a", "1");
		backend.ping();
		session.answerPing();
		backend.awaitConfirmed();
		session.close();

		assertEquals(7, proxy.next().lastSeq);
	}

	/** Some values are new by then and some are not, and no resume would ever put that right. */
	@Test
	void startsOverAfterASnapshotThatWasCutShort() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session first = proxy.next();
		first.sync(true);
		backend.awaitReady();
		first.close();

		Session second = proxy.next();
		assertEquals(7, second.lastSeq);
		second.welcome(false);
		second.snapshot("a", "half");
		second.close();

		assertEquals(0, proxy.next().lastSeq);
	}

	@Test
	void givesUpOnALinkThatGoesQuietDuringASync() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		new Backend("lobby", proxy.port(), 300);
		proxy.next().welcome(false);

		assertTrue(proxy.next().lastSeq == 0, "still waiting on a link that died");
	}

	/** Everything has arrived by then, and applying a large snapshot can take longer than any limit. */
	@Test
	void doesNotCallItQuietOnceTheWholeSnapshotIsIn() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port(), 300);
		backend.applying = false;
		proxy.next().sync(true);
		Thread.sleep(1_200);
		assertEquals(0, proxy.waiting(), "hung up on a snapshot it was still applying");

		backend.applying = true;
		backend.awaitReady();
		Thread.sleep(600);
		assertEquals(SyncState.READY, backend.client.state());
	}

	@Test
	void sendsEverythingItWasGivenBeforeStopping() throws Exception {
		NetworkServer proxy = proxy(0, new File(folder, "network.csv"));
		for (int round = 0; round < 5; round++) {
			Backend backend = new Backend("lobby" + round, proxyPort);
			backend.awaitReady();
			int before = proxy.variableCount();
			for (int i = 0; i < 20_000; i++)
				backend.write("round" + round + "::" + i, "value " + i);
			backend.close();

			assertEquals(before + 20_000, settledCount(proxy), "writes lost in round " + round);
		}
	}

	/** Disabled halfway through connecting, it used to join the network and never leave. */
	@Test
	void neverStaysConnectedAfterStopping() throws Exception {
		NetworkServer proxy = proxy(0, null);
		Random random = new Random(1);
		for (int i = 0; i < 150; i++) {
			Backend backend = new Backend("server" + i, proxyPort);
			Thread.sleep(0, random.nextInt(999_999));
			if (random.nextInt(3) == 0)
				Thread.sleep(random.nextInt(8));
			backend.client.stop();
		}
		await(() -> proxy.connectionCount() == 0, "a stopped server is still on the network");
		Thread.sleep(300);
		assertEquals(0, proxy.connectionCount());
	}

	/**
	 * Six servers behind a link that cuts them off anywhere, in the middle of a frame or a
	 * snapshot, on a proxy that also restarts. Nearly every write is to a name nobody has
	 * used before, because a lost one of those is a variable that only one server has.
	 */
	@Test
	void everyServerAgreesHoweverTheConnectionsBreak() throws Exception {
		File log = new File(folder, "network.csv");
		NetworkServer[] proxy = {proxy(0, log)};
		int port = proxyPort;
		Relay relay = new Relay(port);
		List<Backend> backends = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			Backend backend = new Backend("server" + i, relay.port());
			backend.scripts = new Random(i);
			backends.add(backend);
		}

		for (int round = 0; round < 3; round++) {
			Thread.sleep(1_300);
			proxy[0].stop();
			proxy[0] = proxy(port, log);
		}
		for (Backend backend : backends)
			backend.scripts = null;
		relay.behave();

		long until = System.currentTimeMillis() + 25_000;
		while (System.currentTimeMillis() < until && !backends.stream().allMatch(backend ->
				backend.client.state() == SyncState.READY && backend.quiet(proxy[0].sequence())))
			Thread.sleep(50);

		Backend onlooker = new Backend("onlooker", port);
		onlooker.awaitReady();
		Map<String, String> truth = onlooker.held();
		assertTrue(truth.size() > 100 && relay.cuts.get() > 50,
				"hardly anything happened: " + truth.size() + " variables, " + relay.cuts + " connections");
		for (Backend backend : backends)
			assertEquals("", difference(truth, backend.held()), backend.name + " holds something else");
	}

	/** A resume brings only what changed since, so nothing in it could put that write right. */
	@Test
	void startsOverWhenAWriteWasRefusedDuringAResume() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session first = proxy.next();
		first.sync(true);
		backend.awaitReady();
		first.close();

		Session second = proxy.next();
		assertEquals(7, second.lastSeq);
		second.welcome(true);
		backend.await(() -> backend.client.state() == SyncState.SYNCING, "never started to sync");
		backend.write("coins", "refused");
		second.synced(false);

		Session third = proxy.next();
		assertEquals(0, third.lastSeq, "kept a value nobody else has");
		third.welcome(false);
		third.snapshot("coins", "right");
		third.synced(true);
		backend.awaitReady();
		assertEquals(Map.of("coins", "right"), backend.held());
		assertEquals(2, backend.syncs, "told scripts it was in step when it was not");
	}

	/** Scripts do not stop for a sync, not even for the very end of one. */
	@Test
	void putsBackAWriteRefusedWhileASnapshotIsApplied() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session session = proxy.next();
		int[] sets = {0};
		backend.whileApplying = () -> {
			// first after its entry went in, and once more while that is being put back
			if (++sets[0] == 2 || sets[0] == 4)
				backend.write("a", "refused " + sets[0]);
		};
		session.welcome(false);
		session.snapshot("a", "right");
		session.snapshot("b", "right");
		session.synced(true);
		backend.awaitReady();

		assertEquals(Map.of("a", "right", "b", "right"), backend.held());
		assertTrue(sets[0] >= 3, "nothing was put back");
		assertEquals(List.of(), List.copyOf(backend.announced), "a snapshot is not a change");
	}

	/** The last look at what was refused is over by then, and it is still being refused. */
	@Test
	void putsBackAWriteRefusedJustBeforeItIsReady() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		backend.applying = false;
		Session session = proxy.next();
		session.welcome(false);
		session.snapshot("a", "right");
		session.synced(true);
		backend.await(() -> backend.client.inboundQueue().size() == 2, "never arrived");
		backend.beforeReady = () -> {
			backend.write("a", "refused");
			backend.write("only here", "refused");
		};
		backend.applying = true;
		backend.awaitReady();

		assertEquals(2, backend.distrusted.size(), "nothing was refused");
		assertEquals(Map.of("a", "right"), backend.held());
	}

	/** What the first one said about a variable is worth nothing once there is a second. */
	@Test
	void forgetsAllOfASnapshotThatWasCutShort() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session first = proxy.next();
		first.welcome(false);
		first.snapshot("deleted since", "old");
		backend.await(() -> !backend.held().isEmpty(), "never applied it");
		first.close();

		Session second = proxy.next();
		second.welcome(false);
		second.snapshot("a", "right");
		second.synced(true);
		backend.awaitReady();
		assertEquals(Map.of("a", "right"), backend.held());
	}

	@Test
	void announcesAChangeOnlyOnceItIsInStep() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session first = proxy.next();
		first.sync(true);
		backend.awaitReady();
		first.close();

		Session second = proxy.next();
		second.welcome(true);
		second.delta(8, "missed", "while away");
		second.synced(false);
		second.delta(9, "coins", "5");
		second.delta(10, "coins", null);
		backend.await(() -> backend.client.lastSeq() == 10, "never applied them");

		assertEquals(Map.of("missed", "while away"), backend.held());
		assertEquals(List.of("coins=5", "coins=null"), List.copyOf(backend.announced));
		assertEquals(1, backend.loop.mirroredCount());
	}

	/** Each value takes a while here, and a tick that waited for all of them would be a freeze. */
	@Test
	void doesNotSpendAWholeTickOnWhatIsWaiting() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session session = proxy.next();
		session.sync(true);
		backend.awaitReady();
		backend.applying = false;
		for (int i = 1; i <= 200; i++)
			session.delta(7 + i, "name" + i, "value");
		backend.await(() -> backend.client.inboundQueue().size() == 200, "never arrived");

		backend.slowBy = 2;
		synchronized (backend) {
			long started = System.nanoTime();
			backend.loop.tick();
			long took = System.nanoTime() - started;
			assertTrue(backend.held.size() > 0 && backend.held.size() < 100,
					"one tick applied " + backend.held.size() + " and took " + took / 1_000_000 + " ms");
		}
		backend.applying = true;
		backend.await(() -> backend.client.lastSeq() == 207, "the rest never went in");
	}

	/** Nothing it was given before that may be lost, so the last of it goes out first. */
	@Test
	void sendsWhatIsWaitingBeforeStartingOver() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session first = proxy.next();
		first.sync(true);
		backend.awaitReady();
		for (int i = 0; i < 2_000; i++)
			backend.write("name" + i, "value");
		backend.client.startOver("*");

		int arrived = 0;
		try {
			while (true)
				if (Frame.read(first.in).opcode == Protocol.MUTATE)
					arrived++;
		} catch (SocketTimeoutException waiting) {
			throw new AssertionError("never hung up");
		} catch (IOException over) {
			assertEquals(2_000, arrived);
		}
		assertEquals(SyncState.READY, backend.client.state(), "it is the proxy that hangs up");
		first.close();

		Session second = proxy.next();
		assertEquals("EOFException", backend.client.lastError());
		assertEquals(0, second.lastSeq, "resuming would not bring back what is missing here");
		second.welcome(false);
		second.snapshot("a", "right");
		second.synced(true);
		backend.awaitReady();
		assertEquals(Map.of("a", "right"), backend.held());
		assertTrue(!backend.loop.needsFullSnapshot(), "and it would do it all again next time");
	}

	/** Every write was confirmed, so nothing else would make it ask for more than the changes since. */
	@Test
	void asksForEverythingWhenItStartsOver() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session first = proxy.next();
		first.sync(true);
		backend.awaitReady();
		backend.client.startOver("*");
		assertThrows(EOFException.class, () -> Frame.read(first.in));
		first.close();

		assertEquals(0, proxy.next().lastSeq);
	}

	/** A sync is already on its way then, so it only has to put this right as well. */
	@Test
	void putsItRightInTheSyncThatIsAlreadyRunning() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session session = proxy.next();
		session.welcome(false);
		session.snapshot("net::a", "right");
		backend.await(() -> !backend.held().isEmpty(), "never applied it");
		synchronized (backend) {
			backend.held.clear();
			backend.client.startOver("net::*");
		}
		session.synced(true);
		backend.awaitReady();

		assertEquals(Map.of("net::a", "right"), backend.held());
		assertEquals(0, proxy.waiting(), "there was no need to connect again");
	}

	@Test
	void givesUpOnAProxyThatStopsAnswering() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		proxy.next().sync(true);
		backend.awaitReady();
		for (int i = 0; i < 6; i++)
			backend.ping();
		Thread.sleep(200);
		assertEquals(SyncState.READY, backend.client.state(), "gave up too early");

		backend.ping();
		assertEquals(0, proxy.next().lastSeq, "resumed with writes that may never have arrived");
	}

	/** Its answers wait their turn behind everything else it sends, and that can be a lot. */
	@Test
	void doesNotGiveUpOnAProxyThatIsOnlyBusy() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session session = proxy.next();
		session.sync(true);
		backend.awaitReady();
		for (int i = 1; i <= 30; i++) {
			backend.ping();
			session.delta(7 + i, "name", "value" + i);
			long seq = 7 + i;
			backend.await(() -> backend.client.lastSeq() == seq, "hung up on a proxy that was talking");
		}
		assertEquals(0, proxy.waiting());
	}

	/** Much more than the network can hold at once, on a proxy that has yet to read any of it. */
	@Test
	void waitsForASlowProxyToTakeTheLastWrites() throws Exception {
		ScriptedProxy proxy = new ScriptedProxy();
		Backend backend = new Backend("lobby", proxy.port());
		Session session = proxy.next();
		session.sync(true);
		backend.awaitReady();
		String large = "x".repeat(10_000);
		for (int i = 0; i < 3_000; i++)
			backend.write("name" + i, large);

		AtomicInteger arrived = new AtomicInteger();
		Thread reading = new Thread(() -> {
			try {
				Thread.sleep(500);
				while (true)
					if (Frame.read(session.in).opcode == Protocol.MUTATE)
						arrived.incrementAndGet();
			} catch (IOException | InterruptedException over) {
				// it hung up, so whatever it was going to send is in
			}
		});
		reading.start();
		backend.close();
		reading.join(10_000);

		assertEquals(3_000, arrived.get());
	}

	private static String difference(Map<String, String> truth, Map<String, String> held) {
		StringBuilder found = new StringBuilder();
		Map<String, String> all = new TreeMap<>(truth);
		all.putAll(held);
		for (String name : all.keySet())
			if (!java.util.Objects.equals(truth.get(name), held.get(name)))
				found.append(name).append(": network ").append(truth.get(name)).append(", here ")
						.append(held.get(name)).append("; ");
		return found.toString();
	}

	private int proxyPort;

	private NetworkServer proxy(int port, File log) throws IOException {
		Log quiet = new Log() {
			@Override
			public void info(String message) {
			}

			@Override
			public void warn(String message) {
			}

			@Override
			public void error(String message, Throwable error) {
			}
		};
		for (int attempt = 0; ; attempt++) {
			int chosen = port;
			if (chosen == 0)
				try (ServerSocket free = new ServerSocket(0)) {
					chosen = free.getLocalPort();
				}
			NetworkServer started = new NetworkServer("127.0.0.1", chosen, TOKEN, log, 20, 2.0, 200, quiet);
			try {
				started.start();
				proxyPort = chosen;
				open.add(started::stop);
				return started;
			} catch (IOException taken) {
				started.stop();
				if (attempt == 100)
					throw taken;
			}
		}
	}

	private static int settledCount(NetworkServer proxy) throws InterruptedException {
		int before = -1;
		while (before != proxy.variableCount()) {
			before = proxy.variableCount();
			Thread.sleep(150);
		}
		return before;
	}

	private static void await(BooleanSupplier condition, String message) throws InterruptedException {
		for (int i = 0; i < 1_000; i++) {
			if (condition.getAsBoolean())
				return;
			Thread.sleep(10);
		}
		throw new AssertionError(message);
	}

	/** A server without the server: a plain map where Skript's would be. */
	private final class Backend implements ProxyClient.Host, SyncLoop.Host, AutoCloseable {

		private final String name;
		private final ProxyClient client;
		private final TreeMap<String, String> held = new TreeMap<>();
		private final Queue<String> distrusted = new ConcurrentLinkedQueue<>();
		private final Thread ticking;
		private volatile Random scripts;
		private volatile boolean applying = true;
		private volatile boolean closed;
		private volatile int syncs;
		private volatile int slowBy;
		private volatile Runnable whileApplying;
		private volatile Runnable beforeReady;
		private int askedAtTheEnd;
		private final Queue<String> announced = new ConcurrentLinkedQueue<>();
		private int made;

		private final SyncLoop loop;

		Backend(String name, int port) {
			this(name, port, 60_000);
		}

		Backend(String name, int port, int syncSilenceMs) {
			this.name = name;
			client = new ProxyClient(this, "127.0.0.1", port, TOKEN, name);
			client.timing(20, syncSilenceMs);
			loop = new SyncLoop(this, client.inboundQueue());
			client.start();
			ticking = new Thread(this::live, name + "-ticks");
			ticking.setDaemon(true);
			ticking.start();
			open.add(this);
		}

		private void live() {
			for (int tick = 1; !closed; tick++) {
				synchronized (this) {
					if (applying)
						loop.tick();
					if (scripts != null)
						script(scripts);
					if (scripts != null && tick % 20 == 0)
						ping();
				}
				try {
					Thread.sleep(1);
				} catch (InterruptedException e) {
					return;
				}
			}
		}

		@Override
		public ProxyClient client() {
			// asked for once when the last frame is read, and then to say that it is ready
			if (beforeReady != null && client.inboundQueue().isEmpty() && ++askedAtTheEnd == 2)
				beforeReady.run();
			return client;
		}

		@Override
		public boolean nobodyOnline() {
			return false;
		}

		@Override
		public String localName(String wireName) {
			return wireName;
		}

		@Override
		public boolean set(String localName, String type, byte[] value) {
			Runnable meanwhile = whileApplying;
			if (meanwhile != null)
				meanwhile.run();
			if (slowBy > 0)
				try {
					Thread.sleep(slowBy);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			held.put(localName, new String(value));
			return true;
		}

		@Override
		public boolean delete(String localName) {
			put(localName, null);
			return true;
		}

		@Override
		public void changed(String wireName, String type, byte[] value, String wasType, byte[] wasValue) {
			announced.add(wireName + "=" + (value == null ? null : new String(value)));
		}

		@Override
		public void handle(Frame frame) {
		}

		@Override
		public void synced() {
			syncs++;
		}

		private void put(String variable, String value) {
			if (value != null)
				held.put(variable, value);
			else if (VariableName.isTree(variable))
				VariableName.removeTree(held.navigableKeySet(), VariableName.treeBase(variable));
			else
				held.remove(variable);
		}

		private void script(Random random) {
			String list = "list" + random.nextInt(5) + "::" + name;
			int kind = random.nextInt(600);
			if (kind == 0)
				write("list" + random.nextInt(5) + "::*", null);
			else if (kind < 6)
				write(list + "::*", null);
			else if (kind < 60)
				write("shared::" + random.nextInt(10), random.nextBoolean() ? null : name + made++);
			else
				write(list + "::" + made++, "value" + made);
		}

		synchronized void write(String variable, String value) {
			put(variable, value);
			client.write(value == null ? MutationMode.DELETE : MutationMode.SET, variable,
					value == null ? null : "string", value == null ? null : value.getBytes(), value);
		}

		synchronized void ping() {
			if (client.state() != SyncState.READY)
				return;
			client.ping();
		}

		synchronized Map<String, String> held() {
			return new TreeMap<>(held);
		}

		/** Whether everything it sent has been answered and everything the proxy sent has been applied. */
		synchronized boolean quiet(long seq) {
			ping();
			return client.lastSeq() == seq && !loop.needsFullSnapshot()
					&& client.inboundQueue().isEmpty();
		}

		void awaitReady() throws InterruptedException {
			await(() -> client.state() == SyncState.READY, name + " never got ready");
		}

		void awaitConfirmed() throws InterruptedException {
			await(() -> client.latencyMs() >= 0, "the ping was never answered");
		}

		void await(BooleanSupplier condition, String message) throws InterruptedException {
			ProxyClientTest.await(condition, message);
		}

		@Override
		public void close() throws InterruptedException {
			closed = true;
			ticking.join(5_000);
			client.stop();
		}

		@Override
		public Logger logger() {
			Logger silent = Logger.getAnonymousLogger();
			silent.setLevel(Level.OFF);
			return silent;
		}

		@Override
		public String skriptVersion() {
			return "test";
		}

		@Override
		public long manifestVersion() {
			return 0;
		}

		@Override
		public boolean usePlayerUuids() {
			return true;
		}

		@Override
		public boolean needsFullSnapshot() {
			return loop.needsFullSnapshot();
		}

		@Override
		public void requestFullSnapshot() {
			loop.requestFullSnapshot();
		}

		@Override
		public void unsynced(String wireName) {
			distrusted.add(wireName);
			loop.markUnsynced(wireName);
		}

		@Override
		public void refused(String wireName) {
			distrusted.add(wireName);
			loop.markUnsynced(wireName);
		}

		@Override
		public void sessionEnded() {
			loop.sessionEnded();
		}

		@Override
		public void disconnected() {
		}
	}

	/** Passes bytes along and hangs up after a random number of them. */
	private final class Relay implements AutoCloseable {

		private final ServerSocket listening = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
		private final Random random = new Random(9);
		private final int target;
		private final Collection<Socket> sockets = new ConcurrentLinkedQueue<>();
		private volatile boolean behaving;
		private final AtomicInteger cuts = new AtomicInteger();

		Relay(int target) throws IOException {
			this.target = target;
			open.add(this);
			daemon(() -> {
				while (true) {
					Socket in = listening.accept();
					Socket out;
					try {
						out = new Socket("127.0.0.1", target);
					} catch (IOException e) {
						in.close();
						continue;
					}
					sockets.add(in);
					sockets.add(out);
					cuts.incrementAndGet();
					int cutAfter = random.nextInt(120_000);
					daemon(() -> pump(in, out, cutAfter));
					daemon(() -> pump(out, in, cutAfter));
				}
			});
		}

		private void pump(Socket from, Socket to, int cutAfter) throws IOException {
			try (from; to) {
				InputStream in = from.getInputStream();
				OutputStream out = to.getOutputStream();
				byte[] block = new byte[512];
				int passed = 0;
				for (int read; (read = in.read(block)) > 0; passed += read) {
					if (!behaving && passed + read > cutAfter) {
						out.write(block, 0, Math.max(0, cutAfter - passed));
						return;
					}
					out.write(block, 0, read);
				}
			}
		}

		/** Whatever is open now was still meant to be cut, so it goes too. */
		void behave() throws IOException {
			behaving = true;
			for (Socket socket : sockets)
				socket.close();
		}

		int port() {
			return listening.getLocalPort();
		}

		@Override
		public void close() throws IOException {
			listening.close();
			behave();
		}
	}

	/** A proxy that does only what the test tells it to. */
	private final class ScriptedProxy implements AutoCloseable {

		private final ServerSocket listening = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());

		ScriptedProxy() throws IOException {
			listening.setSoTimeout(10_000);
			open.add(this);
		}

		int port() {
			return listening.getLocalPort();
		}

		Session next() throws IOException {
			return new Session(listening.accept());
		}

		int waiting() throws IOException {
			listening.setSoTimeout(1);
			try {
				listening.accept().close();
				return 1;
			} catch (SocketTimeoutException none) {
				return 0;
			} finally {
				listening.setSoTimeout(10_000);
			}
		}

		@Override
		public void close() throws IOException {
			listening.close();
		}
	}

	private final class Session {

		private final Socket socket;
		private final DataInputStream in;
		private final DataOutputStream out;
		private final long lastSeq;

		Session(Socket socket) throws IOException {
			this.socket = socket;
			open.add(socket);
			socket.setSoTimeout(10_000);
			in = new DataInputStream(socket.getInputStream());
			out = new DataOutputStream(socket.getOutputStream());
			PacketIn hello = Frame.read(in).reader();
			hello.string();
			hello.string();
			hello.varInt();
			hello.string();
			lastSeq = hello.int64();
		}

		void welcome(boolean resuming) throws IOException {
			new PacketOut(Protocol.WELCOME).int64(7).bool(resuming).frame().write(out);
		}

		void snapshot(String name, String value) throws IOException {
			new PacketOut(Protocol.SNAPSHOT).varInt(1).string(name).nullableString("string")
					.nullableBytes(value.getBytes()).frame().write(out);
		}

		void synced(boolean full) throws IOException {
			new PacketOut(Protocol.SYNCED).int64(7).bool(full).frame().write(out);
		}

		void sync(boolean full) throws IOException {
			welcome(!full);
			synced(full);
		}

		void delta(long seq, String name, String value) throws IOException {
			new PacketOut(Protocol.DELTA).int64(seq)
					.varInt((value == null ? MutationMode.DELETE : MutationMode.SET).id())
					.string(name).nullableString(value == null ? null : "string")
					.nullableBytes(value == null ? null : value.getBytes())
					.nullableString(null).nullableBytes(null).frame().write(out);
		}

		void answerPing() throws IOException {
			while (true) {
				Frame frame = Frame.read(in);
				if (frame.opcode != Protocol.PING)
					continue;
				new PacketOut(Protocol.PONG).int64(frame.reader().int64()).frame().write(out);
				return;
			}
		}

		void close() throws IOException {
			socket.close();
		}
	}

	private interface Work {
		void run() throws IOException;
	}

	private static void daemon(Work work) {
		Thread thread = new Thread(() -> {
			try {
				work.run();
			} catch (IOException ignored) {
			}
		});
		thread.setDaemon(true);
		thread.start();
	}
}
