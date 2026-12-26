# Anvil

A provider-agnostic LLM agent harness for **Minecraft 26.4.1** (Fabric).
Plug in an API key from **Google Gemini**, **OpenAI**, **Anthropic**, or any **OpenAI-compatible** endpoint (OpenRouter, Groq, Ollama, LM Studio, vLLM) and collaborate with an LLM **alongside you** inside Minecraft—without hijacking your camera, hotbar, or movement.

## Key features

- **Dedicated in-game UI (`G` or `/anvil`)**: live non-pausing overlay with streaming responses, tool status/duration badges, inline **Allow / Always / Skip** permission prompts, and in-game **Settings** and **Model** screens (zero vanilla chat spam). The bottom bar has the model picker and one arrow button that sends, queues a follow-up, or stops; **Undo / Redo** and the Settings gear are in the top bar.
- **Corner status HUD**: shows what Anvil is doing while the screen is closed. On by default; turn it off in **Settings**.
- **Multi-angle visualization (`render_region`, `render_camera`, `find_ground`)**: off-screen RenderPearl GPU renderer (`RegionGpuRenderer`) producing a labeled **2×2 contact sheet** (up to 4,194,304 blocks — e.g. 256×64×256; presets `overview`, `elevations`, `corners`, optional `cutY` cutaway and `skirt`), camera-independent perspective `render_camera` views, and grounding checks (`find_ground`).
- **SSRF-safe web fetching (`web_fetch`)**: read-only HTTP/HTTPS GET tool with DNS/IP validation (blocking localhost, loopback, link-local, and private ranges), bounded body reads, and HTML-to-text extraction for looking up references and recipes.
- **Multi-session tabs**: independent conversations side by side in `AnvilScreen`; `+` opens one, `×` closes it and deletes its conversation. Tabs are global: they follow you between worlds and come back after a restart.
- **Deterministic building engine**: `build_blueprint` backed by a tick-throttled `CommandDispatcher` and paletted `UndoHistory`.
- **Resilient session core**: modeled after `pi-mono` and `opencode` with typed error classification (`429`, `5xx`, Anthropic `529`, Gemini `RetryInfo`, hard-quota separation), exponential backoff + jitter, outbound image pruning, overflow recovery, canonicalized doom-loop guard, `resume()`, `steer()`, SSE streaming, and cross-restart session persistence.

## Repository layout

- `core/` — **Pure Java 21 (zero Minecraft imports).** `AgentLoop`, `AgentSession`, `ContextManager`, `RetryPolicy`, `ErrorClassifier`, `ProviderException`, `PermissionPolicy`, `ToolRegistry`, `SessionLog`, `SessionSnapshotStore`, `SessionDirectory`, and streaming providers (`OpenAiCompatibleProvider`, `AnthropicProvider`, `GeminiProvider`).
- `mod/` — **Fabric adapter (Minecraft 26.4.1, Java 25).** Pure-Java `builder/` (`Facing`, `BlockStateBuilder`, `StructureCompiler`, `RegionRenderer`), client bridges (`AnvilRuntime`, `CommandDispatcher`, `UndoHistory`, `ChatHistory`), tools (`PerceptionTools`, `WorldEditTools`, `BuilderTools`), and UI (`AnvilScreen`, `AnvilSettingsScreen`, `ModelScreen`, `TranscriptStore`).
See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for architecture details.

## Quick commands

```bash
# Format code
./gradlew spotlessApply

# Run Spotless, Checkstyle, unit tests, and build mod JAR (requires JDK 25)
./gradlew spotlessCheck check :mod:build

# Launch a dev Minecraft client with Anvil loaded (requires JDK 25)
./gradlew :mod:runClient
```

## Using Anvil in-game

1. Drop `anvil-*.jar` into your Minecraft `26.4.1` Fabric `mods/` folder.
2. Press **`G`** (rebindable in Controls) or run **`/anvil`** to open `AnvilScreen`. **`Esc`** closes it. **`G`** closes it too when you are not typing, and **`Ctrl/Cmd+G`** does even while typing.
3. Click the model name under the prompt box (or the **⚙** gear, then the model button) to open the **Model** screen. Pick a provider, enter its API key (optional for Ollama), and choose a model from the list. The Ollama preset needs `ollama pull qwen3.8` first.
   - The list comes from the provider. Search it, or type any model ID and press Enter; typing works when the list cannot load.
   - **Effort** offers only the levels the model has. `Default` leaves it to the provider (GPT-5 models on OpenAI get `medium`).
   - **Context** is how much history is sent before older turns are compacted. `Automatic` is the model's window less room for the reply, at most 200K. Larger costs more.
   - Keys are remembered per provider address, so switching back does not ask again, and one vendor's key is never sent to another.
   - Saving during a run switches it at its next request.
4. **Settings** has the permission tiers (`ALLOW` / `ASK` / `DENY`), the **Status HUD** toggle, and:
   - **Summaries** (`llmCompaction`, on by default) has the model summarize older history when it exceeds the token budget, at the cost of an extra API call.
5. Ask Anvil to inspect or build anything—it renders multi-angle contact sheets and iterates on its own work.
