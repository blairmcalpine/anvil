package dev.anvil.core.agent;

import dev.anvil.core.tool.ToolResult;

import java.util.Objects;

/**
 * Runtime guardrails and tuning knobs for the agent loop.
 *
 * @param contextTokenBudget how large a whole request may grow, system prompt and tools included
 * @param keepRecentTokens how much recent conversation compaction keeps verbatim; 0 derives it from the budget
 */
public record AgentConfig(
		String systemPrompt,
		int maxSteps,
		int maxToolOutputChars,
		int contextTokenBudget,
		int keepRecentTokens,
		int maxOutputTokens,
		RetryPolicy retryPolicy,
		int maxRetainedImages,
		int doomLoopThreshold,
		boolean llmCompaction,
		long compactionTimeoutMs
) {
	public static final int DEFAULT_MAX_OUTPUT_TOKENS = 32_768;
	public static final int DEFAULT_MAX_RETAINED_IMAGES = 2;
	public static final int DEFAULT_DOOM_LOOP_THRESHOLD = 3;
	public static final long DEFAULT_COMPACTION_TIMEOUT_MS = 60_000;
	/** A build takes many steps: survey, place, render, fix, render again. */
	public static final int DEFAULT_MAX_STEPS = 50;

	public static final String DEFAULT_SYSTEM_PROMPT = """
			You are Anvil, an AI collaborator operating alongside a Minecraft player.
			You do NOT hijack the player's camera, hotbar, or movement keys.
			- Perception & grounding: before placing a structure, call find_ground on the footprint to
			measure min/max/median/mode surface Y and slope, and pick a flush floorY. Use render_region
			to view any loaded area as a 2x2 contact sheet (presets: 'overview', 'elevations', 'corners';
			supports cutY cutaway, hide globs, highlight boxes, and skirt terrain padding). Use
			render_camera for perspective close-ups from any angle. Use get_block_at or get_player_state
			for exact point coordinates and block states, and read_region when you need exact block states
			across a box (or to copy/edit blocks verbatim with write_region).
			- Craftsmanship: use cohesive material sets and avoid plain flat
			boxes. Give buildings odd widths when possible, a stone/cobble foundation plinth, log corner
			pillars, recessed windows with depth, roof overhangs with trim, textured palettes (mix 2-3
			complementary blocks), and lighting (lanterns/torches).
			- Building: prefer build_blueprint so stairs, roofs, and
			paired doors are oriented deterministically.
			- Self-critique loop: follow find_ground -> build_blueprint ->
			render_region (overview + cutaway + highlight defects) -> targeted render_camera close-up ->
			fix the worst fault -> re-verify until the build looks well-grounded.
			- Command and build tools return command output and errors directly; check them for failures.
			Use get_recent_chat only for player chat, or for command feedback when a result says output
			could not be captured (remote server).
			- Never fabricate world state; verify outcomes with tool calls.
			- Keep replies concise and clear for the Anvil UI transcript.
			""";

	public AgentConfig {
		systemPrompt = Objects.requireNonNullElse(systemPrompt, DEFAULT_SYSTEM_PROMPT);
		if (maxSteps <= 0) {
			throw new IllegalArgumentException("maxSteps must be positive: " + maxSteps);
		}
		if (maxToolOutputChars <= 0) {
			throw new IllegalArgumentException("maxToolOutputChars must be positive: " + maxToolOutputChars);
		}
		if (contextTokenBudget <= 0) {
			throw new IllegalArgumentException("contextTokenBudget must be positive: " + contextTokenBudget);
		}
		if (keepRecentTokens < 0) {
			throw new IllegalArgumentException("keepRecentTokens must not be negative: " + keepRecentTokens);
		}
		if (maxOutputTokens <= 0) {
			throw new IllegalArgumentException("maxOutputTokens must be positive: " + maxOutputTokens);
		}
		retryPolicy = retryPolicy == null ? RetryPolicy.defaults() : retryPolicy;
		if (maxRetainedImages < 0) {
			throw new IllegalArgumentException("maxRetainedImages must not be negative: " + maxRetainedImages);
		}
		if (doomLoopThreshold < 0) {
			throw new IllegalArgumentException("doomLoopThreshold must not be negative: " + doomLoopThreshold);
		}
		if (compactionTimeoutMs <= 0) {
			throw new IllegalArgumentException("compactionTimeoutMs must be positive: " + compactionTimeoutMs);
		}
	}

	/** Heuristic-only compaction. */
	public AgentConfig(
			String systemPrompt,
			int maxSteps,
			int maxToolOutputChars,
			int contextTokenBudget,
			int keepRecentTokens,
			int maxOutputTokens,
			RetryPolicy retryPolicy,
			int maxRetainedImages,
			int doomLoopThreshold
	) {
		this(
				systemPrompt,
				maxSteps,
				maxToolOutputChars,
				contextTokenBudget,
				keepRecentTokens,
				maxOutputTokens,
				retryPolicy,
				maxRetainedImages,
				doomLoopThreshold,
				false,
				DEFAULT_COMPACTION_TIMEOUT_MS
		);
	}

	public AgentConfig(
			String systemPrompt,
			int maxSteps,
			int maxToolOutputChars,
			int contextTokenBudget,
			int keepRecentTokens
	) {
		this(
				systemPrompt,
				maxSteps,
				maxToolOutputChars,
				contextTokenBudget,
				keepRecentTokens,
				DEFAULT_MAX_OUTPUT_TOKENS,
				RetryPolicy.defaults(),
				DEFAULT_MAX_RETAINED_IMAGES,
				DEFAULT_DOOM_LOOP_THRESHOLD
		);
	}

	public AgentConfig(
			String systemPrompt,
			int maxSteps,
			int maxToolOutputChars,
			int contextTokenBudget,
			int keepRecentTokens,
			int maxOutputTokens
	) {
		this(
				systemPrompt,
				maxSteps,
				maxToolOutputChars,
				contextTokenBudget,
				keepRecentTokens,
				maxOutputTokens,
				RetryPolicy.defaults(),
				DEFAULT_MAX_RETAINED_IMAGES,
				DEFAULT_DOOM_LOOP_THRESHOLD
		);
	}

	public static AgentConfig defaults() {
		return new AgentConfig(
				DEFAULT_SYSTEM_PROMPT,
				DEFAULT_MAX_STEPS,
				ToolResult.DEFAULT_MAX_CHARS,
				32_000,
				0,
				DEFAULT_MAX_OUTPUT_TOKENS,
				RetryPolicy.defaults(),
				DEFAULT_MAX_RETAINED_IMAGES,
				DEFAULT_DOOM_LOOP_THRESHOLD,
				true,
				DEFAULT_COMPACTION_TIMEOUT_MS
		);
	}
}
