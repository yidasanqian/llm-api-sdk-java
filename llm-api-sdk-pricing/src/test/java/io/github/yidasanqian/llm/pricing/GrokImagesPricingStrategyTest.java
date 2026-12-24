package io.github.yidasanqian.llm.pricing;

import io.github.yidasanqian.llm.protocol.Protocol;
import io.github.yidasanqian.llm.usage.Usage;
import io.github.yidasanqian.llm.usage.UsageContext;
import io.github.yidasanqian.llm.usage.UsageMeasurement;
import io.github.yidasanqian.llm.usage.UsageParser;
import io.github.yidasanqian.llm.usage.UsageSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Currency;
import java.util.Map;

import static io.github.yidasanqian.llm.usage.UsageDimensions.COST_IN_USD_TICKS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.OUTPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.USD_TICK_UNIT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GrokImagesPricingStrategyTest {
    private static final Currency USD = Currency.getInstance("USD");
    private static final PricingContext CONTEXT = new PricingContext(Instant.EPOCH, ZoneOffset.UTC);
    private final GrokImagesPricingStrategy strategy = new GrokImagesPricingStrategy();

    @ParameterizedTest
    @CsvSource({"400000000, 0.04", "0, 0", "1, 0.0000000001", "9223372036854775809, 922337203.6854775809"})
    void convertsUpstreamTicksExactly(String ticks, String usd) {
        String body = """
                {"data":[{"url":"https://example.com/image.jpg"}],"usage":{"cost_in_usd_ticks":%s,"total_tokens":900}}
                """.formatted(ticks);
        Usage usage = new UsageParser().parse(body, new UsageContext(Protocol.GROK_IMAGES)).orElseThrow();

        CostBreakdown cost = strategy.calculate(request(usage, GrokImagesPricingStrategy.priceSpec()));

        assertEquals(0, new BigDecimal(usd).compareTo(cost.total()));
        assertEquals(USD, cost.currency());
        assertEquals(UsageSource.UPSTREAM, cost.usageSource());
        assertEquals(1, cost.lines().size());
        assertEquals(COST_IN_USD_TICKS, cost.lines().get(0).dimension());
    }

    @Test
    void rejectsMissingEstimatedFractionalAndWrongUnitCosts() {
        Map<String, UsageMeasurement> valid = Map.of(COST_IN_USD_TICKS, ticks("1"));
        PriceSpec prices = GrokImagesPricingStrategy.priceSpec();

        assertThrows(PricingException.class, () -> strategy.calculate(request(Usage.upstream(Map.of()), prices)));
        assertThrows(PricingException.class, () -> strategy.calculate(request(new Usage(valid, UsageSource.ESTIMATED), prices)));
        assertThrows(PricingException.class, () -> strategy.calculate(request(
                Usage.upstream(Map.of(COST_IN_USD_TICKS, ticks("1.2"))), prices)));
        assertThrows(PricingException.class, () -> strategy.calculate(request(
                Usage.upstream(Map.of(COST_IN_USD_TICKS, UsageMeasurement.tokens(1))), prices)));
        assertThrows(PricingException.class, () -> strategy.calculate(request(
                Usage.upstream(Map.of(COST_IN_USD_TICKS, ticks("1"), OUTPUT_TOKENS, UsageMeasurement.tokens(2))), prices)));
    }

    @Test
    void rejectsCurrencyOrRateThatWouldDistortTheUpstreamCost() {
        Usage usage = Usage.upstream(Map.of(COST_IN_USD_TICKS, ticks("1")));
        PriceSpec prices = GrokImagesPricingStrategy.priceSpec();
        PriceSpec eur = new PriceSpec(Currency.getInstance("EUR"), prices.rates());
        PriceSpec wrongRate = new PriceSpec(USD, Map.of(COST_IN_USD_TICKS, UnitPrice.perUnit(BigDecimal.ONE, USD_TICK_UNIT)));

        assertThrows(PricingException.class, () -> strategy.calculate(request(usage, eur)));
        assertThrows(PricingException.class, () -> strategy.calculate(request(usage, wrongRate)));
    }

    private static PricingRequest request(Usage usage, PriceSpec prices) {
        return new PricingRequest(usage, prices, CONTEXT);
    }

    private static UsageMeasurement ticks(String ticks) {
        return new UsageMeasurement(new BigDecimal(ticks), USD_TICK_UNIT);
    }
}
