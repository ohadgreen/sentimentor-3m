package com.acme.services;

import com.acme.model.trend.DailyTrendResult;
import com.acme.model.trend.TrendAnalysisJob;
import com.acme.model.trend.TrendAnalysisRequest;
import com.acme.model.trend.TrendJobStatus;
import com.acme.repositories.TrendAnalysisJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;

@Service
public class TrendAnalysisOrchestrationService {

    private static final Logger logger = LoggerFactory.getLogger(TrendAnalysisOrchestrationService.class);

    private final TrendAnalysisJobRepository trendJobRepository;
    private final TrendDayProcessor dayProcessor;

    @Lazy
    @Autowired
    private TrendAnalysisOrchestrationService self;

    public TrendAnalysisOrchestrationService(TrendAnalysisJobRepository trendJobRepository,
                                             TrendDayProcessor dayProcessor) {
        this.trendJobRepository = trendJobRepository;
        this.dayProcessor = dayProcessor;
    }

    public String startTrendJob(TrendAnalysisRequest request, String userId) {
        String jobId = UUID.randomUUID().toString();
        TrendAnalysisJob job = new TrendAnalysisJob(jobId, userId, request.getSearchQuery(),
                request.getSentimentObject(), request.getDaysBack(),
                request.getCommentsPerVideo(), request.getVideosPerDay(), request.getDaysForward());
        trendJobRepository.save(job);
        logger.info("Created trend job: {}", jobId);
        self.runTrendJob(jobId);  // called via proxy so @Async takes effect
        return jobId;
    }

    @Async("trendAnalysisExecutor")
    public void runTrendJob(String jobId) {
        TrendAnalysisJob job = trendJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            logger.error("Trend job not found: {}", jobId);
            return;
        }

        job.setJobStatus(TrendJobStatus.IN_PROGRESS);
        job.setTotalDays(job.getDaysBack());
        trendJobRepository.save(job);

        try {
            LocalDate today = LocalDate.now(ZoneOffset.UTC);

            for (int i = job.getDaysBack(); i >= 1; i--) {
                LocalDate day = today.minusDays(i);
                logger.info("Trend job {}: processing day {}", jobId, day);

                DailyTrendResult dayResult = dayProcessor.processDay(job, day).result();
                job.getDailyResults().add(dayResult);
                job.setDaysCompleted(job.getDaysCompleted() + 1);
                trendJobRepository.save(job);
            }

            job.setJobStatus(TrendJobStatus.COMPLETED);
            trendJobRepository.save(job);
            logger.info("Trend job {} completed", jobId);

        } catch (Exception e) {
            logger.error("Trend job {} failed", jobId, e);
            job.setJobStatus(TrendJobStatus.FAILED);
            job.setErrorMessage(e.getMessage());
            trendJobRepository.save(job);
        }
    }
}
