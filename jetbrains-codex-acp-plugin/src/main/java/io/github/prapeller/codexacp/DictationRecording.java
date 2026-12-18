package io.github.prapeller.codexacp;

import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.util.io.FileUtil;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.TargetDataLine;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class DictationRecording {
    static final AudioFormat TRANSCRIPTION_FORMAT = pcm(16_000, 1);
    private static final List<AudioFormat> CAPTURE_FORMATS = List.of(
            TRANSCRIPTION_FORMAT, pcm(48_000, 1), pcm(44_100, 1), pcm(48_000, 2), pcm(44_100, 2), pcm(16_000, 2));
    private static final long RECORDING_LIMIT_NANOS = TimeUnit.MINUTES.toNanos(2);
    private static final long MICROPHONE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5);

    private DictationRecording() {}

    static String recordAndTranscribe(String language, ProgressIndicator indicator, BooleanSupplier finishRecording,
            Runnable onRecording, Runnable onTranscribing, ChatGptDictation dictation) throws IOException, InterruptedException {
        var temp = Files.createTempDirectory("codex-dictation-");
        try {
            var audio = temp.resolve("recording.pcm");
            indicator.setText("Recording voice input");
            var format = record(audio, indicator, finishRecording, onRecording);
            indicator.checkCanceled();
            long frames = Files.size(audio) / format.getFrameSize();
            if (frames < format.getFrameRate() / 10) {
                return "";
            }
            onTranscribing.run();
            if (!TRANSCRIPTION_FORMAT.matches(format)) {
                var normalized = temp.resolve("recording-16khz.pcm");
                normalize(audio, normalized, format, frames);
                audio = normalized;
            }
            indicator.checkCanceled();
            return dictation.transcribe(audio, language, indicator);
        } finally {
            FileUtil.delete(temp.toFile());
        }
    }

    private static AudioFormat record(Path audio, ProgressIndicator indicator, BooleanSupplier finishRecording,
                                      Runnable onRecording) throws IOException, InterruptedException {
        try (var microphone = openMicrophone(); var output = Files.newOutputStream(audio)) {
            indicator.checkCanceled();
            var format = microphone.getFormat();
            int frameSize = format.getFrameSize();
            var buffer = new byte[(int) (format.getFrameRate() / 10) * frameSize];
            microphone.start();
            onRecording.run();
            long startedAt = System.nanoTime();
            long lastAudioAt = startedAt;
            while (System.nanoTime() - startedAt < RECORDING_LIMIT_NANOS) {
                indicator.checkCanceled();
                if (finishRecording.getAsBoolean()) {
                    break;
                }
                if (!microphone.isOpen()) {
                    throw new IOException("The microphone disconnected during recording.");
                }
                // Read only buffered frames so stopping or cancelling never has to wait for a full read.
                int available = Math.min(buffer.length, microphone.available());
                int bytes = available / frameSize * frameSize;
                int captured = bytes == 0 ? 0 : microphone.read(buffer, 0, bytes);
                if (captured > 0) {
                    output.write(buffer, 0, captured);
                    lastAudioAt = System.nanoTime();
                    continue;
                }
                if (System.nanoTime() - lastAudioAt >= MICROPHONE_TIMEOUT_NANOS) {
                    throw new IOException("No audio was received from the microphone. Check the system input device and the IDE's microphone permission.");
                }
                Thread.sleep(20);
            }
            return format;
        }
    }

    private static TargetDataLine openMicrophone() throws IOException {
        Exception lastFailure = null;
        for (var format : CAPTURE_FORMATS) {
            TargetDataLine microphone = null;
            try {
                microphone = AudioSystem.getTargetDataLine(format);
                microphone.open(format);
                return microphone;
            } catch (LineUnavailableException | IllegalArgumentException | SecurityException error) {
                if (microphone != null) {
                    microphone.close();
                }
                if (error instanceof SecurityException) {
                    throw new IOException("Microphone access was denied. Allow microphone access for the IDE in your system settings.", error);
                }
                lastFailure = error;
            }
        }
        throw new IOException("Could not open a microphone. Check the system input device and the IDE's microphone permission.", lastFailure);
    }

    private static void normalize(Path audio, Path normalized, AudioFormat format, long frames) throws IOException {
        try (var source = new AudioInputStream(Files.newInputStream(audio), format, frames);
             var converted = AudioSystem.getAudioInputStream(TRANSCRIPTION_FORMAT, source);
             var output = Files.newOutputStream(normalized)) {
            converted.transferTo(output);
        } catch (IllegalArgumentException error) {
            throw new IOException("Could not convert the microphone recording for transcription.", error);
        }
    }

    private static AudioFormat pcm(int sampleRate, int channels) {
        return new AudioFormat(sampleRate, 16, channels, true, false);
    }
}
