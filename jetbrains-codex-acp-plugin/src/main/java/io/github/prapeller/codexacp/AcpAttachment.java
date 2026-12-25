package io.github.prapeller.codexacp;

import com.google.gson.JsonObject;
import com.intellij.ide.dnd.FileCopyPasteUtil;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.testFramework.BinaryLightVirtualFile;
import com.intellij.util.concurrency.AppExecutorUtil;

import javax.swing.ImageIcon;
import javax.imageio.ImageIO;
import java.awt.Image;
import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.prapeller.codexacp.AcpSession.object;
import static io.github.prapeller.codexacp.AcpSession.string;

sealed interface AcpAttachment {
    String name();

    JsonObject content() throws IOException;

    VirtualFile previewFile(Path directory) throws IOException;

    default void open(Project project, Path directory) {
        if (project.isDisposed()) {
            return;
        }
        AppExecutorUtil.getAppExecutorService().execute(() -> {
            var application = ApplicationManager.getApplication();
            try {
                var file = previewFile(directory);
                application.invokeLater(() -> {
                    if (!project.isDisposed() && file.isValid()) {
                        FileEditorManager.getInstance(project).openFile(file, true);
                    }
                });
            } catch (IOException | IllegalArgumentException error) {
                application.invokeLater(() -> {
                    if (!project.isDisposed()) {
                        Messages.showErrorDialog(project, error.getMessage(), "Open Attachment");
                    }
                });
            }
        });
    }

    static List<? extends AcpAttachment> fromClipboard() throws IOException {
        Transferable systemContents = null;
        try {
            systemContents = Toolkit.getDefaultToolkit().getSystemClipboard().getContents(null);
        } catch (IllegalStateException ignored) {
            // The IDE clipboard may still be available while the desktop clipboard is locked.
        }
        var attachments = fromTransferable(systemContents);
        if (!attachments.isEmpty()) {
            return attachments;
        }
        var ideContents = CopyPasteManager.getInstance().getContents();
        return ideContents == systemContents ? List.of() : fromTransferable(ideContents);
    }

    static boolean hasAttachmentFlavor(DataFlavor[] flavors) {
        if (FileCopyPasteUtil.isFileListFlavorAvailable(flavors)) {
            return true;
        }
        for (var flavor : flavors) {
            if (DataFlavor.imageFlavor.equals(flavor) || isEncodedImageFlavor(flavor)) {
                return true;
            }
        }
        return false;
    }

    static List<? extends AcpAttachment> fromTransferable(Transferable contents) throws IOException {
        if (contents == null) {
            return List.of();
        }
        var files = FileCopyPasteUtil.getFileList(contents);
        if (files != null && !files.isEmpty()) {
            var attachments = files.stream().map(File::toPath).filter(Files::isRegularFile).map(LocalFile::new).toList();
            if (!attachments.isEmpty()) {
                return attachments;
            }
        }
        var image = readImage(contents);
        return image == null ? List.of() : List.of(new ImageAttachment(image));
    }

    static AcpAttachment fromContent(JsonObject content) {
        return switch (string(content, "type")) {
            case "image" -> {
                var data = string(content, "data");
                if (!data.isBlank()) {
                    yield new ImageAttachment(string(content, "mimeType"), data);
                }
                yield fromLink("Image", string(content, "uri"));
            }
            case "resource_link" -> fromLink(string(content, "name"), string(content, "uri"));
            case "resource" -> fromLink("", string(object(content, "resource"), "uri"));
            default -> null;
        };
    }

    static AcpAttachment fromSavedLink(String text) {
        int separator = text.indexOf("](");
        if (!text.startsWith("[") || separator < 1 || !text.endsWith(")") || text.indexOf('\n') >= 0) {
            return null;
        }
        var uri = text.substring(separator + 2, text.length() - 1);
        if (!uri.startsWith("file://") && !uri.startsWith("data:image/")) {
            return null;
        }
        return fromLink(text.substring(1, separator), uri);
    }

    private static AcpAttachment fromLink(String name, String uri) {
        if (uri.isBlank()) {
            return null;
        }
        if (uri.startsWith("data:image/")) {
            int separator = uri.indexOf(";base64,");
            if (separator > 5) {
                return new ImageAttachment(uri.substring(5, separator), uri.substring(separator + 8));
            }
        }
        if (name.isBlank()) {
            try {
                if (uri.startsWith("file:")) {
                    var fileName = Path.of(URI.create(uri)).getFileName();
                    if (fileName != null) {
                        name = fileName.toString();
                    }
                }
            } catch (IllegalArgumentException ignored) {
                // Keep the link visible if the stored path cannot be parsed.
            }
        }
        return new LinkedResource(name.isBlank() ? uri : name, uri);
    }

    private static boolean isEncodedImageFlavor(DataFlavor flavor) {
        return "image".equals(flavor.getPrimaryType())
                && (flavor.isRepresentationClassInputStream() || flavor.getRepresentationClass() == byte[].class)
                && ImageIO.getImageReadersByMIMEType("image/" + flavor.getSubType()).hasNext();
    }

