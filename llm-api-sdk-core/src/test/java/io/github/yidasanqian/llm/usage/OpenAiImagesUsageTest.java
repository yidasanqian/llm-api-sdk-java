package io.github.yidasanqian.llm.usage;

import io.github.yidasanqian.llm.error.ErrorEnvelopeFamily;
import io.github.yidasanqian.llm.protocol.Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.github.yidasanqian.llm.usage.UsageDimensions.IMAGE_INPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.IMAGE_OUTPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.TEXT_INPUT_TOKENS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiImagesUsageTest {
    private static final UsageContext CONTEXT = new UsageContext(Protocol.OPENAI_IMAGES);

    private final UsageParser parser = new UsageParser();

    @Test void normalizesLegacyGenerationWithZeroImageInput() {
        var usage = parser.parse("""
                {"data":[{"b64_json":"aW1hZ2U="}],"usage":{"input_tokens":10,"output_tokens":196,
                  "total_tokens":206,"input_tokens_details":{"text_tokens":10,"image_tokens":0}}}
                """, CONTEXT).orElseThrow();

        assertEquals(Map.of(TEXT_INPUT_TOKENS, UsageMeasurement.tokens(10),
                IMAGE_INPUT_TOKENS, UsageMeasurement.tokens(0),
                IMAGE_OUTPUT_TOKENS, UsageMeasurement.tokens(196)), usage.measurements());
        assertEquals(UsageSource.UPSTREAM, usage.source());
    }

    @Test void usesResponseLevelUsageOnceForMultipleEditedImages() {
        var usage = parser.parse("""
                {"output_format":"webp","data":[{"b64_json":"YQ=="},{"b64_json":"Yg=="}],"usage":{
                  "input_tokens":50,"output_tokens":300,"total_tokens":350,
                  "input_tokens_details":{"text_tokens":10,"image_tokens":40},
                  "output_tokens_details":{"text_tokens":0,"image_tokens":300}}}
                """, CONTEXT).orElseThrow();

        assertEquals(Map.of(TEXT_INPUT_TOKENS, UsageMeasurement.tokens(10),
                IMAGE_INPUT_TOKENS, UsageMeasurement.tokens(40),
                IMAGE_OUTPUT_TOKENS, UsageMeasurement.tokens(300)), usage.measurements());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"input_tokens\":10,\"output_tokens\":50,\"input_tokens_details\":{\"text_tokens\":10}}",
            "{\"input_tokens\":49,\"output_tokens\":50,\"input_tokens_details\":{\"text_tokens\":10,\"image_tokens\":40}}",
            "{\"input_tokens\":50,\"output_tokens\":50,\"total_tokens\":99,\"input_tokens_details\":{\"text_tokens\":10,\"image_tokens\":40}}",
            "{\"input_tokens\":50,\"output_tokens\":50,\"input_tokens_details\":{\"text_tokens\":10,\"image_tokens\":40},\"output_tokens_details\":{\"text_tokens\":1,\"image_tokens\":49}}",
            "{\"input_tokens\":50,\"output_tokens\":50,\"input_tokens_details\":{\"text_tokens\":10,\"image_tokens\":40},\"output_tokens_details\":{\"text_tokens\":0}}",
            "{\"input_tokens\":50,\"output_tokens\":50,\"input_tokens_details\":{\"text_tokens\":10,\"image_tokens\":-1}}",
            "{\"input_tokens\":50,\"output_tokens\":50,\"input_tokens_details\":{\"text_tokens\":10,\"image_tokens\":\"40\"}}"
    })
    void incompleteOrInvalidCountersProvideNoConfirmedUsage(String usage) {
        String body = "{\"output_format\":\"png\",\"data\":[{\"b64_json\":\"YQ==\"}],\"usage\":" + usage + "}";

        assertTrue(parser.parse(body, CONTEXT).isEmpty());
    }

    @Test void additionalSvgAuthoringUsageIsOutsideRasterBillingContract() {
        assertTrue(parser.parse("""
                {"output_format":"svg","svg_usage":{"output_tokens":25},"usage":{"input_tokens":10,
                  "output_tokens":50,"total_tokens":60,"input_tokens_details":{"text_tokens":10,"image_tokens":0}}}
                """, CONTEXT).isEmpty());
    }

    @Test void usesOpenAiErrorEnvelope() {
        assertEquals(ErrorEnvelopeFamily.OPENAI, ErrorEnvelopeFamily.from(CONTEXT.protocol()));
    }
}
