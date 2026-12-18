package io.github.prapeller.codexacp;

import com.intellij.openapi.Disposable;

import javax.swing.JComponent;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

interface AcpCli {
    record Terminal(JComponent component, Supplier<String> sessionId) {}

    CompletableFuture<Terminal> open(Disposable owner, ManagedAgentRuntime.Launch launch, Path directory,
                                     String sessionId, String projectId, List<String> config, boolean readOnly, Runnable exited);
}
