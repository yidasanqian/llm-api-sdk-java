package io.github.yidasanqian.llm.bridge;

import io.github.yidasanqian.llm.protocol.Protocol;
import io.github.yidasanqian.llm.usage.Usage;
import io.github.yidasanqian.llm.usage.UsageContext;
import io.github.yidasanqian.llm.usage.UsageParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static io.github.yidasanqian.llm.usage.UsageDimensions.*;

/** Renders display usage only. Billing always reads the original upstream response. */
final class BridgeResponseUsage {
    private final ObjectMapper mapper;
    private final UsageParser parser;
    private final Protocol client;
    private final Protocol upstream;

    BridgeResponseUsage(Protocol client, Protocol upstream, ObjectMapper mapper) {
        this.client = client;
        this.upstream = upstream;
        this.mapper = mapper;
        this.parser = new UsageParser(mapper);
    }

    void write(ObjectNode response, JsonNode snapshot) {
        if (snapshot == null || !snapshot.isObject()) return;
        String field = Protocol.GEMINI.equals(upstream) ? "usageMetadata" : "usage";
        var usage = parser.parse(mapper.createObjectNode().set(field, snapshot), new UsageContext(upstream));
        usage.ifPresent(value -> response.set(Protocol.GEMINI.equals(client) ? "usageMetadata" : "usage", render(value)));
    }

    private ObjectNode render(Usage usage) {
        if (Protocol.ANTHROPIC_MESSAGES.equals(client)) return anthropic(usage);
        if (Protocol.GEMINI.equals(client)) return gemini(usage);
        return openAi(usage, Protocol.OPENAI_CHAT.equals(client));
    }

    private ObjectNode openAi(Usage usage, boolean chat) {
        ObjectNode result = mapper.createObjectNode();
        put(result, chat ? "prompt_tokens" : "input_tokens", inclusiveInput(usage));
        put(result, chat ? "completion_tokens" : "output_tokens", usage.token(OUTPUT_TOKENS));
        put(result, "total_tokens", total(usage));
        ObjectNode details = mapper.createObjectNode();
        put(details, "cached_tokens", usage.token(CACHE_READ_TOKENS));
        put(details, "cache_write_tokens", usage.token(CACHE_WRITE_TOKENS));
        if (!chat) {
            ObjectNode ttl = mapper.createObjectNode();
            put(ttl, "ttl_30m_tokens", usage.token(CACHE_WRITE_30M_TOKENS));
            put(ttl, "ttl_12h_tokens", usage.token(CACHE_WRITE_12H_TOKENS));
            if (!ttl.isEmpty()) details.set("cache_write_tokens_details", ttl);
        }
        if (!details.isEmpty()) result.set(chat ? "prompt_tokens_details" : "input_tokens_details", details);
        return result;
    }

    private ObjectNode anthropic(Usage usage) {
        ObjectNode result = mapper.createObjectNode();
        put(result, "input_tokens", usage.token(INPUT_TOKENS));
        put(result, "output_tokens", usage.token(OUTPUT_TOKENS));
        put(result, "cache_read_input_tokens", usage.token(CACHE_READ_TOKENS));
        put(result, "cache_creation_input_tokens", usage.token(CACHE_WRITE_TOKENS));
        ObjectNode ttl = mapper.createObjectNode();
        put(ttl, "ephemeral_5m_input_tokens", usage.token(CACHE_WRITE_5M_TOKENS));
        put(ttl, "ephemeral_1h_input_tokens", usage.token(CACHE_WRITE_1H_TOKENS));
        if (!ttl.isEmpty()) result.set("cache_creation", ttl);
        return result;
    }

    private ObjectNode gemini(Usage usage) {
        ObjectNode result = mapper.createObjectNode();
        put(result, "promptTokenCount", inclusiveInput(usage));
        put(result, "candidatesTokenCount", usage.token(OUTPUT_TOKENS));
        put(result, "cachedContentTokenCount", usage.token(CACHE_READ_TOKENS));
        put(result, "totalTokenCount", total(usage));
        return result;
    }

    private Long inclusiveInput(Usage usage) {
        Long input = usage.token(RAW_INPUT_TOKENS);
        if (input == null || !Protocol.ANTHROPIC_MESSAGES.equals(upstream)) return input;
        return Math.addExact(input, Math.addExact(zero(usage.token(CACHE_READ_TOKENS)), zero(usage.token(CACHE_WRITE_TOKENS))));
    }

    private Long total(Usage usage) {
        Long actual = usage.token(TOTAL_TOKENS);
        if (actual != null) return actual;
        Long input = inclusiveInput(usage);
        Long output = usage.token(OUTPUT_TOKENS);
        return input == null || output == null ? null : Math.addExact(input, output);
    }

    private static long zero(Long value) { return value == null ? 0 : value; }

    private static void put(ObjectNode node, String field, Long value) {
        if (value != null) node.put(field, value.longValue());
    }
}
