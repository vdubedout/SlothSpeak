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

### Data Handling

- All API calls go directly from the device to the user-configured providers (e.g., Z.ai, DeepSeek, Together, Brave Search, external MCP servers, or custom OpenAI-compatible endpoints)
- Cleartext `http://` traffic is blocked by default via Android's `network_security_config.xml` (`cleartextTrafficPermitted="false"`) so credentials and conversations travel over HTTPS unless cleartext is explicitly enabled in a custom build
- No intermediate server, analytics, or telemetry
- Conversation history and audio files are stored locally on the device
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
