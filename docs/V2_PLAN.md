# Anvil V2 Architecture Plan

## Why a holistic rethink

V1 proved the concept end-to-end (live screenshots, tool calling, Gemini/Anthropic/OpenAI adapters, bulk edits, automated releases). Live Minecraft testing surfaced two symptoms—transient `429`/`503` errors halting runs, and backwards stair placement on a cabin—but the root causes are structural:

1. **The harness core lacks session resilience semantics.** Errors are untyped exceptions, context grows unchecked with raw screenshot base64 payloads, there is no retry/recovery state machine, no `resume()` or mid-run steering, and no doom-loop guard.
2. **The world-edit layer exposes raw blockstates as the primary abstraction.** Asking an LLM to hand-author `facing=north,half=bottom,shape=straight` across hundreds of coordinates pushes geometry and Minecraft quirk rules onto the model instead of deterministic code.
3. **Vanilla chat is the wrong UI surface for an agent.** Raw JSON error walls, cramped scrollback, zero status indicators, and no interactive controls (Stop / Resume / Approve / Settings) make the harness feel fragile even when the core works.
4. **Tool execution is synchronous-per-tick.** Large builds or multi-step actions either hit arbitrary command caps or risk tick stalls / spam kicks instead of running through a rate-limited command queue with real feedback capture and undo.

V2 treats Anvil as a **serious, modern LLM harness** modeled on `pi-mono` and `opencode`, with Minecraft-native abstractions inspired by `mcbuild`, `mcb`, `Cairn`, and `mciwb`.

---

## Core Design Principles

1. **Harness owns invariants; model owns intent.** The model decides *what* to build, inspect, or say. Deterministic Java code owns retry policies, context budgets, blockstate orientation, door pairing, command throttling, undo snapshots, and error classification.
2. **Session-first, not prompt-first.** Every run operates on an `AgentSession` with explicit lifecycle states (`IDLE`, `RUNNING`, `RETRYING`, `STOPPED`, `ERROR`; `WAITING_APPROVAL` added in PR D1 alongside the UI that can answer it). Users can stop, resume, or steer mid-run without losing valid protocol history.
3. **Typed events power every UI.** Both the dedicated Fabric screen and minimal HUD/chat notifications subscribe to the same `AgentEvent` stream. No UI logic leaks into `core/`.
4. **Context hygiene is automatic.** Binary attachments (screenshots), oversized tool outputs, and old turns are pruned/compacted on outbound requests so free-tier TPM limits and context windows are respected without mutating durable history.
5. **Operate alongside the player.** Anvil remains a collaborator in the world—never hijacking camera, hotbar, or movement.

---

## Architecture Breakdown

### Layer 1: Resilient Harness Core (`core/`)

