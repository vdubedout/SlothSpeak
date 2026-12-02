# Text-to-Speech Input Limits & Chunking Strategy

## Background (Issue #9)

SlothSpeak previously split all TTS answers with a single hardcoded limit of 4096 characters (matching the generic `/v1/audio/speech` cloud API cap). When on-device TTS was selected, long responses between 4001 and 4096 characters were sent as a single utterance to Android's `TextToSpeech.synthesizeToFile(...)`, which rejected them synchronously with:

```
On-device TTS request rejected (code=-1)
```

(`TextToSpeech.ERROR == -1`).

## Engine Limits

| Synthesizer | Limit | Source |
|---|---|---|
| OpenAI-compatible (`/v1/audio/speech` — Together / Custom) | 4096 chars (`DEFAULT_MAX_CHUNK_SIZE`) | API input limit |
| Android On-Device (`TextToSpeech`) | `TextToSpeech.getMaxSpeechInputLength()` (4000 chars on AOSP) | Android SDK (`android.speech.tts.TextToSpeech`) |
| Piper on-device (`OfflineTts`) | 1500 chars (`PiperTtsSynthesizer.MAX_CHUNK_CHARS`) | Self-imposed: no engine cap, but small chunks keep per-chunk latency and peak memory low on mobile |

Note: Third-party TTS engines installed on Android can report different values from `TextToSpeech.getMaxSpeechInputLength()` or reject inputs near the boundary. `OnDeviceTtsSynthesizer` therefore queries `TextToSpeech.getMaxSpeechInputLength()` dynamically and applies headroom rather than hardcoding 4000.

## Chunking Strategy

1. **Per-synthesizer limit (`TtsSynthesizer.maxChunkChars`)**:
   - `TtsSynthesizer` exposes `val maxChunkChars: Int`, defaulting to `4096` (`TextChunker.DEFAULT_MAX_CHUNK_SIZE`) for OpenAI-compatible endpoints.
   - `OnDeviceTtsSynthesizer` overrides `maxChunkChars` using `min(TextToSpeech.getMaxSpeechInputLength() - 1, 3000)` clamped to at least `1`. On AOSP (4000-char API limit), this yields `3000` characters per chunk, leaving ~1000 characters of headroom below the engine limit while avoiding tiny, choppy utterances.
   - `PiperTtsSynthesizer` overrides `maxChunkChars` with a fixed `1500`: sherpa-onnx imposes no input cap, but shorter chunks synthesize faster and cap the native peak memory. Its `OfflineTts.generate()` calls are serialized on a mutex, so the (now serial) progressive chunks stay ordered and never race the ONNX/espeak-ng runtime.
2. **Sentence-boundary splitting (`TextChunker.chunkText`)**:
   - `TextChunker.chunkText(text, maxChunkSize = DEFAULT_MAX_CHUNK_SIZE)` accepts the synthesizer's `maxChunkChars`.
   - It searches backward up to 500 characters from `maxChunkSize` for sentence-ending punctuation (`.`, `!`, `?`, plus an optional closing `"` that fits within `maxChunkSize`), falling back to the last space in that window, and finally a hard cut at `maxChunkSize` if no whitespace exists.
3. **Progressive splitting for fast first audio (`TextChunker.chunkTextProgressive`)**:
   - Playback no longer waits for the whole answer: chunk 0 is deliberately short so synthesis (and playback) starts within a few seconds, while later chunks are generated in the background and queued.
   - `ChunkProfile(maxChunkChars, firstChunkChars, rampFactor = 2.0)` — chunk 0 is cut at the last sentence end within `[80, firstChunkChars]` (or the first sentence end up to `firstChunkChars × 1.5`, then the last word boundary, then a hard cut); every later chunk gets `min(max, ceil(previous × rampFactor))`, with a small tail (≤ max/5 beyond the budget) merged into the last chunk.
   - Resulting schedules: cloud `300, 600, 1200, 2400, 4096…`; system TTS `240, 480, 960, 1920, 3000…`; Piper `180, 360, 720, 1440, 1500…`. A 2.0 ramp keeps playback stall-free whenever the engine synthesizes at least 2× faster than real time at the chosen playback speed; otherwise `AudioPlayer` buffers cleanly at the frontier and `StatusIndicator` shows `Buffering m:ss / m:ss+ · Generating remaining audio… (n/total)`.
4. **Progressive scheduling (`TtsProcessor.processText` → `Flow<TtsEvent>`)**:
   - Chunk 0 is always synthesized alone first (an auth/quota failure surfaces before any other request).
   - Serial engines (Android system TTS, Piper — one native call at a time) then synthesize strictly in index order; cloud engines run up to `3` concurrent requests but events are emitted strictly in order, so playback is always sequential.
   - Cooperative cancellation: Piper polls a `shouldContinue` callback at sentence boundaries via `generateWithConfigAndCallback` (returning 0 stops the native run), and the Android engine is stopped when the synthesizing coroutine is cancelled — a cancelled chunk never writes a partial file.
5. **Persistence (T1/T2)**:
   - T1: the answer text is saved to Room immediately after the LLM step, before synthesis starts.
   - T2: `audioFilePaths` are saved only when every chunk succeeded. Stop, cancel, or a mid-stream failure keeps the text-only row and deletes the run's session directory; a startup sweep (`TtsSessionSweeper`) also removes stale unreferenced directories left by process death.
6. **Recursive fallback (`TtsProcessor`)**:
   - The recursive `TextChunker.splitInHalf` path remains active for cloud providers that enforce tighter token limits (`"maximum input limit"` errors).
7. **Actionable diagnostics**:
   - When `TextToSpeech.synthesizeToFile` rejects an utterance, `OnDeviceTtsSynthesizer` logs and throws `code`, `chars`, and `engineLimit` so failures are immediately diagnosable.

## Error Recovery

If TTS still fails (for example, missing voice data or an unexpected engine error), `StatusIndicator` displays both **Retry** (when retryable) and **Cancel**. Tapping **Cancel** calls `dismissError()` to return the pipeline to `Idle`, persist the already-generated LLM text answer (when available), clean up any incomplete temporary audio files, and allow immediate follow-up questions while keeping the answer readable on screen.

A TTS-failed pair is persisted with its answer text and no audio, and tapping **Read aloud** (`speakReply`) re-synthesizes audio on demand.
