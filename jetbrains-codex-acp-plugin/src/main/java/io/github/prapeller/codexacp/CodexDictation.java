package io.github.prapeller.codexacp;

import com.intellij.icons.AllIcons;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.SystemInfoRt;
import com.intellij.ui.AnimatedIcon;
import com.intellij.util.ui.JBUI;

import javax.swing.JButton;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;
import java.awt.Dimension;
import java.awt.event.HierarchyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

final class CodexDictation implements Disposable {
    private static final Logger LOG = Logger.getInstance(CodexDictation.class);
    private static final String TITLE = "Voice Dictation";
    private static final String LANGUAGE_KEY = "codexAcp.dictationLanguage";
    private static final List<String> LANGUAGE_CODES = List.of(
            "en", "zh", "de", "es", "ru", "ko", "fr", "ja", "pt", "tr", "pl", "ca", "nl", "ar", "sv",
            "it", "id", "hi", "fi", "vi", "he", "uk", "el", "ms", "cs", "ro", "da", "hu", "ta", "no",
            "th", "ur", "hr", "bg", "lt", "la", "mi", "ml", "cy", "sk", "te", "fa", "lv", "bn", "sr",
            "az", "sl", "kn", "et", "mk", "br", "eu", "is", "hy", "ne", "mn", "bs", "kk", "sq", "sw",
            "gl", "mr", "pa", "si", "km", "sn", "yo", "so", "af", "oc", "ka", "be", "tg", "sd", "gu",
            "am", "yi", "lo", "uz", "fo", "ht", "ps", "tk", "nn", "mt", "sa", "lb", "my", "bo", "tl",
            "mg", "as", "tt", "haw", "ln", "ha", "ba", "jw", "su");
    private static final Language AUTO_LANGUAGE = new Language("auto", "Auto-detect");
    private static final List<Language> LANGUAGES = Stream.concat(Stream.of(AUTO_LANGUAGE),
            LANGUAGE_CODES.stream()
                    .map(code -> new Language(code, Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH)))
                    .sorted(Comparator.comparing(Language::name)))
            .toList();

    static JButton install(Project project, JTextComponent input, Disposable owner) {
        if (!SystemInfoRt.isLinux) {
            return null;
        }
        var dictation = new CodexDictation(project, input);
        Disposer.register(owner, dictation);
        return dictation.button;
    }

    private enum State {
        IDLE("Start Voice Dictation"),
        PREPARING("Connecting to ChatGPT"),
        RECORDING("Stop Recording"),
        TRANSCRIBING("Transcribing with ChatGPT");

        private final String label;

        State(String label) {
            this.label = label;
        }
    }

    private record Language(String code, String name) {
        @Override
        public String toString() {
            return this.equals(AUTO_LANGUAGE) ? name : name + " (" + code + ")";
        }
    }

    private final Project project;
    private final JTextComponent input;
    private final JButton button = new JButton();
    private State state;
    private final java.awt.event.HierarchyListener visibilityListener = event -> {
        if ((event.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && !inputIsShowing()) {
            cancel();
        }
    };
    private Job job;
    private boolean disposed;

    private CodexDictation(Project project, JTextComponent input) {
        this.project = project;
        this.input = input;
        button.setMargin(JBUI.emptyInsets());
        button.setPreferredSize(new Dimension(JBUI.scale(25), JBUI.scale(25)));
        button.setRequestFocusEnabled(false);
        button.addActionListener(event -> clicked());
        button.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent event) {
                showPopup(event);
            }

            @Override
            public void mouseReleased(MouseEvent event) {
                showPopup(event);
            }

            private void showPopup(MouseEvent event) {
                if (event.isPopupTrigger() && state == State.IDLE && inputIsShowing()) {
                    showLanguageMenu();
                    event.consume();
                }
            }
        });
        input.addHierarchyListener(visibilityListener);
        setState(State.IDLE);
    }

    private static Language selectedLanguage() {
        var stored = PropertiesComponent.getInstance().getValue(LANGUAGE_KEY, AUTO_LANGUAGE.code());
        return LANGUAGES.stream().filter(language -> language.code().equals(stored)).findFirst().orElse(AUTO_LANGUAGE);
    }

    private void showLanguageMenu() {
        var popup = JBPopupFactory.getInstance().createPopupChooserBuilder(LANGUAGES)
                .setTitle("Dictation Language")
                .setNamerForFiltering(Language::toString)
                .setSelectedValue(selectedLanguage(), true)
                .setItemChosenCallback(language -> {
                    PropertiesComponent.getInstance().setValue(LANGUAGE_KEY, language.code(), AUTO_LANGUAGE.code());
                    updateButtonLabel();
                })
                .createPopup();
        Disposer.register(this, popup);
        popup.showUnderneathOf(button);
    }

    private void clicked() {
        if (state == State.RECORDING && job != null) {
            job.stopRecording = true;
            setState(State.TRANSCRIBING);
            input.requestFocusInWindow();
        } else if (state == State.IDLE && job == null && inputIsShowing()) {
            job = new Job(selectedLanguage().code());
            setState(State.PREPARING);
            job.queue();
        }
    }

    private void insertDraft(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        if (!input.isEditable()) {
            Messages.showErrorDialog(project, "The chat input is read-only.", TITLE);
            return;
        }
        int offset = input.getCaretPosition();
        var original = input.getText();
        var prefix = offset > 0 && !Character.isWhitespace(original.charAt(offset - 1)) ? " " : "";
        var suffix = offset < original.length() && !Character.isWhitespace(original.charAt(offset)) ? " " : "";
        input.setCaretPosition(offset);
        input.replaceSelection(prefix + text + suffix);
        input.setCaretPosition(offset + prefix.length() + text.length());
    }

    private void setState(State value) {
        state = value;
        var icon = switch (value) {
            case IDLE, PREPARING -> AllIcons.CodeWithMe.CwmMicOn;
            case RECORDING -> AllIcons.CodeWithMe.CwmMicOff;
            case TRANSCRIBING -> AnimatedIcon.Default.INSTANCE;
        };
        button.setIcon(icon);
        button.setDisabledIcon(value == State.TRANSCRIBING ? icon : null);
        button.setEnabled(value == State.IDLE || value == State.RECORDING);
        updateButtonLabel();
    }

    private void updateButtonLabel() {
        var label = state == State.IDLE ? state.label + " (" + selectedLanguage().name() + ")" : state.label;
        button.setToolTipText(state == State.IDLE
                ? label + " · Sends the recording to ChatGPT · Right-click to change language" : label);
        button.getAccessibleContext().setAccessibleName(label);
    }

    private boolean inputIsShowing() {
        return !disposed && !project.isDisposed() && input.isShowing();
    }

    private void cancel() {
        if (job != null) {
            job.cancelWork();
            job = null;
            setState(State.IDLE);
        }
    }

    @Override
    public void dispose() {
        disposed = true;
        input.removeHierarchyListener(visibilityListener);
        cancel();
    }

    private final class Job extends Task.Backgroundable {
        private final String language;
        private volatile ProgressIndicator progress;
        private volatile boolean cancelled;
        private volatile boolean stopRecording;
        private String transcript;

        private Job(String language) {
            super(project, TITLE, true);
            this.language = language;
        }

        @Override
        public void run(ProgressIndicator indicator) {
            progress = indicator;
            if (cancelled) {
                indicator.cancel();
            }
            indicator.checkCanceled();
            try {
                indicator.setText(State.PREPARING.label);
                var basePath = project.getBasePath();
                var cloud = ChatGptDictation.connect(basePath == null ? null : Path.of(basePath));
                indicator.checkCanceled();
                showState(State.RECORDING);
                transcript = DictationRecording.recordAndTranscribe(language, indicator, () -> stopRecording,
                        () -> showState(State.TRANSCRIBING), cloud);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ProcessCanceledException(e);
            }
        }

        private void showState(State value) {
            SwingUtilities.invokeLater(() -> {
                if (job == this && inputIsShowing()) {
                    setState(value);
                }
            });
        }

        private void cancelWork() {
            cancelled = true;
            var indicator = progress;
            if (indicator != null) {
                indicator.cancel();
            }
        }

        private boolean finish() {
            if (job != this) {
                return false;
            }
            job = null;
            setState(State.IDLE);
            return inputIsShowing();
        }

        @Override
        public void onSuccess() {
            if (job != this) {
                return;
            }
            try {
                if (inputIsShowing()) {
                    insertDraft(transcript);
                }
            } finally {
                finish();
            }
        }

        @Override
        public void onCancel() {
            finish();
        }

        @Override
        public void onThrowable(Throwable error) {
            if (finish()) {
                LOG.warn("Voice dictation failed", error);
                var cause = error instanceof UncheckedIOException io ? io.getCause() : error;
                var message = cause.getMessage();
                Messages.showErrorDialog(project, message == null ? "Voice dictation failed." : message, TITLE);
            }
        }
    }
}
