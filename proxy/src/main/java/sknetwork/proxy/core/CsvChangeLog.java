package sknetwork.proxy.core;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import sknetwork.common.Log;
import sknetwork.common.VariableEntry;
import sknetwork.common.VariableName;

/**
 * The append-only change log. Same CSV shape as Skript's variables.csv with a
 * sequence number in front:
 *
 * # skNetwork v2 seq=1044
 * 1041, coins::a1b2c3, long, 0000000000000064, 100
 * 1042, party::5::leader, string, 8004416873, eult
 * 1043, x::eult, , ,
 *
 * The last line is a delete tombstone: empty type, empty value. The fifth field
 * is the display string /sknetproxy dump prints; a v1 log has four fields and none.
 */
final class CsvChangeLog implements Storage, FileMaintenance {


	private static final String HEADER_PREFIX = "# skNetwork v";
	private static final String HEADER = "# skNetwork v2 seq=";

	private static final String WARNING = """
			# === skNetwork's network variable storage ===
			# 
			# 
			# Every network variable the proxy holds, one line per write, newest last.
			# Compacting rewrites it to one line per key.
			# Never modify this file by hand.
			""";

	/**
	 * The last line after a clean stop, and taken off again on the next start. Without it,
	 * writes that backends saw may never have reached the disk.
	 */
	private static final String CLOSED = "# closed\n";

	private static final int MIN_LINES_BEFORE_COMPACT = 1_000;

	/** A compacted log holds one line per key, so at 1.0 the very next write is due another. */
	private static final double MIN_COMPACT_RATIO = 1.5;

	private static final String BACKUP_FOLDER = "backup";

	private static final DateTimeFormatter STAMP =
			DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

	private final File file;
	private final File backup;
	private final File temp;
	private final double compactRatio;
	private volatile NamePatterns noPersist;
	private final Log log;

	private Writer out;
	private long dataLines;
	private boolean dirty;

	/** A write was refused by the disk, so this file no longer tells the whole story. */
	private boolean lostWrites;
	private volatile long lastCompaction;
	private volatile long lastFlush;
	private volatile boolean mayBeMissingKeys;

	CsvChangeLog(File file, double compactRatio, Log log) {
		this(file, compactRatio, NamePatterns.none(), log);
	}

	CsvChangeLog(File file, double compactRatio, NamePatterns noPersist, Log log) {
		this.file = file;
		this.backup = new File(file.getPath() + ".bak");
		this.temp = new File(file.getPath() + ".tmp");
		this.compactRatio = usable(compactRatio, log);
		this.noPersist = noPersist;
		this.log = log;
	}

	/** Written as a test for what is allowed, so that NaN is not. */
	private static double usable(double ratio, Log log) {
		if (ratio >= MIN_COMPACT_RATIO)
			return ratio;
		log.warn("'compact-when: " + ratio + "' would rewrite the whole log on almost every write, "
				+ "so " + MIN_COMPACT_RATIO + " is used instead");
		return MIN_COMPACT_RATIO;
	}

