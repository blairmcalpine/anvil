# Architecture

Anvil is intentionally small and explicit. It borrows core harness patterns from **pi** and **opencode** while respecting Minecraft's threading model.

## Harness design patterns

1. **Minimal, explicit agent loop (`pi` style)**
   - No graph frameworks or hidden state machines.
   - `AgentLoop.run()` does one readable loop: compact if over budget -> call provider -> append message -> if tool calls exist, check permissions, execute, truncate, append results, repeat.
   - History mutations are guarded by a dedicated lock; events are always emitted outside the lock to prevent re-entrant deadlocks.
2. **Canonical internal message & event model (`pi` / `opencode` style)**
   - `ContentBlock` (`Text`, `ToolCall`, `ToolResult`) and `AgentEvent` (`TurnStart`, `AssistantText`, `ToolCallStart`, `ToolProgress`, `ToolCallEnd`, `PermissionChecked`, `CompactionPerformed`, `RetryScheduled`, `TurnEnd`, `Error`).
   - `Error` carries a plain-language `message` for the transcript and a technical `detail` (status, redacted body) the player can expand. `ErrorClassifier` builds the message from the provider's own error text.
   - Provider adapters (`OpenAiCompatibleProvider`, `AnthropicProvider`, `GeminiProvider`) translate at the boundary so vendor JSON never leaks into the rest of the codebase.
   - Adjacent `user` / `tool` messages are merged for Anthropic and Gemini so parallel tool calls stay protocol-compliant.
   - Adapters stream through `StreamListener`, which keeps reasoning apart from reply text. `AgentLoop` turns it into `ReasoningDelta` and `ReasoningEnd` (with a duration). Reasoning from Gemini and OpenAI-compatible servers is display-only.
   - Anthropic also needs its thinking blocks back during a tool loop, stored as `ContentBlock.Thinking`. Current models reject a block if anything before it changed, and Anvil rewrites history when it prunes images or compacts. Each block therefore carries a hash of the conversation it was produced from, and `AnthropicProvider` leaves it out once that no longer matches. If the API still rejects the thinking, the request is sent once more without it.
   - OpenAI itself uses the Responses API (`OpenAiResponsesProvider`), as in pi and opencode: its newer models only accept tools there. Requests are stateless (`store: false`), so encrypted reasoning items and each message's `phase` are kept in history and sent back. Compatible servers, and `openai` with a custom base URL, stay on Chat Completions.
   - Errors can also arrive inside a stream after a 200 response. Adapters pass them to `ErrorClassifier.fromStreamError`, so they are retried like any other failure.
   - Shared HTTP execution (`ProviderHttpHelper`) handles cancellation polling, error body truncation, and safe JSON parsing. SSE streams that send nothing for the request timeout are closed and retried as a transient error, since `HttpRequest.timeout` only covers the wait for headers.
3. **Bounded, schema-driven tools (`pi` style)**
   - Every tool declares a JSON Schema and returns a `ToolResult` that is deterministically truncated (`ToolResult.truncateTo`) so giant world scans cannot overflow the context window.
   - `MinecraftTools` validates arguments with clear error messages instead of throwing raw NPEs, letting the model self-correct.
4. **Tiered permission policy (`opencode` style)**
   - Every tool belongs to a `PermissionKind` (`READ`, `WORLD_ACTION`, `CHAT`, `COMMAND`).
   - `PermissionPolicy` maps each tier to `ALLOW`, `ASK`, or `DENY`.
5. **Context compaction + append-only JSONL logs (`pi` / `opencode` style)**
   - `ContextManager` estimates tokens (`~4 chars/token`) and summarizes older turns when exceeding the token budget, keeping recent messages verbatim without orphaning trailing `TOOL` result messages.
   - With `llmCompaction` on (off by default), `LlmCompactor` first asks the configured provider for a tool-free summary, aiming for 70% of the budget so it is not called again right away. Errors, timeouts, blank replies, or an oversized last exchange fall back to the heuristic; after a failed call, the rest of the run uses the heuristic only.
   - `SessionLog` writes player messages and `AgentEvent`s as JSON lines for inspection, logging I/O failures without crashing the loop. Streamed deltas are skipped, image data is replaced with its length, and the configured API key is redacted. The log is not used to restore a session.

