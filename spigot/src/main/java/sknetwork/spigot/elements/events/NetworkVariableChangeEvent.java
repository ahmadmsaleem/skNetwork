package sknetwork.spigot.elements.events;

import java.util.function.Supplier;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class NetworkVariableChangeEvent extends Event {

	private static final HandlerList HANDLERS = new HandlerList();

	private final String name;
	private Supplier<Object> readNew;
	private Supplier<Object> readOld;
	private Object newValue;
	private Object oldValue;

	public NetworkVariableChangeEvent(String name, @Nullable Object newValue, @Nullable Object oldValue) {
		super(!org.bukkit.Bukkit.isPrimaryThread());
		this.name = name;
		this.newValue = newValue;
		this.oldValue = oldValue;
	}

	/** Each value is read the first time something asks for it, and most listeners never ask. */
	public static NetworkVariableChangeEvent readOnDemand(String name, Supplier<Object> newValue,
			Supplier<Object> oldValue) {
		NetworkVariableChangeEvent event = new NetworkVariableChangeEvent(name, null, null);
		event.readNew = newValue;
		event.readOld = oldValue;
		return event;
	}

	public String variable() {
		return name;
	}

	public @Nullable Object newValue() {
		if (readNew != null) {
			newValue = readNew.get();
			readNew = null;
		}
		return newValue;
	}

	public @Nullable Object oldValue() {
		if (readOld != null) {
			oldValue = readOld.get();
			readOld = null;
		}
		return oldValue;
	}

	@Override
	public @NotNull HandlerList getHandlers() {
		return HANDLERS;
	}

	public static HandlerList getHandlerList() {
		return HANDLERS;
	}
}
