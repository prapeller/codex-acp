# Changelog

## 0.0.5

### Added

- Export a saved chat from **Codex History** as a TXT transcript or a ZIP with its transcript, recorded events, session metadata, and available attachments.
- Drag images and MP4 files directly into the chat composer.

### Fixed

- Managed ACP updates can activate adapter 2.18.0. The launcher supports its session rewind, interrupted-request retry, and saved-chat resume paths.
- The **Requests** journal opens with enough room for its table columns.
- The MP4 audio transcription prompt points to **Status → Sign In** in an OpenAI chat.

## 0.0.4

### Added

- The chat progress indicator shows preparation, waiting, reasoning, tool activity, and streaming stages with elapsed time.
- **Reconnect and retry** appears after 45 seconds without a response for eligible OpenAI requests. The plugin stops the request, checks that the interrupted turn is still last and has no model or tool activity, and resends the original message and attachments after rewinding it. Any new draft stays in the composer.
- Saved OpenAI chats refresh before sending the next message after 15 minutes of inactivity. The refresh is skipped while subagents or background terminals are active.

### Fixed

- Managed ACP updates can activate adapter 2.17.0. The launcher handles its workspace configuration, session cursor changes, and session mode requests alongside earlier adapter versions.
- The screenshot selection overlay and crop align across fractionally scaled X11 monitors. Screenshots use FFmpeg's X11 capture when the video tools are available, with Java screen capture as a fallback.

## 0.0.3

### Provider context and permissions

Configure separate global profiles for OpenAI and Ollama. Choose project instructions, tools, MCP access, and per-mode instructions for apply_patch, shell confirmation, and web search confirmation. Allow MCP by server or individual tool. Grant a requested capability from the composer for the next turn. Set the context window, automatic compaction threshold, and input-token warning separately. Apply changes to reconnect the matching idle chat while preserving history and the draft.

### Model request journal

Opt in to recording outgoing requests and incoming responses, including background calls and context compaction. Inspect request purpose, status, model, input, output, cached input, and estimated token cost. View totals and reasoning tokens when reported. Browse paginated bodies, raw formatting, field and context sizes, and tool schemas. Open the latest request as JSON or compare applied and edited context against the same capture without sending another request.

### Screen recording and video analysis

Record a screen region for up to five minutes with optional microphone audio, then attach the MP4 or save it to disk. OpenAI and Ollama can analyze timestamped frames with image-capable models. Audio transcription uses the existing ChatGPT sign-in, and sent messages show clickable frames and the transcript. The plugin offers to install FFmpeg and FFprobe on first use and supports bundling them for offline installation.

### Screenshots and annotations

Capture and crop a screen region from the composer. Add arrows, shapes, or text, or pixelate part of the image. Attach the result, copy it to the clipboard, or save it as PNG.

### Settings and effective configuration

Open the gear beside Open in Codex CLI to reach ACP, Codex, Context, and Requests. Choose the settings language from the title bar and maximize, restore, or close the window. It stays above the IDE when you click elsewhere. Browse effective Codex configuration, setting origins, feature flags, managed requirements, and session overrides. Open source files and edit supported values in user config. Higher-priority settings can override user config.

### Chat controls and history

Use the chat toolbar for provider, model, reasoning, permissions, collaboration mode, and speed where supported. Switching providers in an existing chat forks the conversation. Control model-generated chat titles and next-message suggestions independently. With title generation disabled, the first message supplies the title. Archive, restore, or delete conversations from the history list. Long messages wrap in the transcript, sending scrolls to the latest turn, and controls and status indicators have updated tooltips.

### Provider diagnostics and recording retention

For Ollama, inspect the proxy JSON and compare the selected model with the one Codex requested. Recording starts when applied and stays in memory. For OpenAI, Apply reconnects the current idle chat. Temporary trace files can include the outgoing request, prepared prompt, and WebSocket warmup context when captured. Closing the connection removes its temporary files. Recording is off by default, starts with an empty journal, and shows up to 100 requests per connection subject to capture limits. Captured bodies can contain instructions, conversation history, files, attachments, and tool data.

## 0.0.2

### Added

- Choose **OpenAI** or **Ollama** in the composer. Discover models installed on the Ollama server, including Llama, and attach images when the selected model supports vision. Ollama file edits can use the same full-file diff and approval workflow as OpenAI.
- Switch providers in a new chat while keeping the draft, or fork an existing conversation to continue with the other provider and its prior history. The plugin remembers model preferences per provider and shows the saved provider in **Codex History**.
- Open **Status** for provider-specific information. OpenAI shows its account, workspace, and limits when available. Ollama adds server address and version, model input capabilities, reported context length, and session token usage when available.
- Use voice dictation on Windows, macOS, and Linux. Java Sound records from the microphone and ChatGPT transcribes the audio.
- A blue dot beside **Codex ACP** opens the IDE's **Plugins** settings when the IDE finds a compatible plugin update.

### Fixed

- The embedded **Codex CLI** carries the Ollama provider and selected model when starting or resuming a session. Returning to chat restores the provider.
- Failed turns display the error and are marked **Interrupted** in the live transcript. Reopening a saved chat also replays turn errors from both legacy and paginated history.
- Markdown styling stays scoped to the chat document. Files that need a refresh can be revealed in the IDE's Project view.
- Command approvals and expanded transcript cards use the same blue text for the full command. Image attachments show a compact filename and reveal the full name on hover.

## 0.0.1

- Adds the **Codex ACP** tool window for OpenAI Codex, with managed Node.js, ACP adapter, and Codex CLI setup.
- Supports chat attachments, clickable file references, edit approval diffs, and conversation rewind with file restoration.
- Organizes saved conversations into projects and supports forking, archiving, restoring, and deleting chats.
- Provides model, reasoning, and permission controls, account usage limits, and a handoff to Codex CLI.
