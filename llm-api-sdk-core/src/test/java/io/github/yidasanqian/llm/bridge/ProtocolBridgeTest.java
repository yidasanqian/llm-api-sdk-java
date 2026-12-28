package io.github.yidasanqian.llm.bridge;

import io.github.yidasanqian.llm.json.JsonUtil;
import io.github.yidasanqian.llm.protocol.Protocol;
import io.github.yidasanqian.llm.protocol.SseEvent;
import io.github.yidasanqian.llm.usage.UsageContext;
import io.github.yidasanqian.llm.usage.UsageParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static io.github.yidasanqian.llm.usage.UsageDimensions.CACHE_READ_TOKENS;

class ProtocolBridgeTest {
    @ParameterizedTest
    @MethodSource("orderedOpenAiRequests")
    void preservesGeminiConversationPrefixAndSystemInstruction(Protocol upstream, boolean stream) {
        var bridge = new ProtocolBridge(Protocol.GEMINI, upstream);
        var contents = new java.util.ArrayList<>(List.of(
                Map.of("role", "user", "parts", List.of(Map.of("text", "U1"))),
                Map.of("role", "model", "parts", List.of(Map.of("text", "A1")))));
        Map<String, Object> request = Map.of(
                "systemInstruction", Map.of("parts", List.of(Map.of("text", "Stable instruction"))),
                "contents", contents);
        String field = upstream.equals(Protocol.OPENAI_CHAT) ? "messages" : "input";
        var mapped = bridge.mapRequest(request, stream);
        var original = (List<?>) mapped.get(field);
        assertEquals(upstream.equals(Protocol.OPENAI_CHAT)
                        ? List.of("system", "user", "assistant") : List.of("user", "assistant"),
                original.stream().map(item -> ((Map<?, ?>) item).get("role")).toList());
        contents.add(Map.of("role", "user", "parts", List.of(Map.of("text", "U2"))));
        var extended = bridge.mapRequest(request, stream);
        assertEquals(original, ((List<?>) extended.get(field)).subList(0, original.size()));
        if (upstream.equals(Protocol.OPENAI_RESPONSES)) {
            assertEquals("Stable instruction", mapped.get("instructions"));
            assertEquals(mapped.get("instructions"), extended.get("instructions"));
        }
        assertEquals("model", contents.get(1).get("role"));
    }

    static Stream<Arguments> orderedOpenAiRequests() {
        return Stream.of(Protocol.OPENAI_CHAT, Protocol.OPENAI_RESPONSES)
                .flatMap(upstream -> Stream.of(false, true).map(stream -> Arguments.of(upstream, stream)));
    }

    @ParameterizedTest
    @MethodSource("orderedOpenAiRequests")
    void preservesInterleavedSystemMessagesAndAppendOnlyHistory(Protocol upstream, boolean stream) {
        var bridge = new ProtocolBridge(Protocol.ANTHROPIC_MESSAGES, upstream);
        var history = new java.util.ArrayList<>(List.of(
                Map.of("role", "user", "content", "U1"),
                Map.of("role", "system", "content", List.of(Map.of("type", "text", "text", "S1"))),
                Map.of("role", "assistant", "content", "A1")));
        Map<String, Object> request = Map.of("system", "Top-level instructions", "messages", history);
        String field = upstream.equals(Protocol.OPENAI_CHAT) ? "messages" : "input";
        var original = (List<?>) bridge.mapRequest(request, stream).get(field);
        var expectedRoles = upstream.equals(Protocol.OPENAI_CHAT)
                ? List.of("system", "user", "system", "assistant")
                : List.of("user", "system", "assistant");
        assertEquals(expectedRoles, original.stream().map(item -> ((Map<?, ?>) item).get("role")).toList());
        history.add(Map.of("role", "user", "content", "U2"));
        history.add(Map.of("role", "system", "content", "S2"));
        var extended = (List<?>) bridge.mapRequest(request, stream).get(field);
        assertEquals(original, extended.subList(0, original.size()));
        if (upstream.equals(Protocol.OPENAI_RESPONSES)) {
            assertEquals("Top-level instructions", bridge.mapRequest(request, stream).get("instructions"));
        }
        assertEquals("user", history.get(0).get("role"));
    }

    static Stream<Arguments> supportedBridges() {
        var protocols = List.of(Protocol.OPENAI_CHAT, Protocol.OPENAI_RESPONSES,
                Protocol.ANTHROPIC_MESSAGES, Protocol.GEMINI);
        return protocols.stream().flatMap(client -> protocols.stream().filter(upstream -> !client.equals(upstream))
                .map(upstream -> Arguments.of(client, upstream)));
    }

