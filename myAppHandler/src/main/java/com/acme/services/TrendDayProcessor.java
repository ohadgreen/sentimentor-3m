package com.acme.services;

import com.acme.exceptions.YouTubeQuotaExceededException;
import com.acme.exceptions.YouTubeSearchFailedException;
import com.acme.model.analysisreq.VideoCommentsRequest;
import com.acme.model.comment.AnalysisStatus;
import com.acme.model.comment.CommentSentimentSummary;
import com.acme.model.comment.VideoCommentsSummary;
import com.acme.model.trend.DailyTrendResult;
import com.acme.model.trend.DayOutcome;
import com.acme.model.trend.TrendAnalysisJob;
import com.acme.model.trend.VideoCardInfo;
import com.acme.model.ytsearch.VideoSearchItem;
import com.acme.model.ytsearch.VideoSearchResult;
import com.acme.model.ytsearch.VideoThumbnail;
import com.acme.services.persistence.AnalysisSummaryPersistence;
import common.model.analysisrequest.SentimentAnalysisRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Analyzes one UTC day of a trend job: searches that day's videos, runs sentiment analysis on each and
 * sums the counts. Reports whether anything failed so forward days can be retried.
 */
@Service
public class TrendDayProcessor {

    private static final Logger logger = LoggerFactory.getLogger(TrendDayProcessor.class);
    private static final int MIN_COMMENTS = 100;

    private final GetYouTubeVideoSnippets getYouTubeVideoSnippets;
    private final RawCommentsService rawCommentsService;
    private final SentimentHandlingService sentimentHandlingService;
    private final AnalysisSummaryPersistence analysisSummaryPersistence;
    private final long pollIntervalMs;
    private final long timeoutMs;

    public TrendDayProcessor(GetYouTubeVideoSnippets getYouTubeVideoSnippets,
                             RawCommentsService rawCommentsService,
                             SentimentHandlingService sentimentHandlingService,
                             AnalysisSummaryPersistence analysisSummaryPersistence,
                             @Value("${trend.analysis.poll-interval-ms:2000}") long pollIntervalMs,
                             @Value("${trend.analysis.timeout-ms:300000}") long timeoutMs) {
        this.getYouTubeVideoSnippets = getYouTubeVideoSnippets;
        this.rawCommentsService = rawCommentsService;
        this.sentimentHandlingService = sentimentHandlingService;
        this.analysisSummaryPersistence = analysisSummaryPersistence;
        this.pollIntervalMs = pollIntervalMs;
        this.timeoutMs = timeoutMs;
    }

    /**
     * @throws YouTubeQuotaExceededException when the YouTube quota is exhausted; callers decide how to back off
     */
    public DayOutcome processDay(TrendAnalysisJob job, LocalDate day) {
        String dateLabel = day.toString();
        Instant dayStart = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant dayEnd = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        DailyTrendResult dayResult = new DailyTrendResult(dateLabel);
        List<String> videoIds = new ArrayList<>();
        dayResult.setVideoIds(videoIds);

        VideoSearchResult searchResult;
        try {
            searchResult = getYouTubeVideoSnippets.searchVideosOrThrow(job.getSearchQuery(), null, dayStart, dayEnd);
        } catch (YouTubeSearchFailedException e) {
            logger.warn("Search failed for trend job {} day {}: {}", job.getJobId(), dateLabel, e.getMessage());
            return new DayOutcome(dayResult, true);
        }

        if (searchResult == null || searchResult.getItems() == null || searchResult.getItems().isEmpty()) {
            logger.info("No videos found for day {}", dateLabel);
            return new DayOutcome(dayResult, false);
        }

        List<VideoSearchItem> videos = searchResult.getItems().stream()
                .filter(v -> hasEnoughComments(v, MIN_COMMENTS))
                .limit(job.getVideosPerDay())
                .toList();

        boolean failed = false;
        for (VideoSearchItem video : videos) {
            String videoId = video.getId() != null ? video.getId().getVideoId() : null;
            if (videoId == null) continue;

            videoIds.add(videoId);
            if (dayResult.getFirstVideo() == null) {
                dayResult.setFirstVideo(buildVideoCardInfo(video));
            }
            try {
                if (!processVideo(job, videoId, dayResult)) {
                    failed = true;
                }
            } catch (YouTubeQuotaExceededException e) {
                throw e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failed = true;
            } catch (Exception e) {
                logger.warn("Failed to process video {} for day {}: {}", videoId, dateLabel, e.getMessage());
                failed = true;
            }
        }

        dayResult.setVideoCount(videoIds.size());
        return new DayOutcome(dayResult, failed);
    }

