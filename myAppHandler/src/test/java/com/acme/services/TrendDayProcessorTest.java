package com.acme.services;

import com.acme.exceptions.YouTubeQuotaExceededException;
import com.acme.exceptions.YouTubeSearchFailedException;
import com.acme.model.analysisreq.VideoCommentsRequest;
import com.acme.model.comment.AnalysisStatus;
import com.acme.model.comment.CommentSentimentSummary;
import com.acme.model.trend.DayOutcome;
import com.acme.model.trend.TrendAnalysisJob;
import com.acme.model.ytsearch.VideoSearchId;
import com.acme.model.ytsearch.VideoSearchItem;
import com.acme.model.ytsearch.VideoSearchResult;
import com.acme.model.ytsearch.VideoStatistics;
import com.acme.services.persistence.AnalysisSummaryPersistence;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TrendDayProcessorTest {

    private static final LocalDate DAY = LocalDate.parse("2026-12-10");

    private GetYouTubeVideoSnippets snippets;
    private RawCommentsService rawComments;
    private SentimentHandlingService sentiment;
    private AnalysisSummaryPersistence summaries;
    private TrendDayProcessor processor;
    private TrendAnalysisJob job;

    @BeforeEach
    void setUp() {
        snippets = mock(GetYouTubeVideoSnippets.class);
        rawComments = mock(RawCommentsService.class);
        sentiment = mock(SentimentHandlingService.class);
        summaries = mock(AnalysisSummaryPersistence.class);
        processor = new TrendDayProcessor(snippets, rawComments, sentiment, summaries, 1, 20);
        job = new TrendAnalysisJob("j1", "u1", "q", "obj", 1, 100, 2, 0);
    }

    private static VideoSearchItem video(String id, String commentCount) {
        VideoSearchItem item = new VideoSearchItem();
        VideoSearchId vid = new VideoSearchId();
        vid.setVideoId(id);
        item.setId(vid);
        VideoStatistics stats = new VideoStatistics();
        stats.setCommentCount(commentCount);
        item.setStatistics(stats);
        return item;
    }

    private void searchReturns(VideoSearchItem... items) {
        VideoSearchResult result = new VideoSearchResult();
        result.setItems(List.of(items));
        when(snippets.searchVideosOrThrow(anyString(), any(), any(), any())).thenReturn(result);
    }

    private static CommentSentimentSummary completed(int pos, int neg, int neu) {
        CommentSentimentSummary s = new CommentSentimentSummary();
        s.setAnalysisStatus(AnalysisStatus.COMPLETED);
        s.setPositiveComments(pos);
        s.setNegativeComments(neg);
        s.setNeutralComments(neu);
        s.setTotalCommentsAnalyzed(pos + neg + neu);
        return s;
    }

    private void analysisCompletesFor(String videoId, CommentSentimentSummary summary) {
        UUID id = UUID.randomUUID();
        when(sentiment.handleVideoSentimentAnalysisReq(org.mockito.ArgumentMatchers.argThat(
                r -> r != null && videoId.equals(r.getVideoId())))).thenReturn(id);
        when(sentiment.getOngoingSentimentAnalysis(videoId, id)).thenReturn(summary);
    }

    @Test
    void searchFailureMarksDayFailed() {
        when(snippets.searchVideosOrThrow(anyString(), any(), any(), any()))
                .thenThrow(new YouTubeSearchFailedException(new IOException("boom")));

        DayOutcome outcome = processor.processDay(job, DAY);

        assertThat(outcome.failed()).isTrue();
        assertThat(outcome.result().getVideoCount()).isZero();
        assertThat(outcome.result().getDate()).isEqualTo("2026-12-10");
    }

    @Test
    void noQualifyingVideosIsAValidEmptyDay() {
        searchReturns(video("a", "5"), video("b", "7"));

        DayOutcome outcome = processor.processDay(job, DAY);

        assertThat(outcome.failed()).isFalse();
        assertThat(outcome.result().getVideoCount()).isZero();
    }

    @Test
    void allVideosSucceedSumsCounts() {
        searchReturns(video("a", "500"), video("b", "500"));
        analysisCompletesFor("a", completed(3, 1, 2));
        analysisCompletesFor("b", completed(3, 1, 2));

        DayOutcome outcome = processor.processDay(job, DAY);

        assertThat(outcome.failed()).isFalse();
        assertThat(outcome.result().getPositiveComments()).isEqualTo(6);
        assertThat(outcome.result().getNegativeComments()).isEqualTo(2);
        assertThat(outcome.result().getNeutralComments()).isEqualTo(4);
        assertThat(outcome.result().getTotalCommentsAnalyzed()).isEqualTo(12);
        assertThat(outcome.result().getVideoCount()).isEqualTo(2);
        assertThat(outcome.result().getFirstVideo().getVideoId()).isEqualTo("a");
    }

    @Test
    void videoTimeoutMarksDayFailed() {
        searchReturns(video("a", "500"), video("b", "500"));
        analysisCompletesFor("a", completed(3, 1, 2));
        CommentSentimentSummary stillRunning = new CommentSentimentSummary();
        stillRunning.setAnalysisStatus(AnalysisStatus.IN_PROGRESS);
        analysisCompletesFor("b", stillRunning);

        DayOutcome outcome = processor.processDay(job, DAY);

        assertThat(outcome.failed()).isTrue();
        assertThat(outcome.result().getPositiveComments()).isEqualTo(3);
    }

    @Test
    void videoExceptionMarksDayFailed() {
        searchReturns(video("a", "500"));
        when(rawComments.getRawVideoComments(any(VideoCommentsRequest.class))).thenThrow(new RuntimeException("x"));

        assertThat(processor.processDay(job, DAY).failed()).isTrue();
    }

    @Test
    void missingAnalysisIdMarksDayFailed() {
        searchReturns(video("a", "500"));
        when(sentiment.handleVideoSentimentAnalysisReq(any())).thenReturn(null);
        when(summaries.getCommentsAnalysisSummary("a")).thenReturn(null);

        assertThat(processor.processDay(job, DAY).failed()).isTrue();
    }

    @Test
    void quotaExceptionPropagates() {
        searchReturns(video("a", "500"));
        when(rawComments.getRawVideoComments(any(VideoCommentsRequest.class)))
                .thenThrow(new YouTubeQuotaExceededException());

        assertThatThrownBy(() -> processor.processDay(job, DAY))
                .isInstanceOf(YouTubeQuotaExceededException.class);
    }

    @Test
    void searchWindowIsTheUtcDay() {
        searchReturns();

        processor.processDay(job, DAY);

        verify(snippets).searchVideosOrThrow(eq("q"), isNull(),
                eq(Instant.parse("2026-12-10T00:00:00Z")), eq(Instant.parse("2026-12-11T00:00:00Z")));
    }
}
