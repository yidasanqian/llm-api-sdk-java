package io.github.yidasanqian.llm.pricing;

import io.github.yidasanqian.llm.protocol.Protocol;
import io.github.yidasanqian.llm.usage.Usage;
import io.github.yidasanqian.llm.usage.UsageContext;
import io.github.yidasanqian.llm.usage.UsageParser;
import io.github.yidasanqian.llm.usage.UsageSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Currency;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.github.yidasanqian.llm.usage.UsageDimensions.CACHE_READ_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.INPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.OUTPUT_TOKENS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PeakOffPeakPricingStrategyTest {
    private static final Currency CNY = Currency.getInstance("CNY");
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Instant MONDAY_MORNING = Instant.parse("2026-09-28T01:00:00Z");
    private static final Set<DayOfWeek> WEEKDAYS = EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY);
    private static final List<PeakWindow> DEEPSEEK_WINDOWS = List.of(
            new PeakWindow(LocalTime.of(9, 0), LocalTime.NOON),
            new PeakWindow(LocalTime.of(14, 0), LocalTime.of(18, 0)));
    private static final Set<LocalDate> HOLIDAYS = Set.of(LocalDate.of(2026, 10, 1));
    private static final PriceSpec PEAK = new PriceSpec(CNY, Map.of(
            INPUT_TOKENS, perMillion("2"), OUTPUT_TOKENS, perMillion("8"), CACHE_READ_TOKENS, perMillion("0.04")));
    private static final PriceSpec OFF_PEAK = new PriceSpec(CNY, Map.of(
            INPUT_TOKENS, perMillion("1"), OUTPUT_TOKENS, perMillion("4"), CACHE_READ_TOKENS, perMillion("0.02")));

    private final PricingStrategy deepSeek = new PeakOffPeakPricingStrategy(
            new TokenPricingStrategy(), OFF_PEAK, WEEKDAYS, DEEPSEEK_WINDOWS, HOLIDAYS);

    @ParameterizedTest
    @CsvSource({
            "2026-09-28T00:59:59.999999999Z, 0.000001",
            "2026-09-28T01:00:00Z, 0.000002",
            "2026-09-28T03:59:59.999999999Z, 0.000002",
            "2026-09-28T04:00:00Z, 0.000001",
            "2026-09-28T05:00:00Z, 0.000001",
            "2026-09-28T06:00:00Z, 0.000002",
            "2026-09-28T09:59:59.999999999Z, 0.000002",
            "2026-09-28T10:00:00Z, 0.000001",
            "2026-09-26T01:00:00Z, 0.000001",
            "2026-10-01T01:00:00Z, 0.000001",
            "2026-09-27T16:00:00Z, 0.000001"
    })
    void selectsDeepSeekRatesByLocalDateAndTime(Instant billableAt, String total) {
        CostBreakdown result = deepSeek.calculate(request(Usage.tokens(1, 0), PEAK, billableAt, SHANGHAI));
        assertAmount(total, result.total());
    }

    @Test
    void usesRequestTimeZoneForTheSameInstant() {
        Usage usage = Usage.tokens(1, 0);
        assertAmount("0.000002", deepSeek.calculate(request(usage, PEAK, MONDAY_MORNING, SHANGHAI)).total());
        assertAmount("0.000001", deepSeek.calculate(request(usage, PEAK, MONDAY_MORNING, ZoneOffset.UTC)).total());
    }

    @Test
    void splitsOvernightWindowsByLocalDateAndStillHonorsHolidays() {
        PricingStrategy strategy = new PeakOffPeakPricingStrategy(new TokenPricingStrategy(), OFF_PEAK,
                Set.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY), List.of(
                        new PeakWindow(LocalTime.of(23, 0), LocalTime.MIDNIGHT),
                        new PeakWindow(LocalTime.MIDNIGHT, LocalTime.of(2, 0))),
                Set.of(LocalDate.of(2026, 9, 29)));
        Usage usage = Usage.tokens(1, 0);

        assertAmount("0.000002", strategy.calculate(request(usage, PEAK,
                Instant.parse("2026-09-28T15:59:59.999999999Z"), SHANGHAI)).total());
        assertAmount("0.000001", strategy.calculate(request(usage, PEAK,
                Instant.parse("2026-09-28T16:00:00Z"), SHANGHAI)).total());
        assertAmount("0.000002", strategy.calculate(request(usage, PEAK,
                Instant.parse("2026-09-27T16:00:00Z"), SHANGHAI)).total());
    }

    @Test
    void rejectsEqualBoundsAndOvernightWindowsThatHaveNotBeenSplit() {
        assertThrows(IllegalArgumentException.class, () -> new PeakWindow(LocalTime.NOON, LocalTime.NOON));
        assertThrows(IllegalArgumentException.class, () -> new PeakWindow(LocalTime.MIDNIGHT, LocalTime.MIDNIGHT));
        assertThrows(IllegalArgumentException.class, () -> new PeakWindow(LocalTime.of(23, 0), LocalTime.of(2, 0)));
    }

    @Test
    void copiesScheduleCollectionsAtConstruction() {
        var peakDays = EnumSet.copyOf(WEEKDAYS);
        var peakWindows = new ArrayList<>(DEEPSEEK_WINDOWS);
        var holidays = new HashSet<>(HOLIDAYS);
        PricingStrategy strategy = new PeakOffPeakPricingStrategy(new TokenPricingStrategy(), OFF_PEAK,
                peakDays, peakWindows, holidays);
        peakDays.clear();
        peakWindows.clear();
        holidays.add(LocalDate.of(2026, 9, 28));

        assertAmount("0.000002", strategy.calculate(request(Usage.tokens(1, 0), PEAK, MONDAY_MORNING, SHANGHAI)).total());
    }

    @Test
    void rejectsPriceCardsWithDifferentCurrencies() {
        PriceSpec usd = new PriceSpec(Currency.getInstance("USD"), PEAK.rates());
        assertThrows(IllegalArgumentException.class,
                () -> deepSeek.calculate(request(Usage.tokens(1, 0), usd, MONDAY_MORNING, SHANGHAI)));
    }

    @Test
    void selectedCardMustContainItsOwnRateForPositiveUsage() {
        PricingStrategy strategy = new PeakOffPeakPricingStrategy(new TokenPricingStrategy(),
                new PriceSpec(CNY, Map.of(INPUT_TOKENS, perMillion("1"))), WEEKDAYS, DEEPSEEK_WINDOWS, HOLIDAYS);
        PricingException error = assertThrows(PricingException.class,
                () -> strategy.calculate(request(Usage.tokens(1, 1), PEAK, MONDAY_MORNING, ZoneOffset.UTC)));
        assertEquals("Missing price: " + OUTPUT_TOKENS, error.getMessage());
    }

    @Test
    void billsDeepSeekChatCacheHitCacheMissAndOutputAtSelectedRates() {
        Usage usage = new UsageParser().parse("""
                {"usage":{"prompt_tokens":100,"completion_tokens":20,"total_tokens":120,
                  "prompt_tokens_details":{"cached_tokens":30},
                  "prompt_cache_hit_tokens":30,"prompt_cache_miss_tokens":70}}
                """, new UsageContext(Protocol.OPENAI_CHAT, "deepseek")).orElseThrow();

        CostBreakdown peak = deepSeek.calculate(request(usage, PEAK, MONDAY_MORNING, SHANGHAI));
        CostBreakdown offPeak = deepSeek.calculate(request(usage, PEAK, MONDAY_MORNING, ZoneOffset.UTC));
        assertEquals(List.of(INPUT_TOKENS, OUTPUT_TOKENS, CACHE_READ_TOKENS), peak.lines().stream().map(CostLine::dimension).toList());
        assertEquals(List.of(70L, 20L, 30L), peak.lines().stream().map(line -> line.usage().quantity().longValueExact()).toList());
        assertEquals(List.of(perMillion("2"), perMillion("8"), perMillion("0.04")), peak.lines().stream().map(CostLine::price).toList());
        assertEquals(List.of(perMillion("1"), perMillion("4"), perMillion("0.02")), offPeak.lines().stream().map(CostLine::price).toList());
        assertEquals(CNY, peak.currency());
        assertEquals(UsageSource.UPSTREAM, peak.usageSource());
        assertAmount("0.0003012", peak.total());
        assertAmount("0.0001506", offPeak.total());
    }

    @Test
    void selectsContextTierFromTheSelectedPriceCard() {
        PriceSpec peakPrices = new PriceSpec(CNY, Map.of(), List.of(
                new PriceTier("peak-short", 0, 100L, PEAK.rates()),
                new PriceTier("peak-long", 100, null, PEAK.rates())));
        PriceSpec offPeakPrices = new PriceSpec(CNY, Map.of(), List.of(
                new PriceTier("off-peak-short", 0, 100L, OFF_PEAK.rates()),
                new PriceTier("off-peak-long", 100, null, OFF_PEAK.rates())));
        PricingStrategy strategy = new PeakOffPeakPricingStrategy(
                new TokenPricingStrategy(), offPeakPrices, WEEKDAYS, DEEPSEEK_WINDOWS, HOLIDAYS);
        Usage usage = Usage.tokens(100, 1);

        CostBreakdown peak = strategy.calculate(request(usage, peakPrices, MONDAY_MORNING, SHANGHAI));
        CostBreakdown offPeak = strategy.calculate(request(usage, peakPrices, MONDAY_MORNING, ZoneOffset.UTC));
        assertEquals("peak-long", peak.priceTier());
        assertEquals("off-peak-long", offPeak.priceTier());
        assertAmount("0.000208", peak.total());
        assertAmount("0.000104", offPeak.total());
    }

    private static PricingRequest request(Usage usage, PriceSpec prices, Instant billableAt, ZoneId zone) {
        return new PricingRequest(usage, prices, new PricingContext(billableAt, zone));
    }

    private static UnitPrice perMillion(String amount) {
        return UnitPrice.perMillionTokens(new BigDecimal(amount));
    }

    private static void assertAmount(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), () -> "Expected " + expected + ", got " + actual);
    }
}
