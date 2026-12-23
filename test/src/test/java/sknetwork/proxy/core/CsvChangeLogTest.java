package sknetwork.proxy.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.FilterWriter;
import java.io.IOException;
import java.io.Writer;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import sknetwork.common.VariableEntry;

class CsvChangeLogTest {

	@TempDir
	File folder;

	private File file;
	private RecordingLog log;

	@BeforeEach
	void setUp() {
		file = new File(folder, "network.csv");
		log = new RecordingLog();
	}

	@Test
	void startsEmptyWhenThereIsNoFile() throws IOException {
		VariableStore store = new VariableStore();

		assertEquals(0, open(store));
		assertEquals(0, store.size());
		assertTrue(log.sawAny("starting empty"));
	}

	@Test
	void bringsBackWhatItWrote() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(1, "coins::eult", "long", Numbers.writeLong(100), "100");
		changeLog.append(2, "name", "string", new byte[] {1, 2, 3}, "eult");
		changeLog.close();

		VariableStore store = new VariableStore();
		assertEquals(2, open(store));
		assertEquals(2, store.size());
		assertEquals(100, Numbers.readLong("long", store.get("coins::eult").value));
		assertEquals("eult", store.get("name").display);
		assertEquals(1, store.get("coins::eult").seq);
	}

	@Test
	void replaysATombstoneAsADelete() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(1, "coins", "long", Numbers.writeLong(100), "100");
		changeLog.append(2, "coins", null, null, null);
		changeLog.close();

		VariableStore store = new VariableStore();

		assertEquals(2, open(store));
		assertEquals(0, store.size());
	}

	@Test
	void replaysATreeDelete() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(1, "coins::a", "long", Numbers.writeLong(1), "1");
		changeLog.append(2, "coins::b", "long", Numbers.writeLong(2), "2");
		changeLog.append(3, "other", "long", Numbers.writeLong(3), "3");
		changeLog.append(4, "coins::*", null, null, null);
		changeLog.close();

		VariableStore store = new VariableStore();
		open(store);

		assertEquals(1, store.size());
		assertNotNull(store.get("other"));
	}

	@Test
	void keepsTheLastValueForARepeatedKey() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		for (int i = 1; i <= 5; i++)
			changeLog.append(i, "coins", "long", Numbers.writeLong(i), String.valueOf(i));
		changeLog.close();

		VariableStore store = new VariableStore();

		assertEquals(5, open(store));
		assertEquals(5, Numbers.readLong("long", store.get("coins").value));
	}

	@Test
	void keepsANameThatHoldsANewline() throws IOException {
		String awkward = "a name\nwith, \"everything\"";
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(1, awkward, "long", Numbers.writeLong(7), "7");
		changeLog.close();

		VariableStore store = new VariableStore();
		open(store);

		assertNotNull(store.get(awkward));
	}

	@Test
	void skipsTheLinesItCannotRead() throws IOException {
		Files.writeString(file.toPath(), """
				# skNetwork v2 seq=3
				1, good, long, 0000000000000001, 1
				this is not a line
				2, bad, long, zzzz, 1
				notanumber, bad, long, 01, 1
				3, alsogood, long, 0000000000000002, 2
				""", StandardCharsets.UTF_8);

		VariableStore store = new VariableStore();

		assertEquals(3, open(store));
		assertEquals(2, store.size());
		assertTrue(log.sawWarning("unreadable line"));
	}

	@Test
	void picksUpTheSequenceFromTheHeader() throws IOException {
		Files.writeString(file.toPath(), "# skNetwork v2 seq=5000\n", StandardCharsets.UTF_8);

		assertEquals(5000, open(new VariableStore()));
	}

	@Test
	void startsTheFileWithADoNotEditWarning() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(1, "coins::eult", "long", Numbers.writeLong(100), "100");
		changeLog.close();

		List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);

		assertTrue(lines.get(0).startsWith("#"));
		assertTrue(comments().stream().anyMatch(line -> line.contains("Never modify this file")));
	}

	/** Compaction rewrites the file from nothing, so the notice has to survive it. */
	@Test
	void keepsTheWarningAfterCompacting() throws IOException {
		VariableStore store = new VariableStore();
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(store);

		for (int seq = 1; seq <= 1500; seq++) {
			store.set("coins", "long", Numbers.writeLong(seq), String.valueOf(seq), seq);
			changeLog.append(seq, "coins", "long", Numbers.writeLong(seq), String.valueOf(seq));
		}
		changeLog.maybeCompact(store, 1500);
		changeLog.close();

		assertTrue(comments().stream().anyMatch(line -> line.contains("Never modify this file")));
	}

	/** The notice is only comments, so replaying a file that carries it must be unchanged. */
	@Test
	void replaysStraightPastTheWarning() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(7, "coins::eult", "long", Numbers.writeLong(100), "100");
		changeLog.close();

		VariableStore store = new VariableStore();

		assertEquals(7, open(store));
		assertEquals(1, store.size());
		assertEquals(100, Numbers.readLong("long", store.get("coins::eult").value));
	}

	@Test
	void compactsToOneLinePerLiveKey() throws IOException {
		VariableStore store = new VariableStore();
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(store);

		for (int seq = 1; seq <= 1500; seq++) {
			store.set("coins", "long", Numbers.writeLong(seq), String.valueOf(seq), seq);
			changeLog.append(seq, "coins", "long", Numbers.writeLong(seq), String.valueOf(seq));
		}
		changeLog.maybeCompact(store, 1500);
		changeLog.close();

		assertEquals(1, dataLines().size());
		assertTrue(comments().contains("# skNetwork v2 seq=1500"));
		assertTrue(log.sawAny("compacted"));
		assertTrue(new File(folder, "network.csv.bak").isFile());
	}

	@Test
	void compactsOnDemandBelowTheThreshold() throws IOException {
		VariableStore store = new VariableStore();
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(store);

		for (int seq = 1; seq <= 20; seq++) {
			store.set("coins", "long", Numbers.writeLong(seq), String.valueOf(seq), seq);
			changeLog.append(seq, "coins", "long", Numbers.writeLong(seq), String.valueOf(seq));
		}
		changeLog.maybeCompact(store, 20);
		assertEquals(20, changeLog.dataLines());

		changeLog.compact(store, 20);
		changeLog.close();

		assertEquals(1, changeLog.dataLines());
		assertEquals(1, dataLines().size());
	}

	@Test
	void holdsTheFloorUntilThereAreEnoughLines() {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);

		assertEquals(1_000, changeLog.compactThreshold(1));
		assertEquals(1_000, changeLog.compactThreshold(400));
	}

	@Test
	void followsTheRatioOnceItIsPastTheFloor() {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);

		assertEquals(2_000, changeLog.compactThreshold(1_000));
		assertEquals(20_000, changeLog.compactThreshold(10_000));
	}

	@Test
	void countsAnEmptyStoreAsOneKey() {
		assertEquals(1_000, new CsvChangeLog(file, 2.0, log).compactThreshold(0));
	}

	@Test
	void hasNoTimestampsBeforeAnythingHappens() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());

		assertEquals(0, changeLog.lastFlush());
		assertEquals(0, changeLog.lastCompaction());
	}

	@Test
	void remembersWhenItLastFlushedAndCompacted() throws IOException {
		VariableStore store = new VariableStore();
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(store);

		store.set("coins", "long", Numbers.writeLong(1), "1", 1);
		changeLog.append(1, "coins", "long", Numbers.writeLong(1), "1");
		changeLog.flush();
		assertTrue(changeLog.lastFlush() > 0);

		changeLog.compact(store, 1);
		changeLog.close();

		assertTrue(changeLog.lastCompaction() > 0);
	}

	@Test
	void leavesTheFlushTimeAloneWhenThereIsNothingToWrite() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());

		changeLog.flush();

		assertEquals(0, changeLog.lastFlush());
	}

	@Test
	void copiesTheLogIntoTheBackupFolder() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(1, "coins", "long", Numbers.writeLong(100), "100");

		File copy = changeLog.backup();
		changeLog.close();

		assertNotNull(copy);
		assertEquals("backup", copy.getParentFile().getName());
		assertEquals(folder, copy.getParentFile().getParentFile());
		assertTrue(copy.isFile());
		assertTrue(log.sawAny("backed up"));
	}

	@Test
	void backsUpEveryLineThatWasWritten() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(1, "coins", "long", Numbers.writeLong(100), "100");
		changeLog.append(2, "gems", "long", Numbers.writeLong(7), "7");

		File copy = changeLog.backup();
		changeLog.close();

		List<String> copied = Files.readAllLines(copy.toPath(), StandardCharsets.UTF_8).stream()
				.filter(line -> !line.isBlank() && !line.startsWith("#"))
				.toList();

		assertEquals(2, copied.size());
		assertTrue(copied.get(0).contains("coins"));
		assertTrue(copied.get(1).contains("gems"));
	}

	@Test
	void namesTheBackupAfterTheLogAndTheTime() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());

		File copy = changeLog.backup();
		changeLog.close();

		assertTrue(copy.getName().startsWith("network-"), copy.getName());
		assertTrue(copy.getName().endsWith(".csv"), copy.getName());
	}

	@Test
	void leavesTheLogUsableAfterABackup() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(1, "coins", "long", Numbers.writeLong(100), "100");
		changeLog.backup();
		changeLog.append(2, "gems", "long", Numbers.writeLong(7), "7");
		changeLog.close();

		VariableStore store = new VariableStore();
		assertEquals(2, open(store));
		assertEquals(2, store.size());
	}

	@Test
	void refusesToBackUpALogThatDoesNotExistYet() {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);

		IOException failure = assertThrows(IOException.class, changeLog::backup);

		assertTrue(failure.getMessage().contains("nothing to copy"));
	}

	@Test
	void leavesASmallLogAlone() throws IOException {
		VariableStore store = new VariableStore();
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(store);

		for (int seq = 1; seq <= 500; seq++) {
			store.set("coins", "long", Numbers.writeLong(seq), String.valueOf(seq), seq);
			changeLog.append(seq, "coins", "long", Numbers.writeLong(seq), String.valueOf(seq));
		}
		changeLog.maybeCompact(store, 500);
		changeLog.close();

		assertEquals(500, dataLines().size());
	}

	@Test
	void remembersTheSequenceAfterCompactingAnEmptyStore() throws IOException {
		VariableStore store = new VariableStore();
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(store);

		for (int seq = 1; seq <= 1500; seq++)
			changeLog.append(seq, "gone::" + seq, null, null, null);
		changeLog.maybeCompact(store, 1500);
		changeLog.close();

		VariableStore replayed = new VariableStore();

		assertEquals(1500, open(replayed));
		assertEquals(0, replayed.size());
	}

	@Test
	void keepsWritingAfterACompaction() throws IOException {
		VariableStore store = new VariableStore();
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(store);

		for (int seq = 1; seq <= 1500; seq++) {
			store.set("coins", "long", Numbers.writeLong(seq), String.valueOf(seq), seq);
			changeLog.append(seq, "coins", "long", Numbers.writeLong(seq), String.valueOf(seq));
		}
		changeLog.maybeCompact(store, 1500);
		changeLog.append(1501, "after", "long", Numbers.writeLong(9), "9");
		changeLog.close();

		VariableStore replayed = new VariableStore();

		assertEquals(1501, open(replayed));
		assertNotNull(replayed.get("after"));
		assertNotNull(replayed.get("coins"));
	}

	@Test
	void fallsBackToTheBackupWhenTheLogIsGone() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(1, "coins", "long", Numbers.writeLong(100), "100");
		changeLog.close();

		Files.move(file.toPath(), new File(folder, "network.csv.bak").toPath());

		VariableStore store = new VariableStore();

		assertEquals(1, open(store));
		assertNotNull(store.get("coins"));
		assertTrue(log.sawWarning("recovering from the backup"));
		assertTrue(file.isFile());
	}

	@Test
	void keepsNothingWhenThereIsNoLog() throws IOException {
		Storage changeLog = Storage.of(null, 2.0, NamePatterns.none(), new RecordingLog());
		VariableStore store = new VariableStore();

		assertFalse(changeLog instanceof FileMaintenance);
		assertEquals(0, changeLog.open(store));
		changeLog.append(1, "coins", "long", Numbers.writeLong(1), "1");
		changeLog.flush();
		changeLog.close();

		assertEquals(0, store.size());
		assertNull(store.get("coins"));
	}

	@Test
	void neverWritesAVariableThatIsNoPersist() throws IOException {
		CsvChangeLog changeLog = noPersistLog("session::*");
		changeLog.open(new VariableStore());
		changeLog.append(1, "coins", "long", Numbers.writeLong(100), "100");
		changeLog.append(2, "session::token", "string", "hunter2".getBytes(StandardCharsets.UTF_8), "hunter2");
		changeLog.close();

		assertEquals(1, dataLines().size());
		assertFalse(fileText().contains("hunter2"));
		assertFalse(fileText().contains("session::token"));

		VariableStore replayed = new VariableStore();
		open(replayed);
		assertNotNull(replayed.get("coins"));
		assertNull(replayed.get("session::token"));
	}

	@Test
	void writesNoTombstoneForANoPersistDelete() throws IOException {
		CsvChangeLog changeLog = noPersistLog("session::*");
		changeLog.open(new VariableStore());
		changeLog.append(1, "session::token", "string", "hunter2".getBytes(StandardCharsets.UTF_8), "hunter2");
		changeLog.append(2, "session::token", null, null, null);
		changeLog.close();

		assertEquals(List.of(), dataLines());
	}

	@Test
	void leavesNoPersistOutOfACompaction() throws IOException {
		VariableStore store = new VariableStore();
		CsvChangeLog changeLog = noPersistLog("session::*");
		changeLog.open(store);

		// live in the store, and so offered to compaction, but still not for the disk
		store.set("session::token", "string", "hunter2".getBytes(StandardCharsets.UTF_8), "hunter2", 1);
		for (int seq = 2; seq <= 1500; seq++) {
			store.set("coins", "long", Numbers.writeLong(seq), String.valueOf(seq), seq);
			changeLog.append(seq, "coins", "long", Numbers.writeLong(seq), String.valueOf(seq));
		}
		changeLog.maybeCompact(store, 1500);
		changeLog.close();

		assertEquals(1, dataLines().size());
		assertFalse(fileText().contains("hunter2"));
		assertTrue(log.sawAny("compacted"));
	}

	@Test
	void scrubsTheLogWhenThePatternIsAddedAfterTheValueWasWritten() throws IOException {
		CsvChangeLog before = new CsvChangeLog(file, 2.0, log);
		before.open(new VariableStore());
		before.append(1, "coins", "long", Numbers.writeLong(100), "100");
		before.append(2, "apikey", "string", "hunter2".getBytes(StandardCharsets.UTF_8), "hunter2");
		before.close();
		assertTrue(fileText().contains("hunter2"));

		VariableStore store = new VariableStore();
		CsvChangeLog after = noPersistLog("apikey");
		long highWater = after.open(store);
		after.close();

		assertEquals(2, highWater, "a skipped line still owns its sequence number");
		assertNull(store.get("apikey"));
		assertNotNull(store.get("coins"));
		assertFalse(fileText().contains("hunter2"), "still readable in network.csv");
		assertFalse(backupText().contains("hunter2"), "still readable in network.csv.bak");
		assertTrue(log.sawAny("no-persist"));
	}

	@Test
	void keepsTheOrdinaryBackupWhenNothingWasScrubbed() throws IOException {
		VariableStore store = new VariableStore();
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(store);
		for (int seq = 1; seq <= 1500; seq++) {
			store.set("coins", "long", Numbers.writeLong(seq), String.valueOf(seq), seq);
			changeLog.append(seq, "coins", "long", Numbers.writeLong(seq), String.valueOf(seq));
		}
		changeLog.maybeCompact(store, 1500);
		changeLog.close();

		// the pre-compaction history is what .bak is for when no scrub is involved
		assertTrue(backupText().lines().filter(line -> !line.startsWith("#")).count() > 1000);
	}

	private CsvChangeLog noPersistLog(String... globs) {
		return new CsvChangeLog(file, 2.0, NamePatterns.of(List.of(globs)), log);
	}

	private String fileText() throws IOException {
		return Files.readString(file.toPath(), StandardCharsets.UTF_8);
	}

	private String backupText() throws IOException {
		File bak = new File(folder, "network.csv.bak");
		return bak.isFile() ? Files.readString(bak.toPath(), StandardCharsets.UTF_8) : "";
	}

	@Test
	void replaysThousandsOfClearedListsWithoutReadingEverythingEachTime() throws IOException {
		try (Writer writer = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
			long seq = 0;
			for (int i = 0; i < 200_000; i++)
				writer.write(CsvLine.format(++seq, "coins::" + i, "long", new byte[8], "1") + "\n");
			for (int i = 0; i < 5_000; i++)
				writer.write(CsvLine.format(++seq, "queue::" + (i % 50) + "::*", null, null, null) + "\n");
		}

		VariableStore store = new VariableStore();
		assertTimeoutPreemptively(Duration.ofSeconds(15), () -> open(store));
		assertEquals(200_000, store.size());
	}

	@Test
	void doesNotRewriteTheWholeLogOnEveryWriteHoweverLowTheRatio() throws IOException {
		for (double ratio : new double[] {1.0, 0.5, 0, -3, Double.NaN}) {
			Files.deleteIfExists(file.toPath());
			RecordingLog mine = new RecordingLog();
			CsvChangeLog changeLog = new CsvChangeLog(file, ratio, mine);
			VariableStore store = new VariableStore();
			changeLog.open(store);

			long seq = 0;
			for (int i = 0; i < 2_000; i++)
				write(changeLog, store, "key" + i, ++seq);
			for (int i = 0; i < 500; i++)
				write(changeLog, store, "key1", ++seq);
			changeLog.close();

			long rewrites = mine.lines().stream().filter(line -> line.contains("compacted")).count();
			assertTrue(rewrites <= 3, "a ratio of " + ratio + " rewrote the log " + rewrites + " times");
			assertTrue(mine.sawWarning("compact-when"), "nothing said " + ratio + " is not usable");
		}
	}

	private static void write(CsvChangeLog changeLog, VariableStore store, String name, long seq) {
		store.set(name, "long", new byte[8], "1", seq);
		changeLog.append(seq, name, "long", new byte[8], "1");
		changeLog.maybeCompact(store, seq);
	}

	/**
	 * An update of a variable that was already there, cut at every byte, for a number and
	 * for text. Each restart after has to give back what the one before it held, and the
	 * servers have to be told that something may be missing.
	 */
	@Test
	void neverTurnsAHalfWrittenUpdateIntoAValueOrADelete() throws IOException {
		byte[][][] updates = {{Numbers.writeLong(5_000), Numbers.writeLong(1_000_000)},
				{"member".getBytes(StandardCharsets.UTF_8), "administrator".getBytes(StandardCharsets.UTF_8)}};
		for (byte[][] update : updates) {
			String before = CsvLine.format(1, "coins::steve", "long", update[0], "old") + "\n";
			byte[] whole = (before + CsvLine.format(2, "coins::steve", "long", update[1], "new"))
					.getBytes(StandardCharsets.UTF_8);
			for (int cut = before.length() + 1; cut <= whole.length; cut++) {
				Files.write(file.toPath(), Arrays.copyOf(whole, cut));

				CsvChangeLog first = new CsvChangeLog(file, 2.0, log);
				VariableStore store = new VariableStore();
				long seq = first.open(store);
				assertTrue(first.mayBeMissingKeys());
				assertArrayEquals(update[0], store.get("coins::steve").value, "cut at " + cut);
				first.append(seq + 1, "other", "long", new byte[8], "0");
				first.close();

				VariableStore again = new VariableStore();
				open(again);
				assertArrayEquals(update[0], again.get("coins::steve").value, "second restart, cut at " + cut);
			}
		}
	}

	@Test
	void findsTheEndOfALineThatWasCutOffAfterMegabytes() throws IOException {
		String kept = CsvLine.format(1, "safe", "long", new byte[8], "1") + "\n";
		Files.writeString(file.toPath(), kept + "2, blob, string, " + "ab".repeat(3_000_000));

		VariableStore store = new VariableStore();
		open(store);

		assertEquals(Set.of("safe"), values(store).keySet());
	}

	/** The disk was full for a moment. The write is live in memory and nowhere else. */
	@Test
	void doesNotClaimACleanStopAfterAWriteTheDiskRefused() throws Exception {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		VariableStore store = new VariableStore();
		changeLog.open(store);
		write(changeLog, store, "a", 1);

		Field out = CsvChangeLog.class.getDeclaredField("out");
		out.setAccessible(true);
		Writer real = (Writer) out.get(changeLog);
		out.set(changeLog, new FilterWriter(real) {
			@Override
			public void write(String text, int from, int length) throws IOException {
				throw new IOException("No space left on device");
			}
		});
		write(changeLog, store, "b", 2);
		out.set(changeLog, real);
		write(changeLog, store, "c", 3);
		changeLog.close();

		CsvChangeLog reopened = new CsvChangeLog(file, 2.0, log);
		reopened.open(new VariableStore());
		assertTrue(reopened.mayBeMissingKeys());
		reopened.compact(store, 3);
		reopened.close();

		reopened = new CsvChangeLog(file, 2.0, log);
		reopened.open(new VariableStore());
		assertFalse(reopened.mayBeMissingKeys(), "everything in memory has been written out since");
		reopened.close();
	}

	/** It has to come up on a full disk too, or every server refuses every write until somebody makes room. */
	@Test
	void needsNoRoomOnTheDiskToOpen() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		VariableStore store = new VariableStore();
		changeLog.open(store);
		write(changeLog, store, "a", 1);
		changeLog.close();
		String closed = fileText();

		changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		assertFalse(changeLog.mayBeMissingKeys());
		String opened = fileText();
		assertTrue(closed.startsWith(opened) && opened.length() < closed.length(), "opening wrote: " + opened);

		// killed here, with nothing more written: it must not pass for a clean stop
		CsvChangeLog after = new CsvChangeLog(file, 2.0, log);
		after.open(new VariableStore());
		assertTrue(after.mayBeMissingKeys());
		after.close();
		changeLog.close();
	}

	/** The marker is taken off the end of the file, so it must never be mistaken for one of these. */
	@Test
	void takesNothingButTheMarkerOffTheEnd() throws IOException {
		for (String display : new String[] {"# closed", "x# closed", "\n# closed", "\r# closed", "\"# closed"}) {
			Files.deleteIfExists(file.toPath());
			CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
			changeLog.open(new VariableStore());
			changeLog.append(1, "a", "string", new byte[] {1}, display);
			changeLog.flush();
			String killed = fileText();

			for (int restart = 0; restart < 3; restart++) {
				VariableStore store = new VariableStore();
				open(store);
				assertArrayEquals(new byte[] {1}, store.get("a").value, "display " + display);
				assertTrue(fileText().startsWith(killed), "part of the line went missing: " + fileText());
			}
			changeLog.close();
		}
	}

	/** A copy an admin put back by hand can end in the marker and still be days old. */
	@Test
	void neverTrustsTheBackupToBeComplete() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		VariableStore store = new VariableStore();
		changeLog.open(store);
		write(changeLog, store, "a", 1);
		changeLog.close();
		Files.move(file.toPath(), new File(folder, "network.csv.bak").toPath());

		CsvChangeLog recovered = new CsvChangeLog(file, 2.0, log);
		VariableStore back = new VariableStore();
		recovered.open(back);
		recovered.close();
		assertEquals(1, back.size());
		assertTrue(recovered.mayBeMissingKeys());
	}

	/** Writes sit in a buffer, so a full disk usually shows up here and not when they are made. */
	@Test
	void doesNotClaimACleanStopAfterAFlushTheDiskRefused() throws Exception {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		VariableStore store = new VariableStore();
		changeLog.open(store);
		write(changeLog, store, "a", 1);

		Field out = CsvChangeLog.class.getDeclaredField("out");
		out.setAccessible(true);
		Writer real = (Writer) out.get(changeLog);
		out.set(changeLog, new FilterWriter(real) {
			@Override
			public void flush() throws IOException {
				throw new IOException("No space left on device");
			}
		});
		changeLog.flush();
		out.set(changeLog, real);
		changeLog.close();

		CsvChangeLog reopened = new CsvChangeLog(file, 2.0, log);
		reopened.open(new VariableStore());
		reopened.close();
		assertTrue(reopened.mayBeMissingKeys());
	}

	/** Once everything in memory is on the disk again, the servers can go back to resuming. */
	@Test
	void trustsItselfAgainAfterACompaction() throws Exception {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		VariableStore store = new VariableStore();
		changeLog.open(store);
		write(changeLog, store, "a", 1);
		Field lost = CsvChangeLog.class.getDeclaredField("lostWrites");
		lost.setAccessible(true);
		lost.set(changeLog, true);
		changeLog.compact(store, 1);
		changeLog.close();

		CsvChangeLog reopened = new CsvChangeLog(file, 2.0, log);
		reopened.open(new VariableStore());
		reopened.close();
		assertFalse(reopened.mayBeMissingKeys());
	}

	private static Map<String, String> values(VariableStore store) {
		Map<String, String> values = new TreeMap<>();
		store.entries().forEach(entry -> values.put(entry.getKey(),
				HexFormat.of().formatHex(entry.getValue().value)));
		return values;
	}

	/** What a power cut leaves behind, at every byte the last line could have been cut at. */
	@Test
	void losesOnlyTheLineThatWasCutOffWhereverTheCutLands() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(1, "safe", "long", Numbers.writeLong(1), "1");
		changeLog.close();
		int kept = (int) file.length();

		changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(2, "torn::\u00e9\uD83D\uDE00", "long", Numbers.writeLong(7), "\u00e9");
		changeLog.close();
		byte[] whole = Files.readAllBytes(file.toPath());

		for (int cut = kept; cut < whole.length; cut++) {
			Files.write(file.toPath(), Arrays.copyOf(whole, cut));

			CsvChangeLog reopened = new CsvChangeLog(file, 2.0, log);
			VariableStore store = new VariableStore();
			reopened.open(store);
			assertNotNull(store.get("safe"), "cut at byte " + cut);
			VariableEntry torn = store.get("torn::\u00e9\uD83D\uDE00");
			if (torn != null)
				assertEquals(7, Numbers.readLong("long", torn.value), "half a value was believed, cut at " + cut);

			reopened.append(3, "after", "long", Numbers.writeLong(3), "3");
			reopened.close();

			VariableStore again = new VariableStore();
			open(again);
			assertNotNull(again.get("after"), "the first write after the cut at byte " + cut + " was lost");
			assertNotNull(again.get("safe"));
			assertEquals(values(store).get("torn::\u00e9\uD83D\uDE00"),
					values(again).get("torn::\u00e9\uD83D\uDE00"),
					"the half written line came back to life on the restart after, cut at " + cut);
		}
	}

	@Test
	void keepsTheVariableAListIsNamedAfterThroughARestart() throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		changeLog.open(new VariableStore());
		changeLog.append(1, "party", "long", Numbers.writeLong(1), "1");
		changeLog.append(2, "party::a", "long", Numbers.writeLong(2), "2");
		changeLog.append(3, "party::*", null, null, null);
		changeLog.close();

		VariableStore store = new VariableStore();
		assertEquals(3, open(store));
		assertEquals(Set.of("party"), values(store).keySet());
	}

	/**
	 * Before 1.3.0 a cleared list took the variable it is named after with it. A script that
	 * went on to delete that one as well left no line for it, since it was already gone, so
	 * reading the old lines the new way would bring deleted variables back.
	 */
	@Test
	void readsAListClearedBeforeThisVersionTheWayItWasMeant() throws IOException {
		Files.writeString(file.toPath(), """
				# skNetwork v2 seq=0
				1, party, long, 0000000000000001, 1
				2, party::a, long, 0000000000000002, 2
				3, party::*, , ,\s
				4, guild, long, 0000000000000004, 4
				5, guild::*, , ,
				6, plain, long, 0000000000000006, 6
				""", StandardCharsets.UTF_8);

		VariableStore store = new VariableStore();
		assertEquals(6, open(store));
		assertEquals(Set.of("plain"), values(store).keySet());
	}

	/** Everything that is not a comment: the lines the replay actually reads. */
	private List<String> dataLines() throws IOException {
		return Files.readAllLines(file.toPath(), StandardCharsets.UTF_8).stream()
				.filter(line -> !line.isBlank() && !line.startsWith("#"))
				.toList();
	}

	private List<String> comments() throws IOException {
		return Files.readAllLines(file.toPath(), StandardCharsets.UTF_8).stream()
				.filter(line -> line.startsWith("#"))
				.toList();
	}

	private long open(VariableStore store) throws IOException {
		CsvChangeLog changeLog = new CsvChangeLog(file, 2.0, log);
		long highWater = changeLog.open(store);
		changeLog.close();
		return highWater;
	}
}
