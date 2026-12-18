package io.github.prapeller.codexacp;

import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.util.io.FileUtil;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipFile;

final class AcpVideoTools {
    private static final String STATIC_RELEASE =
            "https://github.com/eugeneware/ffmpeg-static/releases/download/b6.1.1/";
    private static final String WINDOWS_ARM_RELEASE = "https://github.com/FFmpeg-Builds/FFmpeg-Builds/releases/"
            + "download/autobuild-2026-12-18-12-47/";
    private static final String WINDOWS_ARM_ASSET = "ffmpeg-n8.1.4-43-gfc652537fd-winarm64-gpl-8.1";
    private static final String WINDOWS_ARM_SHA =
            "d4625601ed67b10d149ed6bb86d82d6ceb616d27ae2830fd6af3e952222d9e83";
    private static final long FILE_LIMIT = 192L * 1024 * 1024;
    private static final ReentrantLock INSTALL_LOCK = new ReentrantLock();

    private record Release(String asset, int megabytes, String ffmpegSha, String ffprobeSha) {}

    private static final Map<String, Release> RELEASES = Map.of(
            "linux-x64", new Release("linux-x64", 59,
                    "e7e7fb30477f717e6f55f9180a70386c62677ef8a4d4d1a5d948f4098aa3eb99",
                    "4f231a1960d83e403d08f7971e271707bec278a9ae18e21b8b5b03186668450d"),
            "linux-arm64", new Release("linux-arm64", 51,
                    "6bb182d0d75d23028db82e9e4f723ca69b853d055698486e6984ddb2c06fb8ce",
                    "d17ae9b4c297d48e2521ba14e417bb0537c6ff77c584cdbcd6bb0d8d0307a2e8"),
            "macos-x64", new Release("darwin-x64", 51,
                    "ebdddc936f61e14049a2d4b549a412b8a40deeff6540e58a9f2a2da9e6b18894",
                    "fa3add0ce901f7241abe0dfc0155d958fc834aca3f8ce61f87cc712ae669c1e0"),
            "macos-arm64", new Release("darwin-arm64", 39,
                    "a90e3db6a3fd35f6074b013f948b1aa45b31c6375489d39e572bea3f18336584",
                    "bb2db6f5d8cef919da12fbf592119a987202a8c060a886f3cab091f9cab90b64"),
            "windows-x64", new Release("win32-x64", 60,
                    "04e1307997530f9cf2fe35cba2ca7e8875ca91da02f89d6c7243df819c94ad00",
                    "3a7e2dc003dc2cd1472827e4c7c4f056ae1ae0ae7c5bbc580c99b49827351ba4"));

    private AcpVideoTools() {}

    static int downloadMegabytes() {
        var release = RELEASES.get(platform());
        if (release != null) return release.megabytes();
        return platform().equals("windows-arm64") ? 138 : 0;
    }

    static boolean available() {
        return toolDirectory() != null;
    }

    static Path executable(String tool) throws IOException {
        var directory = toolDirectory();
        if (directory == null) throw new IOException("Video tools are missing for " + platform() + ".");
        return directory.resolve(filename(tool));
    }

    private static Path toolDirectory() {
        Path installed = installDirectory();
        if (usable(installed)) return installed;
        var plugin = PluginManagerCore.getPlugin(PluginId.getId("io.github.prapeller.jetbrains-codex-acp-plugin"));
        if (plugin == null) return null;
        Path bundled = plugin.getPluginPath().resolve("media").resolve(platform());
        return usable(bundled) ? bundled : null;
    }

    private static boolean usable(Path directory) {
        for (String tool : new String[]{"ffmpeg", "ffprobe"}) {
            Path executable = directory.resolve(filename(tool));
            if (!Files.isRegularFile(executable) || !Files.isExecutable(executable)) return false;
        }
        return true;
    }

    private static String platform() {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String system = os.startsWith("win") ? "windows" : os.startsWith("mac") ? "macos"
                : os.startsWith("linux") ? "linux" : "unsupported";
        String architecture = switch (System.getProperty("os.arch")) {
            case "amd64", "x86_64" -> "x64";
            case "aarch64", "arm64" -> "arm64";
            default -> "unsupported";
        };
        return system + "-" + architecture;
    }

    private static String filename(String tool) {
        return platform().startsWith("windows-") ? tool + ".exe" : tool;
    }

    private static Path installDirectory() {
        String version = platform().equals("windows-arm64") ? "2026-12-18-12-47" : "b6.1.1";
        return Path.of(PathManager.getSystemPath(), "codex-acp", "media", version, platform());
    }

