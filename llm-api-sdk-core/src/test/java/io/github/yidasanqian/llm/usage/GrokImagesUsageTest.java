package io.github.yidasanqian.llm.usage;

import io.github.yidasanqian.llm.protocol.Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.Map;

import static io.github.yidasanqian.llm.usage.UsageDimensions.COST_IN_USD_TICKS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.USD_TICK_UNIT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GrokImagesUsageTest {
    private static final UsageContext CONTEXT = new UsageContext(Protocol.GROK_IMAGES);
    private final UsageParser parser = new UsageParser();

    @Test
    void recordsTheResponseCostOnceForMultipleImages() {
        Usage usage = parser.parse("""
                {"data":[{"url":"https://example.com/one.jpg"},{"url":"https://example.com/two.jpg"}],
                 "usage":{"cost_in_usd_ticks":800000000,"input_tokens":30,"output_tokens":1000}}
                """, CONTEXT).orElseThrow();

        assertEquals(UsageSource.UPSTREAM, usage.source());
        assertEquals(Map.of(COST_IN_USD_TICKS, new UsageMeasurement(new BigDecimal("800000000"), USD_TICK_UNIT)),
                usage.measurements());
    }

    @Test
    void acceptsConfirmedDeferredResultsIncludingIntegersLargerThanLong() {
        Usage usage = parser.parse("""
                {"request_id":"image-job","status":"done","usage":{"cost_in_usd_ticks":9223372036854775809}}
                """, CONTEXT).orElseThrow();

        assertEquals(new BigDecimal("9223372036854775809"), usage.measurements().get(COST_IN_USD_TICKS).quantity());
    }

    @Test
    void acceptsExplicitZeroCost() {
        Usage usage = parser.parse("""
                {"data":[{"url":"https://example.com/one.jpg"}],"usage":{"cost_in_usd_ticks":0}}
                """, CONTEXT).orElseThrow();

        assertEquals(BigDecimal.ZERO, usage.measurements().get(COST_IN_USD_TICKS).quantity());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            """
            {"request_id":"image-job"}
            """,
            """
            {"request_id":"image-job","usage":{"cost_in_usd_ticks":400000000}}
            """,
            """
            {"status":"pending","usage":{"cost_in_usd_ticks":400000000}}
            """,
            """
            {"status":"failed","usage":{"cost_in_usd_ticks":400000000}}
            """,
            """
            {"status":null,"usage":{"cost_in_usd_ticks":400000000}}
            """,
            """
            {"status":true,"usage":{"cost_in_usd_ticks":400000000}}
            """,
            """
            {"status":"done","error":{"message":"failed"},"usage":{"cost_in_usd_ticks":400000000}}
            """,
            """
            {"status":"done","usage":{"image_cost":2000000}}
            """,
            """
            {"data":[],"usage":{"cost_in_usd_ticks":null}}
            """,
            """
            {"data":[],"usage":{"cost_in_usd_ticks":-1}}
            """,
            """
            {"data":[],"usage":{"cost_in_usd_ticks":0.1}}
            """,
            """
            {"data":[],"usage":{"cost_in_usd_ticks":"400000000"}}
            """
    })
    void leavesUnconfirmedAndInvalidCostsUnpriced(String body) {
        assertTrue(parser.parse(body, CONTEXT).isEmpty());
    }
}
