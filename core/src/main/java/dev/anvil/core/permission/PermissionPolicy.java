package dev.anvil.core.permission;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Decides whether a tool call may run. Each {@link PermissionKind} has a default, and
 * {@link PermissionRule}s narrow it per tool and command type. The last matching rule wins, except
 * that a DENY, from a rule or the kind, always wins.
 */
public final class PermissionPolicy {

	@FunctionalInterface
	public interface ApprovalHandler {
		boolean approve(PermissionKind kind, String toolName, JsonObject arguments);

		/**
		 * The full answer, for handlers that offer "Always" or let the player say why not.
		 *
		 * @param always the rules that answering "Always" would add, empty if it must not be offered
		 */
		default Reply reply(
				PermissionKind kind, String toolName, JsonObject arguments, List<PermissionRule> always) {
			return new Reply(approve(kind, toolName, arguments), "");
		}
	}

	/** @param reason what the player said when declining, or {@code ""} */
	public record Reply(boolean allowed, String reason) {
		public Reply {
			reason = reason == null ? "" : reason.strip();
		}
	}

	/** @param message the tool result to give the model when not allowed */
	public record Verdict(boolean allowed, String message) {}

	/** @param always the ALLOW rules that would stop this call from asking again */
	public record Evaluation(PermissionDecision decision, List<PermissionRule> always) {}

	private final Map<PermissionKind, PermissionDecision> kinds;
	private final List<PermissionRule> rules;
	private final ApprovalHandler approvalHandler;

	public PermissionPolicy(Map<PermissionKind, PermissionDecision> kinds, ApprovalHandler approvalHandler) {
		this(kinds, List.of(), approvalHandler);
	}

	public PermissionPolicy(
			Map<PermissionKind, PermissionDecision> kinds,
			List<PermissionRule> rules,
			ApprovalHandler approvalHandler
	) {
		this.kinds = new EnumMap<>(PermissionKind.class);
		if (kinds != null) {
			kinds.forEach((kind, decision) -> {
				if (kind != null && decision != null) {
					this.kinds.put(kind, decision);
				}
			});
		}
		this.rules = new ArrayList<>(rules == null ? List.of() : rules);
		this.approvalHandler = approvalHandler != null ? approvalHandler : (kind, tool, args) -> false;
	}

	/**
	 * Sensible default: only reads are allowed without asking.
	 */
	public static PermissionPolicy safeDefaults(ApprovalHandler approvalHandler) {
		Map<PermissionKind, PermissionDecision> defaults = new EnumMap<>(PermissionKind.class);
		defaults.put(PermissionKind.READ, PermissionDecision.ALLOW);
		defaults.put(PermissionKind.WORLD_ACTION, PermissionDecision.ASK);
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
		return kinds.getOrDefault(kind, PermissionDecision.ASK);
	}

	public synchronized void setRule(PermissionKind kind, PermissionDecision decision) {
		Objects.requireNonNull(kind, "kind must not be null");
		Objects.requireNonNull(decision, "decision must not be null");
		kinds.put(kind, decision);
	}

	public synchronized void addRules(List<PermissionRule> added) {
		rules.addAll(added);
	}

	public synchronized Evaluation evaluate(PermissionKind kind, String toolName, JsonObject arguments) {
		PermissionDecision base = decisionFor(kind);
		Set<String> resources = new LinkedHashSet<>();
		boolean certain = true;
		if (toolName.equals(PermissionRule.COMMANDS_TOOL)) {
			certain = scanCommands(arguments, resources);
		} else {
			resources.add("*");
		}

		boolean deny = base == PermissionDecision.DENY;
		boolean ask = false;
		List<PermissionRule> always = new ArrayList<>();
		for (String resource : resources) {
			PermissionDecision effect = base;
			for (PermissionRule rule : rules) {
				if (rule.matches(toolName, resource)) {
					deny |= rule.decision() == PermissionDecision.DENY;
					effect = rule.decision();
				}
			}
			if (effect == PermissionDecision.ASK) {
				ask = true;
				always.add(new PermissionRule(toolName, resource, PermissionDecision.ALLOW));
			}
		}
		if (deny) {
			return new Evaluation(PermissionDecision.DENY, List.of());
		}
		if (!certain) {
			// No remembered ALLOW can vouch for this, and a command with a stricter rule might be hiding in it.
			boolean restricted = rules.stream()
					.anyMatch(r -> r.decision() != PermissionDecision.ALLOW && r.appliesTo(toolName));
			boolean mustAsk = base != PermissionDecision.ALLOW || ask || restricted;
			return new Evaluation(mustAsk ? PermissionDecision.ASK : PermissionDecision.ALLOW, List.of());
		}
		return ask
				? new Evaluation(PermissionDecision.ASK, List.copyOf(always))
				: new Evaluation(PermissionDecision.ALLOW, List.of());
	}

	public boolean isPermitted(PermissionKind kind, String toolName, JsonObject arguments) {
		return check(kind, toolName, arguments).allowed();
	}

	/** Decides a call, prompting the player if the rules say to ask. */
	public Verdict check(PermissionKind kind, String toolName, JsonObject arguments) {
		Objects.requireNonNull(kind, "kind must not be null");
		Objects.requireNonNull(toolName, "toolName must not be null");
		JsonObject safeArgs = arguments == null ? new JsonObject() : arguments.deepCopy();
		Evaluation evaluation = evaluate(kind, toolName, safeArgs);
		Reply reply = switch (evaluation.decision()) {
			case ALLOW -> new Reply(true, "");
			case DENY -> new Reply(false, "");
			case ASK -> approvalHandler.reply(kind, toolName, safeArgs, evaluation.always());
		};
		if (reply.allowed()) {
			return new Verdict(true, "");
		}
		return new Verdict(false, reply.reason().isEmpty()
				? "Permission denied for tool '" + toolName + "' (category: " + kind + ")."
				: "The player declined this " + toolName + " call and said: " + reply.reason());
	}

	/** Collects the command types in a batch. Returns whether that is everything it can run. */
	private static boolean scanCommands(JsonObject arguments, Set<String> types) {
		JsonElement commands = arguments == null ? null : arguments.get("commands");
		if (commands == null || !commands.isJsonArray()) {
			return false;
		}
		boolean certain = true;
		for (JsonElement command : commands.getAsJsonArray()) {
			if (!command.isJsonPrimitive()) {
				certain = false;
				continue;
			}
			CommandScanner.Scan scan = CommandScanner.scan(command.getAsString());
			types.addAll(scan.types());
			certain &= scan.certain();
		}
		return certain;
	}
}
