# Architecture

Anvil is intentionally small and explicit. It borrows core harness patterns from **pi** and **opencode** while respecting Minecraft's threading model.

## Harness design patterns

1. **Minimal, explicit agent loop (`pi` style)**
   - No graph frameworks or hidden state machines.
   - `AgentLoop.run()` does one readable loop: compact if over budget -> call provider -> append message -> if tool calls exist, validate arguments, check permissions, execute, truncate, append results, repeat.
   - History mutations are guarded by a dedicated lock; events are always emitted outside the lock to prevent re-entrant deadlocks.
   - **Recovery** (opencode and pi): a reply cut off by the output limit is continued at most twice, and its tool calls are answered with an error instead of run, since their arguments may be half written. A blank reply is nudged twice; a safety block is not. On the last step (`maxSteps`, 50 by default) the model is told to summarize and tools are refused. Messages Anvil adds for this are labelled as not from the player. `AgentSession` drops follow-ups that never reached the model (on stop, or when a run ends) and reports them as `SteersDropped`.
2. **Canonical internal message & event model (`pi` / `opencode` style)**
   - `ContentBlock` (`Text`, `ToolCall`, `ToolResult`) and `AgentEvent` (`TurnStart`, `AssistantText`, `ToolCallStart`, `ToolProgress`, `ToolCallEnd`, `PermissionChecked`, `CompactionPerformed`, `RetryScheduled`, `RetryStarted`, `ModelActivity`, `SteerDelivered`, `TurnEnd`, `Error`).
   - `Error` carries a plain-language `message` for the transcript and a technical `detail` (status, redacted body) the player can expand. `ErrorClassifier` builds the message from the provider's own error text.
   - Provider adapters (`OpenAiCompatibleProvider`, `AnthropicProvider`, `GeminiProvider`) translate at the boundary so vendor JSON never leaks into the rest of the codebase.
   - Adjacent `user` / `tool` messages are merged for Anthropic and Gemini so parallel tool calls stay protocol-compliant.
   - Adapters stream through `StreamListener`, which keeps reasoning apart from reply text. `AgentLoop` turns it into `ReasoningDelta` and `ReasoningEnd` (with a duration). Reasoning from Gemini and OpenAI-compatible servers is display-only.
   - Anthropic also needs its thinking blocks back during a tool loop, stored as `ContentBlock.Thinking`. Current models reject a block if anything before it changed, and Anvil rewrites history when it prunes images or compacts. Each block therefore carries a hash of the conversation it was produced from, and `AnthropicProvider` leaves it out once that no longer matches. If the API still rejects the thinking, the request is sent once more without it.
   - OpenAI itself uses the Responses API (`OpenAiResponsesProvider`), as in pi and opencode: its newer models only accept tools there. Requests are stateless (`store: false`), so encrypted reasoning items and each message's `phase` are kept in history and sent back. Compatible servers, and `openai` with a custom base URL, stay on Chat Completions.
   - Errors can also arrive inside a stream after a 200 response. Adapters pass them to `ErrorClassifier.fromStreamError`, so they are retried like any other failure.
   - A stream that closes cleanly without its terminal event (`message_stop`; a `finish_reason` or `[DONE]`; Gemini's `finishReason`; `response.completed`) is a transient failure, not a short reply.
   - Tool arguments that are not a JSON object stay on the `ToolCall` as `argumentsError` and are returned to the model as a tool error. They are never thrown, so their text cannot be mistaken for a transient error.
   - Prompt caching: Anthropic requests mark the system prompt, last tool, and newest message with `cache_control`, added after thinking is hashed and never on thinking blocks. The Responses API gets a per-conversation `prompt_cache_key`.
   - `ModelLimits` holds each known model's context window and maximum output, with a conservative fallback (also used for Ollama, whose window depends on how it was started). Numbers from the provider's model list win over it.
   - Shared HTTP execution (`ProviderHttpHelper`) handles cancellation polling, error body truncation, and safe JSON parsing. SSE streams that send nothing for the request timeout are closed and retried as a transient error, since `HttpRequest.timeout` only covers the wait for headers.
3. **Model catalog, effort, and switching (`opencode` / `pi` style)**
   - `ModelCatalog` reads each provider's list endpoint into `ModelInfo`. Unknown values stay unknown (0 or `null`). Models that cannot chat with tools are hidden when the list says so; name filtering covers lists without capabilities. Any ID can still be typed.
   - `ModelCatalogLoader` runs it off the render thread: only the newest request can change its state, lists are cached in memory per provider, address, and hashed key, and the screen polls it each frame. The key only travels in a header.
   - OpenAI, Gemini, and Groq do not list effort levels, so `ModelEfforts` holds the documented ones. A model nobody describes offers only `Default`.
   - `Effort.DEFAULT` sends what Anvil sent before the setting existed. Otherwise each adapter translates it: `reasoning.effort` (OpenAI Responses, OpenRouter), `reasoning_effort` (other Chat Completions), `output_config.effort` or a thinking budget (Anthropic), `thinkingLevel` or `thinkingBudget` (Gemini). A server that refuses it gets the request once more without it.
   - `anvil.json` keeps the picked model's limits and effort levels (`recentModels`), so a restart needs no list call, and keys per exact base URL (`apiKeys`), so no key follows a provider switch.
   - Sessions read an `AgentSetup` (provider and limits) before every request, so a switch applies mid-run. Reasoning stays with its model: Anthropic's thinking hash includes the model, OpenAI reasoning items are bound to it, and Gemini thought signatures are stored as `model|signature`.
4. **Bounded, schema-driven tools (`pi` style)**
   - Every tool declares a JSON Schema and returns a `ToolResult` that is deterministically truncated (`ToolResult.truncateTo`) so giant world scans cannot overflow the context window. A tool can declare its own `OutputLimit`: a larger size, which end to keep, and how to get the rest.
   - `ToolArguments` checks calls against that schema before the tool runs, repairing numbers and lists sent as strings and similar slips.
   - `MinecraftTools` validates arguments with clear error messages instead of throwing raw NPEs, letting the model self-correct.
5. **Tiered permission policy with rules (`opencode` style)**
   - Every tool belongs to a `PermissionKind` (`READ`, `WORLD_ACTION`, `CHAT`, `COMMAND`). Structured block edits are `WORLD_ACTION`; only `run_commands` is `COMMAND`.
   - `PermissionPolicy` maps each tier to `ALLOW`, `ASK`, or `DENY`, then applies `PermissionRule`s (tool and pattern wildcards). The last match wins, except that a `DENY` always wins.
   - For `run_commands` the pattern is the command type, and every command in a batch must be allowed. `CommandScanner` strips the slash and `minecraft:` namespace, resolves vanilla aliases, and reports every command after a `run` in `execute` or `return`. What it cannot read (command blocks, click commands) asks.
   - "Always" saves rules for exactly what the prompt listed. Rules are global, not per world.
   - Skipping a prompt sends whatever the player typed to the model as the tool result.
   - Configs without a `rules` key predate this: their `WORLD_ACTION` becomes the stricter of the old `WORLD_ACTION` and `COMMAND`, so no prompt or `DENY` is lost.
6. **Context compaction + append-only JSONL logs (`pi` / `opencode` style)**
   - Context size is the provider's last reported usage (input, cache reads and writes, output) plus a ~4 chars/token estimate of what was added since (pi). Before any usage, and after compaction or a restore, everything is estimated, including the system prompt and tool schemas.
   - The budget is the model's window less room for the reply, at most 200,000; `contextTokenBudget` in config overrides it.
   - Over budget, `ContextManager` keeps the player's first request, any earlier summary, and about the newest 15,000 tokens verbatim, never orphaning a `TOOL` result.
   - With `llmCompaction` on (the default), `LlmCompactor` first asks the configured provider for a tool-free summary in opencode's template, with builds, block palettes, and locations in place of files, aiming for 70% of the budget so it is not called again right away. Errors, timeouts, blank replies, or an oversized last exchange fall back to one line per message; after a failed call, the rest of the run uses that only.
   - Old images are replaced with placeholders four at a time, so earlier messages (and with them the prompt cache and replayed thinking) rarely change.
   - `SessionLog` writes player messages and `AgentEvent`s as JSON lines for inspection, logging I/O failures without crashing the loop. Streamed deltas are skipped, image data is replaced with its length, and the configured API key is redacted. The log is not used to restore a session.

## Minecraft interaction model: "alongside the player"

Anvil collaborates alongside the player rather than hijacking the player's camera, hotbar, or movement (similar to how a coding agent works beside you in a repo rather than taking over your IDE cursor):

- **Direct perception:** `render_region` / `render_camera` (off-screen renders of loaded regions via multimodal `ContentBlock.Image`, independent of the player's view), `read_region` (lossless palette-encoded 3D volume read), and structured state tools (`get_player_state`, `get_target_info`, `get_block_at`, `scan_nearby_blocks`, `scan_nearby_entities`, `get_inventory`).
- **Feedback loop:** in singleplayer, `CommandDispatcher` runs commands on the integrated server as the player and returns their output in the tool result, without writing to chat. On a remote server they are sent over the connection, and system messages that arrive while the batch runs, plus a short window after it, are hidden from chat and returned in the tool result. This is best effort, since replies cannot be matched to commands. `get_recent_chat` reads anything that arrives later.
- **Bulk world editing & commands:** `write_region` (run-length encoded to `/fill` and `/setblock`), `fill_box`, `clone_region`, and `run_commands`—gated by `PermissionKind.WORLD_ACTION`, except `run_commands`, which is `COMMAND`.

## Undo and redo

`UndoHistory` is shared by all tabs, because they share one world. It reaches the game through a small `World` interface, so its rules are tested without Minecraft.

- Each edit snapshots its blocks before sending, in slices of 32,768 so a frame is not stalled, up to 500,000 blocks. `run_commands` is covered for `fill`, `setblock`, and `clone` with absolute coordinates.
- An edit that cannot be captured (too large, unloaded chunk, any other command that may change the world) ends the history there. Restoring something older could overwrite it.
- One Undo reverts one player request, newest edit first. It stops before an edit that a newer request from another tab overlaps; undoing again reverts that newer one first.
- Undo and Redo are refused while any tab is running. The next message to each model says what was reverted; earlier history is never rewritten, since providers reject replayed reasoning after that.
- An interrupted restore keeps its place in history, so it can be finished or put back.
- Only block states are restored: not container or sign contents, entities, dropped items, or knock-on changes outside the edited box such as flowing water.

## The screen

`AnvilScreen` draws and routes input. Layout and text rules live in classes that are tested without starting the game.

- **Prompt box:** the vanilla `MultiLineEditBox`, so wrapping, selection, paste and IME input are not reimplemented. Enter sends and Shift+Enter adds a line. `anvil.classtweaker` widens its private text field, which is the only way to read the cursor line for history recall. `ComposerLayout` shares the space under the transcript between the approval prompt, queued messages, the box and the toolbar, so small windows keep some transcript.
- **Controls:** the toolbar under the box holds the model picker and one arrow button that sends, queues or stops (`ComposerLayout.sendAction`). Undo, Redo and the Settings gear are in the top bar, and Undo and Redo are disabled while any tab runs. The key that opens the screen also closes it, with Ctrl/Cmd while typing (`ToggleKey`); Esc always closes it.
- **Status HUD (`StatusHud`, `HudStatus`):** a corner line for what Anvil is doing while the screen is closed. On by default, toggled in Settings.
- **Per-tab UI state (`TabUiState`):** draft, input history (as in pi's editor), scroll position and queued messages live on the tab, because the screen is recreated on every open.
- **Queued follow-ups (`MessageQueue`):** a follow-up stays above the box until `SteerDelivered` says the model has it, then joins the transcript. Until then it can be edited (`AgentSession.unsteer`) or removed. Messages a run never took, after Stop or an error, go back into the box.
- **Notifications (`Notice`):** finishing, failing and waiting for approval show in the corner `StatusHud` (replacing vanilla toasts) and chime unless the player is looking at that tab. Stopped runs do not. Completion/failure/pause notices linger for 8 seconds (or until that tab is viewed or restarted); an approval waits until it is answered or the run is stopped.
- **Transcript:** `TranscriptRows` turns entries into rows, cached per block until its content, width or expansion changes. Runs of finished read-only calls fold into one row (`TranscriptGrouping`, after opencode's activity summaries); running and failed calls never do. `ToolSummary` says what a call did in a few words and `ReadableJson` replaces raw JSON when a row is open. `LegacyText` resolves Markdown styles before wrapping so they end where they should.

## Thread safety & lifecycle

- **Background threads (`anvil-agent-loop-N`):** run `AgentLoop` and all LLM HTTP calls so the game never freezes.
- **Session tabs (`SessionWorkspace`):** each tab owns its `AgentSession`, `TranscriptStore`, permission prompts, and JSONL log, so tabs can run concurrently. They share one world, undo stack, and command queue. Saved sessions are described below.
- **Game thread (`GameThreadBridge.call`):** every Minecraft world/player read or write runs on `Minecraft.getInstance().execute(...)` with a timeout, preserving interrupt status and unwrapping execution exceptions.
- **Clean shutdown:** `AnvilRuntime` implements `AutoCloseable` and is closed via `ClientLifecycleEvents.CLIENT_STOPPING`.

## Sessions

As in pi, every conversation is its own file. Sessions are global, one per tab:

```
config/anvil/sessions/
  <id>.json          title, created, updated, interrupted, history
  <id>.jsonl         event log
  open-tabs.json     tab order, and the active one
```

- **Lifecycle:** saved tabs are restored at startup and stay open across worlds. Leaving a world stops every run, saves, and tells the model it may be in a different world next. At the title screen nothing can be started. Closing a tab deletes its conversation.
- **Saving:** at each point where history changes (model step, tool start and end, compaction, turn end), atomically, on one I/O thread. Unanswered tool calls get an "interrupted" error result first, so every file can be resumed.
- **Provider state:** history is written as is, including thinking blocks, text phases, thought signatures and `null` tool arguments. Image bytes are not.
- **Restore:** `TranscriptRestore` rebuilds the transcript from history. Durations and images are not saved, so neither is shown. "Continue" is offered only if the file says the last run was interrupted.
- **Damaged files:** skipped, reported to the player, and left untouched.

## Quality gates

- **Version catalog:** `gradle/libs.versions.toml` is the single source of truth for dependency and plugin versions.
- **Formatting:** Spotless (`./gradlew spotlessCheck` / `./gradlew spotlessApply`) paired with `.editorconfig`.
- **Linting:** Checkstyle (`config/checkstyle/checkstyle.xml`) with `maxWarnings = 0`.
- **Compiler checks:** `-Xlint:all,-serial,-classfile` on all subprojects, `-Werror` on `:core`.
- **Tests:** `./gradlew :core:test` exercises the loop, permissions, compaction, truncation, and provider adapters offline.
