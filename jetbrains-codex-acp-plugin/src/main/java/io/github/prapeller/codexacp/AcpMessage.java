package io.github.prapeller.codexacp;

import com.google.gson.JsonArray;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletionException;

import static io.github.prapeller.codexacp.AcpSession.object;

record AcpMessage(List<Part> parts) {
    static final AcpMessage EMPTY = new AcpMessage(List.of());

    AcpMessage {
        parts = List.copyOf(parts);
    }

    sealed interface Part permits Text, Attachment {}

    record Text(String value) implements Part {}

    record Attachment(AcpAttachment value) implements Part {}

    boolean isEmpty() {
        return parts.stream().allMatch(part -> part instanceof Text text && text.value().isBlank());
    }

    JsonArray content() {
        var result = new JsonArray();
        for (var part : parts) {
            switch (part) {
                case Text text -> result.add(object("type", "text", "text", text.value()));
                case Attachment attachment -> {
                    try {
                        result.add(attachment.value().content());
                    } catch (IOException failure) {
                        throw new CompletionException(new IOException("Could not read attachment "
                                + attachment.value().name(), failure));
                    }
                }
            }
        }
        return result;
    }
}
