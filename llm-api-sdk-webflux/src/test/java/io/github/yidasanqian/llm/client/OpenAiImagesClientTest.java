package io.github.yidasanqian.llm.client;

import io.github.yidasanqian.llm.protocol.Protocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.io.buffer.DataBufferLimitException;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.yidasanqian.llm.usage.UsageDimensions.IMAGE_INPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.IMAGE_OUTPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.TEXT_INPUT_TOKENS;
import static org.assertj.core.api.Assertions.assertThat;

class OpenAiImagesClientTest {
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String GENERATE = "/v1/images/generations";
    private static final String EDIT = "/v1/images/edits";
    private static final String GENERATED = """
            {"created":1798099035,"background":"opaque","data":[{"b64_json":"aW1hZ2U="}],
              "output_format":"png","quality":"low","safety_identifier":null,"size":"1536x1024","usage":{
              "input_tokens":12,"input_tokens_details":{"image_tokens":0,"text_tokens":12},
              "output_tokens":664,"output_tokens_details":{"image_tokens":664,"text_tokens":0},"total_tokens":676
            }}
            """;
    private static final String EDITED = """
            {"created":1798099828,"background":"opaque","data":[{"b64_json":"ZWRpdGVk"}],
              "output_format":"png","quality":"low","safety_identifier":null,"size":"1254x1254","usage":{
              "input_tokens":1047,"input_tokens_details":{"image_tokens":1024,"text_tokens":23},
              "output_tokens":962,"output_tokens_details":{"image_tokens":962,"text_tokens":0},"total_tokens":2009
            }}
            """;

    private final AtomicReference<String> requestPath = new AtomicReference<>();
    private final AtomicReference<String> requestAuth = new AtomicReference<>();
    private final AtomicReference<String> requestContentType = new AtomicReference<>();
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private DisposableServer server;

    @AfterEach
    void closeServer() {
        if (server != null) server.disposeNow();
    }

    @Test
    void generatesImageWithBearerAndConfirmedUsage() {
        startServer(200, GENERATED);
        AtomicReference<CallCompletion> completion = new AtomicReference<>();
        CallOptions options = CallOptions.builder().completionListener(completion::set).build();
        try (LlmClient client = LlmClient.builder().build()) {
            LlmResponse response = client.execute(new LlmRequest(endpoint(GENERATE, "gpt-image-2"),
                    Map.of("prompt", "A blue heron", "size", "1536x1024", "quality", "low", "stream", true), options)).block(WAIT);

            assertThat(requestPath).hasValue(GENERATE);
            assertThat(requestAuth).hasValue("Bearer images-test-key");
            assertThat(requestContentType).hasValue("application/json");
            var body = JSON.readTree(requestBody.get());
            assertThat(body.path("model").asString()).isEqualTo("gpt-image-2");
            assertThat(body.path("prompt").asString()).isEqualTo("A blue heron");
            assertThat(body.path("stream").isBoolean()).isTrue();
            assertThat(body.path("stream").asBoolean()).isFalse();
            assertThat(response.body()).isEqualTo(GENERATED);
            assertUsage(response, 12, 0, 664);
            assertThat(completion.get().outcome()).isEqualTo(CallOutcome.COMPLETED);
            assertThat(completion.get().usage()).isEqualTo(response.usage());
        }
    }

    @Test
    void editsImageWithJsonReferenceAndSeparateImageInputUsage() {
        startServer(200, EDITED);
        String imageUrl = "https://example.com/heron.png";
        try (LlmClient client = LlmClient.builder().build()) {
            LlmResponse response = client.execute(new LlmRequest(endpoint(EDIT, "gpt-image-2.6-flare"),
                    Map.of("prompt", "Add clouds", "images", List.of(Map.of("image_url", imageUrl)),
                            "output_format", "png", "size", "1254x1254", "quality", "low"))).block(WAIT);

            assertThat(requestPath).hasValue(EDIT);
            assertThat(requestAuth).hasValue("Bearer images-test-key");
            var body = JSON.readTree(requestBody.get());
            assertThat(body.path("model").asString()).isEqualTo("gpt-image-2.6-flare");
            assertThat(body.path("images").path(0).path("image_url").asString()).isEqualTo(imageUrl);
            assertThat(response.body()).isEqualTo(EDITED);
            assertUsage(response, 23, 1024, 962);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "null",
            "{\"input_tokens\":10,\"output_tokens\":50,\"total_tokens\":60}",
            "{\"input_tokens\":10,\"input_tokens_details\":{\"text_tokens\":\"invalid\",\"image_tokens\":0},\"output_tokens\":50}"
    })
    void returnsImageWithNoConfirmedUsageWhenImageMetersAreIncomplete(String usage) {
        String raw = "{\"data\":[{\"b64_json\":\"aW1hZ2U=\"}],\"usage\":" + usage + "}";
        startServer(200, raw);
        AtomicReference<CallCompletion> completion = new AtomicReference<>();
        CallOptions options = CallOptions.builder().completionListener(completion::set).build();
        try (LlmClient client = LlmClient.builder().build()) {
            LlmResponse response = client.execute(new LlmRequest(endpoint(GENERATE, "gpt-image-2"),
                    Map.of("prompt", "A blue heron"), options)).block(WAIT);

            assertThat(response.successful()).isTrue();
            assertThat(response.body()).isEqualTo(raw);
            assertThat(response.usage()).isEmpty();
            assertThat(completion.get().outcome()).isEqualTo(CallOutcome.COMPLETED);
            assertThat(completion.get().usage()).isEmpty();
        }
    }

