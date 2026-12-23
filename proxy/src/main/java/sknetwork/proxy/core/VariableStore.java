package sknetwork.proxy.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import sknetwork.common.VariableEntry;
import sknetwork.common.VariableName;

final class VariableStore {

	/** Sorted, so clearing a list finds it instead of reading every variable on the network. */
	private final ConcurrentNavigableMap<String, VariableEntry> variables = new ConcurrentSkipListMap<>();

	void set(String name, String type, byte[] value, String display, long seq) {
		variables.put(name, new VariableEntry(type, value, display, seq));
	}

	boolean delete(String name) {
		if (!VariableName.isTree(name))
			return variables.remove(name) != null;

		return VariableName.removeTree(variables.keySet(), VariableName.treeBase(name));
	}

	VariableEntry get(String name) {
		return variables.get(name);
	}

	int size() {
		return variables.size();
	}

	List<Map.Entry<String, VariableEntry>> entries() {
		return new ArrayList<>(variables.entrySet());
	}

	List<Map.Entry<String, VariableEntry>> matching(String glob) {
		Pattern pattern = NamePatterns.compile(glob);
		return variables.entrySet().stream()
				.filter(entry -> pattern.matcher(entry.getKey()).matches())
				.collect(Collectors.toList());
	}



}