    @ParameterizedTest
    @MethodSource("supportedBridges")
    void selectsBothDirectionsWithoutModifyingTheInput(Protocol client, Protocol upstream) {
        ProtocolBridge bridge = new ProtocolBridge(client, upstream);
        Map<String, Object> request = request(client, "hello");

        Map<String, Object> mapped = bridge.mapRequest(request, true);
        assertEquals(upstream.equals(Protocol.GEMINI) ? null : Boolean.TRUE, mapped.get("stream"));
        assertFalse(mapped.containsKey("model"));
        assertFalse(request.containsKey("stream"));
        assertTrue(mapped.containsKey(upstream.equals(Protocol.OPENAI_RESPONSES) ? "input"
                : upstream.equals(Protocol.GEMINI) ? "contents" : "messages"));
        assertEquals(mapped, bridge.mapRequest(request, true));
        assertTrue(mapped.toString().contains("stable prefix"));

        JsonNode response = JsonUtil.toObject(bridge.mapResponse(response(upstream)), JsonNode.class);
        String text;
        if (client.equals(Protocol.OPENAI_CHAT)) text = response.at("/choices/0/message/content").asText();
        else if (client.equals(Protocol.OPENAI_RESPONSES)) text = response.at("/output/0/content/0/text").asText();
        else if (client.equals(Protocol.GEMINI)) text = response.at("/candidates/0/content/parts/0/text").asText();
        else text = response.at("/content/0/text").asText();
        assertEquals("hello", text);
        assertEquals(4L, new UsageParser().parse(response, new UsageContext(client)).orElseThrow()
                .token(CACHE_READ_TOKENS));
    }

    @ParameterizedTest
    @MethodSource("supportedBridges")
    void mapsStreamingTextTerminalAndCacheUsage(Protocol client, Protocol upstream) {
        var bridge = new ProtocolBridge(client, upstream);
        List<SseEvent<String>> mapped = bridge.mapStream(Flux.fromIterable(stream(upstream)), "req-matrix")
                .collectList().block();
        assertNotNull(mapped);
        assertTrue(mapped.stream().anyMatch(event -> event.data().contains("hello")));
        String last = mapped.get(mapped.size() - 1).data();
        if (client.equals(Protocol.OPENAI_CHAT)) assertEquals("[DONE]", last);
        else if (client.equals(Protocol.OPENAI_RESPONSES)) assertTrue(last.contains("response.completed"));
        else if (client.equals(Protocol.ANTHROPIC_MESSAGES)) assertTrue(last.contains("message_stop"));
        else assertTrue(last.contains("finishReason"));
        assertTrue(mapped.stream().map(SseEvent::data).anyMatch(data -> data.matches(
                "(?s).*\"(?:cached_tokens|cache_read_input_tokens|cachedContentTokenCount)\"\\s*:\\s*4\\b.*")));

        String error = bridge.mapError(429, "{\"error\":{\"message\":\"busy\"}}", "req-matrix");
        JsonNode errorBody = JsonUtil.toObject(error, JsonNode.class);
        assertTrue(errorBody.has("error"));
        if (client.equals(Protocol.GEMINI)) assertEquals("RESOURCE_EXHAUSTED", errorBody.at("/error/status").asText());
        if (client.equals(Protocol.ANTHROPIC_MESSAGES)) assertEquals("error", errorBody.path("type").asText());
    }

    @Test
    void responsesStreamPreservesToolFragmentLifecycle() {
        var bridge = new ProtocolBridge(Protocol.OPENAI_RESPONSES, Protocol.OPENAI_CHAT);
        var source = Flux.just(
                event(null, "{\"id\":\"chat-1\",\"choices\":[{\"delta\":{\"content\":\"Looking up weather\"}}]}"),
                event(null, "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call-1\",\"function\":{\"name\":\"weather\",\"arguments\":\"{\"}}]}}]}"),
                event(null, "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"city\\\":\\\"Oslo\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}"),
                event(null, "[DONE]"));
        var mapped = bridge.mapStream(source, "test").collectList().block();
        assertNotNull(mapped);
        assertEquals("response.created", mapped.get(0).event());
        assertEquals(2, mapped.stream().filter(e -> "response.output_item.added".equals(e.event())).count());
        assertEquals(2, mapped.stream().filter(e -> "response.function_call_arguments.delta".equals(e.event())).count());
        var terminal = JsonUtil.toObject(mapped.get(mapped.size() - 1).data(), JsonNode.class);
        assertEquals("response.completed", terminal.path("type").asText());
        assertEquals("call-1", terminal.at("/response/output/1/call_id").asText());
        assertEquals("{\"city\":\"Oslo\"}", terminal.at("/response/output/1/arguments").asText());
        assertFalse(terminal.path("response").has("usage"));
    }

