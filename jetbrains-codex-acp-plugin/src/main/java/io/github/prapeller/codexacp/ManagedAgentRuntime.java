package io.github.prapeller.codexacp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.util.SystemInfoRt;
import com.intellij.util.io.Decompressor;
import com.intellij.openapi.util.io.FileUtil;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

public final class ManagedAgentRuntime {
    static final Duration RELEASE_CHECK_INTERVAL = Duration.ofHours(6);
    private static final String ACP_PACKAGE = "@agentclientprotocol/codex-acp";
    private static final String CLI_PACKAGE = "@openai/codex";
    private static final String NODE_VERSION = "24.13.0";
    private static final Pattern VERSION = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+");
    private static final Pattern CODEX_CLI_VERSION = Pattern.compile("codex-cli (\\S+)");
    private static final Pattern INSTALLATION = Pattern.compile("acp-[0-9]+");
    private static final List<String> RESOURCES = List.of("codex-acp.mjs", "package.json", "npm-shrinkwrap.json");
    private static final ManagedAgentRuntime INSTANCE = new ManagedAgentRuntime();
    private final ReentrantLock installation = new ReentrantLock();
    private final ReentrantLock releaseLookup = new ReentrantLock();
    private final Map<Component, PublishedReleases> publishedReleases = new EnumMap<>(Component.class);

    enum Component {
        ACP(ACP_PACKAGE), CLI(CLI_PACKAGE);

        private final String npmPackage;

        Component(String npmPackage) {
            this.npmPackage = npmPackage;
        }
    }

    record Launch(Path node, Path launcher, String version) {
        List<String> args() {
            return List.of(launcher.toString());
        }

        Map<String, String> environment() {
            return Map.of("CODEX_ACP_JETBRAINS_PLUGIN", "1",
                    "CODEX_ACP_CHAT_FOLDERS", CodexChatFolders.storage().toString());
        }
    }

    record Release(String version, boolean updateAvailable) {}

    record InstalledVersions(String acp, String cli) {
        String version(Component component) {
            return component == Component.ACP ? acp : cli;
        }
    }

    record Releases(InstalledVersions installed, List<Release> available) {}

    private record PublishedReleases(Instant checkedAt, List<String> versions) {}

    private record Node(Path executable, Path npm) {}

    private ManagedAgentRuntime() {}

    static ManagedAgentRuntime getInstance() {
        return INSTANCE;
    }

    Releases releases(Component component, ProgressIndicator indicator, boolean refresh) throws IOException, InterruptedException {
        while (!releaseLookup.tryLock(200, TimeUnit.MILLISECONDS)) {
            indicator.checkCanceled();
        }
        try {
            var launch = current();
            var published = publishedReleases.get(component);
            if (refresh || published == null || Instant.now().isAfter(published.checkedAt().plus(RELEASE_CHECK_INTERVAL))) {
                var versions = fetchPublishedVersions(component, launch, indicator);
                published = new PublishedReleases(Instant.now(), versions);
                publishedReleases.put(component, published);
            }
            var installed = installedVersions(launch, indicator);
            var version = installed.version(component);
            var versions = new ArrayList<>(published.versions());
            if (version != null && VERSION.matcher(version).matches()) {
                versions.add(version);
            }
            var available = versions.stream().distinct()
                    .sorted(((Comparator<String>) ManagedAgentRuntime::compareVersions).reversed())
                    .map(candidate -> new Release(candidate, isNewer(candidate, version)))
                    .toList();
            return new Releases(installed, available);
        } finally {
            releaseLookup.unlock();
        }
    }

