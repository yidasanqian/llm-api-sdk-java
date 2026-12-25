package example;

import io.github.yidasanqian.llm.protocol.Protocol;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LiveProtocolVerificationTest {
    @Test void verifiesEveryDirectionInBothTransports() {
        var nativeCases = LiveProtocolVerification.cases(new String[]{"native-only"});
        var bridgeCases = LiveProtocolVerification.cases(new String[]{"bridge-only"});
        assertEquals(8, nativeCases.size());
        assertEquals(24, bridgeCases.size());
        assertEquals(24, bridgeCases.stream().distinct().count());
        assertTrue(bridgeCases.stream().noneMatch(test -> test.client().equals(test.upstream())));
    }

    @Test void singleRouteUsesItsConfiguredTargetEndpointAndModel() {
        var cases = LiveProtocolVerification.cases(new String[]{"route", "openai-chat:gemini", "sse"});
        assertEquals(1, cases.size());
        var test = cases.get(0);
        assertEquals(Protocol.OPENAI_CHAT, test.client());
        assertEquals(Protocol.GEMINI, test.upstream());
        assertTrue(test.stream());
        var env = Map.of(
                "LLM_TEST_BASE_URL", "https://common.example",
                "LLM_TEST_API_KEY", "common-test-credential",
                "LLM_TEST_GEMINI_BASE_URL", "https://gemini.example",
                "LLM_TEST_GEMINI_MODEL", "default-model",
                "LLM_TEST_MODEL_CHAT_TO_GEMINI", "provider/route-model");
        var endpoint = LiveProtocolVerification.endpoint(test, env::get);
        assertEquals("provider/route-model", endpoint.model());
        assertEquals("https://gemini.example/v1beta/models/provider/route-model:generateContent",
                endpoint.uri().toString());
        assertEquals("https://gemini.example/v1beta/models/provider/route-model:streamGenerateContent?alt=sse",
                endpoint.streamUri().toString());
        assertEquals("common-test-credential", endpoint.headers().get("x-goog-api-key"));
    }

    @Test void cacheObservationSeparatesMissingZeroAndReportedReads() {
        assertEquals("COUNTER_MISSING", LiveProtocolVerification.cacheReadStatus(null));
        assertEquals("NOT_OBSERVED", LiveProtocolVerification.cacheReadStatus(0L));
        assertEquals("HIT", LiveProtocolVerification.cacheReadStatus(1024L));
    }

    @Test void cacheProbeKeepsSharedPrefixAndReplaysAnthropicExactly() {
        String prefix = "Shared prompt prefix";
        var gemini = new LiveProtocolVerification.TestCase(Protocol.OPENAI_CHAT, Protocol.GEMINI, false);
        var messages = new LiveProtocolVerification.TestCase(Protocol.GEMINI, Protocol.ANTHROPIC_MESSAGES, true);
        String warm = LiveProtocolVerification.cachePrompt(gemini, prefix, "A");
        String replay = LiveProtocolVerification.cachePrompt(gemini, prefix, "B");
        assertTrue(warm.startsWith(prefix));
        assertTrue(replay.startsWith(prefix));
        assertNotEquals(warm, replay);
        assertEquals(LiveProtocolVerification.cachePrompt(messages, prefix, "A"),
                LiveProtocolVerification.cachePrompt(messages, prefix, "B"));
    }

    @Test void anthropicWarmAndReplayUseTheSameRoutePromptAndCacheControl() {
        var requests = new CopyOnWriteArrayList<String>();
        var count = new AtomicInteger();
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
                request.receive().aggregate().asString().flatMap(body -> {
                    requests.add(body);
                    boolean replay = count.incrementAndGet() == 2;
                    return response.header("Content-Type", "application/json").sendString(Mono.just("""
                            {"id":"msg-cache","model":"claude-fixture","type":"message","role":"assistant",
                             "content":[{"type":"text","text":"OK"}],"stop_reason":"end_turn",
                             "usage":{"input_tokens":2,"output_tokens":1,"cache_read_input_tokens":%d,
                                      "cache_creation_input_tokens":%d}}
                            """.formatted(replay ? 1024 : 0, replay ? 0 : 1024))).then();
                })).bindNow();
        try {
            var environment = Map.of("LLM_TEST_MESSAGES_BASE_URL", "http://127.0.0.1:" + server.port(),
                    "LLM_TEST_MESSAGES_API_KEY", "fixture-key", "LLM_TEST_MESSAGES_MODEL", "claude-fixture",
                    "LLM_TEST_CACHE_MINIMUM_TOKENS", "512", "LLM_TEST_CACHE_PREFIX_TOKENS", "1024",
                    "LLM_TEST_CACHE_PREFIX", "Shared test prefix");
            var test = new LiveProtocolVerification.TestCase(Protocol.OPENAI_CHAT, Protocol.ANTHROPIC_MESSAGES, false);
            assertEquals(0, LiveProtocolVerification.verifyCache(test, environment::get));
            assertEquals(2, requests.size());
            assertEquals(requests.get(0), requests.get(1));
            var payload = JsonMapper.builder().build().readTree(requests.get(0));
            assertEquals("ephemeral", payload.path("cache_control").path("type").asString());
            assertFalse(payload.has("prompt_cache_key"));
        } finally {
            server.disposeNow();
        }
    }
}
