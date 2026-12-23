package sknetwork.proxy.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import sknetwork.common.Frame;
import sknetwork.common.MutationMode;
import sknetwork.common.PacketIn;
import sknetwork.common.PacketOut;
import sknetwork.common.Protocol;
import sknetwork.common.VariableName;

/**
 * A whole network misbehaving at once. Nothing here checks one rule: it checks that
 * whatever the order of things was, every server ends up with what the proxy has.
 */
class NetworkStormTest {

	private static final String TOKEN = "a-test-token";
	private static final int SERVERS = 12;

	@TempDir
	File folder;

	private final RecordingLog log = new RecordingLog();
	private final List<Server> servers = new ArrayList<>();
	private NetworkServer proxy;
	private int port;

	@AfterEach
	void tearDown() {
		servers.forEach(Server::stop);
		if (proxy != null)
			proxy.stop();
	}

	@Test
	void everyServerAgreesAfterWritesAndReconnects() throws Exception {
		File logFile = new File(folder, "network.csv");
		proxy = start(logFile);
		storm(3_000, () -> {
		});
		agree();
		readsBackTheSame(logFile);
	}

	@Test
	void everyServerAgreesWhenTheProxyKeepsRestarting() throws Exception {
		File logFile = new File(folder, "network.csv");
		proxy = start(logFile);
		storm(4_000, () -> {
			proxy.stop();
			proxy = start(logFile);
		});
		agree();
		readsBackTheSame(logFile);
	}

	@Test
	void everyServerAgreesWhenTheProxyKeepsCrashing() throws Exception {
		File[] logFile = {new File(folder, "network-0.csv")};
		proxy = start(logFile[0]);
		AtomicInteger crashes = new AtomicInteger();
		storm(4_000, () -> {
			// whatever has reached the file by now is all a crash leaves, half a line included
			byte[] left = Files.readAllBytes(logFile[0].toPath());
			logFile[0] = new File(folder, "network-" + crashes.incrementAndGet() + ".csv");
			int torn = Math.max(0, left.length - new Random(crashes.get()).nextInt(200));
			Files.write(logFile[0].toPath(), java.util.Arrays.copyOf(left, torn));
			proxy.stop();
			proxy = start(logFile[0]);
		});
		agree();
		readsBackTheSame(logFile[0]);
		assertTrue(crashes.get() >= 3, "only crashed " + crashes.get() + " times");
	}

	private interface Trouble {
		void happens() throws Exception;
	}

	private void storm(long millis, Trouble trouble) throws Exception {
		for (int i = 0; i < SERVERS; i++) {
			Server server = new Server("server" + i, i);
			servers.add(server);
			server.start();
		}
		long until = System.currentTimeMillis() + millis;
		while (System.currentTimeMillis() < until) {
			Thread.sleep(700);
			trouble.happens();
		}
		for (Server server : servers)
			server.calm();
	}

	/** Waits for the traffic to run out, then holds every server's copy against the proxy's. */
	private void agree() throws Exception {
		long until = System.currentTimeMillis() + 20_000;
		while (System.currentTimeMillis() < until) {
			long now = proxy.sequence();
			if (servers.stream().allMatch(server -> server.synced && server.lastSeq == now)) {
				Thread.sleep(300);
				if (proxy.sequence() == now)
					break;
			}
			Thread.sleep(20);
		}

		TreeMap<String, String> truth = contents();
		for (Server server : servers) {
			if (server.failure != null)
				fail(server.name + " gave up", server.failure);
			assertEquals(proxy.sequence(), server.lastSeq, () -> server.name + " never caught up. " + history(server));
			assertEquals("", difference(truth, server.copy()),
					() -> server.name + " holds something else. " + history(server));
		}
	}

	private String history(Server server) {
		return "synced " + server.synced + ", at " + List.of(server.thread.getStackTrace()).stream()
				.filter(frame -> frame.getClassName().startsWith("sknetwork")).toList() + ", history " + log.lines().stream()
				.filter(line -> line.contains(server.name + " ") || line.contains("live at seq")
						|| line.startsWith("ERROR"))
				.toList();
	}

	private static String difference(TreeMap<String, String> truth, TreeMap<String, String> copy) {
		StringBuilder found = new StringBuilder();
		TreeMap<String, String> all = new TreeMap<>(truth);
		all.putAll(copy);
		for (String name : all.keySet())
			if (!java.util.Objects.equals(truth.get(name), copy.get(name)))
				found.append(name).append(": proxy ").append(truth.get(name))
						.append(", server ").append(copy.get(name)).append("; ");
		return found.toString();
	}

	private void readsBackTheSame(File logFile) throws IOException {
		TreeMap<String, String> truth = contents();
		proxy.stop();
		proxy = start(logFile);
		assertEquals(truth, contents(), "the log does not hold what the proxy held");
	}

	/** What a server joining now would be given. */
	private TreeMap<String, String> contents() throws IOException {
		TreeMap<String, String> all = new TreeMap<>();
		try (FakeBackend joining = new FakeBackend("onlooker", port, TOKEN)) {
			while (true) {
				Frame frame = joining.take();
				if (frame.opcode == Protocol.SYNCED)
					return all;
				if (frame.opcode != Protocol.SNAPSHOT)
					continue;
				PacketIn packet = frame.reader();
				for (int left = packet.varInt(); left > 0; left--) {
					String name = packet.string();
					packet.nullableString();
					all.put(name, new String(packet.nullableBytes()));
				}
			}
		}
	}