    private static BufferedImage readImage(Transferable contents) throws IOException {
        IOException failure = null;
        if (contents.isDataFlavorSupported(DataFlavor.imageFlavor)) {
            try {
                if (contents.getTransferData(DataFlavor.imageFlavor) instanceof Image image) {
                    return snapshot(image);
                }
            } catch (UnsupportedFlavorException | IOException error) {
                failure = new IOException("Could not read the image from the clipboard.", error);
            }
        }
        for (var flavor : contents.getTransferDataFlavors()) {
            if (!isEncodedImageFlavor(flavor)) {
                continue;
            }
            try {
                var data = contents.getTransferData(flavor);
                try (var stream = data instanceof InputStream input ? input
                        : data instanceof byte[] bytes ? new ByteArrayInputStream(bytes) : null) {
                    if (stream != null) {
                        var decoded = ImageIO.read(stream);
                        if (decoded != null) {
                            return decoded;
                        }
                        failure = new IOException("Could not decode the image from the clipboard.");
                    }
                }
            } catch (UnsupportedFlavorException | IOException error) {
                failure = new IOException("Could not read the image from the clipboard.", error);
            }
        }
        if (failure != null) {
            throw failure;
        }
        return null;
    }

    private static BufferedImage snapshot(Image image) throws IOException {
        if (image instanceof BufferedImage buffered) {
            return buffered;
        }
        var loaded = new ImageIcon(image);
        if (loaded.getIconWidth() <= 0 || loaded.getIconHeight() <= 0) {
            throw new IOException("Clipboard image is unavailable.");
        }
        var buffered = new BufferedImage(loaded.getIconWidth(), loaded.getIconHeight(), BufferedImage.TYPE_INT_ARGB);
        var graphics = buffered.createGraphics();
        try {
            graphics.drawImage(loaded.getImage(), 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return buffered;
    }

    record LocalFile(Path path) implements AcpAttachment {
        @Override public String name() {
            return path.getFileName().toString();
        }

        boolean isImage() {
            try {
                return imageMimeType() != null;
            } catch (IOException ignored) {
                return false;
            }
        }

        private String imageMimeType() throws IOException {
            var mimeType = Files.probeContentType(path);
            return mimeType != null && mimeType.startsWith("image/") ? mimeType : null;
        }

        @Override public JsonObject content() throws IOException {
            var mimeType = imageMimeType();
            if (mimeType != null) {
                return imageContent(mimeType, Files.readAllBytes(path));
            }
            return object("type", "resource_link", "uri", path.toUri().toString(), "name", name());
        }

        @Override public VirtualFile previewFile(Path directory) throws IOException {
            return findLocalFile(path);
        }
    }

    record LinkedResource(String name, String uri) implements AcpAttachment {
        @Override public JsonObject content() {
            return object("type", "resource_link", "name", name, "uri", uri);
        }

        @Override public VirtualFile previewFile(Path directory) throws IOException {
            if (uri.startsWith("file:")) {
                return findLocalFile(Path.of(URI.create(uri)));
            }
            if (URI.create(uri).getScheme() == null) {
                return findLocalFile(directory.resolve(uri).normalize());
            }
            throw new IOException("The attachment does not refer to a local file.");
        }
    }

    final class ImageAttachment implements AcpAttachment {
        private static final AtomicInteger NEXT_IMAGE = new AtomicInteger();
        private final String name;
        private final String mimeType;
        private final String encoded;
        private BufferedImage image;
        private byte[] bytes;
        private VirtualFile preview;

        ImageAttachment(BufferedImage image) {
            this("image/png", null);
            this.image = image;
        }

        ImageAttachment(String mimeType, String encoded) {
            this.mimeType = mimeType.isBlank() ? "image/png" : mimeType;
            this.encoded = encoded;
            var extension = switch (this.mimeType) {
                case "image/jpeg" -> "jpg";
                case "image/gif" -> "gif";
                case "image/webp" -> "webp";
                case "image/bmp" -> "bmp";
                case "image/svg+xml" -> "svg";
                default -> "png";
            };
            this.name = "Image " + NEXT_IMAGE.incrementAndGet() + "." + extension;
        }

        @Override public String name() {
            return name;
        }

        @Override public JsonObject content() throws IOException {
            return encoded == null ? imageContent(mimeType, bytes())
                    : object("type", "image", "mimeType", mimeType, "data", encoded);
        }

        @Override public synchronized VirtualFile previewFile(Path directory) throws IOException {
            if (preview == null) {
                var file = new BinaryLightVirtualFile(name, bytes());
                file.setWritable(false);
                preview = file;
            }
            return preview;
        }

        private synchronized byte[] bytes() throws IOException {
            if (bytes == null) {
                if (encoded == null) {
                    var output = new ByteArrayOutputStream();
                    ImageIO.write(image, "png", output);
                    bytes = output.toByteArray();
                    image = null;
                } else {
                    try {
                        bytes = Base64.getDecoder().decode(encoded);
                    } catch (IllegalArgumentException error) {
                        throw new IOException("Could not decode the attached image.", error);
                    }
                }
            }
            return bytes;
        }
    }

    private static VirtualFile findLocalFile(Path path) throws IOException {
        var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
        if (file == null || file.isDirectory()) {
            throw new IOException("The attached file is unavailable: " + path);
        }
        return file;
    }

    private static JsonObject imageContent(String mimeType, byte[] bytes) {
        return object("type", "image", "mimeType", mimeType, "data", Base64.getEncoder().encodeToString(bytes));
    }
}
