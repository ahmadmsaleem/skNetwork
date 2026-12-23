package sknetwork.proxy.core;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import sknetwork.common.VariableName;

/**
 * The log's line format.
 *
 * 1041, coins::a1b2c3, long, 0000000000000064, 100
 * 1043, gone, , ,
 * 1044, party::5::*, , , list
 *
 * The last two are delete tombstones: empty type, empty value.
 * The fifth field is how the writing backend rendered the value, so /sknetproxy dump
 * has something to print. A v1 line has four fields and no display, which reads
 * back as null.
 */
final class CsvLine {

	/**
	 * Marks the tombstone of a list that left the variable it is named after alone. Up to
	 * 1.2.0 that one was deleted too, and a script that then deleted it as well left no line
	 * behind, so reading an old line the new way would bring deleted variables back.
	 */
	static final String LIST_ONLY = "list";

	static String format(long seq, String name, String type, byte[] value, String display) {
		if (value == null)
			return seq + ", " + quote(name) + ", , , " + (VariableName.isTree(name) ? LIST_ONLY : "");
		return seq + ", " + quote(name) + ", " + quote(type) + ", "
				+ HexFormat.of().formatHex(value) + ", " + quote(display);
	}

	static String quote(String value) {
		if (value == null)
			return "";
		if (!needsQuoting(value))
			return value;
		return '"' + escape(value) + '"';
	}

	/** Every field of every write comes through here, so it reads characters and not a pattern. */
	private static boolean needsQuoting(String value) {
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			// anything up to a space, because split() trims all of it from a bare field
			if (c <= ' ' || c == ',' || c == '"' || c == '#' || c == '\\')
				return true;
		}
		return false;
	}

	private static String escape(String value) {
		return value.replace("\\", "\\\\")
				.replace("\"", "\"\"")
				.replace("\r", "\\r")
				.replace("\n", "\\n");
	}
	/** @return the fields, or null if the line will not parse */
	static String[] split(String line) {
		List<String> fields = new ArrayList<>(4);
		StringBuilder field = new StringBuilder();
		boolean quoted = false;
		boolean wasQuoted = false;

		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);

			if (quoted) {
				if (c == '\\' && i + 1 < line.length()) {
					char next = line.charAt(++i);
					field.append(switch (next) {
						case 'n' -> '\n';
						case 'r' -> '\r';
						case '\\' -> '\\';
						default -> next;
					});
				} else if (c != '"') {
					field.append(c);
				} else if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
					field.append('"');
					i++;
				} else {
					quoted = false;
				}
				continue;
			}

			if (c == ',') {
				fields.add(wasQuoted ? field.toString() : field.toString().trim());
				field.setLength(0);
				wasQuoted = false;
			} else if (c == '"' && field.toString().isBlank()) {
				field.setLength(0);
				quoted = true;
				wasQuoted = true;
			} else if (wasQuoted && Character.isWhitespace(c)) {
			} else {
				field.append(c);
			}
		}

		if (quoted)
			return null; // unterminated quote, so the line was cut off mid write
		fields.add(wasQuoted ? field.toString() : field.toString().trim());
		return fields.toArray(new String[0]);
	}
	private CsvLine() {
	}
}
