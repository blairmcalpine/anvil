package dev.anvil.core.permission;

import com.google.gson.JsonObject;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * Maps each {@link PermissionKind} to ALLOW / ASK / DENY.
 * When a kind is set to ASK, an {@link ApprovalHandler} decides whether to approve the call.
 */
public final class PermissionPolicy {

	@FunctionalInterface
	public interface ApprovalHandler {
		boolean approve(PermissionKind kind, String toolName, JsonObject arguments);
	}

	private final Map<PermissionKind, PermissionDecision> rules;
	private final ApprovalHandler approvalHandler;

	public PermissionPolicy(Map<PermissionKind, PermissionDecision> rules, ApprovalHandler approvalHandler) {
		this.rules = new EnumMap<>(PermissionKind.class);
		if (rules != null) {
			rules.forEach((kind, decision) -> {
				if (kind != null && decision != null) {
					this.rules.put(kind, decision);
				}
			});
		}
		this.approvalHandler = approvalHandler != null ? approvalHandler : (kind, tool, args) -> false;
	}

	/**
	 * Sensible default: reads and world actions are allowed; chat and commands ask first.
	 */
	public static PermissionPolicy safeDefaults(ApprovalHandler approvalHandler) {
		Map<PermissionKind, PermissionDecision> defaults = new EnumMap<>(PermissionKind.class);
		defaults.put(PermissionKind.READ, PermissionDecision.ALLOW);
		defaults.put(PermissionKind.WORLD_ACTION, PermissionDecision.ALLOW);
		defaults.put(PermissionKind.CHAT, PermissionDecision.ASK);
		defaults.put(PermissionKind.COMMAND, PermissionDecision.ASK);
		return new PermissionPolicy(defaults, approvalHandler);
	}

	/**
	 * Allows every tool call without prompting (useful for trusted single-player sandboxes).
	 */
	public static PermissionPolicy allowAll() {
		Map<PermissionKind, PermissionDecision> rules = new EnumMap<>(PermissionKind.class);
		for (PermissionKind kind : PermissionKind.values()) {
			rules.put(kind, PermissionDecision.ALLOW);
		}
		return new PermissionPolicy(rules, (k, t, a) -> true);
	}

	public synchronized PermissionDecision decisionFor(PermissionKind kind) {
		Objects.requireNonNull(kind, "kind must not be null");
		return rules.getOrDefault(kind, PermissionDecision.ASK);
	}

	public synchronized void setRule(PermissionKind kind, PermissionDecision decision) {
		Objects.requireNonNull(kind, "kind must not be null");
		Objects.requireNonNull(decision, "decision must not be null");
		rules.put(kind, decision);
	}

	public boolean isPermitted(PermissionKind kind, String toolName, JsonObject arguments) {
		Objects.requireNonNull(kind, "kind must not be null");
		Objects.requireNonNull(toolName, "toolName must not be null");
		JsonObject safeArgs = arguments == null ? new JsonObject() : arguments.deepCopy();
		return switch (decisionFor(kind)) {
			case ALLOW -> true;
			case DENY -> false;
			case ASK -> approvalHandler.approve(kind, toolName, safeArgs);
		};
	}
}
