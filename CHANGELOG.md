# Changelog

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
