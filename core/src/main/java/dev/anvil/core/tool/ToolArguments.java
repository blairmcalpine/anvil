package dev.anvil.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSyntaxException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Checks a call against the tool's JSON Schema before it runs, after repairing the slips models make:
 * numbers and booleans sent as strings, objects and arrays sent as JSON text, a lone value where a list
 * belongs, and {@code null} for an optional field. The repairs follow opencode's tool-input-repair.
 *
 * <p>Only {@code type}, {@code properties}, {@code required}, and {@code items} are read, which is all
 * Anvil's tools declare. Anything else is left to the tool.
 */
public final class ToolArguments {

	private ToolArguments() {}

	/** @param error what the model has to fix, or empty if {@code arguments} can be run */
	public record Checked(JsonObject arguments, String error) {}

	public static Checked check(String toolName, JsonObject arguments, JsonObject schema) {
		List<String> problems = new ArrayList<>();
		JsonElement repaired = repair(arguments, schema, "", problems);
		JsonObject result = repaired.isJsonObject() ? repaired.getAsJsonObject() : arguments;
		String error = problems.isEmpty()
				? ""
				: "Invalid arguments for tool '" + toolName + "': " + String.join("; ", problems)
						+ ". Fix them and call it again.";
		return new Checked(result, error);
	}

	private static JsonElement repair(JsonElement value, JsonObject schema, String path, List<String> problems) {
		if (schema == null || !schema.has("type") || !schema.get("type").isJsonPrimitive()) {
			// Includes unions and untyped fields, which pass through unchecked.
			return value;
		}
		String type = schema.get("type").getAsString();
		JsonElement result = switch (type) {
			case "object" -> repairObject(value, schema, path, problems);
			case "array" -> repairArray(value, schema, path, problems);
			case "integer", "number" -> asNumber(value);
			case "boolean" -> asBoolean(value);
			case "string" -> value.isJsonPrimitive() ? new JsonPrimitive(value.getAsString()) : null;
			default -> value;
		};
		if (result == null) {
			problems.add("'" + (path.isEmpty() ? "arguments" : path) + "' must be of type " + type);
			return value;
		}
		return result;
	}

	private static JsonElement repairObject(JsonElement value, JsonObject schema, String path, List<String> problems) {
		JsonElement parsed = parsedText(value);
		if (!parsed.isJsonObject()) {
			return null;
		}
		JsonObject object = parsed.getAsJsonObject().deepCopy();
		JsonArray required = schema.get("required") instanceof JsonArray names ? names : new JsonArray();
		JsonObject properties = schema.get("properties") instanceof JsonObject fields ? fields : new JsonObject();
		for (Map.Entry<String, JsonElement> property : properties.entrySet()) {
			String name = property.getKey();
			if (object.has(name) && object.get(name).isJsonNull()) {
				object.remove(name);
			}
			if (object.has(name)) {
				JsonObject field = property.getValue() instanceof JsonObject declared ? declared : null;
				object.add(name, repair(object.get(name), field, join(path, name), problems));
			}
		}
		for (JsonElement name : required) {
			if (!object.has(name.getAsString())) {
				problems.add("missing required '" + join(path, name.getAsString()) + "'");
			}
		}
		return object;
	}

	private static JsonElement repairArray(JsonElement value, JsonObject schema, String path, List<String> problems) {
		JsonElement parsed = parsedText(value);
		JsonObject items = schema.get("items") instanceof JsonObject declared ? declared : null;
		if (!parsed.isJsonArray()) {
			// A lone value stands for a list of one, if it is the right kind of value.
			List<String> itemProblems = new ArrayList<>();
			JsonElement item = repair(parsed, items, path, itemProblems);
			if (items == null || !itemProblems.isEmpty()) {
				return null;
			}
			JsonArray single = new JsonArray();
			single.add(item);
			return single;
		}
		JsonArray array = new JsonArray();
		int index = 0;
		for (JsonElement item : parsed.getAsJsonArray()) {
			// One bad element is enough to report; a long voxel list would otherwise list thousands.
			array.add(problems.isEmpty() ? repair(item, items, path + "[" + index + "]", problems) : item);
			index++;
		}
		return array;
	}

	/** The object or array inside a string holding JSON, or {@code value} unchanged. */
	private static JsonElement parsedText(JsonElement value) {
		if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
			try {
				JsonElement parsed = JsonParser.parseString(value.getAsString());
				if (parsed.isJsonObject() || parsed.isJsonArray()) {
					return parsed;
				}
			} catch (JsonSyntaxException e) {
				// Not JSON after all.
			}
		}
		return value;
	}

	private static JsonElement asNumber(JsonElement value) {
		if (!value.isJsonPrimitive() || value.getAsJsonPrimitive().isBoolean()) {
			return null;
		}
		if (value.getAsJsonPrimitive().isNumber()) {
			return value;
		}
		try {
			return new JsonPrimitive(new BigDecimal(value.getAsString().trim()));
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static JsonElement asBoolean(JsonElement value) {
		if (!value.isJsonPrimitive()) {
			return null;
		}
		if (value.getAsJsonPrimitive().isBoolean()) {
			return value;
		}
		return switch (value.getAsString()) {
			case "true" -> new JsonPrimitive(true);
			case "false" -> new JsonPrimitive(false);
			default -> null;
		};
	}

	private static String join(String path, String name) {
		return path.isEmpty() ? name : path + "." + name;
	}
}
