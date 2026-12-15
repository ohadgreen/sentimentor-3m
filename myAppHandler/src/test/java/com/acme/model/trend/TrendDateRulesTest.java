package com.acme.model.trend;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

class TrendDateRulesTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-12-14");

    @Test
    void dayIsDueOnlyTwoDaysLater() {
        LocalDate d = LocalDate.parse("2026-12-14");
        assertThat(TrendDateRules.isDue(d, LocalDate.parse("2026-12-15"))).isFalse();
        assertThat(TrendDateRules.isDue(d, LocalDate.parse("2026-12-16"))).isTrue();
        assertThat(TrendDateRules.isDue(d, LocalDate.parse("2026-12-20"))).isTrue();
    }

    @Test
    void extensionContinuesWhenLastCoveredIsRecentOrFuture() {
        assertThat(TrendDateRules.extensionStart(LocalDate.parse("2026-12-12"), TODAY))
                .isEqualTo(LocalDate.parse("2026-12-13"));
        assertThat(TrendDateRules.extensionStart(LocalDate.parse("2026-12-23"), TODAY))
                .isEqualTo(LocalDate.parse("2026-12-24"));
    }

    @Test
    void extensionStartsTodayWhenLastCoveredIsOld() {
        assertThat(TrendDateRules.extensionStart(LocalDate.parse("2026-12-11"), TODAY)).isEqualTo(TODAY);
    }
}
