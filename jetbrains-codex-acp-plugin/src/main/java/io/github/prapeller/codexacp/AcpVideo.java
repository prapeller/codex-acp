package io.github.prapeller.codexacp;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.util.io.FileUtil;

import javax.imageio.ImageIO;
import javax.sound.sampled.TargetDataLine;
import java.awt.Color;
import java.awt.GraphicsEnvironment;
import java.awt.GraphicsDevice;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Robot;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.awt.AWTException;
import java.awt.BasicStroke;
import java.awt.MouseInfo;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static io.github.prapeller.codexacp.AcpSession.object;

final class AcpVideo {
    static final int LIMIT_SECONDS = 5 * 60;
    private static final int FPS = 15;
    private static final int MAX_SIDE = 1600;
    private static final int AUDIO_INTERVAL = 5;
    private static final int EXTRA_FRAME_LIMIT = 18;
    private static final java.util.regex.Pattern VOICE_CUE = java.util.regex.Pattern.compile(
            "(?iu)(?<!\\p{L})(?:вот\\s+(?:тут|здесь|сюда|это)|смотри(?:те)?\\s+(?:сюда|здесь)|right\\s+here|look\\s+here)(?!\\p{L})");
    private static final java.util.regex.Pattern SPEECH_TOKEN = java.util.regex.Pattern.compile(
            "([\\p{Ps}«\"]*" + VOICE_CUE.pattern() + ")\\p{P}*|\\S+");
    private static final java.util.regex.Pattern FRAME_TIME =
            java.util.regex.Pattern.compile("pts_time:([0-9]+(?:\\.[0-9]+)?)");

    private AcpVideo() {}