	@Override
	public synchronized long open(VariableStore store) throws IOException {
		boolean fromBackup = !file.isFile() && backup.isFile();
		if (fromBackup) {
			log.warn(file.getName() + " is missing but " + backup.getName() + " is not - "
					+ "recovering from the backup, which may be one compaction behind");
			// moved into place whole, so a crash halfway cannot leave a piece of it as the log
			Files.copy(backup.toPath(), temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
			Files.move(temp.toPath(), file.toPath(),
					StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		}

		long highWater = 0;
		dataLines = 0;
		mayBeMissingKeys = !noPersist.isEmpty();

		if (file.isFile()) {
			boolean cutOff = dropCutOffLine();
			boolean closed = takeOffClosed();
			Replay replay = replay(store);
			highWater = replay.highWater();
			int broken = replay.broken();
			int scrubbed = replay.scrubbed();

			mayBeMissingKeys |= broken > 0 || cutOff || fromBackup || !closed;

			if (broken > 0)
				log.warn("skipped " + broken + " unreadable line(s) in " + file.getName());
			log.info("replayed " + (dataLines - scrubbed) + " line(s) from " + file.getName() + ", "
					+ store.size() + " variable(s) live at seq " + highWater);

			out = openAppend(file);
			if (scrubbed > 0) {
				log.info(scrubbed + " line(s) matched 'no-persist' and were left out of memory; "
						+ "rewriting " + file.getName() + " without them");
				scrub(store, highWater);
			}
			return highWater;
		}

		log.info("no " + file.getName() + " yet, starting empty");
		out = openAppend(file);
		return highWater;
	}


	private record Replay(long highWater, int broken, int scrubbed) {
	}

	private Replay replay(VariableStore store) throws IOException {
		long highWater = 0;
		int broken = 0;
		int scrubbed = 0;

		// decoded leniently on purpose: a damaged character has to cost one line, not stop
		// the proxy from starting
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(
				new FileInputStream(file), StandardCharsets.UTF_8))) {
			for (String line = reader.readLine(); line != null; line = reader.readLine()) {
				String trimmed = line.trim();

				if (trimmed.startsWith(HEADER_PREFIX)) {
					highWater = Math.max(highWater, headerSeq(trimmed));
					continue;
				}
				if (trimmed.isEmpty() || trimmed.startsWith("#"))
					continue;

				String[] fields = CsvLine.split(trimmed);
				if (fields == null || fields.length < 4 || fields.length > 5) {
					broken++;
					continue;
				}

				long seq;
				try {
					seq = Long.parseLong(fields[0]);
				} catch (NumberFormatException e) {
					broken++;
					continue;
				}

				String name = fields[1];
				String type = fields[2].isEmpty() ? null : fields[2];
				String value = fields[3];
				String display = fields.length == 5 && !fields[4].isEmpty() ? fields[4] : null;

				if (noPersist.matches(name)) {
					highWater = Math.max(highWater, seq);
					dataLines++;
					scrubbed++;
					continue;
				}

				if (type == null || value.isEmpty()) {
					store.delete(name);
					if (VariableName.isTree(name) && !CsvLine.LIST_ONLY.equals(display))
						store.delete(VariableName.treeBase(name));
				} else {
					try {
						store.set(name, type, HexFormat.of().parseHex(value), display, seq);
					} catch (IllegalArgumentException e) {
						broken++;
						continue;
					}
				}

				highWater = Math.max(highWater, seq);
				dataLines++;
			}
		}
		return new Replay(highWater, broken, scrubbed);
	}

