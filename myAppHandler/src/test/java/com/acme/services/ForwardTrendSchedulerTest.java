package com.acme.services;

import com.acme.exceptions.YouTubeQuotaExceededException;
import com.acme.model.trend.DailyTrendResult;
import com.acme.model.trend.DayOutcome;
import com.acme.model.trend.TrendAnalysisJob;
import com.acme.model.trend.TrendJobStatus;
import com.acme.repositories.TrendAnalysisJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ForwardTrendSchedulerTest {

    private final Map<String, TrendAnalysisJob> store = new HashMap<>();
    private TrendAnalysisJobRepository repo;
    private TrendDayProcessor processor;
    private ForwardTrendScheduler scheduler;

    @BeforeEach
    void setUp() {
        repo = mock(TrendAnalysisJobRepository.class);
        processor = mock(TrendDayProcessor.class);
        when(repo.save(any(TrendAnalysisJob.class))).thenAnswer(inv -> {
            TrendAnalysisJob j = inv.getArgument(0);
            store.put(j.getJobId(), j);
            return j;
        });
        when(repo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(store.get(inv.<String>getArgument(0))));
        Clock clock = Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC);
        scheduler = new ForwardTrendScheduler(repo, processor, new TrendJobStore(repo), clock);
    }

    private TrendAnalysisJob monitoringJob(String id, String next, String end) {
        TrendAnalysisJob j = new TrendAnalysisJob(id, "u1", "q", "obj", 0, 100, 1, 10);
        j.setBackwardEndDate("2026-12-13");
        j.setNextForwardDate(next);
        j.setForwardEndDate(end);
        j.setJobStatus(TrendJobStatus.MONITORING);
        store.put(id, j);
        return j;
    }

    private void dueJobs(TrendAnalysisJob... jobs) {
        when(repo.findByJobStatusAndNextForwardDateLessThanEqual(any(), anyString())).thenReturn(List.of(jobs));
    }

    private void processorSucceeds() {
        when(processor.processDay(any(), any())).thenAnswer(inv ->
                new DayOutcome(new DailyTrendResult(inv.<LocalDate>getArgument(1).toString()), false));
    }

    private void processorFails() {
        when(processor.processDay(any(), any())).thenAnswer(inv ->
                new DayOutcome(new DailyTrendResult(inv.<LocalDate>getArgument(1).toString()), true));
    }

    @Test
    void processesAllDueDaysInOrderThenStops() {
        TrendAnalysisJob j = monitoringJob("j1", "2026-12-14", "2026-12-23");
        dueJobs(j);
        processorSucceeds();

        scheduler.tick();

        InOrder order = inOrder(processor);
        for (String d : List.of("2026-12-14", "2026-12-15", "2026-12-16", "2026-12-17", "2026-12-18")) {
            order.verify(processor).processDay(any(), eq(LocalDate.parse(d)));
        }
        verify(processor, times(5)).processDay(any(), any());
        TrendAnalysisJob saved = store.get("j1");
        assertThat(saved.getNextForwardDate()).isEqualTo("2026-12-19");
        assertThat(saved.getJobStatus()).isEqualTo(TrendJobStatus.MONITORING);
        assertThat(saved.getDailyResults()).hasSize(5);
    }

    @Test
    void completesJobAfterLastDay() {
        TrendAnalysisJob j = monitoringJob("j1", "2026-12-17", "2026-12-18");
        dueJobs(j);
        processorSucceeds();

        scheduler.tick();

        TrendAnalysisJob saved = store.get("j1");
        assertThat(saved.getDailyResults()).extracting(DailyTrendResult::getDate)
                .containsExactly("2026-12-17", "2026-12-18");
        assertThat(saved.getJobStatus()).isEqualTo(TrendJobStatus.COMPLETED);
        assertThat(saved.getNextForwardDate()).isNull();
    }

    @Test
    void failedDayIsNotAppendedAndRetriedNextTick() {
        TrendAnalysisJob j = monitoringJob("j1", "2026-12-14", "2026-12-23");
        dueJobs(j);
        processorFails();

        scheduler.tick();

        verify(processor, times(1)).processDay(any(), any());
        TrendAnalysisJob saved = store.get("j1");
        assertThat(saved.getDailyResults()).isEmpty();
        assertThat(saved.getForwardDayAttempts()).isEqualTo(1);
        assertThat(saved.getNextForwardDate()).isEqualTo("2026-12-14");
    }

    @Test
    void thirdFailureSavesDayAndContinues() {
        TrendAnalysisJob j = monitoringJob("j1", "2026-12-17", "2026-12-23");
        j.setForwardDayAttempts(2);
        dueJobs(j);
        when(processor.processDay(any(), eq(LocalDate.parse("2026-12-17"))))
                .thenReturn(new DayOutcome(new DailyTrendResult("2026-12-17"), true));
        when(processor.processDay(any(), eq(LocalDate.parse("2026-12-18"))))
                .thenReturn(new DayOutcome(new DailyTrendResult("2026-12-18"), false));

        scheduler.tick();

        TrendAnalysisJob saved = store.get("j1");
        assertThat(saved.getDailyResults()).extracting(DailyTrendResult::getDate)
                .containsExactly("2026-12-17", "2026-12-18");
        assertThat(saved.getNextForwardDate()).isEqualTo("2026-12-19");
        assertThat(saved.getForwardDayAttempts()).isZero();
    }

    @Test
    void unexpectedExceptionCountsAsFailedAttempt() {
        TrendAnalysisJob j = monitoringJob("j1", "2026-12-14", "2026-12-23");
        dueJobs(j);
        when(processor.processDay(any(), any())).thenThrow(new IllegalStateException("boom"));

        scheduler.tick();

        assertThat(store.get("j1").getForwardDayAttempts()).isEqualTo(1);
        assertThat(store.get("j1").getDailyResults()).isEmpty();
    }

    @Test
    void quotaExceptionEndsTickWithoutCountingAttempt() {
        TrendAnalysisJob first = monitoringJob("j1", "2026-12-14", "2026-12-23");
        TrendAnalysisJob second = monitoringJob("j2", "2026-12-14", "2026-12-23");
        dueJobs(first, second);
        when(processor.processDay(eq(first), any())).thenThrow(new YouTubeQuotaExceededException());
        processorSucceedsFor(second);

        scheduler.tick();

        verify(processor, never()).processDay(eq(second), any());
        assertThat(store.get("j1").getForwardDayAttempts()).isZero();
    }

    private void processorSucceedsFor(TrendAnalysisJob job) {
        when(processor.processDay(eq(job), any())).thenAnswer(inv ->
                new DayOutcome(new DailyTrendResult(inv.<LocalDate>getArgument(1).toString()), false));
    }

    @Test
    void queriesOnlyJobsDueByCutoff() {
        dueJobs();

        scheduler.tick();

        verify(repo).findByJobStatusAndNextForwardDateLessThanEqual(TrendJobStatus.MONITORING, "2026-12-18");
    }

    @Test
    void brokenJobDoesNotStopOtherJobs() {
        TrendAnalysisJob broken = monitoringJob("j1", "not-a-date", "2026-12-23");
        TrendAnalysisJob healthy = monitoringJob("j2", "2026-12-18", "2026-12-23");
        dueJobs(broken, healthy);
        processorSucceeds();

        scheduler.tick();

        verify(processor).processDay(eq(healthy), eq(LocalDate.parse("2026-12-18")));
        assertThat(store.get("j2").getNextForwardDate()).isEqualTo("2026-12-19");
    }
}