    static boolean isMp4(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".mp4");
    }

    static boolean isX11() {
        String display = System.getenv("DISPLAY");
        return "Linux".equals(System.getProperty("os.name")) && display != null && !display.isBlank()
                && "x11".equalsIgnoreCase(System.getenv("XDG_SESSION_TYPE"));
    }

    static BufferedImage snapshot(GraphicsDevice device, boolean video) throws IOException, AWTException {
        var bounds = device.getDefaultConfiguration().getBounds();
        // Robot can return a partially black frame on fractionally scaled X11 desktops.
        if (isX11() && (video || AcpVideoTools.available())) {
            try (var display = new Display(device, bounds, true)) {
                return display.frame();
            } catch (IOException failure) {
                // Recording needs x11grab, but ordinary screenshots can still use AWT.
                if (video) throw failure;
            }
        }
        return robotFrame(new Robot(device), bounds);
    }

    private static BufferedImage robotFrame(Robot robot, Rectangle bounds) {
        return (BufferedImage) robot.createMultiResolutionScreenCapture(bounds).getResolutionVariants().getLast();
    }

    private static final class Display implements AutoCloseable {
        private final Rectangle bounds;
        private final double scale;
        private final Robot robot;
        private final Process grabber;
        private final BufferedImage image;

        Display(GraphicsDevice device, Rectangle bounds, boolean singleFrame) throws IOException, AWTException {
            this.bounds = bounds;
            var config = device.getDefaultConfiguration();
            var transform = config.getDefaultTransform();
            double sx = transform.getScaleX(), sy = transform.getScaleY();
            scale = Math.max(sx, sy);
            if (!isX11()) {
                robot = new Robot(device);
                grabber = null;
                image = null;
                return;
            }

            robot = null;
            // AWT keeps the monitor origin in desktop coordinates. Scale only the local offset.
            var screen = config.getBounds();
            int x = screen.x + (int) Math.round((bounds.x - screen.x) * sx);
            int y = screen.y + (int) Math.round((bounds.y - screen.y) * sy);
            int width = (int) Math.round(bounds.width * sx);
            int height = (int) Math.round(bounds.height * sy);
            image = new BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR);
            var command = process("ffmpeg", "-nostdin", "-f", "x11grab", "-draw_mouse", "0",
                    "-framerate", Integer.toString(FPS), "-video_size", width + "x" + height,
                    "-i", System.getenv("DISPLAY") + "+" + x + "," + y, "-threads", "1", "-pix_fmt", "bgr24",
                    "-fps_mode", "passthrough");
            if (singleFrame) command.command().addAll(List.of("-frames:v", "1"));
            command.command().addAll(List.of("-f", "rawvideo", "pipe:1"));
            grabber = command.redirectError(ProcessBuilder.Redirect.INHERIT).start();
        }

        BufferedImage frame() throws IOException {
            if (robot != null) {
                return robotFrame(robot, bounds);
            }
            byte[] pixels = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
            var timeout = com.intellij.util.concurrency.AppExecutorUtil.getAppScheduledExecutorService()
                    .schedule(() -> { grabber.destroyForcibly(); }, 5, TimeUnit.SECONDS);
            try {
                if (grabber.getInputStream().readNBytes(pixels, 0, pixels.length) != pixels.length) {
                    throw new IOException("FFmpeg could not capture the X11 screen at " + bounds);
                }
                return image;
            } finally {
                timeout.cancel(false);
            }
        }

        @Override public void close() {
            if (grabber != null) grabber.destroyForcibly();
        }
    }

    static Path record(Rectangle region, TargetDataLine microphone, BooleanSupplier stop,
                       ProgressIndicator progress) throws IOException, AWTException, InterruptedException {
        Path storage = Path.of(PathManager.getSystemPath(), "codex-acp", "recordings");
        Files.createDirectories(storage);
        Path temporary = Files.createTempDirectory(storage, ".recording-");
        var displays = new ArrayList<Display>();
        try {
            for (var device : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
                var configuration = device.getDefaultConfiguration();
                Rectangle overlap = region.intersection(configuration.getBounds());
                if (overlap.isEmpty()) continue;
                displays.add(new Display(device, overlap, false));
            }
            if (displays.isEmpty()) throw new IOException("The recording area is outside the desktop.");
            double scale = Math.min(MAX_SIDE / (double) Math.max(region.width, region.height),
                    displays.stream().mapToDouble(display -> display.scale).max().orElse(1));
            int width = Math.max(2, (int) (region.width * scale) & ~1);
            int height = Math.max(2, (int) (region.height * scale) & ~1);
            Path video = temporary.resolve("video.mp4");
            Path audio = temporary.resolve("audio.pcm");
            int frameCount = captureFrames(region, displays, width, height, microphone, audio, video, stop, progress);

            displays.forEach(Display::close);
            displays.clear();
            Path output = video;
            if (microphone != null && Files.size(audio) > 0) {
                var format = microphone.getFormat();
                output = temporary.resolve("combined.mp4");
                run(progress, 45, "ffmpeg", "-i", video.toString(), "-f", "s16le", "-ar",
                        Integer.toString((int) format.getSampleRate()), "-ac", Integer.toString(format.getChannels()),
                        "-i", audio.toString(), "-af", "apad", "-t", Double.toString(frameCount / (double) FPS),
                        "-c:v", "copy", "-c:a", "aac", "-movflags", "+faststart", output.toString());
            }
            progress.checkCanceled();
            String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss-SSS"));
            return Files.move(output, storage.resolve("Screencast_" + timestamp + ".mp4"));
        } finally {
            displays.forEach(Display::close);
            if (microphone != null) microphone.close();
            FileUtil.delete(temporary.toFile());
        }
    }

    private static int captureFrames(Rectangle region, List<Display> displays, int width, int height,
                                     TargetDataLine microphone, Path audio, Path video, BooleanSupplier stop,
                                     ProgressIndicator progress) throws IOException, InterruptedException {
        var encoder = process("ffmpeg", "-f", "rawvideo", "-pixel_format", "bgr24",
                "-video_size", width + "x" + height, "-framerate", Integer.toString(FPS), "-i", "pipe:0",
                "-an", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-movflags", "+faststart", video.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(video.resolveSibling("encoder.log").toFile()).start();
        int frames = 0;
        var image = new BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR);
        var pixels = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
        long interval = TimeUnit.SECONDS.toNanos(1) / FPS;
        try {
            try (var input = encoder.getOutputStream(); var sound = Files.newOutputStream(audio)) {
                if (microphone != null) microphone.start();
                byte[] audioBuffer = new byte[32768];
                long started = System.nanoTime();
                while (frames < LIMIT_SECONDS * FPS) {
                    progress.checkCanceled();
                    if (frames > 0 && stop.getAsBoolean()) break;
                    if (microphone != null) {
                        int available = Math.min(audioBuffer.length, microphone.available());
                        int frameSize = microphone.getFormat().getFrameSize();
                        int length = available / frameSize * frameSize;
                        if (length > 0) {
                            int read = microphone.read(audioBuffer, 0, length);
                            if (read > 0) sound.write(audioBuffer, 0, read);
                        }
                    }
                    long elapsed = System.nanoTime() - started;
                    int target = Math.min(LIMIT_SECONDS * FPS, 1 + (int) (elapsed / interval));
                    if (target <= frames) {
                        Thread.sleep(8);
                        continue;
                    }
                    if (frames > 0) {
                        while (frames + 1 < target) {
                            progress.checkCanceled();
                            input.write(pixels);
                            frames++;
                        }
                    }
                    paintFrame(region, displays, image);
                    input.write(pixels);
                    frames++;
                }
            }
            await(encoder, progress, 45);
            return frames;
        } catch (IOException failure) {
            var log = video.resolveSibling("encoder.log");
            String detail = Files.exists(log) ? Files.readString(log).strip() : "";
            throw new IOException(detail.isBlank() ? failure.getMessage() : detail, failure);
        } finally {
            if (encoder.isAlive()) encoder.destroyForcibly();
        }
    }

    private static void paintFrame(Rectangle region, List<Display> displays, BufferedImage target) throws IOException {
        var graphics = target.createGraphics();
        try {
            graphics.setColor(Color.BLACK);
            graphics.fillRect(0, 0, target.getWidth(), target.getHeight());
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            var frameTransform = graphics.getTransform();
            graphics.scale(target.getWidth() / (double) region.width, target.getHeight() / (double) region.height);
            graphics.translate(-region.x, -region.y);
            for (Display display : displays) {
                var bounds = display.bounds;
                graphics.drawImage(display.frame(), bounds.x, bounds.y, bounds.width, bounds.height, null);
            }
            graphics.setTransform(frameTransform);
            var pointer = MouseInfo.getPointerInfo();
            if (pointer != null && region.contains(pointer.getLocation())) {
                var location = pointer.getLocation();
                double x = (location.x - region.x) * (target.getWidth() / (double) region.width);
                double y = (location.y - region.y) * (target.getHeight() / (double) region.height);
                double radius = Math.max(2, Math.min(10, Math.min(target.getWidth(), target.getHeight()) / 8.0));
                var marker = new java.awt.geom.Ellipse2D.Double(x - radius, y - radius, radius * 2, radius * 2);
                graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                graphics.setColor(new Color(255, 218, 38, 105));
                graphics.fill(marker);
                graphics.setStroke(new BasicStroke(3));
                graphics.setColor(new Color(30, 25, 12, 210));
                graphics.draw(marker);
                graphics.setStroke(new BasicStroke(1.5f));
                graphics.setColor(new Color(255, 225, 66));
                graphics.draw(marker);
            }
        } finally {
            graphics.dispose();
        }
    }

    record Prepared(JsonArray prompt, AcpMessage display) {}

    static Prepared prepare(AcpMessage message, Path directory, ProgressIndicator progress)
            throws IOException, InterruptedException {
        var result = new JsonArray();
        var display = new ArrayList<AcpMessage.Part>();
        for (var part : message.parts()) {
            progress.checkCanceled();
            display.add(part);
            switch (part) {
                case AcpMessage.Text text -> result.add(object("type", "text", "text", text.value()));
                case AcpMessage.Attachment attachment -> {
                    if (attachment.value() instanceof AcpAttachment.LocalFile file && isMp4(file.name())) {
                        result.add(file.content());
                        int start = result.size();
                        appendVideo(result, file.path(), directory, progress);
                        for (int i = start; i < result.size(); i++) {
                            var block = result.get(i).getAsJsonObject();
                            if (block.has("text")) {
                                display.add(new AcpMessage.Text(block.get("text").getAsString()));
                            } else {
                                display.add(new AcpMessage.Attachment(AcpAttachment.fromContent(block)));
                            }
                        }
                    } else {
                        result.add(attachment.value().content());
                    }
                }
            }
        }
        return new Prepared(result, new AcpMessage(display));
    }

    private static void appendVideo(JsonArray result, Path video, Path directory, ProgressIndicator progress)
            throws IOException, InterruptedException {
        Path work = Files.createTempDirectory("codex-acp-video-");
        try {
            progress.setText("Reading MP4");
            Path source = video.toAbsolutePath();
            Path metadata = work.resolve("metadata.json");
            run(progress, 20, metadata, "ffprobe", "-v", "error", "-show_entries",
                    "format=duration:stream=codec_type", "-of", "json", source.toString());
            double duration;
            boolean hasAudio = false;
            boolean hasVideo = false;
            try {
                var info = JsonParser.parseString(Files.readString(metadata)).getAsJsonObject();
                duration = info.getAsJsonObject("format").get("duration").getAsDouble();
                for (var stream : info.getAsJsonArray("streams")) {
                    String type = stream.getAsJsonObject().get("codec_type").getAsString();
                    hasVideo |= type.equals("video");
                    hasAudio |= type.equals("audio");
                }
            } catch (RuntimeException failure) {
                throw new IOException("Could not read the MP4 duration or streams.", failure);
            }
            if (!hasVideo || !Double.isFinite(duration) || duration <= 0) {
                throw new IOException("The MP4 has no readable video.");
            }
            if (duration > LIMIT_SECONDS + 0.05) throw new IOException("MP4 clips must be 5 minutes or shorter.");
            var speech = new java.util.TreeMap<Integer, String>();
            var frames = new java.util.TreeSet<Integer>();
            for (int seconds = 0; seconds < duration && seconds < LIMIT_SECONDS; seconds += 3) {
                frames.add(seconds * 1000);
            }
            int last = Math.max(0, (int) Math.round(duration * 1000) - 1);
            int regularCount = frames.size();
            if (hasAudio) appendSpeech(speech, source, directory, work, duration, progress, frames, regularCount);
            appendVisualChanges(source, work, progress, frames, regularCount, last);
            frames.add(last);
            for (int millis : frames) {
                boolean finalFrame = millis == last;
                progress.setText("Extracting frame at " + time(millis));
                Path frame = work.resolve("frame.png");
                double seek = (finalFrame ? Math.max(0, last - 400) : millis) / 1000.0;
                Files.deleteIfExists(frame);
                run(progress, 20, "ffmpeg", "-ss", Double.toString(seek), "-i", source.toString(),
                        "-map", "0:v:0", "-frames:v", "1",
                        "-vf", "scale=w='min(iw,1600)':h='min(ih,1600)':force_original_aspect_ratio=decrease"
                                + (finalFrame ? ",reverse" : ""),
                        "-threads", "1", frame.toString());
                BufferedImage image = Files.exists(frame) ? ImageIO.read(frame.toFile()) : null;
                if (image == null && (millis == 0 || finalFrame)) throw new IOException("The MP4 has a missing first or last frame.");
                if (image != null) {
                    var preceding = speech.headMap(finalFrame ? Integer.MAX_VALUE : millis, true);
                    if (!preceding.isEmpty()) {
                        result.add(text("\n" + timestamp(preceding.firstKey()) + String.join(" ", preceding.values())));
                    }
                    preceding.clear();
                    result.add(text("\n" + timestamp(millis)));
                    result.add(new AcpAttachment.ImageAttachment(image).content());
                }
            }
            result.add(text("\n"));
        } finally {
            FileUtil.delete(work.toFile());
        }
    }

    private static void appendSpeech(java.util.Map<Integer, String> speech, Path source, Path directory, Path work,
                                     double duration, ProgressIndicator progress, java.util.Set<Integer> frames,
                                     int regularCount) throws IOException, InterruptedException {
        progress.checkCanceled();
        var dictation = ChatGptDictation.connect(directory);
        for (int start = 0; start < duration && start < LIMIT_SECONDS; start += AUDIO_INTERVAL) {
            Path audio = work.resolve("speech.pcm");
            run(progress, 20, "ffmpeg", "-ss", Integer.toString(start), "-i", source.toString(),
                    "-t", Integer.toString(AUDIO_INTERVAL), "-map", "0:a:0", "-ar", "16000", "-ac", "1",
                    "-f", "s16le", audio.toString());
            if (Files.size(audio) < 3200) continue;
            String words = dictation.transcribe(audio, "auto", progress);
            if (!words.isBlank()) {
                double end = Math.min(duration, start + AUDIO_INTERVAL);
                // Dictation has no word timestamps. Keep pointing phrases together at their frame.
                var tokens = SPEECH_TOKEN.matcher(words);
                while (tokens.find()) {
                    double fraction = (tokens.start() + tokens.end()) / (2.0 * words.length());
                    int moment = (int) ((start + fraction * (end - start)) * 1000);
                    speech.merge(moment, tokens.group(), (a, b) -> a + " " + b);
                    if (tokens.group(1) == null) continue;
                    int last = Math.max(0, (int) (duration * 1000) - 120);
                    for (int offset : new int[]{0, -450, 450}) {
                        if (frames.size() >= regularCount + EXTRA_FRAME_LIMIT) break;
                        frames.add(Math.clamp(moment + offset, 0, last));
                    }
                }
            }
        }
    }

    private static com.google.gson.JsonObject text(String value) {
        return object("type", "text", "text", value);
    }

    private static void appendVisualChanges(Path source, Path work, ProgressIndicator progress,
                                            java.util.Set<Integer> frames, int regularCount, int last)
            throws IOException, InterruptedException {
        int limit = regularCount + EXTRA_FRAME_LIMIT;
        if (frames.size() >= limit) return;
        progress.setText("Finding changes on screen");
        Path changes = work.resolve("visual-changes.txt");
        run(progress, 30, changes, "ffmpeg", "-i", source.toString(), "-map", "0:v:0", "-an",
                "-vf", "fps=5,scale=320:-2,select='gt(scene,0.012)',metadata=print:file=-", "-f", "null", "-");
        var matches = FRAME_TIME.matcher(Files.readString(changes));
        int lastChange = -1000;
        while (matches.find() && frames.size() < limit) {
            int moment = (int) Math.round(Double.parseDouble(matches.group(1)) * 1000);
            if (moment >= last || moment - lastChange < 650) continue;
            frames.add(moment);
            lastChange = moment;
        }
    }

    private static String timestamp(int millis) {
        return time(millis) + ": ";
    }

    private static String time(int millis) {
        return String.format(Locale.ROOT, "%02d:%02d:%02d", millis / 60000, millis / 1000 % 60, millis % 1000 / 10);
    }

    private static void run(ProgressIndicator progress, int timeout, String tool, String... args)
            throws IOException, InterruptedException {
        run(progress, timeout, null, tool, args);
    }

    private static void run(ProgressIndicator progress, int timeout, Path output, String tool, String... args)
            throws IOException, InterruptedException {
        var command = process(tool, args);
        Path errors = Files.createTempFile("codex-acp-ffmpeg-", ".log");
        try {
            var child = command.redirectError(errors.toFile()).redirectOutput(output == null
                    ? ProcessBuilder.Redirect.DISCARD : ProcessBuilder.Redirect.to(output.toFile())).start();
            try {
                child.getOutputStream().close();
                await(child, progress, timeout);
            } catch (IOException failure) {
                String detail = Files.readString(errors).strip();
                throw new IOException(detail.isBlank() ? failure.getMessage() : detail, failure);
            } finally {
                if (child.isAlive()) child.destroyForcibly();
            }
        } finally {
            Files.deleteIfExists(errors);
        }
    }

    private static void await(Process child, ProgressIndicator progress, int timeout)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
        while (!child.waitFor(100, TimeUnit.MILLISECONDS)) {
            progress.checkCanceled();
            if (System.nanoTime() >= deadline) throw new IOException("Video processing timed out.");
        }
        progress.checkCanceled();
        if (child.exitValue() != 0) throw new IOException("Video processing exited with code " + child.exitValue() + ".");
    }

    private static ProcessBuilder process(String tool, String... args) throws IOException {
        var command = new ArrayList<String>();
        command.add(AcpVideoTools.executable(tool).toString());
        if (tool.equals("ffmpeg")) command.addAll(List.of("-hide_banner", "-loglevel", "error", "-y"));
        command.addAll(List.of(args));
        return new ProcessBuilder(command);
    }

}
