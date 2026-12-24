package dev.anvil.core.permission;

/**
 * Risk category for a tool invocation (inspired by opencode's permission tiers).
 */
public enum PermissionKind {
	/** Read-only world/player inspection. Safe to allow by default. */
	READ,
	/** Structured block edits with bounded regions, such as fill_box and build_blueprint. */
	WORLD_ACTION,
	/** Sending chat messages visible to other players. */
	CHAT,
	/** Running slash commands such as /setblock, /give, /tp, /gamemode. */
	COMMAND
}
