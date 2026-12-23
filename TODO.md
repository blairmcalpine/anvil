# Anvil TODO

## Next up

- [x] **Remove `capture_screenshot`** (rely on `render_region` / `render_camera` instead of photographing the player's own screen)
- [x] **Proper collapsible tool call dropdowns** (hide tool result text/images until the user clicks the tool dropdown to expand it)
- [x] **Chat bubble UI layout** (right-align player messages in distinct text bubbles, left-align assistant messages—similar to Grok Build)
- [ ] **Multi-session tabs** (create, switch between, and navigate sessions via tabs in `AnvilScreen`)
- [x] **Give internet access** (`web_fetch` SSRF-safe read-only HTTP GET tool for looking up building tutorials, recipes, block IDs, and references)
- [x] **Fix visualization tools** (improved `render_region` accuracy/readability, added `render_camera` and `check_build` for off-camera inspection)
- [x] **Build on the floor** (`find_ground` surface scanning and grounding checks so builds sit flush on terrain instead of floating or sinking)

## Architecture direction

Anvil operates **alongside the player** (like a coding agent working next to you in the repo—never hijacking your camera, hotbar, or movement).

## World perception & feedback

- [x] **World awareness (perception)**: `render_region` / `render_camera` (off-screen renders via multimodal `ContentBlock.Image`), `read_region` (lossless palette-encoded 3D volume read with exact block IDs/states), `get_player_state`, `scan_nearby_entities`, `get_block_at`, `get_target_info`, `scan_nearby_blocks` (with filter), `get_inventory`
- [x] **Chat & command feedback**: `get_recent_chat` (ring buffer hooked into incoming chat/game messages)

## World interaction (non-intrusive bulk building & commands)

- [x] **Batched commands**: `run_commands`
- [x] **Lossless bulk edits**: `write_region` (mirrors `read_region` palette format + sparse block list, run-length encoded to `/fill` and `/setblock`)
- [x] **High-leverage world helpers**: `fill_box`, `clone_region`, `summon_entity`, `give_item`, `set_time_and_weather`
- [ ] **Survival companion entity (optional future)**: spawn a separate second-player/bot entity with its own inventory and pathfinding for pure survival with zero cheats

## Harness & UX improvements

- [x] **Interactive permission prompts**: inline **Allow / Always / Deny** approval banner in `AnvilScreen`
- [x] **Streaming responses**: SSE token streaming across OpenAI-compatible, Anthropic, and Gemini providers
- [x] **In-game config & chat UI**: dedicated `AnvilScreen` (`G` / `/anvil`) and `AnvilSettingsScreen`
- [ ] **LLM-backed compaction**: optional summarization call via the configured provider when history exceeds the token budget
- [x] **Persistent session reload**: canonical `SessionSnapshotStore` saved/restored across restarts
- [ ] **Model/provider presets**: built-in presets for OpenAI, Anthropic, Gemini, OpenRouter, Groq, and local Ollama
