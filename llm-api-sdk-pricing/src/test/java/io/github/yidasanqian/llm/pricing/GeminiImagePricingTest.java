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

import static io.github.yidasanqian.llm.usage.UsageDimensions.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GeminiImagePricingTest {
    @Test void usesSeparateRatesForTextThinkingAndImageOutput() {
        var usage = new UsageParser().parse("""
                {"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":1124,"thoughtsTokenCount":2,
                  "candidatesTokensDetails":[{"modality":"TEXT","tokenCount":4},{"modality":"IMAGE","tokenCount":1120}]}}
                """, new UsageContext(Protocol.GEMINI_IMAGE)).orElseThrow();
        var prices = new PriceSpec(Currency.getInstance("USD"), Map.of(
                INPUT_TOKENS, rate("1.50"), TEXT_OUTPUT_TOKENS, rate("7.50"), IMAGE_OUTPUT_TOKENS, rate("30")));
        var context = new PricingContext(Instant.EPOCH, ZoneOffset.UTC);

        var cost = new MeteredPricingStrategy().calculate(new PricingRequest(usage, prices, context));

        assertThat(cost.total()).isEqualByComparingTo("0.03366");
        assertThat(cost.lines()).extracting(CostLine::dimension)
                .containsExactlyInAnyOrder(INPUT_TOKENS, TEXT_OUTPUT_TOKENS, IMAGE_OUTPUT_TOKENS);
        var incomplete = new PriceSpec(prices.currency(), Map.of(INPUT_TOKENS, rate("1.50"), IMAGE_OUTPUT_TOKENS, rate("30")));
        assertThrows(PricingException.class, () -> new MeteredPricingStrategy().calculate(new PricingRequest(usage, incomplete, context)));
    }

    private static UnitPrice rate(String amount) {
        return UnitPrice.perMillionTokens(new BigDecimal(amount));
    }
}
