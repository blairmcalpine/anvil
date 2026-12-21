# Anvil TODO

## Player interaction tools (full survival + creative + command parity)

- [ ] **Movement & navigation**: `move_to`, `walk`, `sprint`, `jump`, `sneak`, `swim`, stop/unstuck detection
- [ ] **Combat & block interaction**: `mine_block`, `place_block`, `attack_entity`, `use_item` (right-click block/entity/air)
- [ ] **Inventory & hotbar**: `get_inventory`, `select_hotbar_slot`, `swap_slots`, `drop_item`, `eat_food`, `craft_item`, `interact_container` (chests, furnaces, crafting tables)
- [ ] **World awareness**: `scan_nearby_entities`, `get_block_at`, `get_target_info` (crosshair raycast), `get_recent_chat`, `get_status_effects`
- [ ] **Creative-specific helpers**: `creative_pick_item`, `set_flying`

## Harness & UX improvements

- [ ] **Interactive permission prompts**: allow approving/denying `ASK` tool calls in-game (clickable chat buttons or keybind) instead of auto-denying
- [ ] **Streaming responses**: stream token deltas to the client overlay/chat as they arrive
- [ ] **In-game config & chat UI**: dedicated Fabric screen for API key/provider/model selection and permission toggles (so players don't have to edit `config/anvil/anvil.json` by hand)
- [ ] **LLM-backed compaction**: optional summarization call via the configured provider when history exceeds the token budget
- [ ] **Persistent session reload**: load/resume previous `.jsonl` sessions from disk
- [ ] **Model/provider presets**: built-in presets for OpenAI, Anthropic, Gemini, OpenRouter, Groq, and local Ollama