    @Test
    void keepsHttpErrorBodyAndDoesNotConfirmUsage() {
        String raw = "{\"error\":{\"message\":\"rate limited\"},\"usage\":"
                + JSON.readTree(GENERATED).path("usage") + "}";
        startServer(429, raw);
        AtomicReference<CallCompletion> completion = new AtomicReference<>();
        CallOptions options = CallOptions.builder().completionListener(completion::set).build();
        try (LlmClient client = LlmClient.builder().build()) {
            LlmResponse response = client.execute(new LlmRequest(endpoint(GENERATE, "gpt-image-2"),
                    Map.of("prompt", "A blue heron"), options)).block(WAIT);

            assertThat(response.statusCode()).isEqualTo(429);
            assertThat(response.body()).isEqualTo(raw);
            assertThat(response.usage()).isEmpty();
            assertThat(completion.get().outcome()).isEqualTo(CallOutcome.HTTP_ERROR);
            assertThat(completion.get().usage()).isEmpty();
        }
    }

    @Test
    void rejectsStreamingBeforeCallingTheUpstream() {
        startServer(200, GENERATED);
        try (LlmClient client = LlmClient.builder().build()) {
            LlmRequest request = new LlmRequest(endpoint(GENERATE, "gpt-image-2"), Map.of("prompt", "A blue heron"));

            StepVerifier.create(client.stream(request)).expectError(IllegalArgumentException.class).verify(WAIT);
            assertThat(requestPath.get()).isNull();
        }
    }

    @Test
    void decodesMultiImagePayloadAboveDefaultLimitWhenConfigured() {
        int mebibyte = 1024 * 1024;
        String base64 = "A".repeat(8 * mebibyte);
        String raw = GENERATED.replace("{\"b64_json\":\"aW1hZ2U=\"}",
                "{\"b64_json\":\"" + base64 + "\"},{\"b64_json\":\"" + base64 + "\"}");
        startServer(200, raw);
        LlmRequest request = new LlmRequest(endpoint(GENERATE, "gpt-image-2"),
                Map.of("prompt", "A blue heron", "n", 2));
        try (LlmClient defaults = LlmClient.builder().build();
             LlmClient client = LlmClient.builder().maxInMemorySize(17 * mebibyte).build()) {
            StepVerifier.create(defaults.execute(request))
                    .expectErrorMatches(error -> NestedExceptionUtils.getMostSpecificCause(error)
                            instanceof DataBufferLimitException)
                    .verify(Duration.ofSeconds(10));

            LlmResponse response = client.execute(request).block(Duration.ofSeconds(10));
            assertThat(response.body()).hasSize(raw.length());
            assertUsage(response, 12, 0, 664);
        }
    }

    private static void assertUsage(LlmResponse response, long textInput, long imageInput, long imageOutput) {
        var usage = response.usage().orElseThrow();
        assertThat(usage.measurements()).containsOnlyKeys(TEXT_INPUT_TOKENS, IMAGE_INPUT_TOKENS, IMAGE_OUTPUT_TOKENS);
        assertThat(usage.token(TEXT_INPUT_TOKENS)).isEqualTo(textInput);
        assertThat(usage.token(IMAGE_INPUT_TOKENS)).isEqualTo(imageInput);
        assertThat(usage.token(IMAGE_OUTPUT_TOKENS)).isEqualTo(imageOutput);
    }

    private LlmEndpoint endpoint(String path, String model) {
        return LlmEndpoint.builder(Protocol.OPENAI_IMAGES, URI.create("http://127.0.0.1:" + server.port() + path))
                .apiKey("images-test-key").model(model).build();
    }

    private void startServer(int statusCode, String body) {
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            requestPath.set(request.uri());
            requestAuth.set(request.requestHeaders().get("Authorization"));
            requestContentType.set(request.requestHeaders().get("Content-Type"));
            return request.receive().aggregate().asString().flatMap(payload -> {
                requestBody.set(payload);
                return response.status(statusCode).header("Content-Type", "application/json")
                        .sendString(Mono.just(body)).then();
            });
        }).bindNow();
    }
}