    /** @return false when no completed analysis could be obtained for the video */
    private boolean processVideo(TrendAnalysisJob job, String videoId, DailyTrendResult dayResult)
            throws InterruptedException {
        VideoCommentsRequest commentsRequest = new VideoCommentsRequest();
        commentsRequest.setVideoId(videoId);
        commentsRequest.setTotalCommentsRequired(job.getCommentsPerVideo());
        rawCommentsService.getRawVideoComments(commentsRequest);
        analysisSummaryPersistence.markAsTrend(videoId);

        SentimentAnalysisRequest analysisRequest = new SentimentAnalysisRequest();
        analysisRequest.setVideoId(videoId);
        analysisRequest.setAnalysisObject(job.getSentimentObject());
        analysisRequest.setTotalCommentsToAnalyze(job.getCommentsPerVideo());

        UUID analysisId = sentimentHandlingService.handleVideoSentimentAnalysisReq(analysisRequest);
        if (analysisId == null) {
            // Duplicate guard hit — find the existing analysis for the same object
            analysisId = findExistingAnalysisId(videoId, job.getSentimentObject());
        }
        if (analysisId == null) {
            logger.warn("Could not get analysis ID for video {}", videoId);
            return false;
        }

        CommentSentimentSummary summary = pollUntilComplete(videoId, analysisId);
        if (summary == null) {
            return false;
        }
        dayResult.setPositiveComments(dayResult.getPositiveComments() + summary.getPositiveComments());
        dayResult.setNegativeComments(dayResult.getNegativeComments() + summary.getNegativeComments());
        dayResult.setNeutralComments(dayResult.getNeutralComments() + summary.getNeutralComments());
        dayResult.setTotalCommentsAnalyzed(dayResult.getTotalCommentsAnalyzed() + summary.getTotalCommentsAnalyzed());
        return true;
    }

    private UUID findExistingAnalysisId(String videoId, String sentimentObject) {
        VideoCommentsSummary summary = analysisSummaryPersistence.getCommentsAnalysisSummary(videoId);
        if (summary == null || summary.getSentimentAnalysisStatusMap() == null) return null;

        return summary.getSentimentAnalysisStatusMap().entrySet().stream()
                .filter(e -> sentimentObject.equals(e.getValue().getSentimentObject()))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
    }

    private CommentSentimentSummary pollUntilComplete(String videoId, UUID analysisId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            CommentSentimentSummary summary = sentimentHandlingService.getOngoingSentimentAnalysis(videoId, analysisId);
            if (summary != null && AnalysisStatus.COMPLETED.equals(summary.getAnalysisStatus())) {
                return summary;
            }
            Thread.sleep(pollIntervalMs);
        }
        logger.warn("Timed out waiting for analysis {} on video {}", analysisId, videoId);
        return null;
    }

    private VideoCardInfo buildVideoCardInfo(VideoSearchItem video) {
        VideoCardInfo info = new VideoCardInfo();
        if (video.getId() != null) {
            info.setVideoId(video.getId().getVideoId());
        }
        if (video.getSnippet() != null) {
            info.setTitle(video.getSnippet().getTitle());
            if (video.getSnippet().getThumbnails() != null) {
                VideoThumbnail thumb = video.getSnippet().getThumbnails().getMedium();
                if (thumb == null) thumb = video.getSnippet().getThumbnails().getDefaultThumbnail();
                if (thumb != null) info.setThumbnailUrl(thumb.getUrl());
            }
        }
        if (video.getStatistics() != null) {
            info.setViewCount(video.getStatistics().getViewCount());
            info.setLikeCount(video.getStatistics().getLikeCount());
            info.setCommentCount(video.getStatistics().getCommentCount());
        }
        return info;
    }

    private boolean hasEnoughComments(VideoSearchItem video, int minComments) {
        try {
            return video.getStatistics() != null
                    && Integer.parseInt(video.getStatistics().getCommentCount()) >= minComments;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
