package io.github.yidasanqian.llm.pricing;

import java.time.LocalTime;
import java.util.Objects;

/** A local-time peak window. A midnight end denotes the end of the same date. */
public record PeakWindow(LocalTime startInclusive, LocalTime endExclusive) {
    public PeakWindow {
        Objects.requireNonNull(startInclusive, "startInclusive");
        Objects.requireNonNull(endExclusive, "endExclusive");
        if (startInclusive.equals(endExclusive)
                || (startInclusive.isAfter(endExclusive) && !LocalTime.MIDNIGHT.equals(endExclusive))) {
            throw new IllegalArgumentException("Invalid peak window: split overnight hours by local date");
        }
    }

    boolean contains(LocalTime time) {
        return !time.isBefore(startInclusive)
                && (LocalTime.MIDNIGHT.equals(endExclusive) || time.isBefore(endExclusive));
    }
}
