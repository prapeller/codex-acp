# JetBrains Codex ACP Plugin

Use OpenAI Codex in the **Codex ACP** tool window. The plugin connects to Codex through the Agent Client Protocol and manages Node.js, the ACP adapter, and the Codex CLI.

## Build and install

The plugin targets JetBrains IDE build `253.30387.*`. Build it with JDK 21 and a local IDE installation. Set `CODEX_ACP_JAVAC` to the path to `javac` if the IDE does not bundle it.

```sh
bash jetbrains-codex-acp-plugin/build.sh /path/to/jetbrains-ide
```

Open **Settings → Plugins → Install Plugin from Disk** and choose `jetbrains-codex-acp-plugin/build/jetbrains-codex-acp-plugin.zip`. Then open **View → Tool Windows → Codex ACP**. On first use, the plugin downloads its runtime and prompts you to sign in to Codex when needed.

## Use Codex

- **Chat and files.** Use **New Chat** to start a conversation. Attach files to a prompt, or click a file link in a response to open the referenced line in the IDE.
- **Edit review and rollback.** Review proposed file changes in the chat. The plugin shows a full-file diff when available. Use a message's rewind action to roll back the conversation and restore supported file changes.
- **History and branches.** Open **Codex History** to find saved conversations, group them by project, or start a chat in a project's source folder. Use **Fork Chat** to branch a conversation. History also lets you move, archive, restore, or delete chats.
- **Session controls.** Choose the model, reasoning level, and permission mode in the composer. Use the information icon for account details and usage limits.
- **CLI and updates.** With the IDE's Terminal plugin enabled, use **Open in Codex CLI** to continue the active conversation in the terminal. Use the **CLI** and **ACP** version buttons to check for runtime updates.

[Version history](CHANGELOG.md)

## License

Apache-2.0. The plugin bundles a launcher for the third-party [Codex ACP adapter](https://github.com/agentclientprotocol/codex-acp).
