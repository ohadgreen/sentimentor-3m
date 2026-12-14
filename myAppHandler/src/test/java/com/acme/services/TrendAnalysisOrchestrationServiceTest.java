package com.acme.services;

import com.acme.model.trend.DailyTrendResult;
import com.acme.model.trend.DayOutcome;
import com.acme.model.trend.TrendAnalysisJob;
import com.acme.model.trend.TrendAnalysisRequest;
import com.acme.model.trend.TrendJobStatus;
import com.acme.repositories.TrendAnalysisJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TrendAnalysisOrchestrationServiceTest {

    private final Map<String, TrendAnalysisJob> store = new HashMap<>();
    private TrendAnalysisJobRepository repo;
    private TrendDayProcessor processor;
    private TrendAnalysisOrchestrationService service;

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
        when(processor.processDay(any(), any())).thenAnswer(inv ->
                new DayOutcome(new DailyTrendResult(inv.<LocalDate>getArgument(1).toString()), false));
        Clock clock = Clock.fixed(Instant.parse("2026-12-14T10:00:00Z"), ZoneOffset.UTC);
        service = new TrendAnalysisOrchestrationService(repo, processor, new TrendJobStore(repo), clock);
        ReflectionTestUtils.setField(service, "self", service);
    }

    private static TrendAnalysisRequest request(int daysBack, int daysForward) {
        TrendAnalysisRequest r = new TrendAnalysisRequest();
        r.setSearchQuery("q");
        r.setSentimentObject("obj");
        r.setDaysBack(daysBack);
        r.setDaysForward(daysForward);
        r.setCommentsPerVideo(100);
        r.setVideosPerDay(1);
        return r;
    }

    private TrendAnalysisJob started(int daysBack, int daysForward) {
        String id = service.startTrendJob(request(daysBack, daysForward), "u1");
        return store.get(id);
    }

    @Test
    void startRejectsInvalidRanges() {
        int[][] invalid = {{0, 0}, {31, 0}, {0, 31}, {-1, 5}};
        for (int[] range : invalid) {
            assertThatThrownBy(() -> service.startTrendJob(request(range[0], range[1]), "u1"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
        verify(repo, never()).save(any());
    }

    @Test
    void startSetsScheduleFromClock() {
        ReflectionTestUtils.setField(service, "self", mock(TrendAnalysisOrchestrationService.class));
        ArgumentCaptor<TrendAnalysisJob> saved = ArgumentCaptor.forClass(TrendAnalysisJob.class);

        service.startTrendJob(request(7, 10), "u1");

        verify(repo).save(saved.capture());
        TrendAnalysisJob j = saved.getValue();
        assertThat(j.getBackwardEndDate()).isEqualTo("2026-12-13");
        assertThat(j.getNextForwardDate()).isEqualTo("2026-12-14");
        assertThat(j.getForwardEndDate()).isEqualTo("2026-12-23");
        assertThat(j.getTotalDays()).isEqualTo(17);
        assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.PENDING);
    }

    @Test
    void backwardOnlyJobCompletes() {
        TrendAnalysisJob j = started(3, 0);

        InOrder order = inOrder(processor);
        order.verify(processor).processDay(any(), eq(LocalDate.parse("2026-12-11")));
        order.verify(processor).processDay(any(), eq(LocalDate.parse("2026-12-12")));
        order.verify(processor).processDay(any(), eq(LocalDate.parse("2026-12-13")));
        assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.COMPLETED);
        assertThat(j.getDaysCompleted()).isEqualTo(3);
        assertThat(j.getTotalDays()).isEqualTo(3);
    }

    @Test
    void mixedJobEndsInMonitoring() {
        TrendAnalysisJob j = started(2, 5);

        verify(processor, times(2)).processDay(any(), any());
        verify(processor).processDay(any(), eq(LocalDate.parse("2026-12-12")));
        verify(processor).processDay(any(), eq(LocalDate.parse("2026-12-13")));
        assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.MONITORING);
        assertThat(j.getTotalDays()).isEqualTo(7);
    }

    @Test
    void forwardOnlyJobGoesStraightToMonitoring() {
        TrendAnalysisJob j = started(0, 10);

        verify(processor, never()).processDay(any(), any());
        assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.MONITORING);
        assertThat(j.getTotalDays()).isEqualTo(10);
        assertThat(j.getNextForwardDate()).isEqualTo("2026-12-14");
    }

    @Test
    void resumeSkipsAlreadyProcessedDays() {
        TrendAnalysisJob j = new TrendAnalysisJob("j9", "u1", "q", "obj", 3, 100, 1, 0);
        j.setBackwardEndDate("2026-12-10");
        j.setJobStatus(TrendJobStatus.IN_PROGRESS);
        j.getDailyResults().add(new DailyTrendResult("2026-12-08"));
        j.setDaysCompleted(1);
        store.put("j9", j);

        service.runTrendJob("j9");

        verify(processor, times(2)).processDay(any(), any());
        verify(processor).processDay(any(), eq(LocalDate.parse("2026-12-09")));
        verify(processor).processDay(any(), eq(LocalDate.parse("2026-12-10")));
        assertThat(j.getDailyResults()).extracting(DailyTrendResult::getDate)
                .containsExactly("2026-12-08", "2026-12-09", "2026-12-10");
        assertThat(j.getDaysCompleted()).isEqualTo(3);
        assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.COMPLETED);
    }

    @Test
    void resumeInterruptedJobsRunsPendingAndInProgress() {
        TrendAnalysisJob pending = new TrendAnalysisJob("p1", "u1", "q", "obj", 1, 100, 1, 0);
        pending.setBackwardEndDate("2026-12-13");
        TrendAnalysisJob running = new TrendAnalysisJob("r1", "u1", "q", "obj", 1, 100, 1, 0);
        running.setBackwardEndDate("2026-12-12");
        running.setJobStatus(TrendJobStatus.IN_PROGRESS);
        store.put("p1", pending);
        store.put("r1", running);
        when(repo.findByJobStatusIn(any())).thenReturn(List.of(pending, running));

        service.resumeInterruptedJobs();

        verify(repo).findByJobStatusIn(List.of(TrendJobStatus.PENDING, TrendJobStatus.IN_PROGRESS));
        assertThat(pending.getJobStatus()).isEqualTo(TrendJobStatus.COMPLETED);
        assertThat(running.getJobStatus()).isEqualTo(TrendJobStatus.COMPLETED);
        verify(processor).processDay(eq(pending), eq(LocalDate.parse("2026-12-13")));
        verify(processor).processDay(eq(running), eq(LocalDate.parse("2026-12-12")));
    }

    private TrendAnalysisJob storedJob(String id, String owner, TrendJobStatus status) {
        TrendAnalysisJob j = new TrendAnalysisJob(id, owner, "q", "obj", 0, 100, 1, 10);
        j.setBackwardEndDate("2026-12-13");
        j.setNextForwardDate("2026-12-14");
        j.setForwardEndDate("2026-12-23");
        j.setJobStatus(status);
        store.put(id, j);
        return j;
    }

    private static void assertStatus(Throwable e, HttpStatus status) {
        assertThat(e).isInstanceOf(ResponseStatusException.class);
        assertThat(((ResponseStatusException) e).getStatusCode()).isEqualTo(status);
    }

    @Test
    void extendRejectsOutOfRangeDays() {
        storedJob("m1", "u1", TrendJobStatus.MONITORING);
        assertStatus(org.assertj.core.api.Assertions.catchThrowable(() -> service.extendJob("m1", "u1", 0)), HttpStatus.BAD_REQUEST);
        assertStatus(org.assertj.core.api.Assertions.catchThrowable(() -> service.extendJob("m1", "u1", 31)), HttpStatus.BAD_REQUEST);
    }

    @Test
    void extendRejectsMissingJob() {
        assertStatus(org.assertj.core.api.Assertions.catchThrowable(() -> service.extendJob("nope", "u1", 7)), HttpStatus.NOT_FOUND);
    }

    @Test
    void extendRejectsOtherUsersJob() {
        storedJob("m1", "u1", TrendJobStatus.MONITORING);
        assertStatus(org.assertj.core.api.Assertions.catchThrowable(() -> service.extendJob("m1", "u2", 7)), HttpStatus.FORBIDDEN);
        verify(repo, never()).save(any());
        assertThat(store.get("m1").getForwardEndDate()).isEqualTo("2026-12-23");
    }

    @Test
    void extendRejectsFailedAndRunningJobs() {
        storedJob("f1", "u1", TrendJobStatus.FAILED);
        storedJob("r1", "u1", TrendJobStatus.IN_PROGRESS);
        assertStatus(org.assertj.core.api.Assertions.catchThrowable(() -> service.extendJob("f1", "u1", 7)), HttpStatus.CONFLICT);
        assertStatus(org.assertj.core.api.Assertions.catchThrowable(() -> service.extendJob("r1", "u1", 7)), HttpStatus.CONFLICT);
    }

    @Test
    void extendMonitoringJobContinuesWithoutGap() {
        storedJob("m1", "u1", TrendJobStatus.MONITORING);

        TrendAnalysisJob extended = service.extendJob("m1", "u1", 7);

        assertThat(extended.getForwardEndDate()).isEqualTo("2026-12-30");
        assertThat(extended.getNextForwardDate()).isEqualTo("2026-12-14");
        verify(repo).save(extended);
    }

    @Test
    void latestPutsMonitoringFirstWithoutDuplicates() {
        TrendAnalysisJob m1 = storedJob("m1", "u1", TrendJobStatus.MONITORING);
        TrendAnalysisJob a = storedJob("a", "u1", TrendJobStatus.COMPLETED);
        TrendAnalysisJob b = storedJob("b", "u1", TrendJobStatus.COMPLETED);
        when(repo.findByUserIdAndJobStatusOrderByCreateDateDesc("u1", TrendJobStatus.MONITORING)).thenReturn(List.of(m1));
        when(repo.findTop10ByUserIdOrderByCreateDateDesc("u1")).thenReturn(List.of(a, m1, b));

        assertThat(service.latestJobsForUser("u1")).extracting(TrendAnalysisJob::getJobId)
                .containsExactly("m1", "a", "b");
    }

    @Test
    void resumeMarksStaleInterruptedJobsFailedInsteadOfRerunning() {
        TrendAnalysisJob stale = new TrendAnalysisJob("old", "u1", "q", "obj", 3, 100, 1, 0);
        stale.setBackwardEndDate("2026-10-01");
        stale.setJobStatus(TrendJobStatus.IN_PROGRESS);
        TrendAnalysisJob recent = new TrendAnalysisJob("new", "u1", "q", "obj", 1, 100, 1, 0);
        recent.setBackwardEndDate("2026-12-11"); // today minus 3: still resumed
        recent.setJobStatus(TrendJobStatus.IN_PROGRESS);
        store.put("old", stale);
        store.put("new", recent);
        when(repo.findByJobStatusIn(any())).thenReturn(List.of(stale, recent));

        service.resumeInterruptedJobs();

        verify(processor, never()).processDay(eq(stale), any());
        assertThat(stale.getJobStatus()).isEqualTo(TrendJobStatus.FAILED);
        assertThat(stale.getErrorMessage()).contains("Interrupted");
        assertThat(recent.getJobStatus()).isEqualTo(TrendJobStatus.COMPLETED);
    }

    @Test
    void resumeKeepsGoingWhenExecutorRejectsAJob() {
        TrendAnalysisJob a = new TrendAnalysisJob("a", "u1", "q", "obj", 1, 100, 1, 0);
        a.setBackwardEndDate("2026-12-13");
        TrendAnalysisJob b = new TrendAnalysisJob("b", "u1", "q", "obj", 1, 100, 1, 0);
        b.setBackwardEndDate("2026-12-13");
        when(repo.findByJobStatusIn(any())).thenReturn(List.of(a, b));
        TrendAnalysisOrchestrationService proxy = mock(TrendAnalysisOrchestrationService.class);
        org.mockito.Mockito.doThrow(new org.springframework.core.task.TaskRejectedException("full"))
                .when(proxy).runTrendJob("a");
        ReflectionTestUtils.setField(service, "self", proxy);

        service.resumeInterruptedJobs();

        verify(proxy).runTrendJob("b");
    }

    @Test
    void interruptedBackwardDayIsNotSavedAndJobStaysInProgress() {
        TrendAnalysisJob j = new TrendAnalysisJob("j7", "u1", "q", "obj", 2, 100, 1, 3);
        j.initSchedule(LocalDate.parse("2026-12-14"));
        store.put("j7", j);
        org.mockito.Mockito.doAnswer(inv -> {
            Thread.currentThread().interrupt(); // shutdown interrupts the executor thread mid-day
            return new DayOutcome(new DailyTrendResult(inv.<LocalDate>getArgument(1).toString()), true);
        }).when(processor).processDay(any(), any());

        try {
            service.runTrendJob("j7");
        } finally {
            Thread.interrupted(); // clear the flag for other tests
        }

        verify(processor, times(1)).processDay(any(), any());
        assertThat(j.getDailyResults()).isEmpty();
        assertThat(j.getDaysCompleted()).isZero();
        assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.IN_PROGRESS);
    }
}
