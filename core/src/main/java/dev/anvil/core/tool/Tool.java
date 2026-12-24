package dev.anvil.core.tool;

import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;

/**
 * A single capability exposed to the LLM.
 * Keep tool descriptions crisp and outputs bounded (like pi's tool design).
 */
public interface Tool {

	/** Unique snake_case identifier, e.g. "get_player_state" or "run_command". */
	String name();

	/** Short, action-oriented description explaining when and how to use this tool. */
	String description();

	/** JSON Schema object describing the tool's input arguments. */
	JsonObject parametersSchema();

	/** Risk tier used by {@link dev.anvil.core.permission.PermissionPolicy}. */
	PermissionKind permissionKind();

	/** How much output reaches the model. Override for tools whose useful output is larger or ends with it. */
	default OutputLimit outputLimit() {
		return OutputLimit.DEFAULT;
	}

	/** Execute the tool with validated/parsed JSON arguments. */
	ToolResult execute(JsonObject arguments, ToolContext context);
}
