package sknetwork.spigot;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

import sknetwork.common.Frame;
import sknetwork.common.PacketIn;
import sknetwork.common.VariableName;

/**
 * Which network variables this server holds, and the full snapshot that is putting them
 * right. A snapshot is worked through one entry at a time, so a tick can stop anywhere
 * in it and the next one carries on.
 *
 * Main thread only, apart from {@link #markUnsynced} and {@link #hasUnsynced}.
 */
final class Mirror {

	/** Skript's side of it, so none of this needs a server to be tested. */
	interface Target {

		/** @return false if this server cannot read the value */
		boolean set(String localName, String type, byte[] value);

		void delete(String localName);
	}

	/** Each pass mends what was refused during the one before, so this is only ever reached by a bug. */
	private static final int MAX_PASSES = 20;

	/** Names compared per step. Comparing is far cheaper than applying, or than asking the time. */
	private static final int COMPARED_PER_STEP = 256;

	private final Target target;
	private final UnaryOperator<String> localNames;

	/** Sorted, so clearing a list finds it instead of testing every name on the network. */
	private final NavigableSet<String> names = new TreeSet<>();

	/** Written here but refused by the network, so what this server holds under them is wrong. */
	private final Set<String> unsynced = ConcurrentHashMap.newKeySet();

	/**
	 * Every name in the snapshot so far and the frame it came in, or null between
	 * snapshots. The frame is kept so a value can be read a second time.
	 */
	private NavigableMap<String, Frame> arriving;

	private Frame frame;
	private PacketIn entries;
	private int entriesLeft;

	private boolean settling;
	private int passes;
	private int removed;

	/** Both in order, so what the snapshot left out is found by walking them side by side. */
	private Iterator<String> held;
	private Iterator<String> sent;
	private String nextSent;

	private final Deque<String> gone = new ArrayDeque<>();
	private final Deque<Frame> rereads = new ArrayDeque<>();
	private final Set<String> wanted = new HashSet<>();

	Mirror(Target target, UnaryOperator<String> localNames) {
		this.target = target;
		this.localNames = localNames;
	}

	int size() {
		return names.size();
	}

	void add(String localName) {
		names.add(localName);
	}

	void forget(String localName) {
		if (VariableName.isTree(localName))
			VariableName.removeTree(names, VariableName.treeBase(localName));
		else
			names.remove(localName);
	}

	void markUnsynced(String localName) {
		unsynced.add(localName);
	}

	boolean hasUnsynced() {
		return !unsynced.isEmpty();
	}

	/** Whether a snapshot is part way in. Nothing it applies is news to a script. */
	boolean receiving() {
		return arriving != null;
	}

	/** Whether {@link #step} has something to do before the next frame may be read. */
	boolean busy() {
		return entriesLeft > 0 || settling;
	}

	/** @param reader positioned at the first entry */
	void receive(Frame snapshot, PacketIn reader, int count) {
		if (arriving == null)
			arriving = new TreeMap<>();
		frame = snapshot;
		entries = reader;
		entriesLeft = count;
	}

	/** The last of a full snapshot is in. What it did not mention is gone from the network. */
	void settle() {
		if (arriving == null)
			arriving = new TreeMap<>();

		held = names.iterator();
		sent = arriving.keySet().iterator();
		nextSent = sent.hasNext() ? sent.next() : null;
		settling = true;
		passes = 0;
		removed = 0;
	}

	/**
	 * One more round, for what was refused after the last one looked. Call it once nothing
	 * can be refused any more, and step until it is no longer busy.
	 */
	void mend() {
		settling = !unsynced.isEmpty();
		passes = 0;
	}

	/** @return how many names the snapshot dropped */
	int finish() {
		arriving = null;
		return removed;
	}

	/** The session died. The names stay, and the next full snapshot starts from the top. */
	void abandon() {
		arriving = null;
		frame = null;
		entries = null;
		entriesLeft = 0;
		settling = false;
		held = null;
		sent = null;
		gone.clear();
		rereads.clear();
		wanted.clear();
	}

	/** Does one entry's worth of work. Always moves on, even when it throws. */
	void step() throws IOException {
		if (entriesLeft > 0)
			applyNext();
		else if (held != null)
			compareNext();
		else if (!gone.isEmpty())
			dropRefused(gone.poll());
		else if (!rereads.isEmpty())
			applyAgain(rereads.poll());
		else
			nextPass();
	}

	private void applyNext() throws IOException {
		String name;
		String type;
		byte[] value;
		try {
			name = localNames.apply(entries.string());
			type = entries.nullableString();
			value = entries.nullableBytes();
			entriesLeft--;
		} catch (IOException | RuntimeException e) {
			// there is no telling where the next entry starts, so the rest of this frame is lost
			entriesLeft = 0;
			throw e;
		}

		arriving.put(name, frame);
		apply(name, type, value);
	}

	private void apply(String name, String type, byte[] value) {
		// first, so a write refused from here on is noticed instead of forgotten
		unsynced.remove(name);
		if (target.set(name, type, value))
			names.add(name);
	}

	/** Stops at the first name the snapshot did not mention, which is the only expensive kind. */
	private void compareNext() {
		for (int i = 0; i < COMPARED_PER_STEP; i++) {
			if (!held.hasNext()) {
				held = null;
				sent = null;
				return;
			}

			String name = held.next();
			while (nextSent != null && nextSent.compareTo(name) < 0)
				nextSent = sent.hasNext() ? sent.next() : null;
			if (name.equals(nextSent))
				continue;

			held.remove();
			drop(name);
			return;
		}
	}

	private void dropRefused(String name) {
		names.remove(name);
		drop(name);
	}

	private void drop(String name) {
		unsynced.remove(name);
		removed++;
		target.delete(name);
	}

	/**
	 * A sync takes seconds on a large network and scripts do not stop for it. A write
	 * refused after its entry went in used to stay: this server then said it was synced
	 * while holding a value nobody else had. So those are put back to what the snapshot
	 * said, and it goes round again for whatever was refused in the meantime.
	 */
	private void nextPass() {
		wanted.clear();
		Set<Frame> frames = new HashSet<>();

		if (++passes <= MAX_PASSES)
			for (String name : unsynced) {
				if (VariableName.isTree(name)) {
					collectTree(name, frames);
					continue;
				}
				Frame holds = arriving.get(name);
				if (holds == null) {
					gone.add(name);
				} else {
					wanted.add(name);
					frames.add(holds);
				}
			}

		rereads.addAll(frames);
		if (gone.isEmpty() && frames.isEmpty())
			settling = false;
	}

	/** A refused {@code delete {?list::*}} took everything under it off this server, so all of it comes back. */
	private void collectTree(String tree, Set<Frame> frames) {
		unsynced.remove(tree);
		NavigableMap<String, Frame> beneath =
				VariableName.beneath(arriving, VariableName.treeBase(tree));
		wanted.addAll(beneath.keySet());
		frames.addAll(beneath.values());
	}

	private void applyAgain(Frame snapshot) throws IOException {
		PacketIn again = snapshot.reader();
		int count = again.varInt();
		for (int i = 0; i < count; i++) {
			String name = localNames.apply(again.string());
			String type = again.nullableString();
			byte[] value = again.nullableBytes();
			if (wanted.contains(name))
				apply(name, type, value);
		}
	}
}
