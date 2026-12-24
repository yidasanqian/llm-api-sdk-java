package io.github.yidasanqian.llm.pricing;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Selects a whole price card by local time and delegates the calculation. */
public final class PeakOffPeakPricingStrategy implements PricingStrategy {
    private final PricingStrategy delegate;
    private final PriceSpec offPeakPrices;
    private final Set<DayOfWeek> peakDays;
    private final List<PeakWindow> peakWindows;
    private final Set<LocalDate> holidays;

    /** Uses the request's prices for peak time. Holidays are dates in the request's time zone. */
    public PeakOffPeakPricingStrategy(PricingStrategy delegate, PriceSpec offPeakPrices,
                                      Set<DayOfWeek> peakDays, List<PeakWindow> peakWindows, Set<LocalDate> holidays) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.offPeakPrices = Objects.requireNonNull(offPeakPrices, "offPeakPrices");
        this.peakDays = Set.copyOf(peakDays);
        this.peakWindows = List.copyOf(peakWindows);
        this.holidays = Set.copyOf(holidays);
    }

    @Override
    public CostBreakdown calculate(PricingRequest request) {
        if (!request.prices().currency().equals(offPeakPrices.currency())) {
            throw new IllegalArgumentException("Peak and off-peak prices must use the same currency");
        }

        PricingContext context = request.context();
        ZonedDateTime billableTime = context.billableAt().atZone(context.zoneId());
        LocalTime localTime = billableTime.toLocalTime();
        boolean peak = !holidays.contains(billableTime.toLocalDate())
                && peakDays.contains(billableTime.getDayOfWeek())
                && peakWindows.stream().anyMatch(window -> window.contains(localTime));

        PricingRequest selected = peak ? request : new PricingRequest(request.usage(), offPeakPrices, context);
        return delegate.calculate(selected);
    }
}
