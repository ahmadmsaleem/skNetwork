package sknetwork.spigot;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Logger;

import sknetwork.common.Frame;
import sknetwork.common.Manifest;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import net.kyori.adventure.title.Title.Times;
import sknetwork.common.NetworkSound;
import sknetwork.common.NetworkTabList;
import sknetwork.common.NetworkTitle;
import sknetwork.common.PacketIn;
import sknetwork.common.PingSettings;
import sknetwork.common.Protocol;
import sknetwork.common.PlayerAction;
import sknetwork.common.PlayerChange;
import sknetwork.common.PlayerProperties;
import sknetwork.common.Throttle;
import sknetwork.spigot.elements.events.NetworkPlayerJoinEvent;
import sknetwork.spigot.elements.events.NetworkPlayerQuitEvent;
import sknetwork.spigot.elements.events.NetworkServerSwitchEvent;
import sknetwork.spigot.elements.events.NetworkVariableChangeEvent;
import sknetwork.spigot.elements.types.NetworkPlayer;
import sknetwork.spigot.elements.types.AtomicResult;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;

/** Bukkit and Skript for the {@link SyncLoop}, and everything the proxy sends that is not a variable. */
final class DeltaApplier extends BukkitRunnable implements SyncLoop.Host {

	private static final String EMPTY_JSON = "{\"text\":\"\"}";

	private final SkNetworkSpigot plugin;
	private final SyncLoop loop;

	private long applied;
	private long dropped;
	private final Throttle unreadableWarnings = new Throttle(10_000);

	DeltaApplier(SkNetworkSpigot plugin, Queue<Frame> inbound) {
		this.plugin = plugin;
		this.loop = new SyncLoop(this, inbound);
	}

	SyncLoop loop() {
		return loop;
	}

	long applied() {
		return applied;
	}

	long dropped() {
		return dropped;
	}

	@Override
	public void run() {
		loop.tick();
		plugin.requests().sweep(plugin.isSynced());
	}

	@Override
	public Logger logger() {
		return plugin.getLogger();
	}

	@Override
	public ProxyClient client() {
		return plugin.client();
	}

	@Override
	public boolean nobodyOnline() {
		return plugin.getServer().getOnlinePlayers().isEmpty();
	}

	@Override
	public void synced() {
		plugin.onSynced();
	}

	@Override
	public void handle(Frame frame) throws IOException {
		PacketIn packet = frame.reader();

		switch (frame.opcode) {
			case Protocol.RESULT -> {
				long requestId = packet.int64();
				boolean ok = packet.bool();
				packet.int64(); // seq, which only means anything on the proxy
				String type = packet.nullableString();
				byte[] value = packet.nullableBytes();
				String error = packet.nullableString();

				AtomicResult result = ok
						? AtomicResult.accepted(SkriptBridge.read(type, value))
						: AtomicResult.refused(error);

				// fire and forget has nobody to tell, so a refusal stays in the log.
				// one that was waited on reaches the script.
				if (!plugin.requests().complete(requestId, result) && !ok)
					plugin.getLogger().warning("the proxy refused an atomic change: " + error);
			}
			case Protocol.NETWORK_STATE -> plugin.network().replace(packet);
			case Protocol.PLAYER_DELIVERY -> deliver(packet);
			case Protocol.PLAYER_PROPERTIES -> {
				int count = packet.varInt();
				if (count < 0 || count > 100_000)
					throw new IOException("player detail count " + count + " is out of range");

				List<PlayerProperties> rows = new ArrayList<>(count);
				for (int i = 0; i < count; i++)
					rows.add(PlayerProperties.read(packet));
				plugin.network().properties(rows);
			}
			case Protocol.PING_STATE -> plugin.ping(PingSettings.read(packet));
			case Protocol.PLAYER_EVENT -> playerEvents(packet);
			case Protocol.CONSOLE_COMMAND -> {
				String command = packet.string();
				plugin.getLogger().info("running '" + command + "' for the network");
				org.bukkit.Bukkit.dispatchCommand(org.bukkit.Bukkit.getConsoleSender(), command);
			}
			case Protocol.MANIFEST -> {
				ScriptSync sync = plugin.scripts();
				if (sync != null)
					sync.onManifest(Manifest.read(packet));
			}
			case Protocol.FILE -> {
				long version = packet.int64();
				String path = packet.string();
				byte[] content = packet.nullableBytes();
				ScriptSync sync = plugin.scripts();
				if (sync != null)
					sync.onFile(version, path, content);
			}
			default -> {
				plugin.getLogger().warning("ignoring unexpected opcode 0x"
						+ Integer.toHexString(frame.opcode & 0xFF) + " from the proxy");
			}
		}
	}
	private void playerEvents(PacketIn packet) throws IOException {
		int count = packet.varInt();
		if (count < 0 || count > 100_000)
			throw new IOException("player change count " + count + " is out of range");

		List<PlayerChange> changes = new ArrayList<>(count);
		for (int i = 0; i < count; i++)
			changes.add(PlayerChange.read(packet));

		if (!plugin.isSynced())
			return;

		for (PlayerChange change : changes) {
			NetworkPlayer player = NetworkPlayer.named(change.player());
			if (player == null)
				continue;

			org.bukkit.Bukkit.getPluginManager().callEvent(switch (change.kind()) {
				case JOIN -> new NetworkPlayerJoinEvent(player, change.to());
				case QUIT -> new NetworkPlayerQuitEvent(player, change.from());
				case SWITCH -> new NetworkServerSwitchEvent(player, change.from(), change.to());
			});
		}
	}

