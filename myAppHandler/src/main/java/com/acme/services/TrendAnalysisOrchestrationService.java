package com.acme.services;

import com.acme.model.trend.DailyTrendResult;
import com.acme.model.trend.TrendAnalysisJob;
import com.acme.model.trend.TrendAnalysisRequest;
import com.acme.model.trend.TrendDateRules;
import com.acme.model.trend.TrendJobStatus;
import com.acme.repositories.TrendAnalysisJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class TrendAnalysisOrchestrationService {

    private static final Logger logger = LoggerFactory.getLogger(TrendAnalysisOrchestrationService.class);
    static final int RESUME_WINDOW_DAYS = 3;

    private final TrendAnalysisJobRepository trendJobRepository;
    private final TrendDayProcessor dayProcessor;
    private final TrendJobStore jobStore;
    private final Clock clock;

    @Lazy
    @Autowired
    private TrendAnalysisOrchestrationService self;

    public TrendAnalysisOrchestrationService(TrendAnalysisJobRepository trendJobRepository,
                                             TrendDayProcessor dayProcessor,
                                             TrendJobStore jobStore,
                                             Clock clock) {
        this.trendJobRepository = trendJobRepository;
        this.dayProcessor = dayProcessor;
        this.jobStore = jobStore;
        this.clock = clock;
    }

    public String startTrendJob(TrendAnalysisRequest request, String userId) {
        validateRanges(request.getDaysBack(), request.getDaysForward());
        String jobId = UUID.randomUUID().toString();
        TrendAnalysisJob job = new TrendAnalysisJob(jobId, userId, request.getSearchQuery(),
                request.getSentimentObject(), request.getDaysBack(),
                request.getCommentsPerVideo(), request.getVideosPerDay(), request.getDaysForward());
        job.initSchedule(LocalDate.now(clock));
        trendJobRepository.save(job);
        logger.info("Created trend job: {}", jobId);
        self.runTrendJob(jobId);  // called via proxy so @Async takes effect
        return jobId;
    }

    private static void validateRanges(int daysBack, int daysForward) {
        boolean inRange = daysBack >= 0 && daysBack <= TrendDateRules.MAX_DAYS
                && daysForward >= 0 && daysForward <= TrendDateRules.MAX_DAYS;
        if (!inRange || daysBack + daysForward < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "daysBack and daysForward must be 0-" + TrendDateRules.MAX_DAYS + " and at least one day in total");
        }
    }

    /**
     * Processes the backward days that are not yet in the job's results (so an interrupted job resumes where
     * it stopped), then hands the job to forward monitoring or completes it.
     */
    @Async("trendAnalysisExecutor")
    public void runTrendJob(String jobId) {
        TrendAnalysisJob job = trendJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            logger.error("Trend job not found: {}", jobId);
            return;
        }

        job.setJobStatus(TrendJobStatus.IN_PROGRESS);
        trendJobRepository.save(job);

        try {
            LocalDate backwardEnd = job.effectiveBackwardEndDate();
            Set<String> processed = job.getDailyResults().stream()
                    .map(DailyTrendResult::getDate)
                    .collect(Collectors.toSet());

            for (int i = job.getDaysBack() - 1; i >= 0; i--) {
                LocalDate day = backwardEnd.minusDays(i);
                if (processed.contains(day.toString())) continue;

                logger.info("Trend job {}: processing day {}", jobId, day);
                DailyTrendResult dayResult = dayProcessor.processDay(job, day).result();
                if (Thread.currentThread().isInterrupted()) {
                    // Shutting down: don't save a partial day; the job stays IN_PROGRESS and resumes on restart
                    logger.info("Trend job {} interrupted on day {}; will resume after restart", jobId, day);
                    return;
                }
                job.getDailyResults().add(dayResult);
                job.setDaysCompleted(job.getDaysCompleted() + 1);
                trendJobRepository.save(job);
            }

            job.setJobStatus(job.getNextForwardDate() != null ? TrendJobStatus.MONITORING : TrendJobStatus.COMPLETED);
            trendJobRepository.save(job);
            logger.info("Trend job {} backward phase done, status {}", jobId, job.getJobStatus());

        } catch (Exception e) {
            logger.error("Trend job {} failed", jobId, e);
            job.setJobStatus(TrendJobStatus.FAILED);
            job.setErrorMessage(e.getMessage());
            trendJobRepository.save(job);
        }
    }

    /**
     * Restarts jobs whose backward phase was interrupted by an application restart. Jobs whose window ended
     * more than {@value #RESUME_WINDOW_DAYS} days ago are marked FAILED instead: nobody is waiting for them,
     * and re-running them would spend YouTube quota and analysis cost.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void resumeInterruptedJobs() {
        LocalDate oldestResumable = LocalDate.now(clock).minusDays(RESUME_WINDOW_DAYS);
        List<TrendAnalysisJob> interrupted =
                trendJobRepository.findByJobStatusIn(List.of(TrendJobStatus.PENDING, TrendJobStatus.IN_PROGRESS));
        for (TrendAnalysisJob job : interrupted) {
            try {
                if (job.effectiveBackwardEndDate().isBefore(oldestResumable)) {
                    logger.info("Not resuming stale interrupted trend job {}", job.getJobId());
                    job.setJobStatus(TrendJobStatus.FAILED);
                    job.setErrorMessage("Interrupted by a server restart");
                    trendJobRepository.save(job);
                    continue;
                }
                logger.info("Resuming interrupted trend job {}", job.getJobId());
                self.runTrendJob(job.getJobId());
            } catch (RuntimeException e) {
                logger.error("Could not resume trend job {}", job.getJobId(), e);
            }
        }
    }

    /**
     * Adds {@code days} forward days to a MONITORING or COMPLETED job owned by {@code userId}.
     * See {@link TrendAnalysisJob#extendForward} for where the new days start.
     */
    public TrendAnalysisJob extendJob(String jobId, String userId, int days) {
        if (days < 1 || days > TrendDateRules.MAX_DAYS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "days must be 1-" + TrendDateRules.MAX_DAYS);
        }
        LocalDate today = LocalDate.now(clock);
        return jobStore.update(jobId, job -> {
            if (!userId.equals(job.getUserId())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not your trend analysis");
            }
            if (job.getJobStatus() != TrendJobStatus.MONITORING && job.getJobStatus() != TrendJobStatus.COMPLETED) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Trend analysis in status " + job.getJobStatus() + " can't be extended");
            }
            job.extendForward(days, today);
            logger.info("Trend job {} extended by {} days, now until {}", jobId, days, job.getForwardEndDate());
        }).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Trend analysis not found"));
    }

    /** All of the user's MONITORING jobs (newest first), then their 10 most recent other jobs. */
    public List<TrendAnalysisJob> latestJobsForUser(String userId) {
        List<TrendAnalysisJob> result = new ArrayList<>(
                trendJobRepository.findByUserIdAndJobStatusOrderByCreateDateDesc(userId, TrendJobStatus.MONITORING));
        Set<String> included = new HashSet<>();
        result.forEach(j -> included.add(j.getJobId()));
        for (TrendAnalysisJob job : trendJobRepository.findTop10ByUserIdOrderByCreateDateDesc(userId)) {
            if (included.add(job.getJobId())) {
                result.add(job);
            }
        }
        return result;
    }
}
