package sknetwork.common;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import org.junit.jupiter.api.Test;

class FrameBufferTest {

	@Test
	void appendingLeavesTheFrameInTheBufferAndWritingSendsIt() throws IOException {
		ByteArrayOutputStream wire = new ByteArrayOutputStream();
		DataOutputStream out = new DataOutputStream(new BufferedOutputStream(wire, 1024));

		new Frame((byte) 1, new byte[] {1, 2}).append(out);
		assertEquals(0, wire.size());
		new Frame((byte) 2, new byte[] {3}).write(out);

		DataInputStream in = new DataInputStream(new ByteArrayInputStream(wire.toByteArray()));
		assertArrayEquals(new byte[] {1, 2}, Frame.read(in).payload);
		assertArrayEquals(new byte[] {3}, Frame.read(in).payload);
	}
}
