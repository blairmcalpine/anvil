package dev.anvil.mod.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Shared JSON schema builders and strict argument parsers for Minecraft tools.
 */
final class ToolSupport {

	private ToolSupport() {}

	static JsonObject property(String type, String description) {
		JsonObject prop = new JsonObject();
		prop.addProperty("type", type);
		prop.addProperty("description", description);
		return prop;
	}

	static JsonObject objectSchema(JsonObject properties, String... requiredFields) {
		JsonObject schema = new JsonObject();
		schema.addProperty("type", "object");
		schema.add("properties", properties);
		if (requiredFields.length > 0) {
			JsonArray required = new JsonArray();
			for (String field : requiredFields) {
				required.add(field);
			}
			schema.add("required", required);
		}
		return schema;
	}

	static String requireNonBlankString(JsonObject args, String field) {
		if (args == null || !args.has(field) || args.get(field).isJsonNull()) {
			throw new IllegalArgumentException("Missing required string argument: '" + field + "'");
		}
		JsonElement elem = args.get(field);
		if (!elem.isJsonPrimitive()) {
			throw new IllegalArgumentException("Argument '" + field + "' must be a string");
		}
		String value = elem.getAsString().trim();
		if (value.isEmpty()) {
			throw new IllegalArgumentException("Argument '" + field + "' must not be blank");
		}
		return value;
	}

	static String optionalString(JsonObject args, String field, String defaultValue) {
		if (args == null || !args.has(field) || args.get(field).isJsonNull()) {
			return defaultValue;
		}
		JsonElement elem = args.get(field);
		if (!elem.isJsonPrimitive()) {
			throw new IllegalArgumentException("Argument '" + field + "' must be a string");
		}
		return elem.getAsString().trim();
	}

	static double requireFiniteDouble(JsonObject args, String field) {
		if (args == null || !args.has(field) || args.get(field).isJsonNull()) {
			throw new IllegalArgumentException("Missing required numeric argument: '" + field + "'");
		}
		JsonElement elem = args.get(field);
		if (!elem.isJsonPrimitive()) {
			throw new IllegalArgumentException("Argument '" + field + "' must be a number");
		}
		try {
			double value = elem.getAsDouble();
			if (!Double.isFinite(value)) {
				throw new IllegalArgumentException("Argument '" + field + "' must be finite");
			}
			return value;
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Argument '" + field + "' must be a valid number", e);
		}
	}

	static int requireInt(JsonObject args, String field) {
		if (args == null || !args.has(field) || args.get(field).isJsonNull()) {
			throw new IllegalArgumentException("Missing required integer argument: '" + field + "'");
		}
		JsonElement elem = args.get(field);
		if (!elem.isJsonPrimitive()) {
			throw new IllegalArgumentException("Argument '" + field + "' must be an integer");
		}
		try {
			return elem.getAsInt();
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Argument '" + field + "' must be a valid integer", e);
		}
	}

	static int optionalInt(JsonObject args, String field, int defaultValue, int min, int max) {
		if (args == null || !args.has(field) || args.get(field).isJsonNull()) {
			return defaultValue;
		}
		JsonElement elem = args.get(field);
		if (!elem.isJsonPrimitive()) {
			throw new IllegalArgumentException("Argument '" + field + "' must be an integer");
		}
		try {
			int value = elem.getAsInt();
			return Math.max(min, Math.min(max, value));
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Argument '" + field + "' must be a valid integer", e);
		}
	}

	static double round2(double value) {
		return Math.round(value * 100.0) / 100.0;
	}

	static String shortId(String fullId) {
		return fullId.startsWith("minecraft:") ? fullId.substring("minecraft:".length()) : fullId;
	}

	static void rejectNewlines(String value, String field) {
		if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
			throw new IllegalArgumentException("Argument '" + field + "' must not contain newlines");
		}
	}

	static String stripLeadingSlash(String raw) {
		String trimmed = raw.trim();
		return trimmed.startsWith("/") ? trimmed.substring(1).trim() : trimmed;
	}

	static long checkedBoxVolume(int x1, int y1, int z1, int x2, int y2, int z2, long maxVolume) {
		long sx = Math.abs((long) x2 - x1) + 1;
		long sy = Math.abs((long) y2 - y1) + 1;
		long sz = Math.abs((long) z2 - z1) + 1;
		if (sx > maxVolume || sy > maxVolume || sz > maxVolume) {
			throw new IllegalArgumentException("Region dimensions exceed max volume " + maxVolume + ".");
		}
		try {
			long volume = Math.multiplyExact(Math.multiplyExact(sx, sy), sz);
			if (volume > maxVolume) {
				throw new IllegalArgumentException("Region volume " + volume + " exceeds max " + maxVolume + ".");
			}
			return volume;
		} catch (ArithmeticException e) {
			throw new IllegalArgumentException("Region volume exceeds max " + maxVolume + ".", e);
		}
	}
}
