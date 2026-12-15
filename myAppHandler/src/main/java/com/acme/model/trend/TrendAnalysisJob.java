package com.acme.model.trend;

import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.domain.Persistable;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Document(collection = "trend_analysis_jobs")
public class TrendAnalysisJob implements Persistable<String> {

    @Id
    private String jobId;
    private String userId;
    private String searchQuery;
    private String sentimentObject;
    private int daysBack;
    private int commentsPerVideo;
    private int videosPerDay;
    private TrendJobStatus jobStatus;
    private int daysCompleted;
    private int totalDays;
    private List<DailyTrendResult> dailyResults = new ArrayList<>();
    private String errorMessage;
    // Forward-schedule state (all dates yyyy-MM-dd, UTC). Absent on documents created before forward analysis.
    private int daysForward;
    private String nextForwardDate;
    private String forwardEndDate;
    private int forwardDayAttempts;
    private String backwardEndDate;
    @CreatedDate
    private LocalDateTime createDate;
    @LastModifiedDate
    private LocalDateTime updateDate;

    public TrendAnalysisJob() {
    }

    public TrendAnalysisJob(String jobId, String userId, String searchQuery, String sentimentObject,
                            int daysBack, int commentsPerVideo, int videosPerDay, int daysForward) {
        this.jobId = jobId;
        this.userId = userId;
        this.searchQuery = searchQuery;
        this.sentimentObject = sentimentObject;
        this.daysBack = daysBack;
        this.commentsPerVideo = commentsPerVideo;
        this.videosPerDay = videosPerDay;
        this.daysForward = daysForward;
        this.totalDays = daysBack + daysForward;
        this.jobStatus = TrendJobStatus.PENDING;
    }

    /** Anchors the backward window on yesterday and the forward window on today. */
    public void initSchedule(LocalDate today) {
        backwardEndDate = today.minusDays(1).toString();
        totalDays = daysBack + daysForward;
        if (daysForward > 0) {
            nextForwardDate = today.toString();
            forwardEndDate = today.plusDays(daysForward - 1L).toString();
        }
    }

    /** Last backward day; for legacy documents without it, the day before creation. */
    public LocalDate effectiveBackwardEndDate() {
        if (backwardEndDate != null) {
            return LocalDate.parse(backwardEndDate);
        }
        return createDate.toLocalDate().minusDays(1);
    }

    /** Adds {@code days} forward days after the last covered day (or from today when that is old). */
    public void extendForward(int days, LocalDate today) {
        LocalDate lastCovered = forwardEndDate != null ? LocalDate.parse(forwardEndDate) : effectiveBackwardEndDate();
        LocalDate start = TrendDateRules.extensionStart(lastCovered, today);
        forwardEndDate = start.plusDays(days - 1L).toString();
        daysForward += days;
        totalDays += days;
        if (nextForwardDate == null) {
            nextForwardDate = start.toString();
        }
        jobStatus = TrendJobStatus.MONITORING;
    }

    /**
     * Applies the processing result of forward day {@code day}. A failed outcome is retried (not appended)
     * until the last allowed attempt, which is saved as-is.
     *
     * @return true when the day was appended and the schedule advanced
     */
    public boolean applyForwardOutcome(LocalDate day, DayOutcome outcome) {
        if (nextForwardDate == null || !day.toString().equals(nextForwardDate)) {
            return false;
        }
        if (outcome.failed() && forwardDayAttempts + 1 < TrendDateRules.MAX_FORWARD_ATTEMPTS) {
            forwardDayAttempts++;
            return false;
        }
        dailyResults.add(outcome.result());
        daysCompleted++;
        forwardDayAttempts = 0;
        if (day.toString().equals(forwardEndDate)) {
            nextForwardDate = null;
            jobStatus = TrendJobStatus.COMPLETED;
        } else {
            nextForwardDate = day.plusDays(1).toString();
        }
        return true;
    }

    @Override
    public String getId() {
        return jobId;
    }

    @Override
    public boolean isNew() {
        return createDate == null;
    }

    public String getJobId() {
        return jobId;
    }

    public void setJobId(String jobId) {
        this.jobId = jobId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getSearchQuery() {
        return searchQuery;
    }

    public void setSearchQuery(String searchQuery) {
        this.searchQuery = searchQuery;
    }

    public String getSentimentObject() {
        return sentimentObject;
    }

    public void setSentimentObject(String sentimentObject) {
        this.sentimentObject = sentimentObject;
    }

    public int getDaysBack() {
        return daysBack;
    }

    public void setDaysBack(int daysBack) {
        this.daysBack = daysBack;
    }

    public int getCommentsPerVideo() {
        return commentsPerVideo;
    }

    public void setCommentsPerVideo(int commentsPerVideo) {
        this.commentsPerVideo = commentsPerVideo;
    }

    public int getVideosPerDay() {
        return videosPerDay;
    }

    public void setVideosPerDay(int videosPerDay) {
        this.videosPerDay = videosPerDay;
    }

    public TrendJobStatus getJobStatus() {
        return jobStatus;
    }

    public void setJobStatus(TrendJobStatus jobStatus) {
        this.jobStatus = jobStatus;
    }

    public int getDaysCompleted() {
        return daysCompleted;
    }

    public void setDaysCompleted(int daysCompleted) {
        this.daysCompleted = daysCompleted;
    }

    public int getTotalDays() {
        return totalDays;
    }

    public void setTotalDays(int totalDays) {
        this.totalDays = totalDays;
    }

    public List<DailyTrendResult> getDailyResults() {
        return dailyResults;
    }

    public void setDailyResults(List<DailyTrendResult> dailyResults) {
        this.dailyResults = dailyResults;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public int getDaysForward() {
        return daysForward;
    }

    public void setDaysForward(int daysForward) {
        this.daysForward = daysForward;
    }

    public String getNextForwardDate() {
        return nextForwardDate;
    }

    public void setNextForwardDate(String nextForwardDate) {
        this.nextForwardDate = nextForwardDate;
    }

    public String getForwardEndDate() {
        return forwardEndDate;
    }

    public void setForwardEndDate(String forwardEndDate) {
        this.forwardEndDate = forwardEndDate;
    }

    public int getForwardDayAttempts() {
        return forwardDayAttempts;
    }

    public void setForwardDayAttempts(int forwardDayAttempts) {
        this.forwardDayAttempts = forwardDayAttempts;
    }

    public String getBackwardEndDate() {
        return backwardEndDate;
    }

    public void setBackwardEndDate(String backwardEndDate) {
        this.backwardEndDate = backwardEndDate;
    }

    public LocalDateTime getCreateDate() {
        return createDate;
    }

    public void setCreateDate(LocalDateTime createDate) {
        this.createDate = createDate;
    }

    public LocalDateTime getUpdateDate() {
        return updateDate;
    }

    public void setUpdateDate(LocalDateTime updateDate) {
        this.updateDate = updateDate;
    }
}
