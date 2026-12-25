package io.github.yidasanqian.llm.bridge;

import io.github.yidasanqian.llm.error.ProtocolConversionException;
import io.github.yidasanqian.llm.protocol.Protocol;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CrossProtocolRequestMapperTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void mapsResponsesToChatAndAnthropicWithToolsSchemaAndCacheKey() {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("input", List.of(
                Map.of("type", "message", "role", "user", "content", List.of(Map.of("type", "input_text", "text", "hello"))),
                Map.of("type", "function_call", "call_id", "call_1", "name", "weather", "arguments", "{\"city\":\"Hangzhou\"}"),
                Map.of("type", "function_call_output", "call_id", "call_1", "output", "sunny")
        ));
        request.put("instructions", "Be concise");
        request.put("tools", List.of(Map.of("type", "function", "name", "weather", "description", "Weather",
                "parameters", Map.of("type", "object", "properties", Map.of("city", Map.of("type", "string"))))));
        request.put("text", Map.of("format", Map.of("type", "json_schema", "name", "answer", "strict", true,
                "schema", Map.of("type", "object", "properties", Map.of("answer", Map.of("type", "string"))))));
        request.put("prompt_cache_key", "conversation-1");
        Map<String, Object> chat = new CrossProtocolRequestMapper(Protocol.OPENAI_RESPONSES, Protocol.OPENAI_CHAT, JSON).map(request, true);
        assertEquals(true, chat.get("stream"));
        assertEquals(true, ((Map<?, ?>) chat.get("stream_options")).get("include_usage"));
        assertEquals("conversation-1", chat.get("prompt_cache_key"));
        assertEquals(4, ((List<?>) chat.get("messages")).size());
        assertNotNull(chat.get("response_format"));
        Map<String, Object> messages = new CrossProtocolRequestMapper(Protocol.OPENAI_RESPONSES, Protocol.ANTHROPIC_MESSAGES, JSON).map(request, false);
        assertFalse(messages.containsKey("prompt_cache_key"));
        assertEquals(Map.of("type", "ephemeral"), messages.get("cache_control"));
        assertEquals("weather", ((Map<?, ?>) ((List<?>) messages.get("tools")).get(0)).get("name"));
    }

    @Test
    void mapsOpenAiChatToGeminiAndPreservesGoogleThoughtSignatureCarrier() {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("id", "call-1"); call.put("type", "function");
        call.put("function", Map.of("name", "weather", "arguments", "{\"city\":\"Hangzhou\"}"));
        call.put("extra_content", Map.of("google", Map.of("thought_signature", "sig-1")));
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("messages", List.of(Map.of("role", "user", "content", "weather"), Map.of("role", "assistant", "tool_calls", List.of(call)), Map.of("role", "tool", "tool_call_id", "call-1", "content", "sunny")));
        request.put("tools", List.of(Map.of("type", "function", "function", Map.of("name", "weather", "parameters", Map.of("type", "object")))));
        Map<String, Object> mapped = new CrossProtocolRequestMapper(Protocol.OPENAI_CHAT, Protocol.GEMINI, JSON).map(request, false);
        List<?> contents = (List<?>) mapped.get("contents");
        assertEquals(3, contents.size());
        Map<?, ?> part = (Map<?, ?>) ((List<?>) ((Map<?, ?>) contents.get(1)).get("parts")).get(0);
        assertEquals("sig-1", part.get("thoughtSignature"));
        assertEquals("call-1", ((Map<?, ?>) part.get("functionCall")).get("id"));
    }

    @Test
    void mapsGeminiContentToChatAndResponsesWithNativeIds() {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("systemInstruction", Map.of("parts", List.of(Map.of("text", "Be concise"))));
        request.put("contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", "hello"))), Map.of("role", "model", "parts", List.of(Map.of("functionCall", Map.of("id", "fc-1", "name", "weather", "args", Map.of("city", "Hangzhou"))))), Map.of("role", "user", "parts", List.of(Map.of("functionResponse", Map.of("id", "fc-1", "name", "weather", "response", Map.of("output", "sunny")))))));
        request.put("tools", List.of(Map.of("functionDeclarations", List.of(Map.of("name", "weather", "parametersJsonSchema", Map.of("type", "OBJECT", "properties", Map.of("city", Map.of("type", "STRING"))))))));
        Map<String, Object> chat = new CrossProtocolRequestMapper(Protocol.GEMINI, Protocol.OPENAI_CHAT, JSON).map(request, false);
        assertEquals("system", ((Map<?, ?>) ((List<?>) chat.get("messages")).get(0)).get("role"));
        Map<String, Object> responses = new CrossProtocolRequestMapper(Protocol.GEMINI, Protocol.OPENAI_RESPONSES, JSON).map(request, false);
        assertTrue(responses.get("input") instanceof List<?>);
    }

    @Test
    void preservesInlineAndHttpsImagesAndRejectsUnsupportedGeminiCacheReference() {
        Map<String, Object> request = Map.of("messages", List.of(Map.of("role", "user", "content", List.of(Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,aGVsbG8=")), Map.of("type", "image_url", "image_url", Map.of("url", "https://example.com/image.png"))))));
        Map<String, Object> mapped = new CrossProtocolRequestMapper(Protocol.OPENAI_CHAT, Protocol.GEMINI, JSON).map(request, false);
        List<?> parts = (List<?>) ((Map<?, ?>) ((List<?>) mapped.get("contents")).get(0)).get("parts");
        assertTrue(((Map<?, ?>) parts.get(0)).containsKey("inlineData"));
        assertEquals("https://example.com/image.png", ((Map<?, ?>) ((Map<?, ?>) parts.get(1)).get("fileData")).get("fileUri"));
        assertThrows(ProtocolConversionException.class, () -> new CrossProtocolRequestMapper(Protocol.GEMINI, Protocol.OPENAI_CHAT, JSON).map(Map.of("cachedContent", "cachedContents/x", "contents", List.of()), false));
    }

    @Test
    void rejectsMultipleCandidatesAndUnsupportedSignedHistory() {
        assertThrows(ProtocolConversionException.class, () -> new CrossProtocolRequestMapper(Protocol.OPENAI_CHAT, Protocol.GEMINI, JSON).map(Map.of("n", 2, "messages", List.of(Map.of("role", "user", "content", "hi"))), false));
        Map<String, Object> signed = Map.of("input", List.of(Map.of("type", "function_call", "call_id", "c", "name", "weather", "arguments", "{}", "thought_signature", "sig")));
        assertThrows(ProtocolConversionException.class, () -> new CrossProtocolRequestMapper(Protocol.OPENAI_RESPONSES, Protocol.OPENAI_CHAT, JSON).map(signed, false));
    }
}
