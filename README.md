# SlothSpeak

SlothSpeak is an open-source, bring-your-own-keys Android app for voice conversations with LLMs. It makes the opposite trade-off from most voice assistants: maximum response quality, not minimum latency.

## Why This Exists

Other voice apps use lighter models optimized for low latency. SlothSpeak uses the most capable AI models at maximum reasoning effort, accepts that responses may take minutes, and delivers the answer as natural-sounding speech. The result is voice-driven access to the highest-quality AI reasoning available, without touching a keyboard.

There is no server backend. The app calls AI provider APIs directly from the device.

<table>
  <tr>
    <td><img src="docs/1.jpg" width="300" /></td>
    <td><img src="docs/2.jpg" width="300" /></td>
  </tr>
  <tr>
    <td><img src="docs/3.jpg" width="300" /></td>
    <td><img src="docs/4.jpg" width="300" /></td>
  </tr>
</table>

## Features

**Voice and text Q&A** — Ask by voice or type with the always-available chat composer. Typed questions are answered silently (text only) with a per-answer speaker button that synthesizes and plays the reply on demand; spoken questions are answered with voice playback.

**Live streaming activity timeline** — Responses stream live over SSE (`text/event-stream`) into a chronological `TurnTimeline` rendered directly on the main screen. Each turn displays interleaved reasoning, tool calls, streamed Markdown text, and mid-run steering chips in arrival order, persisted to Room (`qa_pairs.timelineJson`, schema v8) so completed turns replay identically after restarts (with automatic legacy adaptation via `TurnTimeline.fromLegacy` for pre-v8 rows).

**Bounded live thinking box** — `reasoning_content` and `reasoning` traces stream into a compact, bounded 8-line auto-scrolling `ThinkingBlockCard` with user scroll override, collapse toggle, live elapsed duration, and a one-tap full-screen expandable viewer with copy support.

**Inline collapsible tool cards** — MCP, HTTP, Brave Web Search, and Conversation Memory calls appear inline in the timeline as collapsible `ToolCallBlockCard`s with live status transitions (`PREPARING` → `RUNNING` → `AWAITING_APPROVAL` → `SUCCESS` / `ERROR` / `CANCELLED`), structured argument/response previews, and strict auth-header redaction.

**Always-available composer with mid-run steering & graceful Stop** — The bottom composer stays active while a turn is running. Sending a follow-up instruction mid-run queues a live steer (`SteeringQueue`): mid-stream steers abort the current stream and redirect the next step immediately, while mid-tool steers queue cleanly with an option to interrupt the active tool. Tapping **Stop** triggers a non-destructive graceful stop that preserves partial thinking, partial streamed text, and completed tool outputs instead of discarding the turn.

**Rich content & media** — Turns automatically populate a horizontally scrollable **Sources** strip (`SourcesRow` / `SourceExtractor`) from Brave Search results, HTTP GET calls, MCP results, and Markdown links, rendered as dark **Website Link Preview Cards** (`LinkPreviewCard`) with optional opt-in Tier 2 OpenGraph hydration (`OpenGraphFetcher`, off by default in Settings). Inline Markdown images and MCP `image` tool attachments render via SSRF-hardened Coil 3 (`InlineImageBlock` / `SsrfSafeCoilImageLoader`, with a Settings toggle for auto-loading external images) and open in a full-screen pinch-to-zoom lightbox (`ImageLightboxDialog`). MCP base64 images are decoded and stored in app-private `filesDir/media/<conversationId>/` (`MediaStorage`) and deleted automatically when a conversation is deleted or history is cleared.

**TTS Markdown & URL sanitization** — Before text-to-speech chunking, `TtsTextSanitizer` strips fenced code blocks, Markdown formatting, images, citation brackets, and raw URLs (unwrapping `[label](url)` links to their readable label) so spoken answers sound natural.

**Interactive voice mode** — Hands-free continuous conversation using on-device voice activity detection (Silero VAD). After an answer plays back, the app asks "Do you have a follow-up?" and listens for the next question. Say a dismissal phrase ("no", "I'm done", "that's all", …), stay silent, or tap "Stop Conversation" to end. Configurable silence timeout (1–10 s, default 2 s) and an 8-second no-speech timeout.

**Wake word** — Optional "Hey Jarvis" wake word detection running fully on-device with openWakeWord ONNX models bundled in the app (`app/src/main/assets/wakeword/`). Saying the phrase starts a new question. Detection runs only while the app is in the foreground and no pipeline/recording is active.

**On-device streaming STT (English + French)** — The default Speech-to-Text provider (**FUTO**) transcribes locally with the Nemotron 3.5 streaming model (0.6 B, int8) via sherpa-onnx. Words stream onto the capture screen while you speak; when recording stops, the transcript is editable with a character counter and auto-sends 2 seconds after your last edit (or immediately via **Send now**). If live recognition returns no text, the recorded WAV is re-run through batch transcription so the question is not lost. Download the ~650 MB model once from Hugging Face, or import an existing sherpa-onnx model folder. After that, no API key and no network are needed for transcription. English, French, or automatic language selection.

**Cloud STT** — **Together** (`openai/whisper-large-v3`) or any **Custom** OpenAI-compatible `/audio/transcriptions` endpoint (with an optional dedicated custom STT API key).

**On-device TTS (Piper, English + French)** — Pick **On-device (Piper)** as the Text-to-Speech provider to read answers with small local Piper voices through sherpa-onnx. Download the US-English (Lessac) and/or French (SIWIS) voice once (~20 MB each) from Settings → Text-to-Speech, or delete either one later. In **Auto** mode the reply language is detected per answer and the matching voice is used; if only the other voice is downloaded it is used as a fallback, and the language can also be forced to English or Français. After the download, no API key and no network are needed for reading aloud.