    @Test
    void messagesStreamStartsBeforeGeminiToolAndPreservesExplicitZeroCacheRead() {
        var bridge = new ProtocolBridge(Protocol.ANTHROPIC_MESSAGES, Protocol.GEMINI);
        var source = Flux.just(event(null, """
                {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"id":"call-1","name":"weather","args":{"city":"Oslo"}}}]},"finishReason":"STOP"}]}
                """), event(null, """
                {"usageMetadata":{"promptTokenCount":20,"candidatesTokenCount":2,"cachedContentTokenCount":0}}
                """));
        var mapped = bridge.mapStream(source, "test").collectList().block();
        assertNotNull(mapped);
        assertEquals(List.of("message_start", "content_block_start", "content_block_delta",
                "content_block_stop", "message_delta", "message_stop"), mapped.stream().map(SseEvent::event).toList());
        var delta = JsonUtil.toObject(mapped.get(4).data(), JsonNode.class);
        assertEquals("tool_use", delta.at("/delta/stop_reason").asText());
        assertEquals(0, delta.at("/usage/cache_read_input_tokens").asInt(-1));
        assertFalse(delta.path("usage").has("cache_creation_input_tokens"));
    }

    @Test
    void sameProtocolPreservesNativeFieldsAndErrors() {
        ProtocolBridge bridge = new ProtocolBridge(Protocol.GEMINI, Protocol.GEMINI);
        Map<String, Object> nativePayload = Map.of("contents", List.of(), "vendor_extension", true);
        assertEquals(nativePayload, bridge.mapRequest(nativePayload, false));
        String body = "{\"vendor_extension\":true}";
        assertSame(body, bridge.mapResponse(body));
        assertSame(body, bridge.mapError(429, body, "req-test"));
    }

    @Test
    void anthropicCacheOptionIsExplicitAndNativeCacheControlTakesPrecedence() {
        ProtocolBridge bridge = new ProtocolBridge(Protocol.OPENAI_CHAT, Protocol.ANTHROPIC_MESSAGES);
        Map<String, Object> request = Map.of("messages", List.of(Map.of("role", "user", "content", "hello")));
        assertFalse(bridge.mapRequest(request, false).containsKey("cache_control"));
        assertEquals(Map.of("type", "ephemeral"), bridge.mapRequest(request, false,
                new BridgeRequestOptions(true)).get("cache_control"));

        Map<String, Object> nativeCache = Map.of("type", "ephemeral", "ttl", "1h");
        Map<String, Object> nativeRequest = Map.of("messages", List.of(), "cache_control", nativeCache);
        assertSame(nativeCache, bridge.mapRequest(nativeRequest, false,
                new BridgeRequestOptions(true)).get("cache_control"));
    }

    @Test
    void anthropicCacheOptionRejectsNonAnthropicTarget() {
        ProtocolBridge bridge = new ProtocolBridge(Protocol.OPENAI_CHAT, Protocol.OPENAI_RESPONSES);
        assertThrows(io.github.yidasanqian.llm.error.ProtocolConversionException.class,
                () -> bridge.mapRequest(Map.of("messages", List.of()), false,
                        new BridgeRequestOptions(true)));
    }

    @Test
    void unsupportedConversionIsRejectedBeforeAnyCall() {
        assertThrows(IllegalArgumentException.class,
                () -> new ProtocolBridge(Protocol.EMBEDDINGS, Protocol.OPENAI_CHAT));
    }

    @Test
    void eachSubscriptionCreatesItsOwnConversionStateAndOneUpstreamSubscription() {
        ProtocolBridge bridge = new ProtocolBridge(Protocol.OPENAI_CHAT, Protocol.OPENAI_RESPONSES);
        AtomicInteger subscriptions = new AtomicInteger();
        Flux<SseEvent<String>> source = Flux.defer(() -> {
            subscriptions.incrementAndGet();
            return Flux.just(
                    event("response.created", "{\"type\":\"response.created\",\"response\":{\"id\":\"resp-test\",\"model\":\"test\",\"created_at\":1}}"),
                    event("response.output_text.delta", "{\"type\":\"response.output_text.delta\",\"item_id\":\"item-1\",\"content_index\":0,\"delta\":\"hello\"}"),
                    event("response.completed", "{\"type\":\"response.completed\",\"response\":" + response(Protocol.OPENAI_RESPONSES) + "}"));
        });

        Flux<SseEvent<String>> converted = bridge.mapStream(source, "req-test");
        List<SseEvent<String>> first = converted.collectList().block();
        List<SseEvent<String>> second = converted.collectList().block();
        assertNotNull(first);
        assertNotNull(second);
        assertEquals(2, subscriptions.get());
        assertEquals(first, second);
        assertTrue(first.stream().anyMatch(event -> event.data().contains("hello")));
        assertEquals(1, first.stream().filter(event -> "[DONE]".equals(event.data())).count());
    }

