package sknetwork.common;

import java.util.NavigableMap;
import java.util.NavigableSet;

/**
 * The only Skript naming rule either half understands: {@code ::} separates a
 * hierarchy, so {@code x::*} means everything beneath x. Not x itself: Skript keeps
 * {@code {x}} when a script deletes {@code {x::*}}, and so does every server.
 */
public final class VariableName {


	public static final String SEPARATOR = "::";
	public static final String TREE_SUFFIX = SEPARATOR + "*";

	/** Sorts just past every name that starts with a separator, since ';' is the character after ':'. */
	private static final String AFTER_SEPARATOR = ":;";

	public static boolean isTree(String name) {
		return name.endsWith(TREE_SUFFIX);
	}

	public static String treeBase(String name) {
		return isTree(name) ? name.substring(0, name.length() - TREE_SUFFIX.length()) : name;
	}

	/**
	 * @param base a {@link #treeBase(String)}. An empty one is an ordinary list whose own
	 *             name is empty, which is how Skript sees it. It used to mean everything, so
	 *             {@code delete {?::*}} in one script emptied the whole network.
	 */
	public static boolean inTree(String name, String base) {
		return name.startsWith(base + SEPARATOR);
	}

	/**
	 * Removes every name {@link #inTree} would match. Sorted names keep a tree in one
	 * run, so this costs what the tree holds and not what the network holds: testing
	 * each name instead froze every server for tens of milliseconds per cleared list.
	 *
	 * @param base a {@link #treeBase(String)}
	 * @return whether anything was removed
	 */
	public static boolean removeTree(NavigableSet<String> names, String base) {
		NavigableSet<String> beneath = names.subSet(base + SEPARATOR, true, base + AFTER_SEPARATOR, false);
		if (beneath.isEmpty())
			return false;
		beneath.clear();
		return true;
	}

	/** Everything {@link #inTree} would match, as a view of the map. */
	public static <V> NavigableMap<String, V> beneath(NavigableMap<String, V> variables, String base) {
		return variables.subMap(base + SEPARATOR, true, base + AFTER_SEPARATOR, false);
	}

	private VariableName() {
	}
}
