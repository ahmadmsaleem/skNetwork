package sknetwork.spigot;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.concurrent.BlockingQueue;

import sknetwork.common.Frame;

/**
 * Sends queued frames, flushing once the queue runs dry so a burst shares packets
 * instead of sending three for every change.
 */
final class FrameWriter {

	/** A queue that never runs dry still has to be flushed, or a frame could wait in the buffer for good. */
	private static final int FRAMES_PER_FLUSH = 256;

	/** Returns once it reaches the stop frame, with everything before it sent. */
	static void run(BlockingQueue<Frame> queue, DataOutputStream out, Frame stop)
			throws IOException, InterruptedException {
		int unflushed = 0;
		while (true) {
			Frame frame = unflushed < FRAMES_PER_FLUSH ? queue.poll() : null;
			if (frame == null) {
				out.flush();
				unflushed = 0;
				frame = queue.take();
			}
			if (frame == stop) {
				out.flush();
				return;
			}
			frame.append(out);
			unflushed++;
		}
	}

	private FrameWriter() {
	}
}