## Minecraft interaction model: "alongside the player"

Anvil collaborates alongside the player rather than hijacking the player's camera, hotbar, or movement (similar to how a coding agent works beside you in a repo rather than taking over your IDE cursor):

- **Direct perception:** `render_region` / `render_camera` (off-screen renders of loaded regions via multimodal `ContentBlock.Image`, independent of the player's view), `read_region` (lossless palette-encoded 3D volume read), and structured state tools (`get_player_state`, `get_target_info`, `get_block_at`, `scan_nearby_blocks`, `scan_nearby_entities`, `get_inventory`).
- **Feedback loop:** `get_recent_chat` captures incoming chat and server command results so the agent can verify outcomes and self-correct.
- **Bulk world editing & commands:** `write_region` (run-length encoded to `/fill` and `/setblock`), `fill_box`, `clone_region`, and `run_commands`—all gated by `PermissionKind.COMMAND`.

## Thread safety & lifecycle

- **Background threads (`anvil-agent-loop-N`):** run `AgentLoop` and all LLM HTTP calls so the game never freezes.
- **Session tabs (`SessionWorkspace`):** each tab owns its `AgentSession`, `TranscriptStore`, permission prompts, and JSONL log, so tabs can run concurrently. They share one world, undo stack, and command queue. Saved sessions are described below.
- **Game thread (`GameThreadBridge.call`):** every Minecraft world/player read or write runs on `Minecraft.getInstance().execute(...)` with a timeout, preserving interrupt status and unwrapping execution exceptions.
- **Clean shutdown:** `AnvilRuntime` implements `AutoCloseable` and is closed via `ClientLifecycleEvents.CLIENT_STOPPING`.

## Sessions

As in pi, every conversation is its own file, grouped by where it happened:

```
config/anvil/sessions/
  worlds/<key>-<hash>/     one folder per world (WorldId)
    <id>.json              title, created, updated, interrupted, history
    <id>.jsonl             event log
    open-tabs.json         which sessions were open, and the active one
  older/<id>.json          the single snapshot from before sessions were per world
```

- **World identity:** the save folder name in singleplayer, the server address in multiplayer. Display names can repeat, so they are never used. A new save that reuses a deleted world's folder name sees that world's sessions.
- **Lifecycle:** joining a world reopens its tabs; leaving stops every run, saves, and clears the tabs. At the title screen nothing can be started. A tab's file is fixed when the tab gets it, so a run still winding down after a world change writes to its own world. When a session is reopened or deleted, the earlier tab can no longer write it.
- **Saving:** at each point where history changes (model step, tool start and end, compaction, turn end), atomically, on one I/O thread. Unanswered tool calls get an "interrupted" error result first, so every file can be resumed.
- **Provider state:** history is written as is, including thinking blocks, text phases, thought signatures and `null` tool arguments. Image bytes are not.
- **Restore:** `TranscriptRestore` rebuilds the transcript from history. Durations and images are not saved, so neither is shown. "Continue" is offered only if the file says the last run was interrupted.
- **Session list:** closing a tab or pressing Clear keeps the conversation; `History` opens or deletes it. A world keeps its 50 most recently updated sessions and never prunes an open one.
- **Damaged files:** skipped, reported to the player, and left untouched.
- **Older snapshot:** moved to `older/` and listed in every world, because its world is unknown. Sending a message in it moves it into that world.

## Quality gates

- **Version catalog:** `gradle/libs.versions.toml` is the single source of truth for dependency and plugin versions.
- **Formatting:** Spotless (`./gradlew spotlessCheck` / `./gradlew spotlessApply`) paired with `.editorconfig`.
- **Linting:** Checkstyle (`config/checkstyle/checkstyle.xml`) with `maxWarnings = 0`.
- **Compiler checks:** `-Xlint:all,-serial,-classfile` on all subprojects, `-Werror` on `:core`.
- **Tests:** `./gradlew :core:test` exercises the loop, permissions, compaction, truncation, and provider adapters offline.