**OpenAI-compatible LLM providers** — Connect any OpenAI Chat Completions-compatible endpoint: quick-setup presets for **Z.ai** (`glm-5.3`) and **DeepSeek** (`deepseek-v4-flash`), plus **Custom** for any hosted or self-hosted API (vLLM, Ollama, LM Studio, Together, OpenRouter, etc., with optional API key). Models expose configurable thinking toggle and reasoning effort (`low` / `high` / `max`). See [Supported Models](#supported-models).

**Tool use (agent harness)** — Every configured LLM model can use tools in a ReAct loop: **Brave Web Search** (read-only web search), **HTTP Request** (curl-like GET/POST/PUT/PATCH/DELETE/HEAD) and **Conversation Memory** (`search_memory` / `read_conversation`, see below). Mutating HTTP requests require explicit user approval — Allow once, Always allow host, Always allow all, or Deny — with secrets redacted in the confirmation preview. Every tool call is recorded as a trace (name, arguments, result preview, duration, OK/error) that is persisted with the answer and shown as a collapsible "Tools used (N)" section. See [Tool Harness Architecture](#tool-harness-architecture).

**External MCP servers** — Connect remote Model Context Protocol servers over Streamable HTTP (`2025-03-26` / `2025-06-18`) and their tools join the same agent loop. Configure any number of servers in Settings → Tools with per-server authentication — None, Bearer token, or a custom header (secret values stored encrypted) — and a live **Test & discover tools** check that runs the MCP handshake and lists the server's tools. Discovered tools can be toggled individually, and each server carries an approval policy — `ASK_ALL` (ask for every call; default), `ASK_WRITES` (prompts unless the tool is marked read-only and non-destructive), or `ALWAYS_ALLOW` (no prompts) — plus per-tool always-allow entries and "Always allow `<server>`" granted from the confirmation dialog. Every exposed tool is deterministically namespaced `mcp__<server-slug>__<tool>` so external tools can never collide with or shadow built-in ones. v1 covers remote Streamable HTTP servers; local `stdio` servers and OAuth 2.1 browser flows are out of scope. See [Tool Harness Architecture](#tool-harness-architecture).

**Conversation memory** — The assistant remembers past conversations. An **About me** profile (Settings → Memory) is injected into every system prompt. After each answer, a short summary (≤ 30 words) plus up to six keywords is written in the background while the reply is read aloud, stored in Room (`conversation_memory`, FTS4-indexed) and refined on follow-up turns. The model can then call `search_memory` (read-only, no prompt: FTS4 token search with a `LIKE` fallback over summaries and keywords) and `read_conversation` (full transcript, optionally filtered by a query) — the latter **always** asks for approval via the confirmation dialog, and consent is never persisted. Memories can be read, edited or deleted per conversation in Settings → Memory.

**Reasoning traces** — `reasoning_content` and `reasoning` returned by reasoning models stream live into the bounded 8-line `ThinkingBlockCard`, are persisted in the turn timeline (`timelineJson`) and `reasoningText` column, and can be collapsed or expanded to full screen on any saved answer card.

**TTS providers** — **Android system TTS** (default — free and offline out of the box), **On-device (Piper)** (downloaded English/French voices), **Together** (`canopylabs/orpheus-3b-0.1-ft`, reuses the Together STT key), or any **Custom** OpenAI-compatible `/audio/speech` endpoint (with optional API key).

**Playback controls** — Pause/resume, rewind 20 s, forward 30 s, seek bar across chunks, adjustable speed (0.5x–2.0x). Optional notification sound and 3-second pause before playback begins. Mute mode skips playback entirely while still saving the conversation.

**Audio focus & Bluetooth** — Coexists with other audio apps (e.g. Spotify pauses during recording/playback and resumes during processing). Microphone input is automatically routed through a connected Bluetooth headset (classic SCO and BLE).

**Media session controls** — Headset media buttons and notification transport controls (play, pause, stop) work during answer playback.

**Conversation history** — Browse past conversations, replay audio, mark favorites, delete conversations, or delete audio only to reclaim storage. Multi-turn follow-ups always replay clean user/assistant message pairs from Room (including a compact tool trace digest when tools were used; `reasoning_content` is never echoed).

**Retry from failure** — If any pipeline step fails (transcription, LLM, TTS, playback), retry resumes from that step without re-running earlier steps.

**Background processing** — The entire pipeline runs inside an Android foreground service with partial wake locks (65 minutes for the pipeline, 30 for playback), so it continues even if the user navigates away.

**Encrypted API key storage** — All API keys are stored with AES-256 encryption via AndroidX Security-Crypto `EncryptedSharedPreferences`.

**No intermediate server** — The app does not phone home, collect analytics, or transmit telemetry. All API calls go directly from your device to the provider. Your questions and answers are subject to each provider's own data and privacy policies.

## Supported Models

All LLM providers use OpenAI Chat Completions-compatible endpoints, configured in Settings → LLM → **Add model** via three quick-setup presets:

| Preset | Default Base URL | Default Model ID | Notes |
|--------|-----------------|------------------|-------|
| **Z.ai** | `https://api.z.ai/api/paas/v4/` | `glm-5.3` | Thinking enabled by default (`low` / `high` / `max`); API key required |
| **DeepSeek** | `https://api.deepseek.com/v1/` | `deepseek-v4-flash` | Thinking enabled by default (`max_tokens` defaults to `8192`); API key required |
| **Custom** | User-defined | User-defined (or `/models` discovery) | Any OpenAI-compatible hosted or self-hosted endpoint (vLLM, Ollama, LM Studio, Together, OpenRouter, …); optional API key; `sendThinkingParams` off by default |

Every configured provider appears in Settings → LLM and the flat home-screen model switcher (`ModelSwitcher`). Speech-to-Text defaults to **FUTO** (on-device Nemotron 3.5, no key) and also supports **Together** (`openai/whisper-large-v3`) or a **Custom** `/audio/transcriptions` endpoint. Text-to-Speech defaults to **Android system TTS** (free, offline, always ready) and also supports **On-device (Piper)** (downloaded English + French voices), **Together** (`canopylabs/orpheus-3b-0.1-ft`, reuses the Together STT key), or a **Custom** `/audio/speech` endpoint. Details on provider configuration: [docs/compat-providers.md](docs/compat-providers.md).

### On-device STT model

The FUTO provider runs [NVIDIA Nemotron 3.5 ASR Streaming](https://huggingface.co/csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11) (0.6 B, multilingual) through [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx). The 560 ms int8 ONNX export is downloaded on demand (~650 MB) from Hugging Face and can be deleted from Settings.

While you speak, microphone frames are fed to the recognizer and partial text streams onto the capture screen. Stopping the recording opens a review step with an editable transcript and a live character counter; the question is sent to the LLM 2 seconds after the last edit, or immediately via **Send now**. If live recognition returns no text, the recorded WAV is sent through the regular batch transcription path so the question is not lost.

If you already have the model on the device, choose **Import model folder** and pick the directory containing `encoder.int8.onnx` (or `encoder.onnx`), `decoder.int8.onnx`, `joiner.int8.onnx`, and `tokens.txt`. The files are copied into app storage and renamed to the canonical names. FUTO Keyboard and FUTO Voice Input use private GGUF/`.bin` models, which sherpa-onnx cannot load, so those files cannot be reused directly.

Model weights are licensed under OpenMDW 1.1; sherpa-onnx is Apache-2.0. Wake word models are from [openWakeWord](https://github.com/dscripka/openWakeWord) (Apache-2.0, see `app/src/main/assets/wakeword/ATTRIBUTION.md`).

## End-to-End Pipeline

```
Capture audio (M4A via MediaRecorder, or WAV via AudioRecord for streaming STT/VAD)
    → STT (on-device: FUTO sherpa-onnx streaming · cloud: POST audio/transcriptions via TranscriptionClient)
    → LLM turn (LlmTurnExecutor → OpenAiCompatibleClient SSE stream + AgentHarness tool loop):
         adapter.stepStream → live TurnTimeline updates (throttled via LiveTimelineThrottler)
         → tool calls → ToolRegistry.execute (with MCP image saving & source extraction)
         → optional mid-run steering (SteeringQueue) or graceful Stop → repeat until text answer
    → Save answer text & TurnTimeline JSON to Room immediately (T1: early-saved QAPair, no audio yet)
    → Sanitize Markdown/URLs for speech (TtsTextSanitizer) & split into chunks per synthesizer (fast first chunk + ramp, see docs/tts-limits.md)
    → TTS chunk 0 alone → start playing while chunks 1..N synthesize
         (on-device engines serial; cloud ≤ 3 concurrent, emitted in order)
    → Play with seek/speed controls (buffering at the synthesis frontier), audio focus, MediaSession
    → All chunks OK → save audioFilePaths (T2); failure/cancel → delete session audio, keep text
    → Interactive mode: follow-up prompt + VAD listening → next question
```

The pipeline is a state machine driven by `SlothSpeakService.PipelineState` (`Idle → Transcribing → Transcribed → Thinking → UsingTool → AwaitingToolConfirmation → ThinkingComplete → GeneratingAudio → Playing → Complete`, plus `ListeningForFollowUp`, `InteractiveEnding`, and `Error` with the failed step for retry). Every state change is emitted to the UI through a `StateFlow` and mirrored in the foreground notification.

Two performance-minded details: the conversation and a placeholder QAPair are saved to Room *before* the LLM call (updated after the answer arrives, so nothing is lost on cancel), and text-only questions skip TTS entirely — the speaker button on the answer card synthesizes audio on demand and persists the file paths.

## Architecture

```
Compose UI (MainActivity, screens, components)
        │ collects StateFlows, calls actions
        ▼
ViewModels (Conversation / Settings / History / Memory)
        │ bind to service, own recording + wake word lifecycle
        ▼
SlothSpeakService (bound + started foreground service)
        │ orchestrates the pipeline, playback, follow-up loop, notifications
        ├── api/ OpenAiCompatibleClient (Chat Completions), TranscriptionClient (audio/transcriptions), ModelDiscovery
        ├── service/ LlmTurnExecutor, ConversationSummarizer, BackgroundCompletionNotifier, TtsSessionSweeper
        ├── harness/ AgentHarness + OpenAiCompatibleChatAdapter   ← all configured LLM models
        │       └── tools/ ToolRegistry → ToolPlugins (BraveSearch, HttpRequest, MemoryTools, McpTools)
        ├── mcp/ McpClient (Streamable HTTP), McpJsonRpc, McpToolNaming, McpModels   ← external MCP servers
        ├── audio/ recorders (MediaRecorder, PCM+VAD, streaming), TTS (system, Piper, cloud), player, focus, BT routing
        ├── data/ ApiKeyManager, LegacyPrefsMigration, CompatibleProviders, LlmProviderCatalog, SavedApiKeyLookup, ToolConfigManager, MemoryConfigManager, McpConfigManager
        └── data/db/ Room (conversations, qa_pairs, conversation_memory + FTS4) → history, replay & memory
```

- **Foreground service** — `SlothSpeakService` is bound by the ViewModels and started as a foreground service (`dataSync|mediaPlayback|microphone` when mic permission is granted, degrading to `dataSync|mediaPlayback` without `RECORD_AUDIO`; see `ForegroundServiceTypes.kt`). The pipeline runs in a service coroutine scope; playback runs on a separate job so replaying an old answer doesn't kill an in-flight pipeline. When a prompt finishes while the app is in the background, `BackgroundCompletionNotifier` posts an alerting completion notification (policy in `CompletionNotificationPolicy`).
- **UI layer** — Single activity + Jetpack Compose + Material 3 (dark theme). ViewModels expose `StateFlow`s (pipeline state, session items, provider lists, settings state) that composables collect; all service interaction goes through the binder.
- **Storage & upgrade migration** — Room (v8, `slothspeak_db`, with automatic non-destructive `MIGRATION_7_8` adding `qa_pairs.timelineJson`) stores conversations, QAPairs (including favorites, reasoning text, serialized tool traces, chronological `TurnTimeline` JSON, and any historical saved rich text/model labels) and per-conversation memories (`conversation_memory` with an FTS4 index for `search_memory`). MCP image attachments are written to app-private `<filesDir>/media/<conversationId>/` via `MediaStorage` (never stored as base64 in SQLite) and removed automatically when conversations are deleted or history is cleared. All secrets (provider keys, Together/Custom speech keys, Brave key, host-auth header values, and MCP server secrets in `mcp_secure_prefs`) live in `EncryptedSharedPreferences` (master key AES-256-GCM), which also persists rich-content privacy toggles via `ApiKeyManager`. Non-secret config (compatible provider list, tool toggles, write policy, About me profile, auto-summarise toggle, and MCP server configs and cached tool catalogs in `mcp_config_prefs`) lives in plain `SharedPreferences` as JSON. On upgrade, `LegacyPrefsMigration` performs a one-shot, idempotent migration of legacy `openai` STT/TTS selections to `futo`/`ondevice` and purges removed built-in LLM/OpenAI keys while preserving Together/Custom speech keys, compatible providers, prompts, and preferences.

## Code Overview

`app/src/main/java/com/slothspeak/`:

| Package / file | Responsibility |
|---|---|
| `MainActivity.kt` | Single activity: Compose host, navigation (`main`/`settings`/`history`/`memory`), foreground lifecycle hooks for wake word + follow-up listening |
| `SlothSpeakApplication.kt` | Application class, Room DB singleton |
| `api/` | OpenAI-compatible Chat Completions, audio transcription, and `/models` discovery clients |
| `├ ChatCompletionsService.kt` / `OpenAiCompatibleClient.kt` / `SseChatStreamParser.kt` | Retrofit + OkHttp client for all LLM turns (Z.ai, DeepSeek, Custom), SSE streaming (`stream = true`) with `reasoning_content`/`reasoning` capture, fragmented `tool_calls[]` reassembly, automatic `application/json` fallback, and concurrent service caching |
| `├ TranscriptionService.kt` / `TranscriptionClient.kt` | Cloud STT over OpenAI-compatible `audio/transcriptions` (Together, Custom) |
| `├ ModelDiscovery.kt` | Optional `/models` listing for the LLM provider dialog |
| `└ models/` | Moshi request/response types (`ChatCompletionsModels.kt`, `ErrorResponse.kt`, `TranscriptionResponse.kt`) |
| `audio/` | Recording, playback, speech engines |
| `├ AudioRecorder.kt` | MediaRecorder wrapper (M4A/AAC), 5-minute limit with countdown |
| `├ PcmAudioRecorder.kt` | AudioRecord PCM/WAV capture with Silero VAD auto-stop; feeds the streaming STT frames |
| `├ VadAudioRecorder.kt` | VAD recorder for interactive-mode follow-up listening (WAV output, silence/no-speech timeouts) |
| `├ FutoSttEngine.kt` | On-device sherpa-onnx streaming recognizer (Nemotron 3.5) + `FutoStreamingSession` |
| `├ WakeWordDetector.kt` | openWakeWord ONNX pipeline (melspectrogram → embedding → "Hey Jarvis" classifier) |
| `├ TtsProcessor.kt` / `TtsTextSanitizer.kt` | Sanitizes Markdown/code/URLs before speech and runs progressive TTS chunk synthesis (`Started/ChunkReady/Completed` — chunk 0 alone first, then serial on-device or ≤3 parallel cloud with in-order emission; retries + token-limit split) |
| `├ TtsSynthesizer.kt` | `TtsSynthesizer` interface; `OpenAiCompatibleTtsSynthesizer` (Together / Custom `/audio/speech`) + `OnDeviceTtsSynthesizer` (Android system engine) |
| `├ PiperTtsSynthesizer.kt` | On-device Piper TTS via sherpa-onnx `OfflineTts`: per-reply EN/FR voice selection, single mutex-serialized engine, WAV output |
| `├ AudioPlayer.kt` / `PlaybackLoop.kt` / `PlaybackQueue.kt` | Progressive playback over `PlaybackQueue`: starts at chunk 0 while the rest synthesizes, buffers at the frontier, global-timeline seek with frontier clamping, pause/resume/speed/restart |
| `├ AudioFocusManager.kt` | Audio focus lifecycle (recording vs playback modes, transient-loss resume, phone-call detection) |
| `└ BluetoothAudioRouter.kt` | Mic routing to Bluetooth (API 31+ setCommunicationDevice / legacy SCO) |
| `config/` | |
| `└ SystemPrompts.kt` | Default Q&A and follow-up prompts (editable in Settings); `UserProfilePrompt.kt` appends the user's "About me" profile to every system prompt |
| `data/` | Preferences, provider config, DB |
| `├ ApiKeyManager.kt` | Encrypted prefs for speech/provider settings, STT/TTS config, active provider selection, prompts, and playback/interactive flags |
| `├ LegacyPrefsMigration.kt` | One-shot, idempotent upgrade migration from legacy `openai` STT/TTS to `futo`/`ondevice` and cleanup of removed built-in LLM/OpenAI keys |
| `├ CompatibleProviders.kt` | `CompatibleProviderConfig` (Z.ai / DeepSeek / Custom presets) + `CompatibleProviderManager` (config JSON in plain prefs, keys encrypted) |
| `├ LlmProvider.kt` | `LlmProviderUiState` UI model for configured OpenAI-compatible providers |
| `├ LlmProviderCatalog.kt` | Single source of truth for configured providers, active model, and switching (`LlmProviderStore` abstraction for tests) |
| `├ SavedApiKeyLookup.kt` | Pure endpoint-matching lookup that prefills already-saved API keys when reusing a provider URL |
| `├ SpeechProvider.kt` | `SttProviderUiState` / `TtsProviderUiState` / `PiperVoiceUiState` + download progress projection |
| `├ FutoSttModel.kt` | On-device STT model spec, download/resume/delete/import manager (Hugging Face) |
| `├ PiperTtsModel.kt` | Piper voice catalog (English Lessac, French SIWIS), resumable download + safe tar.bz2 extraction + delete manager (k2-fsa/sherpa-onnx releases) |
| `├ ToolConfigManager.kt` | Tool toggles, Brave key, HTTP write policy, allowed write hosts, host-auth profiles (secrets encrypted) |
| `├ MemoryConfigManager.kt` | "About me" profile and the auto-summarise toggle (plain prefs); summaries themselves live in Room |
| `├ McpConfigManager.kt` | External MCP servers: non-secret config + cached tool catalog in plain prefs (`mcp_config_prefs`), per-server secrets encrypted in `EncryptedSharedPreferences` (`mcp_secret_<id>`); UI projection exposes only `hasSecret` |
| `└ db/` | Room: `SlothSpeakDatabase` (v8, migrations incl. v7→v8 `timelineJson`), `ConversationDao`, `ConversationMemoryDao`, entities `Conversation`, `QAPair` (incl. `timelineJson`, `toolCallsJson`, reasoning, rich text), `ConversationMemory` + FTS4 index |
| `harness/` | Agent loop & live timeline |
| `├ AgentHarness.kt` | Streaming ReAct loop: `adapter.stepStream` → live `TurnTimeline` updates, tool execution, MCP image saving, automatic source extraction, mid-run steering, graceful stop, tool-call budget (default 15), joins reasoning across steps |
| `├ TurnTimeline.kt` / `SourceExtractor.kt` / `SteeringQueue.kt` | Chronological `TurnTimeline` model + Moshi JSON serialization (with auth-header redaction & legacy adaptation), deduplicated SSRF-safe source/image extractor, and thread-safe mid-run steering & stop coordinator |
| `└ LlmChatAdapter.kt` | `LlmChatAdapter` interface (`step` / `stepStream`) + `HarnessMessage` model + OpenAI Chat Completions mapping (`OpenAiCompatibleChatAdapter`) |
| `mcp/` | External Model Context Protocol (MCP) servers |
| `├ McpModels.kt` | Config/result models: `McpServerConfig` (endpoint, auth type, approval policy, cached tools), `McpToolDescriptor` (+ `readOnlyHint`/`destructiveHint` annotations), discovery & call results |
| `├ McpJsonRpc.kt` | Pure JSON-RPC 2.0 builders and MCP parsers (`initialize`, `tools/list`, `tools/call`), SSE (`text/event-stream`) frame extraction, OpenAI-safe `inputSchema` normalization, 1,000-char description cap |
| `├ McpToolNaming.kt` | Deterministic, collision-free `mcp__<serverSlug>__<toolName>` namespacing within OpenAI's `^[a-zA-Z0-9_-]{1,64}$` tool-name rule, with bidirectional resolution |
| `└ McpClient.kt` | OkHttp Streamable HTTP transport: initialize handshake with `Mcp-Session-Id` caching (SHA-256 secret fingerprints, never raw secrets), paginated discovery, bounded 512 KB reads, redirects disabled |
| `service/` | |
| `├ SlothSpeakService.kt` | The orchestrator: pipeline state machine, transcription dispatch, LLM turn handoff, tool-harness wiring + confirmation bridge, background conversation summarisation, TTS, playback, follow-up loop, wake-word foreground, notifications, wake locks, retry, replay |
| `├ LlmTurnExecutor.kt` / `LiveTimelineThrottler.kt` | Executes each LLM turn via `OpenAiCompatibleClient` + `AgentHarness` (wiring `SteeringQueue` and `MediaStorage`), throttling streaming timeline snapshots cleanly for the UI |
| `├ ConversationSummarizer.kt` | Builds the bounded summarisation prompt (existing memory + conversation) and defensively parses the model's summary/keywords reply |
| `├ BackgroundCompletionNotifier.kt` / `CompletionNotificationPolicy.kt` | Posts and clears "Answer ready" / "Request failed" notifications when a prompt completes in the background |
| `├ ForegroundServiceTypes.kt` | Selects `dataSync` / `mediaPlayback` / `microphone` FGS types based on API level and granted permissions |
| `└ TtsSessionSweeper.kt` | Startup cleanup of stale, unreferenced TTS session directories left by process death |
| `tools/` | Tool harness |
| `├ ToolPlugin.kt` | Plugin interface (enabled × configured gating, tool definitions, execution) |
| `├ ToolRegistry.kt` | Routes calls to owning plugin; unknown tool/exception/timeout → `isError` results; truncates outputs |
| `├ ToolTypes.kt` | `ToolDefinition` (MCP-aligned schema), `ToolCall`, `ToolResult`, `ToolTraceEntry` (Moshi-serializable), confirmation types |
| `├ ToolSummaries.kt` | Human-readable one-liners for status display and traces |
| `├ MediaStorage.kt` / `OpenGraphFetcher.kt` / `UrlSafetyValidator.kt` | App-private MCP image storage (`filesDir/media/<convId>/`), opt-in SSRF-safe Tier 2 OpenGraph metadata fetcher (128 KB cap, 64-entry LRU), and HTTPS/public-IP + click-scheme validator |
| `├ ToolSafetyPrompt.kt` | Appends the untrusted-tool-output preamble when tools are active or replayed history contains tool data |
| `├ ToolTraceHistoryDigest.kt` | Builds redacted, bracket-neutralised digests of prior tool calls when replaying conversation history |
| `├ plugins/BraveSearchPlugin.kt`, `plugins/HttpRequestPlugin.kt` | See [Tool Harness Architecture](#tool-harness-architecture) |
| `├ plugins/McpToolsPlugin.kt` | Bridges configured external MCP servers into the registry: per-turn snapshots, bounded lazy discovery, `mcp__<slug>__<tool>` namespacing, approval policies, fail-closed confirmations |
| `└ plugins/MemoryToolsPlugin.kt` | `search_memory` (read-only FTS4/LIKE search over conversation memories) and `read_conversation` (full transcript, always asks first) |
| `ui/` | Compose UI |
| `├ screens/MainScreen.kt` | Home: conversation list, composer entry, recording overlay, pipeline status, playback controls, tool-confirmation dialog |
| `├ screens/SettingsScreen.kt` | Settings host: LLM / Tools / Memory / STT / TTS / Voice / Playback / Interactive / Wake Word / System prompts / History management |
| `├ screens/LlmSettingsSection.kt` | OpenAI-compatible provider list + 3-template add/edit dialog (Z.ai, DeepSeek, Custom) + `/models` discovery + thinking chip |
| `├ screens/ToolsSettingsSection.kt` | Tool toggles (incl. Conversation Memory + external MCP servers), Brave key, write policy, allowed hosts, host-auth profiles |
| `├ screens/McpSettingsDialog.kt` | Add/edit dialog for external MCP servers: endpoint URL, auth mode (None / Bearer token / custom header + secret), approval policy, **Test & discover tools**, per-tool enable toggles |
| `├ screens/MemoryScreen.kt` | Memory page (`memory` route): About me editor, auto-summarise toggle, clear-all, lazy browser of every conversation's memory with an edit/delete dialog |
| `├ screens/SpeechSettingsSection.kt` | STT/TTS provider cards + dialogs, FUTO & Piper model management |
| `├ screens/RecordingOverlay.kt` | Capture overlay: manual countdown / VAD indicator / live transcript / transcript editor with auto-send |
| `├ screens/HistoryScreen.kt` | History list with favorites, detail + replay, delete / delete-audio-only |
| `├ components/ChatComposer.kt` | Always-available bottom composer (mic + send, mid-run Steer and graceful Stop controls) with model pill below |
| `├ components/ModelSwitcher.kt` | Flat active-model pill + provider switcher sheet |
| `├ components/QAPairCard.kt` / `TurnTimelineView.kt` | Q&A card rendering chronological `TurnTimeline` blocks, sources, inline/attached media, and speaker/replay controls |
| `├ components/ThinkingBlockCard.kt` / `ToolCallBlockCard.kt` | Bounded 8-line live-streaming/expandable thinking box and inline collapsible MCP/HTTP/Web Search/Memory tool cards |
| `├ components/SourcesRow.kt` / `LinkPreviewCard.kt` | Horizontally scrollable Sources strip and dark Website Link Preview Cards (with opt-in OpenGraph hydration) |
| `├ components/InlineImageBlock.kt` / `ImageLightboxDialog.kt` | SSRF-hardened Coil 3 inline & local MCP image rendering (`SsrfSafeCoilImageLoader`) and full-screen pinch-zoom lightbox |
| `├ components/StatusIndicator.kt` | Pipeline status (thinking/using tool/awaiting confirmation/generating), cancel/retry, playback controls |
| `├ components/ToolConfirmationDialog.kt` | Approval dialog: HTTP writes (method, URL, redacted headers, body preview), conversation reads (title, explanation, details), and MCP tool calls (server, tool, hints, redacted argument preview); fails closed on dismiss |
| `├ components/RecordButton.kt` | Pulsing stop button |
| `├ markdown/MarkdownText.kt` | Markdown + syntax-highlighted code rendering with URI scheme allow-listing |
| `└ theme/` | Dark Material 3 theme (pure black + green/blue accents), typography |
| `util/` | |
| `├ TextChunker.kt` | Progressive split (`chunkTextProgressive`): short first chunk (~180–300 chars) so playback starts fast, later chunks ramp ×2 to the engine cap (4096 cloud, 3000 system engine, 1500 Piper — see `docs/tts-limits.md`) |
| `└ ReplyLanguageDetector.kt` | Fast EN-vs-FR detection of LLM replies (diacritics + function words, code/URLs stripped) that picks the Piper voice |
| `viewmodel/` | |
| `├ ConversationViewModel.kt` | Service binding, session state, recording lifecycle (manual/VAD/streaming), text questions, playback controls, wake word lifecycle, model switcher state |
| `├ SettingsViewModel.kt` | Provider CRUD/activation, thinking levels, STT/TTS config, prompts, interactive & wake word settings, history management |
| `├ MemoryViewModel.kt` | About me / auto-summarise settings, conversation-memory overview list, edit, delete and clear-all |
| `└ HistoryViewModel.kt` | Conversation browsing, favorites, delete, delete-audio-only, replay resolution |

Tests live in `app/src/test/java/com/slothspeak/` and mirror this structure (api, audio, data, db, harness, tools, ui screenshot tests).

## Provider Architecture

**Single OpenAI-compatible LLM architecture** — Every LLM provider is an instance of `CompatibleProviderConfig` managed by `CompatibleProviderManager` (provider list stored as a JSON array in plain prefs; optional per-provider API keys stored in `EncryptedSharedPreferences`). All LLM turns run through `LlmTurnExecutor`, `AgentHarness`, and `OpenAiCompatibleClient` (`ChatCompletionsService`). Each provider carries: display name, base URL, model ID, optional API key, thinking toggle + reasoning effort, a `sendThinkingParams` switch (on for Z.ai/DeepSeek presets, off by default for Custom so vLLM/Ollama don't HTTP 400 on unknown fields), and optional max tokens.

**History replay** — Conversation history is always replayed cleanly as user/assistant message pairs from Room (including a compact, redacted tool trace digest via `ToolTraceHistoryDigest` when earlier turns used tools). `reasoning_content` is never echoed back in request history (DeepSeek rejects it).

**Catalog & key reuse** — `LlmProviderCatalog` is the single source of truth for configured providers, active selection (auto-falling back to the first configured provider), and switching across Settings (`SettingsViewModel`), the home-screen `ModelSwitcher` (`ConversationViewModel`), and `SlothSpeakService`. `LlmProviderStore` abstracts preference reads so unit tests can use an in-memory store (Robolectric cannot provide `AndroidKeyStore`). `SavedApiKeyLookup` prefills saved API keys when reusing an existing endpoint URL. Adding a new provider or model requires no code — configure it in Settings → LLM → **Add model** (with optional `/models` discovery).

**Speech providers** — `TranscriptionClient` (`TranscriptionService`) handles cloud STT for **Together** (`openai/whisper-large-v3`) and **Custom** `/audio/transcriptions` endpoints (`stt_custom_api_key`), while **FUTO** runs locally on-device via `FutoSttEngine`. `OpenAiCompatibleTtsSynthesizer` handles cloud TTS for **Together** (`canopylabs/orpheus-3b-0.1-ft`, reusing the Together STT key) and **Custom** `/audio/speech` endpoints, alongside on-device **Android system TTS** (`OnDeviceTtsSynthesizer`) and **Piper** (`PiperTtsSynthesizer`).

**Upgrade migration** — `LegacyPrefsMigration` runs once (idempotently) on startup to migrate legacy `openai` STT/TTS selections to `futo`/`ondevice` and purge removed built-in LLM/OpenAI keys while preserving Together/Custom speech keys, compatible providers, prompts, and preferences. Room upgrades automatically via non-destructive schema migrations (up to schema v8 via `MIGRATION_7_8`); historical Q&A cards retain their original model labels and any saved rich text.

## Tool Harness Architecture

Tools are available to **every** configured LLM model via `LlmTurnExecutor` and `AgentHarness`.

- **`ToolPlugin`** — the plugin interface: `isConfigured()` (credentials present) × `isEnabled()` (user toggle). A plugin participates in the agent loop only when both are true. `tools()` returns MCP-aligned `ToolDefinition`s (JSON Schema forwarded verbatim as OpenAI `tools[].function.parameters`); `prepare()` is an optional per-turn hook run before tools are read (snapshot dynamic configuration, bounded lazy discovery); `execute()` may simply throw — the registry converts failures to `isError` results.
- **`ToolRegistry`** — routes each `ToolCall` to the active plugin owning the tool. Unknown/disabled tools, exceptions and timeouts become `isError` results so the loop never crashes. `prepare()` fans out to the active plugins concurrently at the start of every LLM turn, isolating per-plugin failures so one unreachable plugin can never block or fail the turn or its siblings. Outputs are truncated (16,000 chars default). Per-call timeout: 30 s default; the production registry uses 10 minutes because the timeout also covers user time spent on write-confirmation prompts (the plugins' own OkHttp clients bound network time separately). Caller-scope cancellation still propagates.
- **`AgentHarness`** — the ReAct loop: build messages (system prompt → history pairs → question), `adapter.stepStream(messages, activeTools)`; if the model requests tools, execute them and append assistant `tool_calls` + `role=tool` results, then repeat. Stops when the model answers in text or after `DEFAULT_MAX_TOOL_CALLS = 15` (configurable via `maxToolCalls`), at which point one final tool-less step synthesizes an answer. Tool failures are returned to the model as error content so it can retry or answer anyway.
- **`OpenAiCompatibleChatAdapter`** — maps `HarnessMessage` to Chat Completions wire format (assistant tool-call turns replayed with empty `content`; tool results sent as `role=tool` with `tool_call_id` only).
- **Write confirmation** — `HttpRequestPlugin` runs GET/HEAD unattended; POST/PUT/PATCH/DELETE suspend the pipeline (`PipelineState.AwaitingToolConfirmation`) until the user answers `ToolConfirmationDialog`: Allow once / Always allow host (persisted) / Always allow all (persisted policy) / Deny. No handler or a broken confirmation flow fails closed — nothing is sent. Redirects are never followed automatically (a redirected write needs its own confirmation); response bodies are capped at 256 KB; HTML is reduced to readable text. Per-host auth profiles (saved header name/value pairs, values encrypted) are attached automatically and always override model-supplied values for the same header; secrets are redacted (`••••••`) in the preview.
- **`BraveSearchPlugin`** — read-only `brave_web_search` (query, count 1–10, freshness) against the Brave Search API with the key from encrypted prefs. Read-only, so it never triggers a confirmation prompt.
- **`MemoryToolsPlugin`** — conversation memory (issue #18), enabled by default and needing no key. `search_memory` (query, limit 1–50) runs unattended: an FTS4 token search over the stored summaries + keywords (model input is reduced to quoted word tokens, so FTS operators can never reach SQLite) combined with a `LIKE` fallback for partial words and punctuation; results carry the `conversation_id`. `read_conversation` (conversation_id, optional query) exposes a full transcript and therefore **always** suspends the pipeline on a confirmation dialog (`ToolConfirmationKind.CONVERSATION_READ`); only an explicit *Allow once* opens the transcript — Deny, a missing handler, a broken confirmation flow or any persisted HTTP write allowance all fail closed — and consent is never stored. Transcripts are capped at 16,000 characters.
- **`McpToolsPlugin`** — exposes tools from configured external MCP servers (Streamable HTTP, see Features) as a fourth plugin. `prepare()` snapshots the enabled servers for the turn, concurrently lazy-discovers any enabled server with an empty tool cache (8 s per-server timeout), persists the discovered catalog and sync errors, and isolates per-server failures so an offline server never blocks sibling servers or the LLM turn; settings changes take effect on the next turn. Discovered tools are exposed under deterministic, collision-free `mcp__<serverSlug>__<toolName>` names (`McpToolNaming`, sanitized to OpenAI's `^[a-zA-Z0-9_-]{1,64}$` rule with hash-suffix disambiguation) so external tools can never shadow built-in ones, and each `inputSchema` is normalized to an OpenAI-safe object schema (guaranteed `type: object`/`properties`, top-level `$schema` stripped). Approval policies apply per server before any remote call: `ASK_ALL` (default) always prompts; `ASK_WRITES` skips the prompt only when the server hints `readOnlyHint == true` and does not hint `destructiveHint == true` — unannotated tools fail closed and still prompt; `ALWAYS_ALLOW` skips all prompts; per-tool always-allow entries persist from the dialog. Prompts reuse `ToolConfirmationDialog` (`ToolConfirmationKind.MCP_TOOL`) showing the server, raw tool name, read-only/destructive hints and a redacted argument preview capped at 2,000 characters. Everything fails closed: a missing or broken confirmation flow, a dismissal, or an unexpected decision yields an error result with zero remote calls, and servers or tools disabled mid-turn are refused. MCP sessions are closed best-effort when the service shuts down.
- **Background summarisation** — after an answer is saved, `SlothSpeakService` launches `ConversationSummarizer` on `Dispatchers.IO` while the reply is read aloud: the active provider is asked for a ≤ 30-word summary and ≤ 6 keywords, seeded with the conversation's existing memory so follow-ups refine it. Every failure is logged and swallowed; the result is upserted into `conversation_memory` (Room, FTS4 triggers keep the index in sync). Because this runs concurrently with the next turn, `OpenAiCompatibleClient` caches its OkHttp/Retrofit instances in `ConcurrentHashMap`s.
- **Tool traces** — every execution records a `ToolTraceEntry` (name, arguments, 500-char result preview, error flag, duration). The trace list is serialized to JSON, persisted on the QAPair (`toolCallsJson`), and rendered as a collapsible "Tools used (N)" section with OK/Error badges.

## Tech Stack

| Layer | Technology |
|-------|-----------|
| Language | Kotlin |
| UI | Jetpack Compose + Material 3 |
| HTTP | OkHttp 4 + Retrofit 2 |
| JSON | Moshi (codegen) |
| Images & Markdown | Coil 3 (`coil-compose` + `coil-network-okhttp`, SSRF-hardened) + Multiplatform Markdown Renderer |
| Database | Room (v8) |
| Secret storage | EncryptedSharedPreferences (AES-256) |
| Audio recording | MediaRecorder (M4A/AAC) + AudioRecord (PCM/WAV for VAD & streaming STT) |
| Voice activity detection | Silero VAD (android-vad, ONNX Runtime Mobile) |
| On-device STT | sherpa-onnx 2.0.2 (vendored AAR in `app/libs/`) + Nemotron 3.5 streaming model |
| On-device TTS | sherpa-onnx 2.0.2 `OfflineTts` + Piper voices (Lessac EN / SIWIS FR, int8, ~20 MB each, downloaded on demand) |
| Wake word | openWakeWord ONNX models (ONNX Runtime Java API, `app/libs/onnxruntime-android-1.28.2.jar`) |
| Audio playback | MediaPlayer |
| Background work | Foreground Service + Kotlin Coroutines |
| Min / target / compile SDK | 26 (Android 8.0) / 35 / 35 |

## Building

Prerequisites: JDK 21 (the project compiles to JVM 17 bytecode), Android SDK 35, and a `local.properties` containing `sdk.dir=/path/to/android-sdk` (git-ignored).

```bash
git clone https://github.com/JonesSteven/SlothSpeak.git
cd SlothSpeak
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

Configure an OpenAI-compatible LLM provider (Z.ai, DeepSeek, or a Custom / self-hosted endpoint — keyless local endpoints work too!) in Settings; no API keys are required at build time, and on-device STT (FUTO) and TTS (Android system TTS / Piper) also work without cloud keys.

### Tests

```bash
./gradlew test
```

JVM unit tests run under Robolectric (`app/src/test/java/com/slothspeak/`, covering the tool plugins, harness mapping, registry, provider catalog, config managers, and API JSON mapping). UI composables are covered by Roborazzi screenshot tests that render headlessly and write PNGs to `app/build/ui-screenshots/` (build output, not committed). If you change Compose UI code, the screenshot tests must pass; add or update cases only when the visuals actually change.

There is also one connected-device instrumentation test (`app/src/androidTest/…/FutoSttOnDeviceTest.kt`) that downloads the real ~650 MB on-device STT model and transcribes bundled English/French samples — run with `./gradlew connectedDebugAndroidTest` on a physical device.

## Known Limitations

- No transcript review for cloud STT providers — with Together or custom STT the question goes straight to the LLM (the editable transcript step is FUTO-only).
- Cleartext `http://` traffic is disabled by default in `app/src/main/res/xml/network_security_config.xml` (`cleartextTrafficPermitted="false"`), so self-hosted endpoints should use HTTPS (or a local reverse proxy/tunnel) unless cleartext is explicitly enabled in a custom build.
- External MCP servers support remote Streamable HTTP endpoints only — local `stdio` servers and OAuth 2.1 browser flows are out of scope for v1.
- TTS retry regenerates all chunks rather than only failed ones.
- Playback speed above ~2× can outpace on-device synthesis; the player then buffers cleanly at the frontier (the status card shows `Buffering… Generating remaining audio`).
- On-device STT requires a ~650 MB model (downloaded or imported); wake word supports only the bundled "Hey Jarvis" phrase.
- On-device Piper TTS requires at least one downloaded voice (~20 MB each, English and French available); with no voice installed the provider reports itself as unconfigured.
- Follow-up listening is cancelled when the app goes to the background.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for setup, code style, and PR guidelines. For security reports, see [SECURITY.md](SECURITY.md).

## License

MIT — see [LICENSE.md](LICENSE.md).