    static void install(ProgressIndicator progress) throws IOException, InterruptedException {
        while (!INSTALL_LOCK.tryLock(250, TimeUnit.MILLISECONDS)) progress.checkCanceled();
        try {
            progress.checkCanceled();
            if (available()) return;
            Path destination = installDirectory();
            Files.createDirectories(destination.getParent());
            Path staging = Files.createTempDirectory(destination.getParent(), ".video-tools-");
            try {
                var release = RELEASES.get(platform());
                if (release != null) {
                    installStatic(release, staging, progress);
                } else if (platform().equals("windows-arm64")) {
                    installWindowsArm(staging, progress);
                } else {
                    throw new IOException("Video tools are unavailable for " + platform() + ".");
                }

                for (String tool : new String[]{"ffmpeg", "ffprobe"}) {
                    Path executable = staging.resolve(filename(tool));
                    if (!Files.isExecutable(executable) && !executable.toFile().setExecutable(true, true)) {
                        throw new IOException("Could not make " + executable.getFileName() + " executable.");
                    }
                }
                progress.checkCanceled();
                if (available()) return;
                if (Files.exists(destination)) FileUtil.delete(destination.toFile());
                try {
                    Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(staging, destination);
                }
            } finally {
                FileUtil.delete(staging.toFile());
            }
        } finally {
            INSTALL_LOCK.unlock();
        }
    }

    private static void installStatic(Release release, Path staging, ProgressIndicator progress) throws IOException {
        installGzip("ffmpeg", release.asset(), release.ffmpegSha(), staging, progress);
        installGzip("ffprobe", release.asset(), release.ffprobeSha(), staging, progress);
        download(STATIC_RELEASE + release.asset() + ".LICENSE", staging.resolve("LICENSE"), progress);
        download(STATIC_RELEASE + release.asset() + ".README", staging.resolve("SOURCE"), progress);
    }

    private static void installGzip(String tool, String asset, String expected, Path staging,
                                    ProgressIndicator progress) throws IOException {
        progress.setText("Downloading " + tool);
        Path archive = staging.resolve(tool + ".gz");
        download(STATIC_RELEASE + tool + "-" + asset + ".gz", archive, progress);
        MessageDigest digest = sha256();
        try (var gzip = new GZIPInputStream(Files.newInputStream(archive));
             var checked = new DigestInputStream(gzip, digest)) {
            copy(checked, staging.resolve(filename(tool)), progress);
        }
        verify(digest, expected);
        Files.delete(archive);
    }

    private static void installWindowsArm(Path staging, ProgressIndicator progress) throws IOException {
        progress.setText("Downloading FFmpeg and FFprobe");
        Path archive = staging.resolve("ffmpeg.zip");
        download(WINDOWS_ARM_RELEASE + WINDOWS_ARM_ASSET + ".zip", archive, progress);
        MessageDigest digest = sha256();
        try (var checked = new DigestInputStream(Files.newInputStream(archive), digest)) {
            byte[] buffer = new byte[65536];
            while (checked.read(buffer) != -1) progress.checkCanceled();
        }
        verify(digest, WINDOWS_ARM_SHA);
        try (var zip = new ZipFile(archive.toFile())) {
            for (String tool : new String[]{"ffmpeg.exe", "ffprobe.exe"}) {
                extract(zip, "/bin/" + tool, staging.resolve(tool), progress);
            }
            extract(zip, "/LICENSE.txt", staging.resolve("LICENSE"), progress);
        }
        Files.writeString(staging.resolve("SOURCE"), WINDOWS_ARM_RELEASE + WINDOWS_ARM_ASSET
                + ".zip\nhttps://github.com/FFmpeg-Builds/FFmpeg-Builds\nhttps://ffmpeg.org\n");
        Files.delete(archive);
    }

    private static void extract(ZipFile zip, String suffix, Path target, ProgressIndicator progress)
            throws IOException {
        var entry = zip.stream().filter(item -> !item.isDirectory() && item.getName().endsWith(suffix))
                .findFirst().orElseThrow(() -> new IOException("Missing " + target.getFileName() + " in download."));
        try (var input = zip.getInputStream(entry)) {
            copy(input, target, progress);
        }
    }

    private static void download(String url, Path target, ProgressIndicator progress) throws IOException {
        progress.checkCanceled();
        var connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(20_000);
        connection.setRequestProperty("User-Agent", "Codex-ACP-JetBrains");
        try (var input = connection.getInputStream()) {
            copy(input, target, progress);
        } finally {
            connection.disconnect();
        }
    }

    private static void copy(InputStream input, Path target, ProgressIndicator progress) throws IOException {
        try (var output = Files.newOutputStream(target)) {
            byte[] buffer = new byte[65536];
            long size = 0;
            while (true) {
                progress.checkCanceled();
                int read = input.read(buffer);
                if (read == -1) return;
                size += read;
                if (size > FILE_LIMIT) throw new IOException(target.getFileName() + " exceeds the video tool size limit.");
                output.write(buffer, 0, read);
            }
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static void verify(MessageDigest digest, String expected) throws IOException {
        if (!HexFormat.of().formatHex(digest.digest()).equals(expected)) {
            throw new IOException("The video tool download did not match its published build. Try again later.");
        }
    }
}
