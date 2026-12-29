# Security Policy

## Supported Versions

| Version | Supported |
|---------|-----------|
| Latest  | Yes       |

## Reporting a Vulnerability

If you discover a security vulnerability in SlothSpeak, please report it responsibly.

**Do not open a public GitHub issue for security vulnerabilities.**

Instead, please report vulnerabilities by emailing the maintainers or using [GitHub's private vulnerability reporting](https://github.com/JonesSteven/SlothSpeak/security/advisories/new).

Please include the following in your report:

- A description of the vulnerability
- Steps to reproduce the issue
- The potential impact
- Any suggested fixes (if applicable)

## Response Timeline

- **Acknowledgment**: We will acknowledge receipt of your report within 72 hours
- **Assessment**: We will assess the vulnerability and determine its severity within 7 days
- **Fix**: Critical vulnerabilities will be prioritized for a fix as soon as possible
- **Disclosure**: We will coordinate with you on public disclosure timing

## Security Considerations

### API Key Storage

SlothSpeak stores API keys locally on the device using Android's `EncryptedSharedPreferences` with AES-256-GCM encryption. API keys are never transmitted to any server other than the respective AI provider's API endpoint.

### External MCP Servers

SlothSpeak can invoke tools exposed by external Model Context Protocol (MCP) servers over Streamable HTTP. These connections follow the same no-intermediate-server principle as every other API call: the app talks to the configured MCP endpoint directly from the device, and only that server ever sees the request.

**Credential isolation**

- Bearer tokens and custom header values are stored exclusively in `EncryptedSharedPreferences` (`mcp_secure_prefs`, AES-256-GCM), keyed by `mcp_secret_<serverId>`.
- Server metadata and the cached tool catalog live in plain preferences (`mcp_config_prefs`) and never contain secrets. Deleting a server removes both its config and its stored secret, and switching a server's auth mode to None clears the secret immediately so no stale credentials are left behind.
- Secrets never appear in logs, in the Settings UI (the UI state, `McpServerUiState`, exposes only a `hasSecret` boolean), in confirmation dialogs, or in persisted tool traces.
- In-memory MCP session cache keys never contain the raw secret — they use a SHA-256 fingerprint of it, so a cached session is invalidated when the URL, auth mode, header name, or secret changes without ever keeping the plaintext around.

**Network hardening**

- Automatic redirects are disabled (`followRedirects(false)` / `followSslRedirects(false)`) so Authorization headers are never replayed to a redirect target; a redirect response fails the call and asks the user to update the endpoint URL instead.
- Custom auth header names are validated against the RFC 9110 token grammar, and reserved transport/protocol headers (`Accept`, `Content-Type`, `Content-Length`, `Transfer-Encoding`, `Host`, `Connection`, `Mcp-Session-Id`, `Mcp-Protocol-Version`) can never be overridden by a custom auth header. Header values are restricted to printable ASCII so control characters cannot be smuggled into an auth header, and secret values are never included in validation error messages.
- Response sizes and catalogs are bounded: 512 KB per response, 50 tools per server, 10 `tools/list` pagination pages, and 1,000 characters per tool description.
- Cleartext `http://` is blocked by Android's `network_security_config.xml` (`cleartextTrafficPermitted="false"`) — MCP endpoints must use HTTPS unless cleartext is explicitly enabled in a custom build.

**Fail-closed approvals & untrusted output containment**

- The default approval policy for every new server is ask-every-call (`ASK_ALL`). `ASK_WRITES` skips the prompt only when the server explicitly hints `readOnlyHint == true` and does not hint `destructiveHint == true`; tools without annotations always prompt (fail closed). `ALWAYS_ALLOW` and per-tool "always allow" entries are opt-in only.
- MCP tool invocations go through the same `ToolConfirmationDialog` as other sensitive tools (`ToolConfirmationKind.MCP_TOOL`), showing the server, raw tool name, read-only/destructive hints, and a redacted argument preview (secrets scrubbed, capped at 2,000 characters). Dismissing the dialog, a missing confirmation handler, a broken confirmation flow, or an unexpected decision all fail closed — the tool call never leaves the device.
- Exposed tool names are deterministically namespaced as `mcp__<server-slug>__<tool>`, so an external tool can never shadow or collide with a built-in tool.
- Results returned by MCP tools are treated as untrusted data: persisted tool traces and replayed conversation history pass through the same redacted, bracket-neutralised digest pipeline (`ToolTraceHistoryDigest`) used for every tool, and the tool-safety system-prompt preamble (`ToolSafetyPrompt`) stays active whenever tool output is in play.

### Rich Content, Media & Timeline Hardening

Because LLM responses, web search snippets, HTTP responses, and MCP tool outputs are untrusted content, SlothSpeak enforces strict defense-in-depth boundaries across inline images, link previews, clickable links, and persisted turn timelines:

**HTTPS-only & SSRF-hardened network loading (`UrlSafetyValidator` & `SsrfSafeCoilImageLoader`)**

- All external image URLs, thumbnail URLs, MCP resource URLs, and OpenGraph preview targets must pass `UrlSafetyValidator.isSafeExternalHttpsUrl`: strictly `https://`, non-empty public hostname, blocking `localhost`, `.localhost`, `.local`, `.internal`, and numeric IPv4/IPv6 literals (including decimal/octal/hex/short `inet_aton` forms and IPv4-mapped IPv6 addresses) that resolve to loopback (`127.0.0.0/8`, `::1`), RFC 1918 private networks (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), link-local / cloud metadata (`169.254.0.0/16`, `fe80::/10`), CGNAT (`100.64.0.0/10`), ULA (`fc00::/7`), multicast, or reserved ranges.
- External image loading uses a dedicated `SsrfSafeCoilImageLoader` with `.serviceLoaderEnabled(false)` (disabling Coil's unsandboxed ServiceLoader network auto-discovery) and explicitly registers `OkHttpNetworkFetcherFactory` backed by `UrlSafetyValidator.createSsrfSafeOkHttpClient()`.
- `createSsrfSafeOkHttpClient()` enforces fail-closed SSRF-safe DNS (`createSsrfSafeDns`, rejecting resolution if any returned address is blocked), re-validates every HTTP redirect target (blocking HTTPS→HTTP downgrades and redirects to private/local hosts), verifies the connected socket `InetAddress` against DNS rebinding, enforces bounded timeouts, and strips `Authorization`, `Cookie`, and `Proxy-Authorization` headers so app credentials never leak to third-party origins.
- Users can also disable automatic external image loading in Settings (**Auto-load external images**), turning remote images into explicit tap-to-load cards while continuing to render app-private local MCP attachments offline.

**Opt-in Tier 2 OpenGraph link preview fetcher (`OpenGraphFetcher`)**

- Website link preview cards hydrate first from zero-network Tier 1 metadata (Brave Search results, HTTP GET URLs, MCP resource metadata, and Markdown links).
- Tier 2 OpenGraph fetching (`OpenGraphFetcher`) is **opt-in and disabled by default** in Settings (**OpenGraph link previews**). When enabled, requests run exclusively through `UrlSafetyValidator.createSsrfSafeOkHttpClient()`, verify HTML content types, read at most **128 KB** (`MAX_HEAD_BYTES = 131_072`) stopping early as soon as `</head>` is reached, validate extracted `og:image` URLs against `isSafeExternalHttpsUrl`, and cache results in a thread-safe bounded **64-entry LRU cache**.

**Strict auth-header redaction on persisted `TurnTimeline` details**

- `TurnTimeline` JSON serialization (`TurnTimeline.toJson`) and deserialization (`TurnTimeline.fromJson`) both apply `sanitizeHeaders` to `HttpCallDetails.sanitizedHeaders`, stripping `Authorization`, `Proxy-Authorization`, `X-Api-Key`, `Api-Key`, `Cookie`, `Set-Cookie`, and any header whose lowercase name contains `auth`, `token`, `secret`, `key`, `cookie`, `credential`, or `password`.
- Live HTTP and MCP tool confirmation and timeline builders apply the same sanitization before emitting snapshots so secrets are never persisted in `qa_pairs.timelineJson` or surfaced in inline tool cards.

**App-private MCP image storage (`MediaStorage`)**

- Base64 image blocks returned by MCP `tools/call` responses are never placed in LLM prompt text, `TurnTimeline` JSON, or Room/SQLite rows.
- Instead, `MediaStorage` decodes and writes validated images atomically to app-private `<filesDir>/media/<conversationId>/<uuid>.<ext>`, storing only the relative path (`media/<conversationId>/<uuid>.<ext>`) in `TurnTimeline.media`.
- `MediaStorage` enforces a strict raster MIME allowlist (`image/png`, `image/jpeg`, `image/jpg`, `image/webp`, `image/gif` — SVG and non-image MIME types are rejected), enforces a **10 MB** decoded size cap (`MAX_DECODED_BYTES`) with a pre-allocation encoded-length check, and validates all file lookups (`resolveFile`) via canonical path prefix checks that reject empty paths, absolute paths, null bytes, backslashes, `..` traversal, and symlinks escaping `<filesDir>/media/`.
- Conversation media directories are deleted automatically when a conversation is deleted (from History, Settings, or abandoned early-saved turns) and `<filesDir>/media/` is removed cleanly on **Clear all history**.

**Fail-closed clickable URI scheme allowlist**

- All clickable links in Markdown answers (`MarkdownText`), `SourcesRow`, `LinkPreviewCard`, and `InlineImageBlock` / `ImageLightboxDialog` are validated fail-closed via `UrlSafetyValidator.isSafeClickUrl` / `isAllowedMarkdownUri`, allowing only `http`, `https`, and `mailto` URIs. Schemes such as `javascript:`, `file:`, `content:`, `intent:`, and `data:` are silently rejected so untrusted LLM output cannot launch arbitrary Android intents or access local content providers.

### Data Handling

- All API calls go directly from the device to the user-configured providers (e.g., Z.ai, DeepSeek, Together, Brave Search, external MCP servers, or custom OpenAI-compatible endpoints)
- Cleartext `http://` traffic is blocked by default via Android's `network_security_config.xml` (`cleartextTrafficPermitted="false"`) so credentials and conversations travel over HTTPS unless cleartext is explicitly enabled in a custom build
- No intermediate server, analytics, or telemetry
- Conversation history, audio files, and MCP media attachments are stored locally in app-private storage on the device
- The app sets `android:allowBackup="false"` to prevent backup of sensitive data

### Audio Recording

- The microphone is only activated when the user initiates recording or during interactive voice mode follow-up listening
- Audio files are stored in the app's private directory
- Users can delete all audio files from Settings

### Permissions

The app requests only the permissions necessary for its functionality:

- `RECORD_AUDIO` — Voice recording
- `INTERNET` — API calls to AI providers
- `FOREGROUND_SERVICE` — Background pipeline processing
- `WAKE_LOCK` — Prevent CPU sleep during long API calls
- `BLUETOOTH_CONNECT` — Optional Bluetooth headset routing
- `POST_NOTIFICATIONS` — Pipeline status notifications

## Best Practices for Users

- Set spending limits on your AI provider accounts
- Revoke and rotate API keys if you suspect they have been compromised
- Keep your device secure with a screen lock
- Update to the latest version of SlothSpeak for security fixes
