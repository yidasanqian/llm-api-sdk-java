package io.github.yidasanqian.llm.usage;

import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

import static io.github.yidasanqian.llm.usage.UsageDimensions.COST_IN_USD_TICKS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.USD_TICK_UNIT;

final class GrokImagesUsage {
    private GrokImagesUsage() { }

    static Optional<Usage> parse(JsonNode root) {
        JsonNode status = root.get("status");
        boolean completed = status == null ? root.path("data").isArray() : "done".equals(status.asString(""));
        if (!completed || root.hasNonNull("error")) return Optional.empty();

        JsonNode cost = root.path("usage").path(COST_IN_USD_TICKS);
        if (!cost.isIntegralNumber()) return Optional.empty();
        BigDecimal ticks = cost.decimalValue();
        if (ticks.signum() < 0) return Optional.empty();

        // The amount already includes all charges and discounts for the request.
        return Optional.of(Usage.upstream(Map.of(COST_IN_USD_TICKS, new UsageMeasurement(ticks, USD_TICK_UNIT))));
    }
}