	private void deliver(PacketIn packet) throws IOException {
		PlayerAction action = PlayerAction.byId((byte) packet.varInt());
		boolean everyone = packet.bool();
		int count = packet.varInt();
		Set<String> named = new HashSet<>();
		for (int i = 0; i < count; i++)
			named.add(packet.string().toLowerCase(Locale.ROOT));
		byte[] body = packet.nullableBytes();
		if (body == null || (!everyone && named.isEmpty()))
			return;

		// read once and shown to everyone, since the text cannot differ between them
		Consumer<Player> show = null;
		if (everyone && action == PlayerAction.MESSAGE) {
			Component message = NetworkText.fromJson(new PacketIn(body).string());
			plugin.getServer().getConsoleSender().sendMessage(message);
			show = player -> player.sendMessage(message);
		}

		for (Player player : plugin.getServer().getOnlinePlayers()) {
			if (!everyone && !named.contains(player.getName().toLowerCase(Locale.ROOT)))
				continue;
			if (show == null)
				show = reader(action, new PacketIn(body));
			show.accept(player);
		}
	}

	private static Consumer<Player> reader(PlayerAction action, PacketIn body) throws IOException {
		return switch (action) {
			case MESSAGE -> {
				Component message = NetworkText.fromJson(body.string());
				yield player -> player.sendMessage(message);
			}
			case ACTION_BAR -> {
				Component text = NetworkText.fromJson(body.string());
				yield player -> player.sendActionBar(text);
			}
			case TITLE -> {
				NetworkTitle read = NetworkTitle.read(body);
				Title title = Title.title(
						NetworkText.fromJson(read.title() == null ? EMPTY_JSON : read.title()),
						NetworkText.fromJson(read.subtitle() == null ? EMPTY_JSON : read.subtitle()),
						Times.times(ticks(read.fadeIn()), ticks(read.stay()), ticks(read.fadeOut())));
				yield player -> player.showTitle(title);
			}
			case SOUND -> {
				NetworkSound sound = NetworkSound.read(body);
				yield player -> player.playSound(player.getLocation(), sound.key(), sound.volume(),
						sound.pitch());
			}
			case TAB_LIST -> {
				NetworkTabList tab = NetworkTabList.read(body);
				Component header = tab.header() == null ? null : NetworkText.fromJson(tab.header());
				Component footer = tab.footer() == null ? null : NetworkText.fromJson(tab.footer());
				yield player -> {
					if (header != null)
						player.sendPlayerListHeader(header);
					if (footer != null)
						player.sendPlayerListFooter(footer);
				};
			}
			default -> player -> {
			};
		};
	}

	private static Duration ticks(int ticks) {
		return Duration.ofMillis(Math.max(ticks, 0) * 50L);
	}

	/**
	 * With no storage registered, Skript hands the variable to the next database that
	 * accepts the name: the catch-all CSV one. That writes network variables to local
	 * disk and then dies on a null source. Dropping is the only safe move.
	 */
	private boolean hasNoStorage() {
		if (SkNetworkStorage.instance() != null)
			return false;
		dropped++;
		return true;
	}

	@Override
	public boolean set(String localName, String type, byte[] value) {
		if (value == null) {
			delete(localName);
			return false;
		}
		if (hasNoStorage())
			return false;
		if (!SkriptBridge.applySet(localName, type, value, SkNetworkStorage.instance())) {
			dropped++;
			warnUnreadable(localName, type);
			return false;
		}
		applied++;
		return true;
	}

	@Override
	public boolean delete(String localName) {
		if (hasNoStorage())
			return false;
		SkriptBridge.applyDelete(localName);
		applied++;
		return true;
	}

	/**
	 * The name Skript sees, prefix included and cased the way Skript cases it. The proxy
	 * keeps names byte for byte, and one with a capital in it can arrive from a jar older
	 * than the fix in EffAtomic. Skript lowercases the name in every read, so it goes into
	 * the map lowercased too or no script can see it.
	 */
	@Override
	public String localName(String wireName) {
		return SkriptBridge.normalize(plugin.prefix() + wireName);
	}

	/**
	 * Nothing fires when no script is listening, and a script that is only pays for the
	 * values it asks for: reading one can cost more than putting it in the map did.
	 */
	@Override
	public void changed(String wireName, String type, byte[] value, String wasType, byte[] wasValue) {
		if (NetworkVariableChangeEvent.getHandlerList().getRegisteredListeners().length == 0)
			return;
		org.bukkit.Bukkit.getPluginManager().callEvent(NetworkVariableChangeEvent.readOnDemand(
				SkriptBridge.normalize(wireName), () -> SkriptBridge.read(type, value),
				() -> SkriptBridge.read(wasType, wasValue)));
	}

	private void warnUnreadable(String localName, String type) {
		if (!unreadableWarnings.allow())
			return;
		plugin.getLogger().warning("cannot read {" + localName + "} of type '" + type
				+ "' on this server, so it is missing from the mirror. " + dropped
				+ " change(s) dropped so far. Every server needs the same Skript and plugin versions.");
	}
}
