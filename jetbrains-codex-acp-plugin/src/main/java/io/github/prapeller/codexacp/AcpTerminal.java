package io.github.prapeller.codexacp;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.framing.CloseFrame;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshakeBuilder;
import org.java_websocket.server.WebSocketServer;
import org.jetbrains.plugins.terminal.LocalTerminalDirectRunner;
import org.jetbrains.plugins.terminal.ShellStartupOptions;

import javax.swing.SwingUtilities;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.prapeller.codexacp.AcpSession.object;
import static io.github.prapeller.codexacp.AcpSession.string;

public final class AcpTerminal implements AcpCli {
    private static final Logger LOG = Logger.getInstance(AcpTerminal.class);
    private static final String TOKEN_ENV = "CODEX_ACP_TERMINAL_TOKEN";
    private final Project project;

    public AcpTerminal(Project project) {
        this.project = project;
    }

    @Override public CompletableFuture<Terminal> open(Disposable owner, ManagedAgentRuntime.Launch launch,
                                                      Path directory, String sessionId, String projectId, List<String> config,
                                                      boolean readOnly, Runnable exited) {
        if (!sessionId.isBlank()) {
            return CompletableFuture.completedFuture(openWidget(owner, launch, directory, sessionId, null, config, readOnly, exited));
        }
        try {
            var relay = new SessionRelay(launch, directory, projectId, config);
            Disposer.register(owner, relay);
            relay.start();
            return relay.ready.orTimeout(10, TimeUnit.SECONDS).thenApplyAsync(
                    ignored -> openWidget(owner, launch, directory, "", relay, config, readOnly, exited), SwingUtilities::invokeLater);
        } catch (IOException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private Terminal openWidget(Disposable owner, ManagedAgentRuntime.Launch launch, Path directory, String sessionId,
                                SessionRelay relay, List<String> config, boolean readOnly, Runnable exited) {
        var command = new ArrayList<>(List.of(launch.node().toString(), launch.launcher().toString(),
                "cli"));
        command.addAll(config);
        if (relay == null) {
            command.add("resume");
        } else {
            command.addAll(List.of("--remote", "ws://127.0.0.1:" + relay.getPort(), "--remote-auth-token-env", TOKEN_ENV));
        }
        command.addAll(List.of("--cd", directory.toString()));
        if (readOnly) {
            command.addAll(List.of("--sandbox", "read-only", "--ask-for-approval", "on-request"));
        }
        var options = new ShellStartupOptions.Builder().workingDirectory(directory.toString());
        if (relay == null) {
            command.addAll(List.of("--", sessionId));
        } else {
            options.envVariables(Map.of(TOKEN_ENV, relay.token));
        }
        var widget = LocalTerminalDirectRunner.createTerminalRunner(project)
                .startShellTerminalWidget(owner, options.shellCommand(command).build(), true);
        widget.addTerminationCallback(() -> SwingUtilities.invokeLater(exited), owner);
        SwingUtilities.invokeLater(widget::requestFocus);
        return new Terminal(widget.getComponent(), relay == null ? () -> sessionId : () -> relay.sessionId);
    }

    private static final class SessionRelay extends WebSocketServer implements Disposable {
        private final String token = UUID.randomUUID().toString();
        private final CompletableFuture<Void> ready = new CompletableFuture<>();
        private final AtomicReference<WebSocket> client = new AtomicReference<>();
        private final String projectId;
        private final Process process;
        private final BufferedWriter requests;
        private volatile JsonElement startRequest;
        private volatile String sessionId = "";

        SessionRelay(ManagedAgentRuntime.Launch launch, Path directory, String projectId, List<String> config) throws IOException {
            super(new InetSocketAddress("127.0.0.1", 0), 1);
            this.projectId = projectId;
            var command = new ArrayList<>(List.of(launch.node().toString(), launch.launcher().toString(), "cli"));
            command.addAll(config);
            command.addAll(List.of("app-server", "--listen", "stdio://"));
            process = new ProcessBuilder(command)
                    .directory(directory.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            requests = process.outputWriter(StandardCharsets.UTF_8);
        }

        @Override public void onStart() {
            ready.complete(null);
        }

        @Override public ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(
                WebSocket connection, Draft draft, ClientHandshake request) throws InvalidDataException {
            if (!("Bearer " + token).equals(request.getFieldValue("Authorization"))) {
                throw new InvalidDataException(CloseFrame.POLICY_VALIDATION, "Invalid Codex CLI connection token");
            }
            return super.onWebsocketHandshakeReceivedAsServer(connection, draft, request);
        }

        @Override public void onOpen(WebSocket connection, ClientHandshake request) {
            if (!client.compareAndSet(null, connection)) {
                connection.close(CloseFrame.POLICY_VALIDATION);
                return;
            }
            AppExecutorUtil.getAppExecutorService().execute(() -> forwardResponses(connection));
        }

        @Override public void onMessage(WebSocket connection, String text) {
            try {
                var message = JsonParser.parseString(text).getAsJsonObject();
                var id = message.get("id");
                if (startRequest == null && id != null && "thread/start".equals(string(message, "method"))) {
                    var params = object(message, "params");
                    if (projectId != null && params != null && !params.has("projectId")) {
                        params.addProperty("projectId", projectId);
                        text = message.toString();
                    }
                    startRequest = id;
                }
                requests.write(text);
                requests.newLine();
                requests.flush();
            } catch (IOException | RuntimeException failure) {
                onError(connection, failure);
                connection.close(CloseFrame.UNEXPECTED_CONDITION, "Codex app server stopped receiving requests");
            }
        }

        private void forwardResponses(WebSocket connection) {
            try (var reader = process.inputReader(StandardCharsets.UTF_8)) {
                for (String line; connection.isOpen() && (line = reader.readLine()) != null; ) {
                    if (sessionId.isEmpty() && startRequest != null) {
                        var response = JsonParser.parseString(line).getAsJsonObject();
                        if (!response.has("method") && startRequest.equals(response.get("id"))) {
                            sessionId = string(object(object(response, "result"), "thread"), "id");
                            if (sessionId.isEmpty()) {
                                startRequest = null;
                            }
                        }
                    }
                    connection.send(line);
                }
            } catch (IOException | RuntimeException failure) {
                onError(connection, failure);
            } finally {
                if (connection.isOpen()) {
                    connection.close(CloseFrame.GOING_AWAY, "Codex app server stopped");
                }
            }
        }

        @Override public void onClose(WebSocket connection, int code, String reason, boolean remote) {}

        @Override public void onError(WebSocket connection, Exception failure) {
            if (!ready.completeExceptionally(failure)) {
                LOG.debug("Codex CLI connection failed", failure);
            }
        }

        @Override public void dispose() {
            ready.cancel(false);
            AppExecutorUtil.getAppExecutorService().execute(() -> {
                process.descendants().forEach(ProcessHandle::destroy);
                process.destroy();
                try {
                    stop(1000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
        }
    }
}
