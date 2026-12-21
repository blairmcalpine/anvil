# Anvil

A provider-agnostic LLM agent harness for **Minecraft 26.4.1** (Fabric).
Plug in an API key from **OpenAI**, **Anthropic**, **Google Gemini**, or any **OpenAI-compatible** endpoint (OpenRouter, Groq, Ollama, LM Studio, vLLM) and give an LLM full player-level access to your Minecraft client.

## Repository layout

Anvil is split into two Gradle modules so the harness itself can be developed and tested **without launching Minecraft**:

- `core/` — **Pure Java (zero Minecraft imports, Java 21).** Contains the agent loop, canonical message/event model, tool registry, permission policy, context compaction, JSONL session logger, and LLM provider adapters.
- `mod/` — **Thin Fabric adapter (Minecraft 26.4.1, Java 25).** Wires `core/` to the Minecraft client via a thread-safe bridge, immutable JSON config, and `/anvil` commands.

Dependency versions are centralized in `gradle/libs.versions.toml`.

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for how the harness design borrows from **pi** and **opencode**.

## Prerequisites

- **JDK 21+** for running `:core:check` / `:core:test` (pure harness tests & checks)
- **JDK 25** for building/running `:mod` (Minecraft 26.4.1 requirement)
  - On macOS with Homebrew: `brew install openjdk@25`

## Quick commands

```bash
# Run pure harness unit tests, Checkstyle, and strict compiler checks (fast, no Minecraft required)
./gradlew :core:check

# Run just the unit tests
./gradlew :core:test

# Check or apply Spotless formatting across the repo
./gradlew spotlessCheck
./gradlew spotlessApply

# Full verification across all modules (requires JDK 25)
./gradlew check

# Build the Fabric mod JAR (requires JDK 25)
./gradlew :mod:build

# Launch a dev Minecraft client with Anvil loaded (requires JDK 25)
./gradlew :mod:runClient
```

## Code quality & conventions

- **Version catalog:** `gradle/libs.versions.toml`
- **Formatting:** Spotless (`./gradlew spotlessApply`) + `.editorconfig` (tab indentation for Java/Gradle, 2 spaces for JSON/TOML/XML)
- **Static checks:** Checkstyle (`config/checkstyle/checkstyle.xml`) with zero warnings allowed
- **Compiler flags:** `-Xlint:all,-serial,-classfile` across subprojects, plus `-Werror` on `:core`

## Configuration

On first launch, Anvil creates `config/anvil/anvil.json` inside your Minecraft directory:

```json
{
  "provider": "openai",
  "baseUrl": "",
  "apiKey": "sk-...",
  "model": "gpt-4.1",
  "maxSteps": 20,
  "contextTokenBudget": 32000,
  "permissions": {
    "READ": "ALLOW",
    "WORLD_ACTION": "ALLOW",
    "CHAT": "ASK",
    "COMMAND": "ASK"
  }
}
```

Supported `provider` values:
- `"openai"` (default `https://api.openai.com/v1`)
- `"openrouter"` (default `https://openrouter.ai/api/v1`)
- `"groq"` (default `https://api.groq.com/openai/v1`)
- `"ollama"` (default `http://localhost:11434/v1`, no API key required)
- `"openai-compatible"` (set `baseUrl` for LM Studio, vLLM, etc.; API key optional when `baseUrl` is set)
- `"anthropic"` (default `https://api.anthropic.com`)
- `"gemini"` (default `https://generativelanguage.googleapis.com`, API key sent via `x-goog-api-key` header)

## In-game commands

- `/anvil ask <prompt>` — give the agent a task or question
- `/anvil stop` — cancel the active run
- `/anvil clear` — reset conversation history
- `/anvil reload` — reload `config/anvil/anvil.json` and rebuild the provider
