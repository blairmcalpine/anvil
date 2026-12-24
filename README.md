# Anvil

A provider-agnostic LLM agent harness for **Minecraft 26.4.1** (Fabric).
Plug in an API key from **Google Gemini**, **OpenAI**, **Anthropic**, or any **OpenAI-compatible** endpoint (OpenRouter, Groq, Ollama, LM Studio, vLLM) and collaborate with an LLM **alongside you** inside Minecraft—without hijacking your camera, hotbar, or movement.

## Key features

- **Dedicated in-game UI (`G` or `/anvil`)**: live non-pausing overlay with streaming responses, tool status/duration badges, **Stop / Resume / Steer / Undo / Redo / Clear**, inline **Allow / Always / Deny** permission prompts, and an in-game **Settings** screen (zero vanilla chat spam).
- **Multi-angle visualization (`render_region`, `render_camera`, `find_ground`)**: pure-Java2D software isometric renderer producing a labeled **2×2 contact sheet** (`NW`, `NE`, `SE`, `SW` views, optional `cutY` cutaway) with L-shaped stair, slab, door, and fence silhouettes, camera-independent `render_camera` views, and grounding checks (`find_ground`).
- **SSRF-safe web fetching (`web_fetch`)**: read-only HTTP/HTTPS GET tool with DNS/IP validation (blocking localhost, loopback, link-local, and private ranges), bounded body reads, and HTML-to-text extraction for looking up references and recipes.
- **Multi-session tabs**: independent conversations side by side in `AnvilScreen`; `+` opens one, `×` closes it. Conversations are saved per world, open tabs come back when you rejoin, and **History** lists past ones to reopen or delete.
- **Deterministic building engine**: `build_blueprint` backed by a tick-throttled `CommandDispatcher` and paletted `UndoHistory`.
- **Resilient session core**: modeled after `pi-mono` and `opencode` with typed error classification (`429`, `5xx`, Anthropic `529`, Gemini `RetryInfo`, hard-quota separation), exponential backoff + jitter, outbound image pruning, overflow recovery, canonicalized doom-loop guard, `resume()`, `steer()`, SSE streaming, and cross-restart session persistence.

## Repository layout

- `core/` — **Pure Java 21 (zero Minecraft imports).** `AgentLoop`, `AgentSession`, `ContextManager`, `RetryPolicy`, `ErrorClassifier`, `ProviderException`, `PermissionPolicy`, `ToolRegistry`, `SessionLog`, `SessionSnapshotStore`, `SessionDirectory`, and streaming providers (`OpenAiCompatibleProvider`, `AnthropicProvider`, `GeminiProvider`).
- `mod/` — **Fabric adapter (Minecraft 26.4.1, Java 25).** Pure-Java `builder/` (`Facing`, `BlockStateBuilder`, `StructureCompiler`, `RegionRenderer`), client bridges (`AnvilRuntime`, `CommandDispatcher`, `UndoHistory`, `ChatHistory`), tools (`PerceptionTools`, `WorldEditTools`, `BuilderTools`), and UI (`AnvilScreen`, `AnvilSettingsScreen`, `TranscriptStore`).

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
2. Press **`G`** (rebindable in Controls) or run **`/anvil`** to open `AnvilScreen`.
3. Click **Settings** to pick a provider, enter your API key (optional for Ollama), and choose permission tiers (`ALLOW` / `ASK` / `DENY`).
   - **Preset** fills in the provider, base URL, and default model for OpenAI, Anthropic, Gemini, OpenRouter, Groq, or local Ollama. It keeps your API key, so check the key belongs to that provider. The Ollama preset needs `ollama pull qwen3.8` first.
   - **Summaries** (`llmCompaction`, on by default) has the model summarize older history when it exceeds the token budget, at the cost of an extra API call.
   - The token budget and output limit follow the model. To cap the budget, set `contextTokenBudget` in `config/anvil/anvil.json`; `0` means automatic.
4. Ask Anvil to inspect or build anything—it renders multi-angle contact sheets and iterates on its own work.
