# Anvil TODO

## Architecture direction

Anvil operates **alongside the player** (like a coding agent working next to you in the repo—never hijacking your camera, hotbar, or movement).

## World perception & feedback

- [x] **World awareness (perception)**: `capture_screenshot` (live rendered frame via multimodal `ContentBlock.Image`), `read_region` (lossless palette-encoded 3D volume read with exact block IDs/states), `get_player_state`, `scan_nearby_entities`, `get_block_at`, `get_target_info`, `scan_nearby_blocks` (with filter), `get_inventory`
- [x] **Chat & command feedback**: `get_recent_chat` (ring buffer hooked into incoming chat/game messages)

## World interaction (non-intrusive bulk building & commands)

- [x] **Batched commands**: `run_commands`
- [x] **Lossless bulk edits**: `write_region` (mirrors `read_region` palette format + sparse block list, run-length encoded to `/fill` and `/setblock`)
- [x] **High-leverage world helpers**: `fill_box`, `clone_region`, `summon_entity`, `give_item`, `set_time_and_weather`
- [ ] **Survival companion entity (optional future)**: spawn a separate second-player/bot entity with its own inventory and pathfinding for pure survival with zero cheats

## Harness & UX improvements

- [ ] **Interactive permission prompts**: allow approving/denying `ASK` tool calls in-game (clickable chat buttons or keybind) instead of auto-denying
- [ ] **Streaming responses**: stream token deltas to the client overlay/chat as they arrive
- [ ] **In-game config & chat UI**: dedicated Fabric screen for API key/provider/model selection and permission toggles (so players don't have to edit `config/anvil/anvil.json` by hand)
- [ ] **LLM-backed compaction**: optional summarization call via the configured provider when history exceeds the token budget
- [ ] **Persistent session reload**: load/resume previous `.jsonl` sessions from disk
- [ ] **Model/provider presets**: built-in presets for OpenAI, Anthropic, Gemini, OpenRouter, Groq, and local Ollama
