package dev.anvil.mod.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/** Tool arguments and results as indented {@code key: value} lines instead of raw JSON. */
public final class ReadableJson {

	/** Keep every item, for arguments the player may be asked to approve. */
	public static final int ALL_ITEMS = Integer.MAX_VALUE;

	private static final String INDENT = "  ";

	private ReadableJson() {}

	/** {@code text} reformatted if it is a JSON object or array, otherwise unchanged. */
	public static String format(String text, int maxItems) {
		String trimmed = text == null ? "" : text.strip();
		if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
			return trimmed;
		}
		try {
			return format(JsonParser.parseString(trimmed), maxItems);
		} catch (JsonParseException e) {
			// Clipped output is no longer valid JSON.
			return trimmed;
		}
	}

	public static String format(JsonElement json, int maxItems) {
		List<String> lines = new ArrayList<>();
		if (json.isJsonObject()) {
			appendObject(lines, "", json.getAsJsonObject(), maxItems);
		} else if (json.isJsonArray()) {
			appendItems(lines, "", json.getAsJsonArray(), maxItems);
		} else {
			lines.add(scalar(json));
		}
		return String.join("\n", lines);
	}

	private static void appendObject(List<String> lines, String indent, JsonObject object, int maxItems) {
		for (Map.Entry<String, JsonElement> field : object.entrySet()) {
			JsonElement value = field.getValue();
			String label = indent + field.getKey() + ":";
			if (value.isJsonObject() && !value.getAsJsonObject().isEmpty()) {
				lines.add(label);
				appendObject(lines, indent + INDENT, value.getAsJsonObject(), maxItems);
			} else if (value.isJsonArray() && !fitsOneLine(value.getAsJsonArray())) {
				lines.add(label);
				appendItems(lines, indent + INDENT, value.getAsJsonArray(), maxItems);
			} else if (value.isJsonArray()) {
				lines.add(label + " " + inline(value.getAsJsonArray(), maxItems));
			} else if (isMultiline(value)) {
				lines.add(label);
				value.getAsString().lines().forEach(line -> lines.add(indent + INDENT + line));
			} else {
				lines.add(label + " " + scalar(value));
			}
		}
	}

	private static void appendItems(List<String> lines, String indent, JsonArray array, int maxItems) {
		int shown = Math.min(maxItems, array.size());
		for (int i = 0; i < shown; i++) {
			JsonElement item = array.get(i);
			if (item.isJsonObject()) {
				lines.add(indent + "- " + flat(item.getAsJsonObject()));
			} else if (item.isJsonArray()) {
				lines.add(indent + "- " + inline(item.getAsJsonArray(), maxItems));
			} else {
				lines.add(indent + "- " + scalar(item));
			}
		}
		if (shown < array.size()) {
			lines.add(indent + "… +" + (array.size() - shown) + " more");
		}
	}

	/** Numbers and single words read well side by side; commands and objects do not. */
	private static boolean fitsOneLine(JsonArray array) {
		for (JsonElement item : array) {
			if (!item.isJsonPrimitive() || item.getAsString().indexOf(' ') >= 0) {
				return false;
			}
		}
		return true;
	}

	private static String inline(JsonArray array, int maxItems) {
		StringJoiner out = new StringJoiner(", ", "[", "]");
		int shown = Math.min(maxItems, array.size());
		for (int i = 0; i < shown; i++) {
			out.add(scalar(array.get(i)));
		}
		if (shown < array.size()) {
			out.add("… +" + (array.size() - shown) + " more");
		}
		return out.toString();
	}

	private static String flat(JsonObject object) {
		StringJoiner out = new StringJoiner("  ");
		object.entrySet().forEach(field -> out.add(field.getKey() + "=" + scalar(field.getValue())));
		return out.toString();
	}

	private static boolean isMultiline(JsonElement value) {
		return value.isJsonPrimitive() && value.getAsString().indexOf('\n') >= 0;
	}

	private static String scalar(JsonElement value) {
		return value.isJsonPrimitive() ? value.getAsString() : value.toString();
	}
}
