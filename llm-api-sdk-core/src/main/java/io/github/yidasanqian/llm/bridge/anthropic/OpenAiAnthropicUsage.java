package io.github.yidasanqian.llm.bridge.anthropic;

import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;

/** Maps inclusive OpenAI prompt counts to the disjoint counters on an Anthropic response. */
final class OpenAiAnthropicUsage {
    private final boolean chat;
    private Long input;
    private Long output;
    private Long cacheRead;
    private Long cacheWrite;

    OpenAiAnthropicUsage(boolean chat) {
        this.chat = chat;
    }

    void update(JsonNode usage) {
        if (usage == null || !usage.isObject()) return;
        input = counter(usage, chat ? "prompt_tokens" : "input_tokens", input);
        output = counter(usage, chat ? "completion_tokens" : "output_tokens", output);
        JsonNode details = usage.path(chat ? "prompt_tokens_details" : "input_tokens_details");
        cacheRead = counter(details, "cached_tokens", cacheRead);
        Long reportedWrite = counter(details, "cache_write_tokens", null);
        if (reportedWrite != null) {
            cacheWrite = reportedWrite;
        } else {
            JsonNode ttl = details.path("cache_write_tokens_details");
            Long halfHour = counter(ttl, "ttl_30m_tokens", null);
            Long halfDay = counter(ttl, "ttl_12h_tokens", null);
            if (halfHour != null || halfDay != null) cacheWrite = Math.addExact(zero(halfHour), zero(halfDay));
        }
    }

    Map<String, Long> counters() {
        var result = new LinkedHashMap<String, Long>();
        if (input != null) result.put("input_tokens", Math.max(Math.max(input - zero(cacheRead), 0) - zero(cacheWrite), 0));
        if (output != null) result.put("output_tokens", output);
        if (cacheRead != null) result.put("cache_read_input_tokens", cacheRead);
        if (cacheWrite != null) result.put("cache_creation_input_tokens", cacheWrite);
        return result;
    }

    private static Long counter(JsonNode node, String field, Long previous) {
        JsonNode value = node.path(field);
        return value.isIntegralNumber() && value.canConvertToLong() && value.asLong() >= 0
                ? Long.valueOf(value.asLong()) : previous;
    }

    private static long zero(Long value) { return value == null ? 0 : value; }
}
