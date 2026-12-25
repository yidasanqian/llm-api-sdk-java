package example;

import io.github.yidasanqian.llm.bridge.BridgeRequestOptions;
import io.github.yidasanqian.llm.bridge.ProtocolBridge;
import io.github.yidasanqian.llm.client.CallCompletion;
import io.github.yidasanqian.llm.client.CallOptions;
import io.github.yidasanqian.llm.client.CallOutcome;
import io.github.yidasanqian.llm.client.LlmClient;
import io.github.yidasanqian.llm.client.LlmEndpoint;
import io.github.yidasanqian.llm.client.LlmRequest;
import io.github.yidasanqian.llm.client.LlmStreamEvent;
import io.github.yidasanqian.llm.protocol.Protocol;
import io.github.yidasanqian.llm.protocol.SseEvent;
import io.github.yidasanqian.llm.usage.Usage;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.github.yidasanqian.llm.usage.UsageDimensions.CACHE_READ_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.CACHE_WRITE_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.INPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.OUTPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.TIER_BASIS_TOKENS;

    /** Manual, potentially billable verification. Never invoked by tests or CI. */
public final class LiveProtocolVerification {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(90);
    private static final int OUTPUT_LIMIT = 512;
    private static final String PROMPT = "只回复OK";
    private static final List<Protocol> PROTOCOLS = List.of(Protocol.OPENAI_CHAT, Protocol.OPENAI_RESPONSES,
            Protocol.ANTHROPIC_MESSAGES, Protocol.GEMINI);

    private LiveProtocolVerification() { }

    public static void main(String[] args) {
        int failures;
        try {
            failures = args.length > 0 && "cache".equals(args[0])
                    ? verifyCache(routeCase(args), System::getenv)
                    : verifyCases(cases(args), System::getenv);
        } catch (RuntimeException error) {
            failures = 1;
            System.out.println("configuration=FAIL reason=" + safeReason(error));
        }
        if (failures > 0) System.exit(1);
    }

    private static int verifyCases(List<TestCase> cases, Function<String, String> environment) {
        Map<TestCase, LlmEndpoint> endpoints = new LinkedHashMap<>();
        // Resolve the entire selection before making any potentially billable request.
        for (TestCase test : cases) endpoints.put(test, endpoint(test, environment));
        int failures = 0;
        try (var client = LlmClient.builder().idleTimeout(CALL_TIMEOUT).build()) {
            for (var entry : endpoints.entrySet()) {
                TestCase test = entry.getKey();
                LlmEndpoint target = entry.getValue();
                try {
                    Result result = verify(client, test, target, PROMPT, false);
                    System.out.println(label(test, target) + " status=" + result.statusCode()
                            + " inputTokens=" + result.inputTokens() + " outputTokens=" + result.outputTokens()
                            + " text=true terminal=true rawUsage=true result=PASS");
                } catch (RuntimeException error) {
                    failures++;
                    System.out.println(label(test, target) + " result=FAIL reason=" + safeReason(error));
                }
            }
        }
        System.out.println("cases=" + cases.size() + " passed=" + (cases.size() - failures) + " failed=" + failures);
        return failures;
    }

