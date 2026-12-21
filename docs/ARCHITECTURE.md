# Architecture

Anvil is intentionally small and explicit. It borrows core harness patterns from **pi** and **opencode** while respecting Minecraft's threading model.

## Harness design patterns

1. **Minimal, explicit agent loop (`pi` style)**
   - No graph frameworks or hidden state machines.
   - `AgentLoop.run()` does one readable loop: compact if over budget -> call provider -> append message -> if tool calls exist, check permissions, execute, truncate, append results, repeat.
   - History mutations are guarded by a dedicated lock; events are always emitted outside the lock to prevent re-entrant deadlocks.
2. **Canonical internal message & event model (`pi` / `opencode` style)**
   - `ContentBlock` (`Text`, `ToolCall`, `ToolResult`) and `AgentEvent` (`TurnStart`, `AssistantText`, `ToolCallStart`, `ToolCallEnd`, `PermissionChecked`, `CompactionPerformed`, `TurnEnd`, `Error`).
   - Provider adapters (`OpenAiCompatibleProvider`, `AnthropicProvider`, `GeminiProvider`) translate at the boundary so vendor JSON never leaks into the rest of the codebase.
   - Adjacent `user` / `tool` messages are merged for Anthropic and Gemini so parallel tool calls stay protocol-compliant.
   - Shared HTTP execution (`ProviderHttpHelper`) handles cancellation polling, error body truncation, and safe JSON parsing.
3. **Bounded, schema-driven tools (`pi` style)**
   - Every tool declares a JSON Schema and returns a `ToolResult` that is deterministically truncated (`ToolResult.truncateTo`) so giant world scans cannot overflow the context window.
   - `MinecraftTools` validates arguments with clear error messages instead of throwing raw NPEs, letting the model self-correct.
4. **Tiered permission policy (`opencode` style)**
   - Every tool belongs to a `PermissionKind` (`READ`, `WORLD_ACTION`, `CHAT`, `COMMAND`).
   - `PermissionPolicy` maps each tier to `ALLOW`, `ASK`, or `DENY`.
5. **Context compaction + append-only JSONL logs (`pi` / `opencode` style)**
   - `ContextManager` estimates tokens (`~4 chars/token`) and summarizes older turns when exceeding the token budget, keeping recent messages verbatim without orphaning trailing `TOOL` result messages.
   - `SessionLog` writes every `AgentEvent` as a single JSON line to disk for easy inspection and replay, logging I/O failures without crashing the loop.

## Minecraft interaction model: "act like the player"

Instead of locking Anvil into only commands or only survival scripts, every capability goes through the local player:

- **Read state / scan world:** works in every mode (survival, creative, adventure, spectator).
- **Player controls & actions:** look, walk, jump, mine, place blocks, attack, interact with inventories (survival with no cheats).
- **Slash commands & chat:** dispatched through the player's connection when allowed by permissions and server/world cheats.

## Thread safety & lifecycle

- **Background thread (`anvil-agent-loop`):** runs `AgentLoop` and all LLM HTTP calls so the game never freezes.
- **Game thread (`GameThreadBridge.call`):** every Minecraft world/player read or write runs on `Minecraft.getInstance().execute(...)` with a timeout, preserving interrupt status and unwrapping execution exceptions.
- **Clean shutdown:** `AnvilRuntime` implements `AutoCloseable` and is closed via `ClientLifecycleEvents.CLIENT_STOPPING`.

## Quality gates

- **Version catalog:** `gradle/libs.versions.toml` is the single source of truth for dependency and plugin versions.
- **Formatting:** Spotless (`./gradlew spotlessCheck` / `./gradlew spotlessApply`) paired with `.editorconfig`.
- **Linting:** Checkstyle (`config/checkstyle/checkstyle.xml`) with `maxWarnings = 0`.
- **Compiler checks:** `-Xlint:all,-serial,-classfile` on all subprojects, `-Werror` on `:core`.
- **Tests:** `./gradlew :core:test` exercises the loop, permissions, compaction, truncation, and provider adapters offline.