    @Test
    void mapsHttpErrorsToTheClientEnvelope() {
        ProtocolBridge bridge = new ProtocolBridge(Protocol.ANTHROPIC_MESSAGES, Protocol.OPENAI_RESPONSES);
        JsonNode response = JsonUtil.toObject(bridge.mapError(429,
                "{\"error\":{\"type\":\"rate_limit_error\",\"message\":\"busy\"}}", "req-test"), JsonNode.class);
        assertEquals("error", response.path("type").asText());
        assertEquals("busy", response.path("error").path("message").asText());
        assertEquals("rate_limit_error", response.path("error").path("type").asText());
    }

    private static SseEvent<String> event(String name, String data) {
        return SseEvent.<String>builder().event(name).data(data).build();
    }

    private static String response(Protocol protocol) {
        if (Protocol.OPENAI_CHAT.equals(protocol)) return """
                    {"id":"chat-test","model":"test","choices":[{"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12,"prompt_tokens_details":{"cached_tokens":4}}}
                    """;
        if (Protocol.OPENAI_RESPONSES.equals(protocol)) return """
                    {"id":"resp-test","model":"test","created_at":1,"status":"completed",
                     "output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"hello"}]}],
                     "usage":{"input_tokens":10,"output_tokens":2,"total_tokens":12,"input_tokens_details":{"cached_tokens":4}}}
                    """;
        if (Protocol.ANTHROPIC_MESSAGES.equals(protocol)) return """
                    {"id":"msg-test","model":"test","type":"message","role":"assistant",
                     "content":[{"type":"text","text":"hello"}],"stop_reason":"end_turn",
                     "usage":{"input_tokens":6,"output_tokens":2,"cache_read_input_tokens":4}}
                    """;
        if (Protocol.GEMINI.equals(protocol)) return """
                    {"responseId":"gemini-test","modelVersion":"test","candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"hello"}]},"finishReason":"STOP"}],
                     "usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":2,"cachedContentTokenCount":4,"totalTokenCount":12}}
                    """;
        throw new IllegalArgumentException(protocol.id());
    }

    private static Map<String, Object> request(Protocol client, String text) {
        if (Protocol.GEMINI.equals(client)) {
            return Map.of("systemInstruction", Map.of("parts", List.of(Map.of("text", "stable prefix"))),
                    "contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", text)))));
        }
        if (Protocol.OPENAI_RESPONSES.equals(client)) {
            return Map.of("instructions", "stable prefix", "input", text, "max_output_tokens", 256);
        }
        var user = Map.of("role", "user", "content", text);
        if (Protocol.ANTHROPIC_MESSAGES.equals(client)) {
            return Map.of("system", "stable prefix", "messages", List.of(user), "max_tokens", 256);
        }
        return Map.of("model", "public-model", "messages",
                List.of(Map.of("role", "system", "content", "stable prefix"), user), "max_completion_tokens", 256);
    }

    private static List<SseEvent<String>> stream(Protocol upstream) {
        if (Protocol.OPENAI_CHAT.equals(upstream)) return List.of(
                event(null, "{\"id\":\"chat-test\",\"model\":\"test\",\"created\":1,\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"hello\"},\"finish_reason\":\"stop\"}]}"),
                event(null, "{\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12,\"prompt_tokens_details\":{\"cached_tokens\":4}}}"),
                event(null, "[DONE]"));
        if (Protocol.OPENAI_RESPONSES.equals(upstream)) return List.of(
                event("response.created", "{\"type\":\"response.created\",\"response\":{\"id\":\"resp-test\",\"model\":\"test\",\"created_at\":1}}"),
                event("response.output_text.delta", "{\"type\":\"response.output_text.delta\",\"item_id\":\"item-1\",\"output_index\":0,\"content_index\":0,\"delta\":\"hello\"}"),
                event("response.completed", "{\"type\":\"response.completed\",\"response\":" + response(upstream) + "}"));
        if (Protocol.ANTHROPIC_MESSAGES.equals(upstream)) return List.of(
                event("message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg-test\",\"model\":\"test\",\"content\":[],\"usage\":{\"input_tokens\":6,\"output_tokens\":0,\"cache_read_input_tokens\":4}}}"),
                event("content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}"),
                event("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"hello\"}}"),
                event("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}"),
                event("message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":2}}"),
                event("message_stop", "{\"type\":\"message_stop\"}"));
        return List.of(event(null, "{\"responseId\":\"gemini-test\",\"modelVersion\":\"test\",\"candidates\":[{\"index\":0,\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"hello\"}]},\"finishReason\":\"STOP\"}]}"),
                event(null, "{\"usageMetadata\":{\"promptTokenCount\":10,\"candidatesTokenCount\":2,\"cachedContentTokenCount\":4,\"totalTokenCount\":12}}"));
    }
}