    static int verifyCache(TestCase test, Function<String, String> environment) {
        String minimum = requiredEnv(environment, "LLM_TEST_CACHE_MINIMUM_TOKENS");
        if ("unsupported".equalsIgnoreCase(minimum)) {
            System.out.println("case=" + test.id() + " cacheRead=UNSUPPORTED result=SKIP");
            return 0;
        }
        int minimumTokens = positiveTokenCount(minimum);
        int prefixTokens = positiveTokenCount(requiredEnv(environment, "LLM_TEST_CACHE_PREFIX_TOKENS"));
        require(prefixTokens > minimumTokens, "cache-prefix-must-exceed-target-model-minimum");
        String prefix = requiredEnv(environment, "LLM_TEST_CACHE_PREFIX");
        LlmEndpoint target = endpoint(test, environment);
        try (var client = LlmClient.builder().idleTimeout(CALL_TIMEOUT).build()) {
            Result warm = verify(client, test, target, cachePrompt(test, prefix, "A"), true);
            require(warm.promptTokens() != null && warm.promptTokens() > minimumTokens,
                    "reported-prompt-tokens-do-not-exceed-cache-minimum");
            Result replay = verify(client, test, target, cachePrompt(test, prefix, "B"), true);
            require(replay.promptTokens() != null && replay.promptTokens() > minimumTokens,
                    "reported-prompt-tokens-do-not-exceed-cache-minimum");
            System.out.println(label(test, target) + " cacheRead=" + cacheReadStatus(replay.cacheReadTokens())
                    + " warmReadTokens=" + printableCount(warm.cacheReadTokens()) + " warmWriteTokens=" + printableCount(warm.cacheWriteTokens())
                    + " replayReadTokens=" + printableCount(replay.cacheReadTokens()) + " replayWriteTokens=" + printableCount(replay.cacheWriteTokens())
                    + " result=PASS");
            return 0;
        } catch (RuntimeException error) {
            System.out.println(label(test, target) + " result=FAIL reason=" + safeReason(error));
            return 1;
        }
    }

    private static int positiveTokenCount(String text) {
        int tokens = Integer.parseInt(text);
        require(tokens > 0, "cache-token-count-must-be-positive");
        return tokens;
    }

    static String cachePrompt(TestCase test, String prefix, String suffix) {
        // The automatic Messages breakpoint includes the final cacheable content block.
        String tail = Protocol.ANTHROPIC_MESSAGES.equals(test.upstream()) ? "" : "（场景" + suffix + "）";
        return prefix + "\n\n" + PROMPT + tail;
    }

    private static String label(TestCase test, LlmEndpoint endpoint) {
        String model = endpoint.model();
        String safeModel = model.matches("[a-zA-Z0-9._:/@-]{1,200}") ? model : "configured-model";
        return "case=" + test.id() + " targetModel=" + safeModel + " targetHost=" + endpoint.uri().getHost();
    }

    private static String safeReason(RuntimeException error) {
        return error instanceof VerificationFailure ? error.getMessage() : error.getClass().getSimpleName();
    }

    private static Result verify(LlmClient client, TestCase test, LlmEndpoint endpoint,
                                 String prompt, boolean cache) {
        var bridge = new ProtocolBridge(test.client(), test.upstream());
        var upstream = new ProtocolProbe(test.upstream());
        var converted = new ProtocolProbe(test.client());
        var completion = new AtomicReference<CallCompletion>();
        var options = CallOptions.builder().completionListener(completion::set)
                .rawEventHandler(event -> {
                    upstream.event(event);
                    return Mono.empty();
                }).build();
        Map<String, Object> sourceBody = requestBody(test.client(), prompt);
        boolean legacyAnthropicCache = cache && test.client().equals(Protocol.OPENAI_CHAT)
                && test.upstream().equals(Protocol.ANTHROPIC_MESSAGES);
        if (legacyAnthropicCache) {
            sourceBody = new LinkedHashMap<>(sourceBody);
            sourceBody.put("prompt_cache_key", "live-cache-verification");
        }
        BridgeRequestOptions bridgeOptions = new BridgeRequestOptions(
                cache && test.upstream().equals(Protocol.ANTHROPIC_MESSAGES) && !legacyAnthropicCache);
        var request = new LlmRequest(endpoint,
                bridge.mapRequest(sourceBody, test.stream(), bridgeOptions), options);
        Mono<Void> consumed;
        if (test.stream()) {
            var raw = client.stream(request).<SseEvent<String>>handle((event, sink) -> {
                if (event instanceof LlmStreamEvent.Headers headers) {
                    requireSuccessfulHttp(headers.statusCode());
                } else if (event instanceof LlmStreamEvent.Failure failure) {
                    throw new VerificationFailure("http-" + failure.statusCode());
                } else if (event instanceof LlmStreamEvent.Data data) {
                    sink.next(data.event());
                }
            });
            consumed = bridge.mapStream(raw, "manual-verification").doOnNext(converted::event).then();
        } else {
            consumed = client.execute(request).doOnNext(response -> {
                requireSuccessfulHttp(response.statusCode());
                upstream.response(response.body());
                converted.response(bridge.mapResponse(response.body()));
            }).then();
        }
        consumed.block(CALL_TIMEOUT);
        upstream.verify();
        converted.verify();
        CallCompletion finished = completion.get();
        require(finished != null && finished.outcome() == CallOutcome.COMPLETED, "transport-not-completed");
        Usage usage = finished.usage().orElseThrow(() -> new VerificationFailure("raw-upstream-usage-missing"));
        Long inputTokens = usage.token(INPUT_TOKENS);
        Long outputTokens = usage.token(OUTPUT_TOKENS);
        require(inputTokens != null && outputTokens != null, "raw-upstream-token-meters-missing");
        return new Result(finished.statusCode(), inputTokens, outputTokens, usage.token(TIER_BASIS_TOKENS),
                usage.token(CACHE_READ_TOKENS), usage.token(CACHE_WRITE_TOKENS));
    }