    private List<String> fetchPublishedVersions(Component component, Launch launch, ProgressIndicator indicator)
            throws IOException, InterruptedException {
        var node = managedNode();
        if (node == null) {
            throw new IOException("The managed Node.js runtime is unavailable.");
        }
        var json = runNpm(node, launch.launcher().getParent(), indicator,
                List.of("view", component.npmPackage, "versions", "--json", "--prefer-online"), Duration.ofSeconds(45));
        var versions = new ArrayList<String>();
        for (var entry : JsonParser.parseString(json).getAsJsonArray()) {
            var version = entry.getAsString();
            if (VERSION.matcher(version).matches()) {
                versions.add(version);
            }
        }
        return List.copyOf(versions);
    }

    InstalledVersions prepare(Component component, String targetVersion, ProgressIndicator indicator)
            throws IOException, InterruptedException {
        if (targetVersion != null) {
            checkedVersion(targetVersion, component);
        }
        while (!installation.tryLock(200, TimeUnit.MILLISECONDS)) {
            indicator.checkCanceled();
        }
        try {
            return prepareLocked(component, targetVersion, indicator);
        } finally {
            installation.unlock();
        }
    }

    private InstalledVersions prepareLocked(Component component, String targetVersion, ProgressIndicator indicator)
            throws IOException, InterruptedException {
        var root = root();
        Files.createDirectories(root);
        try (var channel = FileChannel.open(root.resolve("install.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            indicator.checkCanceled();
            var node = ensureNode(indicator);
            var installed = activeDirectory();
            var active = installed == null ? null : launch(node, installed);
            String targetAcp = targetVersion;
            String targetCli = readCliOverride(installed);
            if (component == Component.CLI) {
                if (!managesCli() || active == null) {
                    throw new IOException("Codex CLI updates require the managed Codex ACP runtime.");
                }
                var currentCli = readCliVersion(active, indicator);
                if (!isNewer(targetVersion, currentCli)) {
                    return new InstalledVersions(active.version(), currentCli);
                }
                targetAcp = active.version();
                targetCli = targetVersion;
            } else if (active != null && !isNewer(targetVersion, active.version())) {
                return installedVersions(refreshLauncher(active, indicator), indicator);
            }

            var candidate = Files.createTempDirectory(root, "acp-");
            boolean activated = false;
            try {
                indicator.setText("Preparing Codex ACP");
                copyResources(candidate);
                if (targetCli != null) {
                    writeCliOverride(candidate, targetCli);
                }
                var npmArgs = targetAcp == null ? List.of("ci") : List.of("install", "--no-save", ACP_PACKAGE + "@" + targetAcp);
                runNpm(node, candidate, indicator, npmArgs, Duration.ofMinutes(5));
                var launch = launch(node, candidate);
                if (targetAcp != null && !targetAcp.equals(launch.version())) {
                    throw new IOException("The installed Codex ACP reported an unexpected version.");
                }
                verifyLauncher(launch, indicator);
                var cli = readCliVersion(launch, indicator);
                if (targetCli != null && managesCli() && !targetCli.equals(cli)) {
                    throw new IOException("The installed Codex CLI reported an unexpected version.");
                }
                indicator.checkCanceled();
                var marker = candidate.resolve("active.tmp");
                Files.writeString(marker, candidate.getFileName().toString());
                Files.move(marker, root.resolve("active"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                activated = true;
                return new InstalledVersions(launch.version(), cli);
            } finally {
                if (!activated) {
                    FileUtil.delete(candidate.toFile());
                }
            }
        }
    }

    static boolean managesCli() {
        return System.getenv().getOrDefault("CODEX_PATH", "").isEmpty();
    }

    private static String readCliOverride(Path folder) throws IOException {
        if (folder == null || !Files.isRegularFile(folder.resolve("package.json"))) {
            return null;
        }
        var overrides = JsonParser.parseString(Files.readString(folder.resolve("package.json")))
                .getAsJsonObject().getAsJsonObject("overrides");
        return overrides == null || !overrides.has(CLI_PACKAGE)
                ? null : checkedVersion(overrides.get(CLI_PACKAGE).getAsString(), Component.CLI);
    }

    private static void writeCliOverride(Path folder, String version) throws IOException {
        var file = folder.resolve("package.json");
        var manifest = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        var overrides = manifest.getAsJsonObject("overrides");
        if (overrides == null) {
            overrides = new JsonObject();
            manifest.add("overrides", overrides);
        }
        overrides.addProperty(CLI_PACKAGE, version);
        Files.writeString(file, manifest.toString());
    }

    private static InstalledVersions installedVersions(Launch launch, ProgressIndicator indicator) throws InterruptedException {
        try {
            return new InstalledVersions(launch.version(), readCliVersion(launch, indicator));
        } catch (IOException e) {
            return new InstalledVersions(launch.version(), null);
        }
    }

    private static String readCliVersion(Launch launch, ProgressIndicator indicator) throws IOException, InterruptedException {
        var output = run(launch.launcher().getParent(), indicator, Duration.ofSeconds(30),
                List.of(launch.node().toString(), launch.launcher().toString(), "cli", "-V"), Map.of());
        var version = CODEX_CLI_VERSION.matcher(output);
        if (!version.matches()) {
            throw new IOException("The Codex CLI did not report its version.");
        }
        return version.group(1);
    }

    private static Launch refreshLauncher(Launch launch, ProgressIndicator indicator) throws IOException, InterruptedException {
        byte[] source;
        try (var resource = ManagedAgentRuntime.class.getResourceAsStream("/codex-runtime/codex-acp.mjs")) {
            if (resource == null) {
                throw new IOException("The plugin is missing codex-acp.mjs.");
            }
            source = resource.readAllBytes();
        }
        if (Arrays.equals(Files.readAllBytes(launch.launcher()), source)) {
            return launch;
        }
        var candidate = Files.createTempFile(launch.launcher().getParent(), "codex-acp-", ".mjs");
        try {
            Files.write(candidate, source);
            verifyLauncher(new Launch(launch.node(), candidate, launch.version()), indicator);
            Files.move(candidate, launch.launcher(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return launch;
        } finally {
            Files.deleteIfExists(candidate);
        }
    }

    private static void verifyLauncher(Launch launch, ProgressIndicator indicator) throws IOException, InterruptedException {
        var command = new ArrayList<String>();
        command.add(launch.node().toString());
        command.addAll(launch.args());
        command.add("--version");
        var directory = launch.launcher().getParent();
        var environment = new HashMap<>(launch.environment());
        // A project chat exercises every launcher transformation before the adapter is imported.
        environment.put("CODEX_ACP_PROJECT_ID", "codex-acp-compatibility");
        environment.put("CODEX_ACP_PROJECT_CWD", directory.toString());
        var version = run(directory, indicator, Duration.ofSeconds(30), command, environment);
        if (!version.equals(ACP_PACKAGE + " " + launch.version())) {
            throw new IOException("The installed Codex ACP reported an unexpected version.");
        }
    }

    Launch current() throws IOException {
        var installed = activeDirectory();
        var node = managedNode();
        if (installed == null || node == null) {
            throw new IOException("Open Codex ACP to install its ACP adapter.");
        }
        return launch(node, installed);
    }

    private static Path root() {
        return PathManager.getSystemDir().resolve("jetbrains-codex-acp-plugin").resolve("runtime-v1");
    }

    private static Path activeDirectory() throws IOException {
        var marker = root().resolve("active");
        if (!Files.isRegularFile(marker)) {
            return null;
        }
        var name = Files.readString(marker).strip();
        if (!INSTALLATION.matcher(name).matches()) {
            return null;
        }
        var folder = root().resolve(name);
        return Files.isRegularFile(folder.resolve("codex-acp.mjs")) && Files.isRegularFile(packageFile(folder))
                ? folder : null;
    }

    private static Launch launch(Node node, Path folder) throws IOException {
        return new Launch(node.executable(), folder.resolve("codex-acp.mjs"), readVersion(folder));
    }

    private static Path packageFile(Path folder) {
        return folder.resolve("node_modules").resolve(ACP_PACKAGE).resolve("package.json");
    }

    private static String readVersion(Path folder) throws IOException {
        return checkedVersion(JsonParser.parseString(Files.readString(packageFile(folder)))
                .getAsJsonObject().get("version").getAsString(), Component.ACP);
    }

    private static String checkedVersion(String value, Component component) throws IOException {
        if (!VERSION.matcher(value).matches()) {
            throw new IOException("Codex " + component + " did not report a stable release version.");
        }
        return value;
    }

    private static void copyResources(Path folder) throws IOException {
        for (var name : RESOURCES) {
            try (var resource = ManagedAgentRuntime.class.getResourceAsStream("/codex-runtime/" + name)) {
                if (resource == null) {
                    throw new IOException("The plugin is missing " + name + ".");
                }
                Files.copy(resource, folder.resolve(name));
            }
        }
    }

    private static Path nodeDirectory() {
        return root().resolve("node-" + NODE_VERSION);
    }

    private static Node managedNode() {
        var dir = nodeDirectory();
        for (var layout : List.of(
                new Node(dir.resolve("bin/node"), dir.resolve("lib/node_modules/npm/bin/npm-cli.js")),
                new Node(dir.resolve("node.exe"), dir.resolve("node_modules/npm/bin/npm-cli.js")))) {
            if (Files.isRegularFile(layout.executable()) && Files.isRegularFile(layout.npm())) {
                return layout;
            }
        }
        return null;
    }

    private static Node ensureNode(ProgressIndicator indicator) throws IOException, InterruptedException {
        var installed = managedNode();
        if (installed != null) {
            return installed;
        }

        indicator.setText("Installing the Codex Node.js runtime");
        var platform = SystemInfoRt.isWindows ? "win" : SystemInfoRt.isMac ? "darwin" : "linux";
        var arch = switch (System.getProperty("os.arch")) {
            case "aarch64", "arm64" -> "arm64";
            case "x86_64", "amd64" -> "x64";
            default -> throw new IOException("No managed Node.js runtime for " + System.getProperty("os.arch") + ".");
        };
        var distribution = "node-v" + NODE_VERSION + "-" + platform + "-" + arch;
        var archiveName = distribution + (SystemInfoRt.isWindows ? ".zip" : ".tar.gz");
        var release = URI.create("https://nodejs.org/dist/v" + NODE_VERSION + "/");
        var staging = Files.createTempDirectory(root(), "node-");
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build()) {
            var checksum = fetch(client, release.resolve("SHASUMS256.txt"), HttpResponse.BodyHandlers.ofString(), indicator)
                    .lines()
                    .map(line -> line.strip().split("\\s+", 2))
                    .filter(fields -> fields.length == 2 && archiveName.equals(fields[1]))
                    .map(fields -> fields[0]).findFirst()
                    .orElseThrow(() -> new IOException("The Node.js release is missing a checksum for " + archiveName + "."));
            var archive = fetch(client, release.resolve(archiveName),
                    HttpResponse.BodyHandlers.ofFile(staging.resolve(archiveName)), indicator);
            verifyChecksum(archive, checksum);
            indicator.checkCanceled();
            var extractor = SystemInfoRt.isWindows ? new Decompressor.Zip(archive) : new Decompressor.Tar(archive);
            extractor.extract(staging);
            var extracted = staging.resolve(distribution);
            var executable = extracted.resolve(SystemInfoRt.isWindows ? "node.exe" : "bin/node");
            if (!Files.isExecutable(executable)) {
                throw new IOException("The extracted Node.js runtime has no executable.");
            }
            Files.move(extracted, nodeDirectory(), StandardCopyOption.ATOMIC_MOVE);
            var node = managedNode();
            if (node == null) {
                throw new IOException("The Node.js release did not contain npm.");
            }
            return node;
        } finally {
            FileUtil.delete(staging.toFile());
        }
    }

    private static <T> T fetch(HttpClient client, URI uri, HttpResponse.BodyHandler<T> body, ProgressIndicator indicator)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(2)).build();
        var pending = client.sendAsync(request, body);
        try {
            while (true) {
                indicator.checkCanceled();
                try {
                    var response = pending.get(200, TimeUnit.MILLISECONDS);
                    if (response.statusCode() != 200) {
                        throw new IOException("Node.js download returned HTTP " + response.statusCode() + ".");
                    }
                    return response.body();
                } catch (java.util.concurrent.TimeoutException ignored) {
                    // Check whether the setup was cancelled.
                } catch (java.util.concurrent.ExecutionException failure) {
                    throw new IOException("Could not download Node.js.", failure.getCause());
                }
            }
        } finally {
            pending.cancel(true);
        }
    }

    private static void verifyChecksum(Path archive, String expected) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var stream = new DigestInputStream(Files.newInputStream(archive), digest)) {
                stream.transferTo(java.io.OutputStream.nullOutputStream());
            }
            if (!HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(expected)) {
                throw new IOException("The Node.js archive checksum does not match.");
            }
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static boolean isNewer(String candidate, String installed) {
        if (candidate == null || installed == null) {
            return false;
        }
        var baseVersion = installed.split("[-+]", 2)[0];
        if (!VERSION.matcher(candidate).matches() || !VERSION.matcher(baseVersion).matches()) {
            return false;
        }
        int comparison = compareVersions(candidate, baseVersion);
        return comparison > 0 || comparison == 0 && installed.startsWith(baseVersion + "-");
    }

    private static int compareVersions(String left, String right) {
        var leftParts = left.split("\\.");
        var rightParts = right.split("\\.");
        for (int i = 0; i < leftParts.length; i++) {
            int difference = new BigInteger(leftParts[i]).compareTo(new BigInteger(rightParts[i]));
            if (difference != 0) {
                return difference;
            }
        }
        return 0;
    }

    private static String runNpm(Node node, Path cwd, ProgressIndicator indicator, List<String> arguments, Duration timeout)
            throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of(node.executable().toString(), node.npm().toString(),
                "--ignore-scripts", "--no-audit", "--no-fund", "--global=false", "--include=optional",
                "--registry=https://registry.npmjs.org/"));
        command.addAll(arguments);
        return run(cwd, indicator, timeout, command, Map.of());
    }

