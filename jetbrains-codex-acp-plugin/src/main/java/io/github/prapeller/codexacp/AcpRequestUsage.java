package io.github.prapeller.codexacp;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import static io.github.prapeller.codexacp.AcpSession.object;

record AcpRequestUsage(Long input, Long cachedInput, Long cacheWrite, Long cacheWrite30m, Long cacheWrite12h,
                       Long output, Long cachedOutput, Long reasoning) {
    static AcpRequestUsage read(JsonObject usage) {
        var inputDetails = details(usage, "input_tokens_details", "prompt_tokens_details");
        var outputDetails = details(usage, "output_tokens_details", "completion_tokens_details");
        var writeDetails = object(inputDetails, "cache_write_tokens_details");
        var input = count(usage, "input_tokens", "prompt_tokens");
        var output = count(usage, "output_tokens", "completion_tokens");
        var writes = count(usage, "cache_write_input_tokens", "cache_write_tokens");
        return new AcpRequestUsage(input,
                within(input, count(usage, "cached_input_tokens"), count(inputDetails, "cached_tokens")),
                writes == null ? count(inputDetails, "cache_write_tokens") : writes,
                count(writeDetails, "ttl_30m_tokens"), count(writeDetails, "ttl_12h_tokens"),
                output,
                within(output, count(usage, "cached_output_tokens"), count(outputDetails, "cached_tokens")),
                within(output, count(usage, "reasoning_output_tokens", "reasoning_tokens"),
                        count(outputDetails, "reasoning_tokens")));
    }

    Long uncachedInput() {
        return remaining(input, cachedInput);
    }

    Long uncachedOutput(boolean openAi) {
        return cachedOutput == null && openAi ? output : remaining(output, cachedOutput);
    }

    private static Long remaining(Long total, Long part) {
        if (total == null || part == null) return null;
        return total - part;
    }

    private static Long within(Long total, Long flat, Long nested) {
        Long count = flat == null ? nested : flat;
        return count == null || (total != null && count > total) ? null : count;
    }

    private static JsonObject details(JsonObject usage, String responsesKey, String chatKey) {
        var details = object(usage, responsesKey);
        return details == null ? object(usage, chatKey) : details;
    }

    private static Long count(JsonObject data, String... keys) {
        if (data == null) return null;
        for (String key : keys) {
            if (data.get(key) instanceof JsonPrimitive value && value.isNumber()) {
                try {
                    long number = value.getAsBigDecimal().longValueExact();
                    if (number >= 0) return number;
                } catch (ArithmeticException | NumberFormatException ignored) {
                    // This field did not contain a whole token count.
                }
            }
        }
        return null;
    }
}
