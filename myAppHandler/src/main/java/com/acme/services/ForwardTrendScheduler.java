package com.acme.services;

import com.acme.exceptions.YouTubeQuotaExceededException;
import com.acme.model.trend.DailyTrendResult;
import com.acme.model.trend.DayOutcome;
import com.acme.model.trend.TrendAnalysisJob;
import com.acme.model.trend.TrendDateRules;
import com.acme.model.trend.TrendJobStatus;
import com.acme.repositories.TrendAnalysisJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hourly tick that processes forward days of MONITORING trend jobs once they are due
 * (day D is due when D+2 has started, so all of D's videos are at least a day old).
 */
@Component
public class ForwardTrendScheduler {

    private static final Logger logger = LoggerFactory.getLogger(ForwardTrendScheduler.class);

    private final TrendAnalysisJobRepository repository;
    private final TrendDayProcessor dayProcessor;
    private final TrendJobStore jobStore;
    private final Clock clock;

    public ForwardTrendScheduler(TrendAnalysisJobRepository repository, TrendDayProcessor dayProcessor,
                                 TrendJobStore jobStore, Clock clock) {
        this.repository = repository;
        this.dayProcessor = dayProcessor;
        this.jobStore = jobStore;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${trend.forward.tick-ms:3600000}",
            initialDelayString = "${trend.forward.initial-delay-ms:60000}")
    public void tick() {
        LocalDate today = LocalDate.now(clock);
        String cutoff = today.minusDays(2).toString();
        for (TrendAnalysisJob due : repository.findByJobStatusAndNextForwardDateLessThanEqual(TrendJobStatus.MONITORING, cutoff)) {
            try {
                processDueDays(due, today);
            } catch (YouTubeQuotaExceededException e) {
                logger.warn("YouTube quota exceeded; stopping forward tick, will retry next tick");
                return;
            } catch (RuntimeException e) {
                // One broken job must not block forward days of the others
                logger.error("Trend job {}: forward processing failed", due.getJobId(), e);
            }
        }
    }

    private void processDueDays(TrendAnalysisJob job, LocalDate today) {
        while (job.getNextForwardDate() != null) {
            LocalDate day = LocalDate.parse(job.getNextForwardDate());
            if (!TrendDateRules.isDue(day, today)) {
                return;
            }
            logger.info("Trend job {}: processing forward day {}", job.getJobId(), day);

            DayOutcome outcome;
            try {
                outcome = dayProcessor.processDay(job, day);
            } catch (YouTubeQuotaExceededException e) {
                throw e;
            } catch (RuntimeException e) {
                logger.warn("Trend job {}: forward day {} failed: {}", job.getJobId(), day, e.getMessage());
                outcome = new DayOutcome(new DailyTrendResult(day.toString()), true);
            }

            DayOutcome result = outcome;
            AtomicBoolean advanced = new AtomicBoolean(false);
            Optional<TrendAnalysisJob> saved = jobStore.update(job.getJobId(),
                    fresh -> advanced.set(fresh.applyForwardOutcome(day, result)));
            if (saved.isEmpty() || !advanced.get()) {
                return; // failed attempt (retried next tick) or job gone
            }
            job = saved.get();
        }
    }
}
