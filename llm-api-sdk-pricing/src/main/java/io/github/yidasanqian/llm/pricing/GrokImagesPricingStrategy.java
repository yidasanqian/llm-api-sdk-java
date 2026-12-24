package io.github.yidasanqian.llm.pricing;

import io.github.yidasanqian.llm.usage.UsageMeasurement;
import io.github.yidasanqian.llm.usage.UsageSource;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.Map;

import static io.github.yidasanqian.llm.usage.UsageDimensions.COST_IN_USD_TICKS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.USD_TICK_UNIT;

/** Converts the Grok Images request's reported cost to USD. */
public final class GrokImagesPricingStrategy implements PricingStrategy {
    private static final Currency USD = Currency.getInstance("USD");
    private static final BigDecimal USD_PER_TICK = new BigDecimal("0.0000000001");
    private static final PriceSpec PRICE_SPEC = new PriceSpec(USD,
            Map.of(COST_IN_USD_TICKS, UnitPrice.perUnit(USD_PER_TICK, USD_TICK_UNIT)));
    private final MeteredPricingStrategy metered = new MeteredPricingStrategy();

    /** Returns the fixed conversion card to pass in {@link PricingRequest}. */
    public static PriceSpec priceSpec() {
        return PRICE_SPEC;
    }

    @Override
    public CostBreakdown calculate(PricingRequest request) {
        Map<String, UsageMeasurement> measurements = request.usage().measurements();
        UsageMeasurement cost = measurements.get(COST_IN_USD_TICKS);
        if (request.usage().source() != UsageSource.UPSTREAM || measurements.size() != 1 || cost == null
                || !USD_TICK_UNIT.equals(cost.unit()) || cost.quantity().stripTrailingZeros().scale() > 0) {
            throw new PricingException("Grok Images requires a single upstream integer USD tick measurement");
        }

        UnitPrice rate = request.prices().rates().get(COST_IN_USD_TICKS);
        if (!USD.equals(request.prices().currency()) || rate == null || !USD_TICK_UNIT.equals(rate.unit())
                || rate.amount().compareTo(USD_PER_TICK.multiply(rate.perQuantity())) != 0) {
            throw new PricingException("Grok Images requires the fixed USD tick conversion");
        }
        return metered.calculate(request);
    }
}
