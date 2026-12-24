package io.github.yidasanqian.llm.usage;

import io.github.yidasanqian.llm.protocol.Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.github.yidasanqian.llm.usage.UsageDimensions.CACHE_READ_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.IMAGE_OUTPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.INPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.TEXT_OUTPUT_TOKENS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeminiImageUsageTest {
    private static final UsageContext GENERATE_CONTENT = new UsageContext(Protocol.GEMINI_IMAGE);
    private static final UsageContext INTERACTIONS = new UsageContext(Protocol.GEMINI_INTERACTIONS_IMAGE);
    private final UsageParser parser = new UsageParser();

    @Test void separatesGenerateContentOutputAndAccountsForCacheAndToolPrompts() {
        var usage = parser.parse("""
                {"usageMetadata":{
                  "promptTokenCount":140,"cachedContentTokenCount":56,"toolUsePromptTokenCount":16,
                  "candidatesTokenCount":1132,"thoughtsTokenCount":18,"totalTokenCount":1306,
                  "candidatesTokensDetails":[{"modality":"IMAGE","tokenCount":1120},{"modality":"TEXT","tokenCount":12}]
                }}
                """, GENERATE_CONTENT).orElseThrow();

        assertEquals(UsageSource.UPSTREAM, usage.source());
        assertEquals(Map.of(INPUT_TOKENS, UsageMeasurement.tokens(100), CACHE_READ_TOKENS, UsageMeasurement.tokens(56),
                TEXT_OUTPUT_TOKENS, UsageMeasurement.tokens(30), IMAGE_OUTPUT_TOKENS, UsageMeasurement.tokens(1120)),
                usage.measurements());
    }

    @Test void handlesImageOnlyResponseWithNoTextCandidateTokens() {
        var usage = parser.parse("""
                {"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":1120,"totalTokenCount":1130,
                  "candidatesTokensDetails":[{"modality":"IMAGE","tokenCount":1120}]}}
                """, GENERATE_CONTENT).orElseThrow();

        assertEquals(0L, usage.token(TEXT_OUTPUT_TOKENS));
        assertEquals(1120L, usage.token(IMAGE_OUTPUT_TOKENS));
    }

    @Test void acceptsTextOnlyInteractionAndAddsThoughtsExactlyOnce() {
        var usage = parser.parse("""
                {"status":"completed","usage":{
                  "total_input_tokens":7,"total_cached_tokens":0,"total_tool_use_tokens":0,
                  "total_output_tokens":23,"output_tokens_by_modality":[{"modality":"text","tokens":23}],
                  "total_thought_tokens":49,"total_tokens":79
                }}
                """, INTERACTIONS).orElseThrow();

        assertEquals(7L, usage.token(INPUT_TOKENS));
        assertEquals(72L, usage.token(TEXT_OUTPUT_TOKENS));
        assertEquals(0L, usage.token(IMAGE_OUTPUT_TOKENS));
    }

    @Test void separatesInteractionImageTokensFromTextAndThoughts() {
        var usage = parser.parse("""
                {"status":"completed","usage":{
                  "total_input_tokens":10,"total_output_tokens":1124,"total_thought_tokens":16,"total_tokens":1150,
                  "output_tokens_by_modality":[{"modality":"image","tokens":1120},{"modality":"text","tokens":4}]
                }}
                """, INTERACTIONS).orElseThrow();

        assertEquals(20L, usage.token(TEXT_OUTPUT_TOKENS));
        assertEquals(1120L, usage.token(IMAGE_OUTPUT_TOKENS));
    }

    @Test void doesNotRequireModalityDetailsForExplicitlyZeroCandidateOutput() {
        var usage = parser.parse("""
                {"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":0,"thoughtsTokenCount":3,"totalTokenCount":13}}
                """, GENERATE_CONTENT).orElseThrow();

        assertEquals(3L, usage.token(TEXT_OUTPUT_TOKENS));
        assertEquals(0L, usage.token(IMAGE_OUTPUT_TOKENS));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            """
            {"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":1120}}
            """,
            """
            {"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":1121,
              "candidatesTokensDetails":[{"modality":"IMAGE","tokenCount":1120}]}}
            """,
            """
            {"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":1120,"totalTokenCount":1140,
              "candidatesTokensDetails":[{"modality":"IMAGE","tokenCount":1120}]}}
            """,
            """
            {"usageMetadata":{"promptTokenCount":10,"cachedContentTokenCount":11,"candidatesTokenCount":0}}
            """,
            """
            {"usageMetadata":{"promptTokenCount":10,"cacheTokensDetails":[{"modality":"TEXT","tokenCount":2}],"candidatesTokenCount":0}}
            """,
            """
            {"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":1,
              "candidatesTokensDetails":[{"modality":"AUDIO","tokenCount":1}]}}
            """,
            """
            {"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":1,
              "candidatesTokensDetails":[{"modality":"TEXT","tokenCount":"1"}]}}
            """,
            """
            {"usageMetadata":{"promptTokenCount":9223372036854775807,"candidatesTokenCount":1,
              "candidatesTokensDetails":[{"modality":"IMAGE","tokenCount":1}]}}
            """,
            """
            {"error":{},"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":0}}
            """
    })
    void leavesIncompleteOrInconsistentGenerateContentUsageUnconfirmed(String body) {
        assertTrue(parser.parse(body, GENERATE_CONTENT).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"in_progress", "cancelled", "failed"})
    void ignoresNonCompletedInteractions(String status) {
        var body = """
                {"status":"%s","usage":{"total_input_tokens":7,"total_output_tokens":23,
                  "output_tokens_by_modality":[{"modality":"text","tokens":23}]}}
                """.formatted(status);

        assertTrue(parser.parse(body, INTERACTIONS).isEmpty());
    }
}
