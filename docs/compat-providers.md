# OpenAI-Compatible Providers (SlothSpeak)

OpenAI Chat Completions-compatible endpoints are **the sole LLM provider architecture** in SlothSpeak. Every configured model runs through a unified pipeline (`LlmTurnExecutor` → `AgentHarness` → `OpenAiCompatibleClient`), with full support for multi-turn replay, reasoning traces, tool calling, and background conversation memory summarization. You can add, configure, and switch between providers entirely from the Settings UI — no code changes required.

## Quick-Setup Presets

| Preset | Default Base URL | Default Model | Thinking | Key Required |
|--------|-----------------|---------------|----------|--------------|
| **Z.ai** | `https://api.z.ai/api/paas/v4/` | `glm-5.3` | Enabled by default (`low` / `high` / `max`); `thinking.type` = enabled/disabled | Yes |
| **DeepSeek** | `https://api.deepseek.com/v1/` | `deepseek-v4-flash` | Enabled by default; `max_tokens` defaults to `8192` | Yes |
| **Custom** | User-defined | User-defined (or `/models` discovery) | Enabled in UI; `sendThinkingParams` OFF by default | Optional |

*(Note: Any OpenAI Chat Completions-compatible provider — including OpenRouter, Together, Groq, vLLM, Ollama, LM Studio, or other hosted/self-hosted endpoints — can be added via the **Custom** preset.)*

## Configuration

Providers are added and edited in **Settings → LLM → Add model** using the three templates (**Z.ai**, **DeepSeek**, **Custom**), with optional `/models` endpoint discovery (`ModelDiscovery`). Only configured providers appear in the list; the active provider is highlighted and exposes its thinking chip and Modify/Delete actions, and the home-screen `ModelSwitcher` pill lets you switch between configured providers with one tap. When reusing an endpoint URL, `SavedApiKeyLookup` automatically prefills a matching saved key.

Each provider instance has:
- **Display Name** — friendly label shown in UI
- **Base URL** — must include up to and including the API version path (e.g. `https://api.z.ai/api/paas/v4/`, `https://api.deepseek.com/v1/`)
- **Model ID** — the model string sent in the `model` field (e.g. `glm-5.3`, `deepseek-v4-flash`, `qwen3.8-27b`)
- **API Key** — stored in `EncryptedSharedPreferences`; optional for Custom providers (no `Authorization` header when blank)
- **Thinking toggle** — enable/disable reasoning/thinking for this provider
- **Reasoning Effort** — Low / High / Max (only sent when thinking is enabled and `sendThinkingParams` is on)
- **Send thinking parameters** — advanced toggle: ON for Z.ai/DeepSeek templates, OFF for Custom (vLLM/Ollama may 400 on unknown `thinking`/`reasoning_effort` fields)
- **Max Tokens** — optional; DeepSeek defaults to 8192 when thinking is enabled

## Thinking / Reasoning Trace

### Capture
When a compatible provider returns `reasoning_content` in the Chat Completions response, it is:
1. Captured as `reasoningText` in the `QAPair` entity
2. Persisted to the Room database
3. Displayed as a collapsible 'View thinking' / 'Hide thinking' section in `QAPairCard`

### Important notes
- **GLM effort fallback**: Z.ai silently falls back to `max` (extremely slow) if `reasoning_effort` is missing or invalid. Always send explicit effort.
- **DeepSeek CoT consumes max_tokens**: Chain-of-thought reasoning counts toward `max_tokens`. Default is 8192 when thinking enabled.
- **Never echo reasoning_content in request history**: Including `reasoning_content` in request messages causes DeepSeek to reject with HTTP 400, and wastes tokens on other providers. History messages (user/assistant pairs) only carry `role` and `content`.

## Self-Hosted (Custom) Providers

For self-hosted models (e.g., via vLLM, Ollama, or LM Studio):

| Platform | Example Base URL | Notes |
|----------|-----------------|-------|
| **vLLM** | `https://vllm.example.ts.net/v1/` | Add `--reasoning-parser` flag to emit `reasoning_content` |
| **Ollama** | `https://ollama.example.ts.net/v1/` | OpenAI-compatible endpoint; may not support `reasoning_content` |
| **LM Studio** | `https://lmstudio.example.ts.net/v1/` | OpenAI-compatible endpoint; local inference |

> **HTTPS & Cleartext HTTP Note:** Android's `app/src/main/res/xml/network_security_config.xml` sets `cleartextTrafficPermitted="false"` by default. Self-hosted endpoints should therefore be fronted by HTTPS (for example, via a local reverse proxy, Tailscale Serve, or Cloudflare/ngrok tunnel) unless cleartext `http://` traffic is explicitly enabled in a custom build.

When using Custom providers:
- API key is **optional** — leave blank for local/self-hosted endpoints without auth
- **Send thinking parameters** is OFF by default (vLLM/Ollama may return HTTP 400 on unknown fields)
- The client still parses `reasoning_content` whenever present in the response
- For vLLM with `--reasoning-parser`, the response will include `reasoning_content` alongside `content`

## Architecture

```
Settings UI / ModelSwitcher
        │
        ▼
LlmProviderCatalog ──► CompatibleProviderManager (SharedPrefs JSON + EncryptedSharedPrefs keys)
        │
        ▼
LlmTurnExecutor ──► AgentHarness / OpenAiCompatibleChatAdapter
                           │
                           ▼
                    OpenAiCompatibleClient ──► ChatCompletionsService (Retrofit)
                                               POST /chat/completions
```

## Request Format

```json
{
  "model": "glm-5.3",
  "messages": [
    {"role": "system", "content": "You are a helpful assistant..."},
    {"role": "user", "content": "Previous question"},
    {"role": "assistant", "content": "Previous answer"},
    {"role": "user", "content": "Current question"}
  ],
  "thinking": {"type": "enabled"},
  "reasoning_effort": "high",
  "max_tokens": 8192
}
```

History messages **never** carry `reasoning_content`. The `thinking` and `reasoning_effort` fields are omitted when thinking is disabled or when `sendThinkingParams` is false for the provider.

---

## Tool use & Conversation Memory

Every configured LLM model runs through `LlmTurnExecutor` and `AgentHarness` (no longer gated by provider family). When at least one tool plugin is enabled **and** configured in Settings → Tools, the model may call `brave_web_search` (Brave Search API), `http_request` (curl-like HTTP), `search_memory`, or `read_conversation` (Conversation Memory); results are fed back, and the loop repeats until the model answers in text. Mutating HTTP requests (POST/PUT/PATCH/DELETE) and `read_conversation` require user approval in a confirmation dialog. After each turn, `ConversationSummarizer` also updates the conversation's memory in the background (when auto-summarise is enabled). See the "Tool Harness Architecture" section of the main [README](../README.md) for details.

Tool-calling support depends on the server exposing the OpenAI `tools` / `tool_calls` Chat Completions fields; self-hosted models without tool-calling support should keep the tools disabled in Settings.
