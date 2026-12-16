package io.github.prapeller.codexacp;

import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.util.io.FileUtil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class DictationRecording {
    static final int SAMPLE_RATE = 16_000;

    private DictationRecording() {}

    static String recordAndTranscribe(String language, ProgressIndicator indicator, BooleanSupplier finishRecording,
            Runnable onTranscribing, ChatGptDictation dictation) throws IOException, InterruptedException {
        var temp = Files.createTempDirectory("codex-dictation-");
        try {
            var audio = temp.resolve("recording.pcm");
            indicator.setText("Recording voice input");
            record(audio, temp.resolve("recorder.stderr"), indicator, finishRecording);
            if (Files.size(audio) < 3_200) {
                return "";
            }
            indicator.checkCanceled();
            onTranscribing.run();
            return dictation.transcribe(audio, language, indicator);
        } finally {
            FileUtil.delete(temp.toFile());
        }
    }

    private static void record(Path audio, Path errors, ProgressIndicator indicator, BooleanSupplier finishRecording)
            throws IOException, InterruptedException {
        var builder = new ProcessBuilder("arecord", "-q", "-t", "raw", "-f", "S16_LE",
                "-r", Integer.toString(SAMPLE_RATE), "-c", "1", "-d", "120")
                .redirectOutput(audio.toFile()).redirectError(errors.toFile());
        final Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new IOException("Could not run arecord. Dictation requires the ALSA recording utility.", e);
        }
        try {
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                indicator.checkCanceled();
                if (finishRecording.getAsBoolean()) {
                    process.destroy();
                    if (!process.waitFor(2, TimeUnit.SECONDS)) {
                        throw new IOException("The microphone recorder did not stop.");
                    }
                    return;
                }
            }
            if (process.exitValue() != 0) {
                throw processError("Could not record from the microphone.", errors);
            }
        } finally {
            process.destroyForcibly();
        }
    }

    private static IOException processError(String message, Path errors) throws IOException {
        var detail = Files.readString(errors).strip().lines().findFirst().orElse("");
        return new IOException(detail.isBlank() ? message : message + " " + detail);
    }
}
