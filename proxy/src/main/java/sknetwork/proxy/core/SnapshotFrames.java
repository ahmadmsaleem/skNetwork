package sknetwork.proxy.core;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import sknetwork.common.Frame;
import sknetwork.common.PacketOut;
import sknetwork.common.Protocol;
import sknetwork.common.VariableEntry;

/**
 * A full snapshot, encoded one frame at a time as the connection's own writer gets to
 * it. Encoding all of it up front held the thread every write on the network goes
 * through, and kept a second copy of the whole map for each backend that was joining.
 */
final class SnapshotFrames implements Iterator<Frame> {

	static final int CHUNK = 500;

	private static final int CHUNK_BYTES = Frame.MAX_LENGTH / 2;

	/** Entries never change once made, so another thread can read these while writes go on. */
	private final List<Map.Entry<String, VariableEntry>> pending;
	private int start;

	SnapshotFrames(List<Map.Entry<String, VariableEntry>> pending) {
		this.pending = pending;
	}

	@Override
	public boolean hasNext() {
		return start < pending.size();
	}

	@Override
	public Frame next() {
		if (!hasNext())
			throw new NoSuchElementException();

		PacketOut entries = PacketOut.body();
		int end = start;
		while (end < pending.size() && end - start < CHUNK) {
			Map.Entry<String, VariableEntry> entry = pending.get(end);

			// measured before it is appended, not after: a value landing on a nearly
			// full chunk would otherwise carry the frame past the cap, and a backend
			// that cannot read its snapshot reconnects into the same one for ever
			if (end > start && entries.size() + NetworkServer.entrySize(entry) > CHUNK_BYTES)
				break;

			entries.string(entry.getKey())
					.nullableString(entry.getValue().type)
					.nullableBytes(entry.getValue().value);
			end++;
		}

		Frame frame = new PacketOut(Protocol.SNAPSHOT)
				.varInt(end - start)
				.raw(entries.payload())
				.frame();
		start = end;
		return frame;
	}
}