#### 1.1 Typed Error Classification (`ProviderException` + `ErrorClassifier`)
Replace generic `IllegalStateException` throws in `ProviderHttpHelper` with a structured `ProviderException`:
- `statusCode` (nullable `Integer`)
- `responseHeaders` (`Retry-After`, `retry-after-ms`) — captured directly from `HttpResponse.headers()`
- `suggestedDelayMs` (nullable `Long`) — parsed from HTTP headers **or** Gemini's `google.rpc.RetryInfo.retryDelay` JSON body field (e.g. `"23s"`)
- `rawBody` (truncated and **API-key redacted** before storing/displaying in UI or `SessionLog`)
- `ErrorKind`:
  - `TRANSIENT` — HTTP `429` (rate limit), `500–504`, `524`, **`529`** (Anthropic `overloaded_error`), overloaded/resource-exhausted messages, timeouts, socket/IO failures → **retry with backoff**
  - `CONTEXT_OVERFLOW` — HTTP `400`/`413` matching known context/token-limit messages (explicitly **excluding** `429`, avoiding the `pi-mono` #1038 bug) → **compact once & retry**
  - `AUTH_OR_QUOTA` — HTTP `401`, `403`, billing/hard daily quota exhaustion (including Gemini `429 RESOURCE_EXHAUSTED` whose body indicates daily/free-tier quota exhaustion rather than per-minute throttling) → **terminal, clear actionable message**
  - `BAD_REQUEST` — other `400`/`404`/`422` → **terminal**
  - `CANCELLED` — user abort / interrupt → **never retry**

#### 1.2 Retry Policy (`RetryPolicy`)
Follow `opencode` / `pi-mono` defaults (all configurable via `AnvilConfig`):
- `maxAttempts = 5`
- Initial delay `2s`, factor `2x`, `+25%` jitter, capped at `30s` without server hints
- Honor `suggestedDelayMs` (`Retry-After` seconds/HTTP-date, `retry-after-ms`, Gemini `RetryInfo.retryDelay`), bounded to `90s` max per wait
- Sleep is interruptible by the run's `AtomicBoolean` cancel token
- Emit `AgentEvent.RetryScheduled(attempt, maxAttempts, delayMs, reason)` and `AgentEvent.RetryCancelled` so the UI shows a live countdown (`Retrying in 4s (2/5)...`)

#### 1.3 Context Hygiene & Compaction (`ContextManager` v2)
- **Outbound image pruning:** When building each outbound request copy (never mutating durable history), keep only the latest `N` screenshots (default `2`) as base64; replace older `ContentBlock.Image` blocks with a lightweight text placeholder `[Earlier screenshot omitted]`. Count **only retained** images in `estimateTokens()` so pruned images no longer inflate token estimates.
- **Overflow recovery:** Separate threshold compaction (proactive) from overflow compaction (reactive, once per run after dropping any failed attempt).
- **Preserve Gemini `thoughtSignature`:** Every compaction, cloning, and outbound copy preserves `ContentBlock.ToolCall.thoughtSignature` verbatim.
- **Canonicalized doom-loop detection (`opencode` style):** Track the last `K` tool calls (default `3`) using canonicalized JSON keys (`{"a":1,"b":2}` == `{"b":2,"a":1}`). Exempt or raise `K` for legitimate polling tools (`get_recent_chat`, `capture_screenshot`). On trigger, emit `AgentEvent.DoomLoopDetected` and return a clear nudge instead of burning steps and rate limits.

#### 1.4 Session Semantics (`AgentSession`)
Lift state management out of `AnvilRuntime` into a pure-Java `AgentSession` wrapping `AgentLoop`:
- **States:** `IDLE`, `RUNNING`, `RETRYING`, `STOPPED`, `ERROR` (plus `WAITING_APPROVAL` added in PR D1)
- **Operations:**
  - `send(prompt)` — start a turn from `IDLE`/`STOPPED`/`ERROR`
  - `resume()` — **continuation entry point** (does **not** append a new user message; resets the step budget on `MAX_STEPS`). When resuming after a mid-batch cancel, any skipped tool calls already carry synthetic `"Cancelled before execution."` (`isError=true`) results so the model explicitly sees and reacts to them rather than silently assuming they ran.
  - `steer(message)` — queue a follow-up user message mid-run. Delivered after the active tool batch finishes **and** checked before returning `COMPLETED` (when the model emits no tool calls) so steers are never silently left behind. Calling `steer()` during `RETRYING` waits in the queue without interrupting the backoff sleep (use `stop()` to abort a retry).
  - `stop()` — cancel active HTTP request, retry sleep, or command batch cleanly while keeping history protocol-valid.
  - `clear()` — reset session history.
  - `snapshot()` — immutable, **lightweight** view for UI rendering (state, messages without raw full-size base64 blobs, tool call summaries, usage, active retry countdown).

---

### Layer 2: World Interaction & Building System (`mod/`)

#### 2.1 Async, Rate-Limited Command Executor (`CommandDispatcher`)
Replace synchronous "send 100 commands in one game tick" dispatch with a client-ticked queue (`ClientTickEvents.END_CLIENT_TICK`):
- **Blocking-future tool contract:** Tools block the background `anvil-agent-loop` thread on a `CompletableFuture` (honoring `ToolContext.cancelled()`) until all commands in the batch are dispatched, preventing the LLM from taking a screenshot of a half-built structure or queueing overlapping mutations.
- **Adaptive rate limiting:** Default `2–4 commands/tick` on remote multiplayer servers, higher (e.g. `16/tick`) when `client.hasSingleplayerServer()`.
- **Paired multi-block atomicity:** Callers can group commands (e.g. door `half=lower` + `half=upper`, bed head + foot) so they are always dispatched in the **same tick batch** and never pop off from intermediate neighbor updates.
- **Disconnect safety:** Clears all queued commands and completes pending futures as cancelled on `ClientPlayConnectionEvents.DISCONNECT`.
- **Feedback note:** Server command responses in `ClientReceiveMessageEvents.GAME` carry no correlation ID; provide a best-effort settle window + concise summary rather than claiming exact per-command attribution in multiplayer.

#### 2.2 Bounded, World-Safe Undo Stack (`UndoHistory`)
- **Coverage:** Snapshots bounding boxes before **every** mutating world tool: `write_region`, `fill_box`, `clone_region`, and all `build_*` tools.
- **Storage:** Compact paletted snapshot (`String[] palette` + `int[]` indices) capped by max snapshot count and total memory bytes.
- **Safety invariants:**
  - Cleared on `ClientPlayConnectionEvents.DISCONNECT` and dimension changes (never undo a Nether snapshot into the Overworld).
  - Verifies chunks are loaded before snapshotting (fails clearly instead of recording fake air).
  - Warns explicitly if the box contains block entities (chests, signs, banners), since `BlockState` snapshots do not capture NBT contents.
- Exposed via `/anvil undo` and the UI **Undo** button (PR D1).

#### 2.3 Declarative Structure & Geometry Engine (`builder/`)
Keep pure-Java geometry code free of Minecraft imports (in `mod/src/main` or a dedicated pure package) so it stays 100% unit-testable without Minecraft jars.
- **Shared primitives & RLE compiler:**
  - `Facing`, `BlockStateBuilder` — single source of truth for stair orientation (`facing` = tall side / uphill direction, `half=bottom|top`, auto-derived `shape`), logs (`axis`), slabs, and **paired doors** (`half=lower` + `half=upper` grouped in one atomic tick batch).
  - Extract `WorldEditTools`'s existing X-axis RLE compiler into one shared helper reused by both `write_region` and `build_*` tools (no duplicated compilers).
- **Initial high-value builder tools (kept focused for V2):**
  - `build_box_room` — flush floor, walls, optional corner pillars, framed openings (paired doors + recessed windows)
  - `build_gable_roof` — exact stair orientation toward ridge, optional overhang, gable-end infill, ridge cap/slabs, optional inverted eaves
  - `build_blueprint` — compact ASCII-layer JSON blueprint compiler with legend, automatic rotation (`facing`), and paired doors
- **Deferred (YAGNI until needed):** `build_flat_roof` (trivial `fill_box`), `build_hip_roof` (high corner-stair complexity), and `build_stairway`.

---

### Layer 3: Dedicated In-Game Agent UI (`mod/ui/`)

Split into two clean PRs so the core UX lands quickly without getting bogged down in complex form widgets:

#### PR D1 — Core `AnvilScreen` & `WAITING_APPROVAL`
- Fabric `Screen` opened via keybind (default `G`) or `/anvil ui`.
- Scrollable transcript pane (User, Assistant, System/Status, compact Tool Call badges).
- Live status bar (`IDLE` / `Thinking…` / `Executing build_gable_roof (24/80)…` / `Retrying in 4s (2/5)…` / `Stopped` / `Error`) + estimated token usage.
- Prompt input + **Send**, **Stop**, **Resume**, **Clear**, and **Undo** buttons.
- **Interactive `WAITING_APPROVAL`:** Wire `PermissionPolicy.ApprovalHandler` to a `CompletableFuture<Boolean>` answered via inline **Allow / Deny** buttons (`stop()`, `close()`, and disconnect always complete pending futures with `false` so the background thread can never hang).
- **Screenshot-while-UI-open handling:** Temporarily hide `AnvilScreen` for one render frame (or close/restore) during `capture_screenshot` so the agent photographs the **Minecraft world**, not the Anvil UI.
- **Minimal HUD pill:** When `AnvilScreen` is closed, show a subtle corner indicator (`Anvil: Working…` / `Anvil: Retrying 2/5…` / `Anvil: Press G to resume`) instead of spamming vanilla chat.

#### PR D2 — In-Game Settings & Rich Cards
- Settings tab editing provider, base URL, API key (masked), model, max steps, retry policy, image retention count, and per-category permission tiers (`ALLOW`/`ASK`/`DENY`) with live reload.
- Safe thread-synchronized `PermissionPolicy` rule updates + `Always Allow` persistence to `config/anvil/anvil.json`.
- Collapsible tool call cards (expandable args/output) and screenshot thumbnails.

---

## Phased Delivery Plan

1. **PR A — `feat/resilient-session-core` (`core/` + config fields):** `ProviderException` (incl. `529`, header capture, Gemini `RetryInfo`/quota classification, API-key redaction), `RetryPolicy`, outbound image pruning + accurate token accounting, overflow recovery, canonicalized doom-loop guard, `AgentSession` (`send`/`resume`/`steer`/`stop`/`clear`/`snapshot`), and new retry/image settings in `AnvilConfig`. *(No `WAITING_APPROVAL` yet; no disk session reload.)*
2. **PR B — `feat/async-dispatcher-and-undo` (`mod/`):** Blocking-future `CommandDispatcher` (disconnect-safe, adaptive MP/SP rate, paired-block atomicity) + paletted, disconnect/dimension/loaded-chunk-safe `UndoHistory` covering `write_region`, `fill_box`, and `clone_region` + `/anvil undo`.
3. **PR C — `feat/builder-engine` (pure Java + thin `mod/` wrappers):** Shared `Facing`, `BlockStateBuilder`, and RLE compiler (reused by `write_region`), plus `build_box_room`, `build_gable_roof`, and `build_blueprint` with unit tests verifying stair/door orientations.
4. **PR D1 — `feat/anvil-screen-ui` (`mod/ui/`):** Core `AnvilScreen`, interactive `WAITING_APPROVAL` (Allow/Deny), screenshot frame capture fix, and closed-UI HUD pill.
5. **PR D2 — `feat/anvil-settings-ui` (`mod/ui/`):** Settings tab, `Always Allow` persistence, collapsible tool cards, screenshot thumbnails.

---

## Non-Goals (for V2)

- Hijacking the player's camera, hotbar, or movement keys.
- Survival bot/second-player entity with autonomous pathfinding (separate future milestone).
- Full disk session reload of binary screenshots & `thoughtSignature` (deferred until a dedicated snapshot schema is designed).
- Streaming token-by-token HTTP SSE parsing across all 3 providers (polish item after PR D2).
