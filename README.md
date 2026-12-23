# Codex ACP for JetBrains IDEs

Chat with Codex in a dedicated JetBrains tool window through the Agent Client Protocol (ACP). Use OpenAI or an Ollama server, review file changes in the IDE, and continue the same conversation in the embedded Codex CLI.

## What's new in 0.0.4

- **ACP 2.17.0 compatibility.** Install adapter 2.17.0 from the **ACP** version menu.
- **Request progress and retry.** The chat shows the current stage and elapsed time. Eligible OpenAI requests offer **Reconnect and retry** after 45 seconds without model or tool activity.
- **Idle OpenAI chats.** When you send the next message after 15 minutes of inactivity, the plugin refreshes an eligible saved conversation before sending.
- **Screenshots on Linux X11.** Region selection and cropping handle fractional display scaling across monitors. Screenshots can use FFmpeg's X11 capture to avoid partial black frames.

## Chat and attachments

- Start with **New Chat** or reopen a saved conversation. Responses stream in Markdown alongside plans, tool activity, and command output when the agent supplies them. Stop an active response from the composer or use **Jump to latest message** to return to the bottom of the transcript.
- The progress indicator shows elapsed time and stages such as **Preparing request**, **Waiting for response**, **Thinking**, and **Using tools**. After 15 minutes of inactivity in an open, saved OpenAI chat, the plugin refreshes the idle session before sending the next message. It skips the refresh while subagents or background terminals are running and keeps the draft if the refresh fails.
- For OpenAI requests that support rollback, **Reconnect and retry** appears after 45 seconds of waiting for the first response. Clicking it stops the request. The plugin resends the original message and attachments only if the interrupted turn is still the last turn and contains no model or tool activity. A new draft stays in the composer.
- Attach or paste files and images. Click an image attachment to open it and hover over its label for the full name. Image input requires a model that supports it. Click file references to open the cited location in the editor and reveal the file in the Project view.
- Type `/` for available slash commands. Press **Enter** to send and **Shift+Enter** for a new line. Drag the handle above the composer to resize it.
- On Windows, macOS, and Linux, use the microphone button for voice dictation. Right-click it to pick a language or enable auto-detection. Dictation uses the system microphone through Java Sound and requires a ChatGPT sign-in in Codex. The plugin sends the recording to ChatGPT and inserts the transcription into the editable draft.

## Screenshots and screen recording

- Click the screenshot button to select and crop a screen region. Add arrows, shapes, or text, or pixelate part of the image. Attach the result, copy it to the clipboard, or save it as PNG.
- On Linux X11, the screenshot editor accounts for fractional display scaling when selecting a region across monitors. It uses FFmpeg's X11 capture when the video tools are available and falls back to Java's screen capture if needed.
- Click the video camera beside the screenshot button to record a screen region for up to five minutes. Turn off **Microphone** to capture the screen without audio. Click **Stop** to add the MP4 to the draft, or use **Save MP4 As…** from the attachment's context menu.
- In both OpenAI and Ollama chats, an image-capable model can analyze timestamped frames. The plugin sends MP4 audio to ChatGPT for transcription using your Codex sign-in. Sent messages show clickable frames and the transcript when available. Frame and speech timestamps are approximate.

## Providers and session controls

- **Provider.** Choose **OpenAI** or **Ollama**. For Ollama, run a server with at least one installed model and pick that model in the composer. Llama is available when installed on that server. The plugin uses `http://localhost:11434/v1` by default. To use a different port or endpoint, set `CODEX_OSS_PORT` or `CODEX_OSS_BASE_URL` in the IDE's environment.
- **Switch Provider.** In a fresh chat, switch providers and keep the draft. In an existing conversation, confirm **Fork Chat** to carry its history into a branch under the selected provider. Saved chats open with their recorded provider, and model preferences are remembered separately for OpenAI and Ollama.
- **Model and Reasoning.** Select an available model and, when supported, its reasoning effort.
- **Mode.** Choose an available permission mode such as **Read-only**, **Workspace access**, **Auto review**, or **Full access**. Read-only requires approval for file edits and network access.
- **Collaboration and Speed.** Choose **Default** or **Plan** under Collaboration. Under Speed, choose **Normal** or an available **Fast** or **Ultrafast** tier. The provider and session determine which controls and options are available.

