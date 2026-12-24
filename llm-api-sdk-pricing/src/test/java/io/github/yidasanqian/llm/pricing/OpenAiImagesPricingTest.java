package io.github.yidasanqian.llm.pricing;

import io.github.yidasanqian.llm.protocol.Protocol;
import io.github.yidasanqian.llm.usage.UsageContext;
import io.github.yidasanqian.llm.usage.UsageParser;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Currency;
import java.util.Map;
import java.util.stream.Collectors;

import static io.github.yidasanqian.llm.usage.UsageDimensions.IMAGE_INPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.IMAGE_OUTPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.TEXT_INPUT_TOKENS;
import static org.junit.jupiter.api.Assertions.assertEquals;

class OpenAiImagesPricingTest {
    private static final PriceSpec STANDARD = new PriceSpec(Currency.getInstance("USD"), Map.of(
            TEXT_INPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("5")),
            IMAGE_INPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("8")),
            IMAGE_OUTPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("30"))));

    @Test void pricesReportedEditUsageWithSeparateReferenceImageInput() {
        var usage = new UsageParser().parse("""
                {"output_format":"png","quality":"low","size":"1254x1254","usage":{
                  "input_tokens":1047,"input_tokens_details":{"image_tokens":1024,"text_tokens":23},
                  "output_tokens":962,"output_tokens_details":{"image_tokens":962,"text_tokens":0},"total_tokens":2009}}
                """, new UsageContext(Protocol.OPENAI_IMAGES)).orElseThrow();
        var cost = new MeteredPricingStrategy().calculate(new PricingRequest(
                usage, STANDARD, new PricingContext(Instant.EPOCH, ZoneOffset.UTC)));

        assertEquals(0, new BigDecimal("0.037167").compareTo(cost.total()));
        assertEquals(Map.of(TEXT_INPUT_TOKENS, new BigDecimal("0.000115"),
                        IMAGE_INPUT_TOKENS, new BigDecimal("0.008192"),
                        IMAGE_OUTPUT_TOKENS, new BigDecimal("0.02886")),
                cost.lines().stream().collect(Collectors.toMap(CostLine::dimension, line -> line.amount().stripTrailingZeros())));
    }

    @Test void pricesReportedUsageForLowQualityLandscapeGeneration() {
        var usage = new UsageParser().parse("""
                {"output_format":"png","quality":"low","size":"1536x1024","usage":{
                  "input_tokens":12,"input_tokens_details":{"image_tokens":0,"text_tokens":12},
                  "output_tokens":664,"output_tokens_details":{"image_tokens":664,"text_tokens":0},"total_tokens":676}}
                """, new UsageContext(Protocol.OPENAI_IMAGES)).orElseThrow();

        var cost = new MeteredPricingStrategy().calculate(new PricingRequest(
                usage, STANDARD, new PricingContext(Instant.EPOCH, ZoneOffset.UTC)));

        assertEquals(0, new BigDecimal("0.01998").compareTo(cost.total()));
    }
}