	private long headerSeq(String line) {
		int marker = line.indexOf("seq=");
		if (marker < 0)
			return 0;
		try {
			return Long.parseLong(line.substring(marker + 4).trim());
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	/**
	 * Every line this class writes ends in a newline, so one that does not was cut short by
	 * a crash. It has to leave the file and not only this replay: half a value can still
	 * read as a whole one, and once more lines follow it nothing shows that it ever was.
	 *
	 * @return whether there was one
	 */
	private boolean dropCutOffLine() throws IOException {
		try (RandomAccessFile bytes = new RandomAccessFile(file, "rw")) {
			long end = endOfLastWholeLine(bytes);
			if (end == bytes.length())
				return false;
			log.warn("the last line of " + file.getName() + " was cut short, which is what a crash "
					+ "leaves behind. It is dropped, and every server is sent a full copy");
			bytes.setLength(end);
			return true;
		}
	}

	/**
	 * Taken off instead of adding a line that says it is open again, because that needs room
	 * on the disk. The proxy has to start on a full one too, and without the room for that
	 * line a crash later would have passed for a clean stop.
	 *
	 * @return whether the last stop was a clean one
	 */
	private boolean takeOffClosed() throws IOException {
		byte[] marker = ("\n" + CLOSED).getBytes(StandardCharsets.UTF_8);
		try (RandomAccessFile bytes = new RandomAccessFile(file, "rw")) {
			long start = bytes.length() - marker.length;
			if (start < 0)
				return false;
			byte[] end = new byte[marker.length];
			bytes.seek(start);
			bytes.readFully(end);
			if (!Arrays.equals(end, marker))
				return false;
			// all but the newline, which belongs to the line before
			bytes.setLength(start + 1);
			return true;
		}
	}

	/** Read backwards in blocks, because a cut off line can be megabytes long. */
	private static long endOfLastWholeLine(RandomAccessFile bytes) throws IOException {
		byte[] block = new byte[8192];
		long end = bytes.length();
		while (end > 0) {
			int size = (int) Math.min(block.length, end);
			bytes.seek(end - size);
			bytes.readFully(block, 0, size);
			for (int i = size - 1; i >= 0; i--)
				if (block[i] == '\n')
					return end - size + i + 1;
			end -= size;
		}
		return 0;
	}

	private Writer openAppend(File target) throws IOException {
		boolean fresh = !target.isFile() || target.length() == 0;
		Writer writer = new BufferedWriter(new OutputStreamWriter(
				new FileOutputStream(target, true), StandardCharsets.UTF_8));
		if (fresh) {
			writer.write(WARNING + HEADER + "0\n");
			writer.flush();
		}
		return writer;
	}

	@Override
	public synchronized void append(long seq, String name, String type, byte[] value, String display) {
		if (out == null)
			return;
		if (noPersist.matches(name))
			return;

		try {
			out.write(CsvLine.format(seq, name, type, value, display) + "\n");
			dataLines++;
			dirty = true;
		} catch (IOException e) {
			lostWrites = true;
			log.error("could not append to " + file.getName() + " - the change is live in memory "
					+ "but will not survive a restart", e);
		}
	}

	@Override
	public synchronized void noPersist(NamePatterns patterns, VariableStore store, long seq) {
		this.noPersist = patterns;
		compact(store, seq, true);
	}

	@Override
	public synchronized void flush() {
		if (out == null || !dirty)
			return;
		try {
			out.flush();
			dirty = false;
			lastFlush = System.currentTimeMillis();
		} catch (IOException e) {
			lostWrites = true;
			log.error("could not flush " + file.getName(), e);
		}
	}

	@Override
	public boolean mayBeMissingKeys() {
		return mayBeMissingKeys;
	}

	@Override
	public long lastCompaction() {
		return lastCompaction;
	}

	@Override
	public long lastFlush() {
		return lastFlush;
	}

	@Override
	public synchronized long compactThreshold(long liveKeys) {
		return Math.max(MIN_LINES_BEFORE_COMPACT, (long) (compactRatio * Math.max(liveKeys, 1)));
	}

	@Override
	public synchronized File backup() throws IOException {
		flush();
		if (!file.isFile())
			throw new IOException(file.getName() + " does not exist yet, so there is nothing to copy");

		File parent = file.getParentFile();
		File folder = parent == null ? new File(BACKUP_FOLDER) : new File(parent, BACKUP_FOLDER);
		if (!folder.isDirectory() && !folder.mkdirs())
			throw new IOException("could not create " + folder);

		File target = new File(folder, stamped());
		Files.copy(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
		log.info("backed up " + file.getName() + " to " + BACKUP_FOLDER + "/" + target.getName());
		return target;
	}

	private String stamped() {
		String name = file.getName();
		int dot = name.lastIndexOf('.');
		String base = dot < 0 ? name : name.substring(0, dot);
		String extension = dot < 0 ? "" : name.substring(dot);
		return base + "-" + STAMP.format(LocalDateTime.now()) + extension;
	}

	@Override
	public synchronized void compact(VariableStore store, long seq) {
		compact(store, seq, false);
	}

	@Override
	public synchronized long bytes() {
		return file.length();
	}

	@Override
	public synchronized long dataLines() {
		return dataLines;
	}

	@Override
	public synchronized void maybeCompact(VariableStore store, long seq) {
		if (dataLines > compactThreshold(store.size()))
			compact(store, seq, false);
	}

	private synchronized void scrub(VariableStore store, long seq) {
		compact(store, seq, true);
	}

	private synchronized void compact(VariableStore store, long seq, boolean scrubBackup) {
		List<Map.Entry<String, VariableEntry>> live = new ArrayList<>(store.entries());
		live.removeIf(entry -> noPersist.matches(entry.getKey()));

		try {
			flush();

			try (FileOutputStream raw = new FileOutputStream(temp);
					Writer writer = new BufferedWriter(new OutputStreamWriter(raw, StandardCharsets.UTF_8))) {
				writer.write(WARNING + HEADER + seq + "\n");
				for (Map.Entry<String, VariableEntry> entry : live) {
					VariableEntry variable = entry.getValue();
					writer.write(CsvLine.format(variable.seq, entry.getKey(), variable.type,
							variable.value, variable.display) + "\n");
				}
				writer.flush();
				raw.getFD().sync();
			}

			if (out != null) {
				out.close();
				out = null;
			}

			if (file.isFile())
				Files.move(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
			Files.move(temp.toPath(), file.toPath(),
					StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);

			if (scrubBackup && file.isFile())
				Files.copy(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);

			long before = dataLines;
			out = new BufferedWriter(new OutputStreamWriter(
					new FileOutputStream(file, true), StandardCharsets.UTF_8));
			dataLines = live.size();
			dirty = false;
			lostWrites = false;
			lastCompaction = System.currentTimeMillis();

			log.info("compacted " + file.getName() + ": " + before + " lines -> " + dataLines);
		} catch (IOException e) {
			log.error("compaction of " + file.getName() + " failed, carrying on with the existing log", e);
			if (out == null) {
				try {
					out = new BufferedWriter(new OutputStreamWriter(
							new FileOutputStream(file, true), StandardCharsets.UTF_8));
				} catch (IOException reopen) {
					log.error("could not reopen " + file.getName() + " either - changes are no longer "
							+ "being persisted", reopen);
				}
			}
		}
	}

	@Override
	public synchronized void close() {
		if (out == null)
			return;
		try {
			if (!lostWrites)
				out.write(CLOSED);
			out.close();
		} catch (IOException e) {
			log.error("could not close " + file.getName(), e);
		}
		out = null;
	}


}