    private static Map<String, Object> requestBody(Protocol protocol, String prompt) {
        if (protocol.equals(Protocol.GEMINI)) {
            return Map.of("contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", prompt)))),
                    "generationConfig", Map.of("maxOutputTokens", OUTPUT_LIMIT));
        }
        if (protocol.equals(Protocol.OPENAI_RESPONSES)) {
            return Map.of("input", prompt, "max_output_tokens", OUTPUT_LIMIT);
        }
        String tokenLimit = protocol.equals(Protocol.OPENAI_CHAT) ? "max_completion_tokens" : "max_tokens";
        return Map.of("messages", List.of(Map.of("role", "user", "content", prompt)), tokenLimit, OUTPUT_LIMIT);
    }

    static List<TestCase> cases(String[] args) {
        if (args.length > 0 && "route".equals(args[0])) return List.of(routeCase(args));
        String mode = args.length == 0 ? "all" : args[0];
        require(args.length <= 1 && List.of("all", "native-only", "bridge-only").contains(mode),
                "use-all-native-only-bridge-only-route-or-cache");
        var result = new ArrayList<TestCase>();
        if (!"bridge-only".equals(mode)) {
            for (Protocol protocol : PROTOCOLS) addCases(result, protocol, protocol);
        }
        if (!"native-only".equals(mode)) {
            for (Protocol client : PROTOCOLS) {
                for (Protocol upstream : PROTOCOLS) {
                    if (!client.equals(upstream)) addCases(result, client, upstream);
                }
            }
        }
        return List.copyOf(result);
    }

    private static void addCases(List<TestCase> cases, Protocol client, Protocol upstream) {
        cases.add(new TestCase(client, upstream, false));
        cases.add(new TestCase(client, upstream, true));
    }

    static LlmEndpoint endpoint(TestCase test, Function<String, String> environment) {
        String route = protocolKey(test.client()) + "_TO_" + protocolKey(test.upstream());
        String target = protocolKey(test.upstream());
        String rootValue = firstConfigured(environment.apply("LLM_TEST_BASE_URL_" + route),
                environment.apply("LLM_TEST_" + target + "_BASE_URL"), environment.apply("LLM_TEST_BASE_URL"));
        require(rootValue != null, "missing-base-url-for-" + route);
        URI root = URI.create(rootValue);
        require(("http".equalsIgnoreCase(root.getScheme()) || "https".equalsIgnoreCase(root.getScheme()))
                && root.getHost() != null && root.getUserInfo() == null
                && root.getQuery() == null && root.getFragment() == null, "invalid-base-url");
        String base = root.toString().replaceAll("/+$", "");
        String model = firstConfigured(environment.apply("LLM_TEST_MODEL_" + route),
                environment.apply("LLM_TEST_" + target + "_MODEL"));
        require(model != null, "missing-model-configuration-for-" + route);
        String path = requestPath(test.upstream(), model);
        String key = firstConfigured(environment.apply("LLM_TEST_API_KEY_" + route),
                environment.apply("LLM_TEST_" + target + "_API_KEY"), environment.apply("LLM_TEST_API_KEY"));
        require(key != null, "missing-api-key-for-" + route);
        var builder = LlmEndpoint.builder(test.upstream(), URI.create(base + path)).model(model).apiKey(key);
        if (test.upstream().equals(Protocol.GEMINI)) {
            builder.streamUri(URI.create(base + path.replace(":generateContent", ":streamGenerateContent") + "?alt=sse"));
        }
        return builder.build();
    }

    private static String requestPath(Protocol protocol, String model) {
        if (protocol.equals(Protocol.OPENAI_CHAT)) return "/v1/chat/completions";
        if (protocol.equals(Protocol.OPENAI_RESPONSES)) return "/v1/responses";
        if (protocol.equals(Protocol.ANTHROPIC_MESSAGES)) return "/v1/messages";
        return "/v1beta/models/" + modelPath(model) + ":generateContent";
    }

    private static String protocolKey(Protocol protocol) {
        if (protocol.equals(Protocol.OPENAI_CHAT)) return "CHAT";
        if (protocol.equals(Protocol.OPENAI_RESPONSES)) return "RESPONSES";
        if (protocol.equals(Protocol.ANTHROPIC_MESSAGES)) return "MESSAGES";
        return "GEMINI";
    }

    private static String modelPath(String model) {
        return Stream.of(model.split("/", -1)).map(segment -> {
            require(!segment.isBlank() && !segment.equals(".") && !segment.equals(".."), "invalid-model-path");
            return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
        }).collect(Collectors.joining("/"));
    }

    private static String firstConfigured(String... candidates) {
        return Stream.of(candidates).filter(value -> value != null && !value.isBlank()).findFirst().orElse(null);
    }

    private static String requiredEnv(Function<String, String> environment, String name) {
        String value = environment.apply(name);
        require(value != null && !value.isBlank(), "missing-" + name);
        return value;
    }

    private static TestCase routeCase(String[] args) {
        require(args.length == 3, "provide-client:upstream-and-json-or-sse");
        String[] pair = args[1].split(":", -1);
        require(pair.length == 2 && List.of("json", "sse").contains(args[2]), "invalid-live-route");
        return new TestCase(protocol(pair[0]), protocol(pair[1]), "sse".equals(args[2]));
    }

    private static Protocol protocol(String name) {
        return switch (name) {
            case "openai-chat" -> Protocol.OPENAI_CHAT;
            case "openai-responses" -> Protocol.OPENAI_RESPONSES;
            case "anthropic-messages" -> Protocol.ANTHROPIC_MESSAGES;
            case "gemini" -> Protocol.GEMINI;
            default -> throw new VerificationFailure("unsupported-protocol-name");
        };
    }

    static String cacheReadStatus(Long cacheReadTokens) {
        if (cacheReadTokens == null) return "COUNTER_MISSING";
        return cacheReadTokens > 0 ? "HIT" : "NOT_OBSERVED";
    }

    private static String printableCount(Long count) {
        return count == null ? "COUNTER_MISSING" : Long.toString(count);
    }

    private static void requireSuccessfulHttp(int status) {
        require(status >= 200 && status < 300, "http-" + status);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new VerificationFailure(reason);
    }

    record TestCase(Protocol client, Protocol upstream, boolean stream) {
        String id() { return client.id() + "->" + upstream.id() + "/" + (stream ? "sse" : "json"); }
    }

    private record Result(int statusCode, long inputTokens, long outputTokens, Long promptTokens,
                          Long cacheReadTokens, Long cacheWriteTokens) { }

    private static final class VerificationFailure extends RuntimeException {
        VerificationFailure(String reason) { super(reason); }
    }

    /** Keeps only observations, never accumulates generated text or raw events. */
    private static final class ProtocolProbe {
        private final Protocol protocol;
        private boolean text;
        private boolean terminal;
        private boolean successfulFinish;

        ProtocolProbe(Protocol protocol) { this.protocol = protocol; }

        void response(String body) {
            JsonNode root = parse(body);
            inspect(root, false, "");
            terminal = true;
        }

        void event(SseEvent<String> event) {
            String data = event.data();
            if (data == null || data.isBlank()) return;
            if ("[DONE]".equals(data.trim())) {
                if (protocol.equals(Protocol.OPENAI_CHAT)) terminal = true;
                if (protocol.equals(Protocol.OPENAI_CHAT) || protocol.equals(Protocol.OPENAI_RESPONSES)) return;
            }
            JsonNode root = parse(data);
            String type = event.event() == null ? root.path("type").asString("") : event.event();
            inspect(root, true, type);
        }

        private JsonNode parse(String data) {
            JsonNode root = JSON.readTree(data);
            require(root != null && root.isObject(), "invalid-protocol-json");
            require(!root.hasNonNull("error") && !"error".equals(root.path("type").asString("")), "protocol-error");
            return root;
        }

        private void inspect(JsonNode root, boolean stream, String type) {
            require(!"error".equals(type), "protocol-error");
            if (protocol.equals(Protocol.OPENAI_CHAT)) {
                JsonNode choice = root.path("choices").path(0);
                text |= !choice.path(stream ? "delta" : "message").path("content").asString("").isBlank();
                successfulFinish |= "stop".equals(choice.path("finish_reason").asString(""));
            } else if (protocol.equals(Protocol.OPENAI_RESPONSES)) {
                if (stream && "response.output_text.delta".equals(type)) {
                    text |= !root.path("delta").asString("").isBlank();
                }
                JsonNode response = stream ? root.path("response") : root;
                for (var item : response.path("output")) {
                    for (var content : item.path("content")) {
                        if ("output_text".equals(content.path("type").asString(""))) {
                            text |= !content.path("text").asString("").isBlank();
                        }
                    }
                }
                if (!stream || "response.completed".equals(type)) {
                    successfulFinish |= "completed".equals(response.path("status").asString(""));
                    terminal = true;
                }
                require(!List.of("response.failed", "response.incomplete").contains(type), "response-not-completed");
            } else if (protocol.equals(Protocol.ANTHROPIC_MESSAGES)) {
                if (stream) {
                    text |= !root.path("delta").path("text").asString("").isBlank();
                    text |= !root.path("content_block").path("text").asString("").isBlank();
                } else {
                    for (var content : root.path("content")) {
                        if ("text".equals(content.path("type").asString(""))) {
                            text |= !content.path("text").asString("").isBlank();
                        }
                    }
                }
                String stop = (stream ? root.path("delta") : root).path("stop_reason").asString("");
                successfulFinish |= "end_turn".equals(stop) || "stop_sequence".equals(stop);
                terminal |= "message_stop".equals(type);
            } else if (protocol.equals(Protocol.GEMINI)) {
                JsonNode candidate = root.path("candidates").path(0);
                for (var part : candidate.path("content").path("parts")) {
                    if (!part.path("thought").asBoolean(false)) text |= !part.path("text").asString("").isBlank();
                }
                successfulFinish |= "STOP".equals(candidate.path("finishReason").asString(""));
                terminal |= successfulFinish;
            }
        }

        void verify() {
            require(text, "response-text-missing");
            require(terminal && successfulFinish, "successful-protocol-termination-missing");
        }
    }
}
