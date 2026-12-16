package io.github.prapeller.codexacp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;

final class CodexAccountScope {
    private static final String AUTH_CLAIMS = "https://api.openai.com/auth";

    private CodexAccountScope() {}

    static boolean belongsToAnotherAccount(String rolloutPath) {
        if (rolloutPath.isBlank()) {
            return false;
        }
        try {
            var home = CodexRolloutMetadata.home();
            var owner = CodexRolloutMetadata.read(home, rolloutPath);
            if (!"true".equals(string(owner, "account_scoped"))) {
                return false;
            }
            var auth = JsonParser.parseString(Files.readString(home.resolve("auth.json"))).getAsJsonObject();
            var tokens = CodexAppServer.object(auth, "tokens");
            var mode = string(auth, "auth_mode");
            if (tokens == null || (!mode.isEmpty() && !"chatgpt".equals(mode))) {
                return false;
            }
            var claims = authClaims(string(tokens, "id_token"));
            var user = string(claims, "chatgpt_user_id");
            if (user.isEmpty()) {
                user = string(claims, "user_id");
            }
            var account = string(tokens, "account_id");
            if (account.isEmpty()) {
                account = string(claims, "chatgpt_account_id");
            }
            return differs(string(owner, "creator_user_id"), user)
                    || differs(string(owner, "creator_account_id"), account);
        } catch (IOException | RuntimeException ignored) {
            // External logins and the system keyring may not expose a file-backed identity.
            return false;
        }
    }

    private static JsonObject authClaims(String token) {
        var parts = token.split("\\.");
        if (parts.length != 3) {
            return null;
        }
        // These claims are only for the UI prompt. Codex validates authorization itself.
        var json = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        return CodexAppServer.object(JsonParser.parseString(json).getAsJsonObject(), AUTH_CLAIMS);
    }

    private static boolean differs(String owner, String active) {
        return !owner.isEmpty() && !active.isEmpty() && !owner.equals(active);
    }

    private static String string(JsonObject object, String field) {
        return CodexRolloutMetadata.text(object, field);
    }
}