	private NetworkServer start(File logFile) throws IOException {
		for (int attempt = 0; attempt < 100; attempt++) {
			if (port == 0)
				try (ServerSocket free = new ServerSocket(0)) {
					port = free.getLocalPort();
				}
			NetworkServer started = new NetworkServer("127.0.0.1", port, TOKEN, logFile, 20, 2.0, 300, log);
			try {
				started.start();
				return started;
			} catch (BindException taken) {
				started.stop();
				if (servers.isEmpty())
					port = 0;
			}
		}
		throw new IOException("no port to be had");
	}

	/** Behaves the way a backend does: mirrors, resumes, and starts over after half a snapshot. */
	private final class Server {

		private final String name;
		private final Random random;
		private final TreeMap<String, String> copy = new TreeMap<>();
		private final Thread thread;
		private volatile boolean running = true;
		private volatile boolean writing = true;
		private volatile boolean synced;
		private volatile long lastSeq;
		private volatile Throwable failure;
		private volatile Socket socket;

		Server(String name, long seed) {
			this.name = name;
			this.random = new Random(seed);
			this.thread = new Thread(this::live, name);
		}

		void start() {
			thread.setDaemon(true);
			thread.start();
		}

		void calm() {
			writing = false;
		}

		void stop() {
			running = false;
			Socket open = socket;
			try {
				if (open != null)
					open.close();
			} catch (IOException ignored) {
			}
		}

		synchronized TreeMap<String, String> copy() {
			return new TreeMap<>(copy);
		}

		private void live() {
			while (running)
				try {
					session();
				} catch (IOException e) {
					synced = false;
					try {
						Thread.sleep(20 + random.nextInt(150));
					} catch (InterruptedException interrupted) {
						return;
					}
				} catch (RuntimeException | Error e) {
					failure = e;
					return;
				}
		}

		private void session() throws IOException {
			try (Socket opened = new Socket()) {
				socket = opened;
				opened.setTcpNoDelay(true);
				opened.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
				DataInputStream in = new DataInputStream(new BufferedInputStream(opened.getInputStream()));
				DataOutputStream out = new DataOutputStream(opened.getOutputStream());
				new PacketOut(Protocol.HELLO).string(name).string(TOKEN).varInt(Protocol.VERSION)
						.string("test").int64(lastSeq).int64(0).bool(true).frame().write(out);

				int dropsAfter = 50 + random.nextInt(1_500);
				while (running) {
					Frame frame = Frame.read(in);
					handle(frame);
					if (!synced || !writing)
						continue;
					if (dropsAfter-- <= 0)
						throw new IOException("pulled the plug");
					if (frame.opcode == Protocol.SYNCED || frame.opcode == Protocol.DELTA && random.nextInt(14) == 0)
						write(out);
				}
			}
		}

		private void write(DataOutputStream out) throws IOException {
			String list = "list" + random.nextInt(4) + "::" + random.nextInt(4);
			for (int i = 1 + random.nextInt(3); i > 0; i--) {
				int kind = random.nextInt(10);
				boolean delete = kind < 3;
				String variable = kind == 0 ? list + "::*" : list + "::" + random.nextInt(20);
				String value = name + "-" + random.nextInt(1_000_000);
				new PacketOut(Protocol.MUTATE).int64(1)
						.varInt((delete ? MutationMode.DELETE : MutationMode.SET).id())
						.string(variable)
						.nullableString(delete ? null : "string")
						.nullableBytes(delete ? null : value.getBytes())
						.nullableString(null).nullableBytes(null).bool(false)
						.nullableString(delete ? null : value).frame().write(out);
			}
		}

		private synchronized void handle(Frame frame) throws IOException {
			PacketIn packet = frame.reader();
			switch (frame.opcode) {
				case Protocol.WELCOME -> {
					packet.int64();
					if (!packet.bool()) {
						copy.clear();
						lastSeq = 0;
					}
				}
				case Protocol.SNAPSHOT -> {
					for (int left = packet.varInt(); left > 0; left--) {
						String variable = packet.string();
						packet.nullableString();
						copy.put(variable, new String(packet.nullableBytes()));
					}
				}
				case Protocol.SYNCED -> {
					lastSeq = packet.int64();
					synced = true;
				}
				case Protocol.DELTA -> {
					long seq = packet.int64();
					assertTrue(seq > lastSeq, name + " was sent " + seq + " after " + lastSeq);
					packet.varInt();
					String variable = packet.string();
					packet.nullableString();
					byte[] value = packet.nullableBytes();
					if (value != null)
						copy.put(variable, new String(value));
					else if (VariableName.isTree(variable))
						VariableName.removeTree(copy.navigableKeySet(), VariableName.treeBase(variable));
					else
						copy.remove(variable);
					lastSeq = seq;
				}
				default -> {
				}
			}
		}
	}
}
