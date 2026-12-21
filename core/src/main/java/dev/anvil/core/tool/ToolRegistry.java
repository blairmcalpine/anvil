package dev.anvil.core.tool;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Thread-safe central registry of tools available to the agent loop.
 */
public final class ToolRegistry {

	private final Map<String, Tool> tools = new LinkedHashMap<>();

	public synchronized ToolRegistry register(Tool tool) {
		Objects.requireNonNull(tool, "tool must not be null");
		String name = Objects.requireNonNull(tool.name(), "tool.name() must not be null");
		if (name.isBlank()) {
			throw new IllegalArgumentException("Tool name must not be blank");
		}
		if (tools.containsKey(name)) {
			throw new IllegalArgumentException("Duplicate tool name: " + name);
		}
		tools.put(name, tool);
		return this;
	}

	public synchronized Optional<Tool> get(String name) {
		if (name == null) {
			return Optional.empty();
		}
		return Optional.ofNullable(tools.get(name));
	}

	public synchronized List<Tool> all() {
		return List.copyOf(tools.values());
	}

	public synchronized List<ToolSpec> specs() {
		List<ToolSpec> specs = new ArrayList<>(tools.size());
		for (Tool tool : tools.values()) {
			specs.add(new ToolSpec(tool.name(), tool.description(), tool.parametersSchema()));
		}
		return List.copyOf(specs);
	}

	public record ToolSpec(String name, String description, JsonObject parametersSchema) {
		public ToolSpec {
			Objects.requireNonNull(name, "name must not be null");
			description = description == null ? "" : description;
			parametersSchema = parametersSchema == null ? defaultSchema() : parametersSchema.deepCopy();
		}

		@Override
		public JsonObject parametersSchema() {
			return parametersSchema.deepCopy();
		}

		private static JsonObject defaultSchema() {
			JsonObject obj = new JsonObject();
			obj.addProperty("type", "object");
			obj.add("properties", new JsonObject());
			return obj;
		}
	}
}
