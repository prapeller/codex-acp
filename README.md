# Codex ACP for JetBrains IDEs

Chat with Codex in a dedicated JetBrains tool window through the Agent Client Protocol (ACP). Use OpenAI or an Ollama server, review file changes in the IDE, and continue the same conversation in the embedded Codex CLI.

## Chat and attachments

- Start with **New Chat** or reopen a saved conversation. Responses stream in Markdown alongside plans, tool activity, and command output when the agent supplies them. Stop an active response from the composer or use **Jump to latest message** to return to the bottom of the transcript.
- Attach or paste files and images. Click an image attachment to open it and hover over its label for the full name. Image input requires a model that supports it. Click file references to open the cited location in the editor and reveal the file in the Project view.
- Type `/` for available slash commands. Press **Enter** to send and **Shift+Enter** for a new line. Drag the handle above the composer to resize it.
- On Windows, macOS, and Linux, use the microphone button for voice dictation. Right-click it to pick a language or enable auto-detection. Dictation uses the system microphone through Java Sound and requires a ChatGPT sign-in in Codex. The plugin sends the recording to ChatGPT and inserts the transcription into the editable draft.

## Providers and session controls

- **Provider.** Choose **OpenAI** or **Ollama**. For Ollama, run a server with at least one installed model and pick that model in the composer. Llama is available when installed on that server. The plugin uses `http://localhost:11434/v1` by default. To use a different port or endpoint, set `CODEX_OSS_PORT` or `CODEX_OSS_BASE_URL` in the IDE's environment.
- **Switch Provider.** In a fresh chat, switch providers and keep the draft. In an existing conversation, confirm **Fork Chat** to carry its history into a branch under the selected provider. Saved chats open with their recorded provider, and model preferences are remembered separately for OpenAI and Ollama.
- **Model and Reasoning.** Select an available model and, when supported, its reasoning effort.
- **Mode.** Choose an available permission mode such as **Read-only**, **Workspace access**, **Auto review**, or **Full access**. Read-only requires approval for file edits and network access.
- **Collaboration and Speed.** Choose **Default** or **Plan** under Collaboration. Under Speed, choose **Normal** or an available **Fast** or **Ultrafast** tier. The provider and session determine which controls and options are available.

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
- The plugin downloads and manages Node.js, the ACP adapter, and Codex CLI on first use. Click the **CLI** or **ACP** version button to see the installed version, check available releases, and install a newer version for new connections. If `CODEX_PATH` points to your own Codex CLI, the plugin displays that version and you update it separately.
- When the IDE finds a compatible Codex ACP plugin update, a blue dot appears beside the **Codex ACP** title. Click it to find the update in the IDE's **Plugins** settings.

## Build and install

The plugin targets JetBrains IDE build `253.30387.1` through `253.30387.*`. Build it with JDK 21 and a local IDE installation. Set `CODEX_ACP_JAVAC` to the path to `javac` if the IDE does not bundle it.

```sh
bash jetbrains-codex-acp-plugin/build.sh /path/to/jetbrains-ide
```

In **Settings → Plugins**, choose **Install Plugin from Disk** and select `jetbrains-codex-acp-plugin/build/jetbrains-codex-acp-plugin.zip`. Then open **View → Tool Windows → Codex ACP**. The first launch prepares the runtime and prompts you to sign in to Codex when needed.

[Version history](CHANGELOG.md)

## License

Apache-2.0. The plugin bundles a launcher for the third-party [Codex ACP adapter](https://github.com/agentclientprotocol/codex-acp).
