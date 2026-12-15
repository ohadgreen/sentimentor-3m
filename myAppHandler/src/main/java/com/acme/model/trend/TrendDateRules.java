package com.acme.model.trend;

import java.time.LocalDate;

/** Date rules for forward trend analysis. All dates are UTC days. */
public final class TrendDateRules {

    public static final int MAX_DAYS = 30;
    public static final int MAX_FORWARD_ATTEMPTS = 3;

    private TrendDateRules() {
    }

    /** Day D is due once D+2 has started, so every video published on D is at least one day old. */
    public static boolean isDue(LocalDate day, LocalDate today) {
        return !today.isBefore(day.plusDays(2));
    }

    /** First day of an extension: continue without a gap when the job's last day is recent, otherwise start today. */
    public static LocalDate extensionStart(LocalDate lastCovered, LocalDate today) {
        return lastCovered.isBefore(today.minusDays(2)) ? today : lastCovered.plusDays(1);
    }
}