    private static String run(Path cwd, ProgressIndicator indicator, Duration timeout, List<String> command,
                              Map<String, String> environment)
            throws IOException, InterruptedException {
        indicator.checkCanceled();
        var logs = Files.createTempDirectory("codex-acp-");
        var output = logs.resolve("stdout");
        var errors = logs.resolve("stderr");
        Process process = null;
        try {
            var builder = new ProcessBuilder(command).directory(cwd.toFile())
                    .redirectError(errors.toFile()).redirectOutput(output.toFile());
            builder.environment().remove("NODE_OPTIONS");
            builder.environment().putAll(environment);
            process = builder.start();
            process.getOutputStream().close();
            long deadline = System.nanoTime() + timeout.toNanos();
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                indicator.checkCanceled();
                if (System.nanoTime() >= deadline) {
                    throw new IOException("Timed out while preparing Codex ACP.");
                }
            }
            if (process.exitValue() != 0) {
                var stderr = Files.readString(errors).strip();
                var detail = stderr.lines().filter(line -> line.startsWith("Error: ")).findFirst()
                        .or(() -> stderr.lines().findFirst()).orElse("Exit code " + process.exitValue());
                throw new IOException("Codex ACP preparation failed. " + detail);
            }
            return Files.readString(output).strip();
        } finally {
            if (process != null) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            FileUtil.delete(logs.toFile());
        }
    }
}