## Settings and model requests

Open the gear next to **Open in Codex CLI** in the Codex ACP toolbar. Use the settings title bar to choose a language, maximize, restore, or close the window. The settings window stays above the IDE when you click elsewhere.

- **ACP** saves preferences globally and applies them to open chats. Use the chat toolbar for model and session controls. Turn off model-generated chat titles to use the first message as the title. Turn off next-message suggestions to stop their background model requests.
- **Codex** shows the effective configuration, its sources, available feature flags, managed requirements, and session overrides. Open a config file in the editor or update a user setting by entering its key and JSON value. Project, session, and managed overrides can take precedence.
- **Requests** shows outgoing model requests and incoming responses for the open chat connection, including background calls. Select either row to view its recorded body. The table shows input, output, cached input, and estimated USD cost in separate columns. The request viewer also shows compact JSON sizes by field and context section, and the tool schemas. Turn on recording in **ACP**. Changing OpenAI recording with **Apply** reconnects the current idle chat and clears its temporary recordings. Other OpenAI connections pick up the recording change on reconnect. Ollama retains bodies in memory. OpenAI uses the local Codex trace and can also show the prepared prompt and WebSocket warmup context.
- The footer in **Requests** totals the listed calls and shows cached, uncached, and reasoning token counts when available. Estimates use the recorded model and the current [OpenAI Standard API token rates](https://developers.openai.com/api/docs/pricing) or published [Ollama Cloud rates](https://ollama.com/pricing). A confirmed local Ollama model has a zero Ollama token fee. For cloud requests, `≤` indicates an upper bound when cached input is missing. Rows with unavailable usage or model rates may show a dash. Estimates cover provider token charges.
- In **Context**, select **OpenAI** or **Ollama** under **Provider**. Hover over a checkbox to read its explanation. **Apply** saves settings globally for the selected provider and reconnects the current chat if it uses that provider. Other chats pick up the settings when opened or reconnected.
- In **Context**, select **Open latest request JSON** to open the outgoing body and captured transport details in the editor. OpenAI recordings include the prepared prompt and WebSocket warmup context when Codex captured them. A null value means a transport detail was unavailable. Ollama headers redact credentials. Change an option and click **Diff** to compare the applied and edited settings against the same recording without sending a request. The comparison uses the captured input and tool definitions. During recording, the latest Ollama input before filtering is also kept in memory, up to 32 MiB.

Recording is off by default. A recorded body can include file contents, attachments, and tool results. The list shows up to 100 requests per connection, subject to capture limits. The plugin removes its OpenAI trace directory when the adapter process exits normally or the IDE closes the connection. Requests sent before recording was enabled are unavailable.

By default, **ACP** generates chat titles with the model and leaves next-message suggestions off. Both **Context** profiles enable project rules, shell commands, file edits with apply_patch, plugins and web search, and capability requests. Workspace image viewing and MCP are off by default. Ollama also enables bundled Codex instructions, earlier conversation messages, and attachments.

Under **Instructions**, each permission mode has separate switches for editing text with apply_patch (one call per file), confirming every shell command, and confirming every web search. New installations enable apply_patch in all four modes. Shell and web search confirmations are on by default in Read-only and Workspace access and off in Auto review and Full access. Saved preferences take precedence. Both providers receive English instructions conditional on the current permission mode. The chat mode controls actual tool permissions.

When the model asks for a capability, choose **Next Turn** to grant temporary access or **Cancel** to decline. The chat reconnects with global settings after that turn. Tool actions still follow the chat's permission mode. Use an MCP server name to allow the server's tools, or use `server/tool` to allow a specific tool. The picker lists configured servers and any tool names defined by their allowlists.

Ollama applies the outbound section and tool filters to new requests. Workspace tools include the project rules and permission context needed by the agent. Codex assembles requests for OpenAI. The OpenAI form shows settings the plugin can change, and **Requests** shows recorded context. Removing context from future requests does not remove copies from earlier history or from a provider.

The context window, automatic compaction threshold, and input-token warning are separate. Ollama can use the model's reported maximum or a smaller custom window. Both providers accept a custom window setting through Codex. The configured window controls Codex's budget, and the server may enforce its own limit. Leave the compaction threshold blank to use the Codex default. The optional warning marks recorded requests whose reported input reaches the specified threshold.

## Edit review and rollback

- Review proposed edits in JetBrains' diff editor. When full file contents are available, the plugin opens the before-and-after diff before enabling approval. Command permission requests show the command and its working directory when provided. Expand a command card in the transcript to read the full command and any output. Use the approval options shown in the chat.
- Open the diffs again from **Changed Files**. Use **Roll Back File Changes** to restore files when the complete change data is available. To return to an earlier turn, use the prompt's rewind action. It restores supported file edits and puts the original prompt back into the composer.
- Interrupted turns show their error in the transcript. Saved turn errors also appear when you reopen the chat.

## History, branches, and projects

- Open **Codex History** to search by chat title or working directory, reveal archived chats, see providers and branch relationships, or refresh the list. Reopen or fork a saved conversation. Use **Fork Chat** in the tool window to branch the current chat.
- Rename, archive, restore, or permanently delete chats. Deleting a branch can include its descendants after confirmation. Use **Change Source Dir** to change a chat's working folder or recover a chat whose previous folder is missing.
- Use **New Project** to create a Codex project with one or more source folders. Rename or delete a project, replace a source folder, or start a chat in one of its folders. Toggle **Group by project** and move chats into or out of a project through the context menu or by dragging them between groups.

## Status, CLI, and updates

- Open **Status** to see the active session, working directory, and available context and token usage. For OpenAI, the panel shows account and workspace details, usage limits and reset times when reported, and sign-in and sign-out actions. For Ollama, it shows server details, model input capabilities, and the model's reported context length when available.
- With the JetBrains Terminal plugin enabled, choose **Open in Codex CLI** or send `/cli` to open the embedded terminal in the same **Codex ACP** tool window. The CLI resumes the saved conversation in its working folder, carries the configured Ollama model, and preserves the **Read-only** sandbox when selected. Choose **Return to Chat** or exit the terminal to reopen the conversation.
- The plugin downloads and manages Node.js, the ACP adapter, and Codex CLI on first use. Click the **CLI** or **ACP** version button to see the installed version, check available releases, and install a newer version for new connections. Use **ACP** to select adapter **2.17.0**. The plugin checks compatibility before activating an adapter update and keeps the active version if the update fails. If `CODEX_PATH` points to your own Codex CLI, the plugin displays that version and you update it separately.
- When the IDE finds a compatible Codex ACP plugin update, a blue dot appears beside the **Codex ACP** title. Click it to find the update in the IDE's **Plugins** settings.

## Build and install

The plugin targets JetBrains IDE build `253.30387.1` through `253.30387.*`. Build it with JDK 21 and a local IDE installation. Set `CODEX_ACP_JAVAC` to the path to `javac` if the IDE does not bundle it.

```sh
bash jetbrains-codex-acp-plugin/build.sh /path/to/jetbrains-ide
```

In **Settings → Plugins**, choose **Install Plugin from Disk** and select `jetbrains-codex-acp-plugin/build/jetbrains-codex-acp-plugin.zip`. Then open **View → Tool Windows → Codex ACP**. The first launch prepares the runtime and prompts you to sign in to Codex when needed.

On the first screen recording or MP4 analysis, Codex ACP offers to download FFmpeg and FFprobe for the current OS and architecture. The plugin verifies the download and keeps it in the IDE system directory for future use.

To bundle video tools with the installer, set `CODEX_ACP_MEDIA_DIR` to a directory of self-contained video tool bundles before building. Use subdirectories named `linux-x64`, `linux-arm64`, `macos-x64`, `macos-arm64`, `windows-x64`, or `windows-arm64`. Each bundle needs FFmpeg with H.264 and AAC encoding, FFprobe, and a `LICENSE` file with the applicable notices. Include build and source information in `SOURCE`. Use `ffmpeg.exe` and `ffprobe.exe` on Windows.

[Version history](CHANGELOG.md)

## License

Apache-2.0. The plugin bundles a launcher for the third-party [Codex ACP adapter](https://github.com/agentclientprotocol/codex-acp).
