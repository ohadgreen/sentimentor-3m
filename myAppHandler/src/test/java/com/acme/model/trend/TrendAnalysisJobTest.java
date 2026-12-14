package com.acme.model.trend;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class TrendAnalysisJobTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-12-14");

    private static TrendAnalysisJob job(int daysBack, int daysForward) {
        return new TrendAnalysisJob("j1", "u1", "q", "obj", daysBack, 100, 1, daysForward);
    }

    private static TrendAnalysisJob monitoring(int daysForward) {
        TrendAnalysisJob j = job(0, daysForward);
        j.initSchedule(TODAY);
        j.setJobStatus(TrendJobStatus.MONITORING);
        return j;
    }

    private static DayOutcome ok(String date) {
        return new DayOutcome(new DailyTrendResult(date), false);
    }

    private static DayOutcome failed(String date) {
        return new DayOutcome(new DailyTrendResult(date), true);
    }

    @Test
    void initScheduleForMixedJob() {
        TrendAnalysisJob j = job(7, 10);
        j.initSchedule(TODAY);
        assertThat(j.getBackwardEndDate()).isEqualTo("2026-12-13");
        assertThat(j.getNextForwardDate()).isEqualTo("2026-12-14");
        assertThat(j.getForwardEndDate()).isEqualTo("2026-12-23");
        assertThat(j.getTotalDays()).isEqualTo(17);
    }

    @Test
    void initScheduleForBackwardOnlyJobHasNoForwardWindow() {
        TrendAnalysisJob j = job(7, 0);
        j.initSchedule(TODAY);
        assertThat(j.getNextForwardDate()).isNull();
        assertThat(j.getForwardEndDate()).isNull();
        assertThat(j.getTotalDays()).isEqualTo(7);
    }

    @Test
    void legacyJobDerivesBackwardEndFromCreateDate() {
        TrendAnalysisJob j = new TrendAnalysisJob();
        j.setCreateDate(LocalDateTime.parse("2026-10-05T09:00:00"));
        assertThat(j.effectiveBackwardEndDate()).isEqualTo(LocalDate.parse("2026-10-04"));
    }

    @Test
    void storedBackwardEndDateWins() {
        TrendAnalysisJob j = new TrendAnalysisJob();
        j.setCreateDate(LocalDateTime.parse("2026-10-05T09:00:00"));
        j.setBackwardEndDate("2026-10-01");
        assertThat(j.effectiveBackwardEndDate()).isEqualTo(LocalDate.parse("2026-10-01"));
    }

    @Test
    void applySuccessAppendsAndAdvances() {
        TrendAnalysisJob j = monitoring(3);
        assertThat(j.applyForwardOutcome(TODAY, ok("2026-12-14"))).isTrue();
        assertThat(j.getDailyResults()).extracting(DailyTrendResult::getDate).containsExactly("2026-12-14");
        assertThat(j.getNextForwardDate()).isEqualTo("2026-12-15");
        assertThat(j.getDaysCompleted()).isEqualTo(1);
        assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.MONITORING);
    }

    @Test
    void applyLastDayCompletesJob() {
        TrendAnalysisJob j = monitoring(1);
        assertThat(j.applyForwardOutcome(TODAY, ok("2026-12-14"))).isTrue();
        assertThat(j.getNextForwardDate()).isNull();
        assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.COMPLETED);
    }

    @Test
    void failedOutcomeIsRetriedThenSavedOnThirdAttempt() {
        TrendAnalysisJob j = monitoring(3);

        assertThat(j.applyForwardOutcome(TODAY, failed("2026-12-14"))).isFalse();
        assertThat(j.getDailyResults()).isEmpty();
        assertThat(j.getForwardDayAttempts()).isEqualTo(1);

        assertThat(j.applyForwardOutcome(TODAY, failed("2026-12-14"))).isFalse();
        assertThat(j.getForwardDayAttempts()).isEqualTo(2);

        assertThat(j.applyForwardOutcome(TODAY, failed("2026-12-14"))).isTrue();
        assertThat(j.getDailyResults()).extracting(DailyTrendResult::getDate).containsExactly("2026-12-14");
        assertThat(j.getForwardDayAttempts()).isZero();
        assertThat(j.getNextForwardDate()).isEqualTo("2026-12-15");
    }

    @Test
    void applyForWrongDayIsIgnored() {
        TrendAnalysisJob j = monitoring(3);
        assertThat(j.applyForwardOutcome(LocalDate.parse("2026-12-15"), ok("2026-12-15"))).isFalse();
        assertThat(j.getDailyResults()).isEmpty();
        assertThat(j.getNextForwardDate()).isEqualTo("2026-12-14");
        assertThat(j.getDaysCompleted()).isZero();
    }

    @Test
    void applyAfterExtensionKeepsMonitoring() {
        TrendAnalysisJob j = monitoring(1);
        j.extendForward(5, TODAY); // extension lands while day 12-14 is in flight
        j.applyForwardOutcome(TODAY, ok("2026-12-14"));
        assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.MONITORING);
        assertThat(j.getNextForwardDate()).isEqualTo("2026-12-15");
        assertThat(j.getForwardEndDate()).isEqualTo("2026-12-19");
    }

    @Test
    void extendCompletedOldJobStartsTodayWithGap() {
        TrendAnalysisJob j = job(7, 0);
        j.setBackwardEndDate("2026-10-04");
        j.setTotalDays(7);
        j.setJobStatus(TrendJobStatus.COMPLETED);

        j.extendForward(7, TODAY);

        assertThat(j.getNextForwardDate()).isEqualTo("2026-12-14");
        assertThat(j.getForwardEndDate()).isEqualTo("2026-12-20");
        assertThat(j.getDaysForward()).isEqualTo(7);
        assertThat(j.getTotalDays()).isEqualTo(14);
        assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.MONITORING);
    }

    @Test
    void extendJustCompletedForwardJobContinuesWithoutGap() {
        TrendAnalysisJob j = job(0, 5);
        j.setBackwardEndDate("2026-12-07");
        j.setForwardEndDate("2026-12-12");
        j.setNextForwardDate(null);
        j.setTotalDays(5);
        j.setJobStatus(TrendJobStatus.COMPLETED);

        j.extendForward(3, TODAY);

        assertThat(j.getNextForwardDate()).isEqualTo("2026-12-13");
        assertThat(j.getForwardEndDate()).isEqualTo("2026-12-15");
        assertThat(j.getDaysForward()).isEqualTo(8);
        assertThat(j.getTotalDays()).isEqualTo(8);
    }
}
