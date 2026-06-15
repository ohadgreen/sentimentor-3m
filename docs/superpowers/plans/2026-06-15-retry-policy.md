# Retry Policy Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add structured error classification in `aiWorker` and retry/drop/stop decision logic in `myAppHandler`, plus stale-chunk detection to recover from aiWorker crashes.

**Architecture:** `aiWorker` catches all exceptions from `chatModel.call()` and JSON parsing, maps them to a `ChunkErrorType`, and always sends a response back (success or error) on the JMS queue. `myAppHandler` reads the error type and decides: retry the chunk, drop the whole analysis, or stop all analyses system-wide. A `@Scheduled` component in `myAppHandler` independently scans in-flight chunks and retries any that have been waiting beyond a configurable threshold.

**Tech Stack:** Java 21, Spring Boot 3.4.0, Spring AI 1.0.0-M5, ActiveMQ JMS, JUnit 5, Mockito (via `spring-boot-starter-test`).

**Spec:** `docs/superpowers/specs/2026-06-15-openai-retry-fault-handling-design.md`

---

## File Map

| Action | Path | Purpose |
|---|---|---|
| CREATE | `common/src/main/java/common/model/analysisrequest/ChunkErrorType.java` | Error type enum shared by both services |
| MODIFY | `common/src/main/java/common/model/analysisrequest/SentimentAnalysisChunkResponse.java` | Add error fields + static factory |
| CREATE | `myAppHandler/src/main/java/com/acme/model/comment/ChunkTrackingInfo.java` | Per-chunk metadata (pageNumber, sentAt, retryCount) |
| MODIFY | `myAppHandler/src/main/java/com/acme/model/comment/CommentSentimentSummary.java` | Replace `processingChunkIds` with `chunkTracking` map |
| MODIFY | `myAppHandler/src/main/java/com/acme/services/SentimentHandlingService.java` | All retry/drop/stop logic + updated tracking |
| MODIFY | `myAppHandler/src/main/java/com/acme/configuration/AsyncConfig.java` | Add `@EnableScheduling` |
| MODIFY | `myAppHandler/src/main/resources/application.yml` | Add `analysis.chunk.*` config block |
| CREATE | `myAppHandler/src/main/java/com/acme/services/StaleChunkDetector.java` | Scheduled stale-chunk scanner |
| MODIFY | `aiWorker/src/main/java/com/acme/services/SentimentAnalysisService.java` | Exception classification + error responses |
| CREATE | `aiWorker/src/test/java/com/acme/services/SentimentAnalysisServiceTest.java` | Unit tests for error classification |
| CREATE | `myAppHandler/src/test/java/com/acme/services/SentimentHandlingServiceTest.java` | Unit tests for retry/drop/stop logic |
| MODIFY | `frontend/src/components/videoStats/SentimentAnalysis.js` | Stop polling and show error on FAILED status |

---

## Task 1: `common` — ChunkErrorType enum

**Files:**
- Create: `common/src/main/java/common/model/analysisrequest/ChunkErrorType.java`

- [ ] **Step 1: Create the enum**

```java
package common.model.analysisrequest;

public enum ChunkErrorType {
    TIMEOUT,
    RATE_LIMITED,
    BAD_FORMATTING,
    BUDGET_EXCEEDED,
    GENERIC
}
```

- [ ] **Step 2: Compile to verify**

```
mvn compile -pl common
```

Expected: `BUILD SUCCESS`

- [ ] **Step 3: Commit**

```
git add common/src/main/java/common/model/analysisrequest/ChunkErrorType.java
git commit -m "feat(common): add ChunkErrorType enum for AI error classification"
```

---

## Task 2: `common` — Extend SentimentAnalysisChunkResponse with error fields

**Files:**
- Modify: `common/src/main/java/common/model/analysisrequest/SentimentAnalysisChunkResponse.java`

- [ ] **Step 1: Write the failing test**

Create `common/src/test/java/common/model/analysisrequest/SentimentAnalysisChunkResponseTest.java`:

```java
package common.model.analysisrequest;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SentimentAnalysisChunkResponseTest {

    @Test
    void errorFactory_setsErrorFlagAndType() {
        UUID analysisId = UUID.randomUUID();
        UUID chunkId = UUID.randomUUID();

        SentimentAnalysisChunkResponse response = SentimentAnalysisChunkResponse.error(
                analysisId, chunkId, ChunkErrorType.TIMEOUT, "Connection timed out");

        assertTrue(response.isError());
        assertEquals(ChunkErrorType.TIMEOUT, response.getErrorType());
        assertEquals("Connection timed out", response.getErrorMessage());
        assertEquals(analysisId, response.getAnalysisId());
        assertEquals(chunkId, response.getAnalysisChunkId());
        assertNotNull(response.getCommentSentiments());
        assertTrue(response.getCommentSentiments().isEmpty());
    }

    @Test
    void successConstructor_doesNotSetErrorFlag() {
        SentimentAnalysisChunkResponse response = new SentimentAnalysisChunkResponse(
                UUID.randomUUID(), UUID.randomUUID(), java.util.List.of(), 10, 5);

        assertFalse(response.isError());
        assertNull(response.getErrorType());
        assertNull(response.getErrorMessage());
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

```
mvn test -pl common -Dtest=SentimentAnalysisChunkResponseTest
```

Expected: compile error — `isError()`, `getErrorType()`, `getErrorMessage()`, and `error()` don't exist yet.

- [ ] **Step 3: Add error fields and factory method to SentimentAnalysisChunkResponse**

Add to `SentimentAnalysisChunkResponse.java` (after the existing fields and before the no-arg constructor):

```java
import java.util.Collections;

// --- new fields ---
private boolean error;
private ChunkErrorType errorType;
private String errorMessage;

// --- new static factory ---
public static SentimentAnalysisChunkResponse error(
        UUID analysisId, UUID analysisChunkId,
        ChunkErrorType errorType, String errorMessage) {
    SentimentAnalysisChunkResponse r = new SentimentAnalysisChunkResponse();
    r.setAnalysisId(analysisId);
    r.setAnalysisChunkId(analysisChunkId);
    r.setError(true);
    r.setErrorType(errorType);
    r.setErrorMessage(errorMessage);
    r.setCommentSentiments(Collections.emptyList());
    return r;
}

// --- new getters/setters ---
public boolean isError() { return error; }
public void setError(boolean error) { this.error = error; }
public ChunkErrorType getErrorType() { return errorType; }
public void setErrorType(ChunkErrorType errorType) { this.errorType = errorType; }
public String getErrorMessage() { return errorMessage; }
public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
```

- [ ] **Step 4: Run test to verify it passes**

```
mvn test -pl common -Dtest=SentimentAnalysisChunkResponseTest
```

Expected: `BUILD SUCCESS`, 2 tests pass.

- [ ] **Step 5: Commit**

```
git add common/src/main/java/common/model/analysisrequest/SentimentAnalysisChunkResponse.java
git add common/src/test/java/common/model/analysisrequest/SentimentAnalysisChunkResponseTest.java
git commit -m "feat(common): add error fields and factory method to SentimentAnalysisChunkResponse"
```

---

## Task 3: `myAppHandler` — ChunkTrackingInfo model

**Files:**
- Create: `myAppHandler/src/main/java/com/acme/model/comment/ChunkTrackingInfo.java`

- [ ] **Step 1: Create ChunkTrackingInfo**

```java
package com.acme.model.comment;

import java.time.Instant;

public class ChunkTrackingInfo {
    private int pageNumber;
    private Instant sentAt;
    private int retryCount;

    public ChunkTrackingInfo() {}

    public ChunkTrackingInfo(int pageNumber, Instant sentAt, int retryCount) {
        this.pageNumber = pageNumber;
        this.sentAt = sentAt;
        this.retryCount = retryCount;
    }

    public int getPageNumber() { return pageNumber; }
    public void setPageNumber(int pageNumber) { this.pageNumber = pageNumber; }
    public Instant getSentAt() { return sentAt; }
    public void setSentAt(Instant sentAt) { this.sentAt = sentAt; }
    public int getRetryCount() { return retryCount; }
    public void setRetryCount(int retryCount) { this.retryCount = retryCount; }
}
```

- [ ] **Step 2: Compile**

```
mvn compile -pl myAppHandler -Dfrontend.skip=true
```

Expected: `BUILD SUCCESS`

- [ ] **Step 3: Commit**

```
git add myAppHandler/src/main/java/com/acme/model/comment/ChunkTrackingInfo.java
git commit -m "feat(myAppHandler): add ChunkTrackingInfo model for per-chunk tracking"
```

---

## Task 4: `myAppHandler` — Migrate CommentSentimentSummary to chunkTracking map

**Files:**
- Modify: `myAppHandler/src/main/java/com/acme/model/comment/CommentSentimentSummary.java`

- [ ] **Step 1: Replace processingChunkIds with chunkTracking**

In `CommentSentimentSummary.java`:

1. Remove the field:
```java
private Set<UUID> processingChunkIds;
```

2. Add the replacement field (after `pageSize`):
```java
private Map<UUID, ChunkTrackingInfo> chunkTracking;
```

3. Remove `getProcessingChunkIds()` and `setProcessingChunkIds(Set<UUID> processingChunkIds)`.

4. Add in their place:
```java
public Map<UUID, ChunkTrackingInfo> getChunkTracking() { return chunkTracking; }
public void setChunkTracking(Map<UUID, ChunkTrackingInfo> chunkTracking) { this.chunkTracking = chunkTracking; }
```

5. Update the import section — remove `java.util.Set`, add `java.util.Map` (it is likely already imported).

- [ ] **Step 2: Compile and check for broken usages**

```
mvn compile -pl myAppHandler -Dfrontend.skip=true
```

Expected: compile errors in `SentimentHandlingService.java` referencing `processingChunkIds` — this is expected and will be fixed in the next task.

- [ ] **Step 3: Commit (with compilation errors expected)**

```
git add myAppHandler/src/main/java/com/acme/model/comment/CommentSentimentSummary.java
git commit -m "feat(myAppHandler): replace processingChunkIds with chunkTracking map in CommentSentimentSummary"
```

---

## Task 5: `myAppHandler` — Update SentimentHandlingService

This is the main task. It fixes the compile errors from Task 4 and adds all retry/drop/stop logic.

**Files:**
- Modify: `myAppHandler/src/main/java/com/acme/services/SentimentHandlingService.java`
- Modify: `myAppHandler/src/main/resources/application.yml`

- [ ] **Step 1: Add config to application.yml**

Add the following block to the end of `myAppHandler/src/main/resources/application.yml`:

```yaml
analysis:
  chunk:
    max-retries: 3
```

- [ ] **Step 2: Rewrite SentimentHandlingService**

Replace the entire content of `SentimentHandlingService.java` with:

```java
package com.acme.services;

import com.acme.model.comment.*;
import com.acme.services.persistence.AnalysisResultPersistence;
import com.acme.services.persistence.AnalysisSummaryPersistence;
import com.acme.services.persistence.CommentsPersistence;
import common.model.analysisrequest.*;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Pageable;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.slf4j.LoggerFactory.getLogger;

@Service
public class SentimentHandlingService {
    private final Logger logger = getLogger(SentimentHandlingService.class);
    private static final int DEFAULT_PAGE_SIZE = 10;
    private static final int PARALLEL_CHUNKS_COUNT = 2;
    private static final int MAX_COMMENT_TEXT_LENGTH = 300;

    private final ConcurrentHashMap<UUID, CommentSentimentSummary> sentimentWorkerTrackMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Object> analysisLocks = new ConcurrentHashMap<>();
    private final AtomicBoolean quotaExceeded = new AtomicBoolean(false);

    @Value("${jms.queues.analysis-request}")
    private String analysisRequestQueue;

    @Value("${analysis.chunk.max-retries:3}")
    private int maxRetries;

    private final AnalysisSummaryPersistence analysisSummaryPersistence;
    private final CommentsPersistence commentsPersistence;
    private final AnalysisResultPersistence analysisResultPersistence;
    private final JmsTemplate jmsTemplate;

    public SentimentHandlingService(AnalysisSummaryPersistence analysisSummaryPersistence,
                                    CommentsPersistence commentsPersistence,
                                    AnalysisResultPersistence analysisResultPersistence,
                                    JmsTemplate jmsTemplate) {
        this.analysisSummaryPersistence = analysisSummaryPersistence;
        this.commentsPersistence = commentsPersistence;
        this.analysisResultPersistence = analysisResultPersistence;
        this.jmsTemplate = jmsTemplate;
    }

    public CommentSentimentSummary getOngoingSentimentAnalysis(String videoId, UUID analysisId) {
        logger.info("Fetching ongoing sentiment analysis for videoId: {}, analysisId: {}", videoId, analysisId);
        CommentSentimentSummary trackedSummary = sentimentWorkerTrackMap.get(analysisId);
        if (trackedSummary != null) {
            return trackedSummary;
        }
        VideoCommentsSummary commentsAnalysisSummary = analysisSummaryPersistence.getCommentsAnalysisSummary(videoId);
        if (commentsAnalysisSummary != null) {
            return commentsAnalysisSummary.getSentimentAnalysisStatusMap().get(analysisId);
        }
        return new CommentSentimentSummary(videoId, analysisId, AnalysisStatus.IN_PROGRESS);
    }

    public UUID handleVideoSentimentAnalysisReq(SentimentAnalysisRequest sentimentAnalysisRequest) {
        if (quotaExceeded.get()) {
            logger.warn("Rejecting new analysis — OpenAI quota exceeded");
            return null;
        }

        String videoId = sentimentAnalysisRequest.getVideoId();
        String sentimentObject = sentimentAnalysisRequest.getAnalysisObject();
        UUID analysisId = UUID.randomUUID();
        sentimentAnalysisRequest.setAnalysisId(analysisId);

        VideoCommentsSummary commentsAnalysisSummary = analysisSummaryPersistence.getCommentsAnalysisSummary(videoId);
        if (commentsAnalysisSummary == null) {
            logger.error("No comments summary found for videoId: {}", videoId);
            return null;
        }
        if (commentsAnalysisSummary.getTotalComments() == 0) {
            logger.error("No comments found for videoId: {}", videoId);
            return null;
        }

        Map<UUID, CommentSentimentSummary> sentimentAnalysisStatusMap = commentsAnalysisSummary.getSentimentAnalysisStatusMap();
        Set<String> existingSentimentObjects = sentimentAnalysisStatusMap.values().stream()
                .map(CommentSentimentSummary::getSentimentObject)
                .collect(Collectors.toSet());
        if (existingSentimentObjects.contains(sentimentObject)) {
            logger.warn("Sentiment analysis for object '{}' already exists for videoId: {}", sentimentObject, videoId);
            return null;
        }

        String videoTitle = commentsAnalysisSummary.getVideoTitle();
        String moreInfo = sentimentAnalysisRequest.getMoreInfo();
        if (moreInfo == null || moreInfo.isBlank()) {
            String description = commentsAnalysisSummary.getDescription();
            if (description != null && !description.isBlank()) {
                moreInfo = description.length() > 100 ? description.substring(0, 100) : description;
            }
        }
        sentimentAnalysisRequest.setMoreInfo(moreInfo);

        int totalCommentsForVideo = commentsAnalysisSummary.getTotalComments();
        int totalCommentsToAnalyze = Math.min(sentimentAnalysisRequest.getTotalCommentsToAnalyze(), totalCommentsForVideo);
        int chunksNeeded = (int) Math.ceil((double) totalCommentsToAnalyze / DEFAULT_PAGE_SIZE);
        int chunksToProcess = Math.min(chunksNeeded, PARALLEL_CHUNKS_COUNT);

        Map<UUID, ChunkTrackingInfo> chunkTracking = new HashMap<>();

        for (int i = 0; i < chunksToProcess; i++) {
            List<CommentToAnalyze> commentsPage = extractCommentsPage(videoId, i, DEFAULT_PAGE_SIZE);
            UUID analysisChunkId = UUID.randomUUID();
            SentimentAnalysisChunkRequest analysisChunkRequest = new SentimentAnalysisChunkRequest(
                    analysisId, videoId, videoTitle, sentimentObject, moreInfo,
                    totalCommentsToAnalyze, analysisChunkId, commentsPage, DEFAULT_PAGE_SIZE, i);
            callAiWorkerForChunkAnalysis(analysisChunkRequest);
            chunkTracking.put(analysisChunkId, new ChunkTrackingInfo(i, Instant.now(), 0));
        }

        logger.info("@@@ Sentiment analysis request created for videoId: {}, analysisId: {}, chunks: {}",
                videoId, analysisId, chunkTracking.size());

        CommentSentimentSummary commentSentimentSummary =
                new CommentSentimentSummary(videoId, analysisId, videoTitle, sentimentObject, moreInfo);
        commentSentimentSummary.setAnalysisStatus(AnalysisStatus.IN_PROGRESS);
        commentSentimentSummary.setTotalCommentsToAnalyze(totalCommentsToAnalyze);
        commentSentimentSummary.setChunkTracking(chunkTracking);
        commentSentimentSummary.setCurrentPage(chunksToProcess - 1);
        commentSentimentSummary.setPageSize(DEFAULT_PAGE_SIZE);

        analysisLocks.put(analysisId, new Object());
        sentimentWorkerTrackMap.put(analysisId, commentSentimentSummary);

        sentimentAnalysisStatusMap.put(analysisId, commentSentimentSummary);
        commentsAnalysisSummary.setSentimentAnalysisStatusMap(sentimentAnalysisStatusMap);
        analysisSummaryPersistence.updateAnalysisSummary(videoId, commentsAnalysisSummary);

        return analysisId;
    }

    public void handleChunkAnalysisResponse(SentimentAnalysisChunkResponse response) {
        UUID analysisId = response.getAnalysisId();
        Object lock = analysisLocks.get(analysisId);
        if (lock == null) {
            logger.error("No lock for analysis ID: {} — may have completed or been dropped", analysisId);
            return;
        }
        synchronized (lock) {
            handleChunkAnalysisResponseInternal(response);
        }
    }

    private void handleChunkAnalysisResponseInternal(SentimentAnalysisChunkResponse chunkAnalysisResponse) {
        UUID analysisId = chunkAnalysisResponse.getAnalysisId();
        CommentSentimentSummary commentSentimentSummary = sentimentWorkerTrackMap.get(analysisId);
        if (commentSentimentSummary == null) {
            logger.error("No analysis found for ID: {}", analysisId);
            return;
        }

        Map<UUID, ChunkTrackingInfo> chunkTracking = commentSentimentSummary.getChunkTracking();
        ChunkTrackingInfo trackingInfo = chunkTracking.remove(chunkAnalysisResponse.getAnalysisChunkId());
        if (trackingInfo == null) {
            logger.warn("Unexpected chunk ID: {} for analysis: {} — discarding",
                    chunkAnalysisResponse.getAnalysisChunkId(), analysisId);
            return;
        }

        if (chunkAnalysisResponse.isError()) {
            ChunkErrorType errorType = chunkAnalysisResponse.getErrorType();
            logger.warn("@@@ Chunk {} failed — errorType: {}, message: {}",
                    chunkAnalysisResponse.getAnalysisChunkId(), errorType, chunkAnalysisResponse.getErrorMessage());

            if (errorType == ChunkErrorType.BUDGET_EXCEEDED) {
                stopAllAnalyses();
            } else if (trackingInfo.getRetryCount() < maxRetries) {
                logger.info("Retrying chunk (attempt {}/{})", trackingInfo.getRetryCount() + 1, maxRetries);
                retryChunk(analysisId, trackingInfo);
            } else {
                logger.error("Max retries ({}) exceeded for analysis {}, dropping", maxRetries, analysisId);
                dropAnalysis(analysisId);
            }
            return;
        }

        List<CommentSentimentResult> commentSentimentResults = convertToAnalysisResultList(
                chunkAnalysisResponse.getCommentSentiments(),
                commentSentimentSummary.getVideoId(),
                commentSentimentSummary.getSentimentObject());

        analysisResultPersistence.saveCommentSentimentResult(commentSentimentResults);
        updateCommentSentimentCounts(commentSentimentSummary, commentSentimentResults);

        int newTotalAnalyzed = commentSentimentSummary.getTotalCommentsAnalyzed() + commentSentimentResults.size();
        commentSentimentSummary.setTotalCommentsAnalyzed(newTotalAnalyzed);
        commentSentimentSummary.setTotalInputTokens(
                commentSentimentSummary.getTotalInputTokens() + chunkAnalysisResponse.getInputTokens());
        commentSentimentSummary.setTotalOutputTokens(
                commentSentimentSummary.getTotalOutputTokens() + chunkAnalysisResponse.getOutputTokens());

        int totalCommentsToAnalyze = commentSentimentSummary.getTotalCommentsToAnalyze();
        int chunksInFlight = chunkTracking.size();
        int potentiallyProcessingComments = chunksInFlight * commentSentimentSummary.getPageSize();
        int estimatedTotal = newTotalAnalyzed + potentiallyProcessingComments;

        logger.info("@@@ Chunk processed. Total analyzed: {}/{}. In-flight: {}",
                newTotalAnalyzed, totalCommentsToAnalyze, chunksInFlight);

        if (newTotalAnalyzed < totalCommentsToAnalyze && estimatedTotal < totalCommentsToAnalyze) {
            int nextPageNumber = commentSentimentSummary.getCurrentPage() + 1;
            int remainingComments = totalCommentsToAnalyze - newTotalAnalyzed;
            int nextPageSize = Math.min(remainingComments, commentSentimentSummary.getPageSize());

            List<CommentToAnalyze> nextCommentsPage = extractCommentsPage(
                    commentSentimentSummary.getVideoId(), nextPageNumber, nextPageSize);

            if (!nextCommentsPage.isEmpty()) {
                UUID newChunkId = UUID.randomUUID();
                SentimentAnalysisChunkRequest nextChunkRequest = new SentimentAnalysisChunkRequest(
                        commentSentimentSummary.getAnalysisId(),
                        commentSentimentSummary.getVideoId(),
                        commentSentimentSummary.getVideoTitle(),
                        commentSentimentSummary.getSentimentObject(),
                        commentSentimentSummary.getMoreInfo(),
                        totalCommentsToAnalyze,
                        newChunkId,
                        nextCommentsPage,
                        commentSentimentSummary.getPageSize(),
                        nextPageNumber);

                callAiWorkerForChunkAnalysis(nextChunkRequest);
                chunkTracking.put(newChunkId, new ChunkTrackingInfo(nextPageNumber, Instant.now(), 0));
                commentSentimentSummary.setCurrentPage(nextPageNumber);
            }
        } else if (chunkTracking.isEmpty()) {
            logger.info("@@@ All chunks done for analysis {}: +{} -{} ~{} total={}",
                    analysisId,
                    commentSentimentSummary.getPositiveComments(),
                    commentSentimentSummary.getNegativeComments(),
                    commentSentimentSummary.getNeutralComments(),
                    commentSentimentSummary.getTotalCommentsAnalyzed());
            commentSentimentSummary.setCurrentPage(999);
            commentSentimentSummary.setChunkTracking(null);
            handleCompleteAnalysis(commentSentimentSummary);
        }
    }

    private void retryChunk(UUID analysisId, ChunkTrackingInfo existingInfo) {
        CommentSentimentSummary summary = sentimentWorkerTrackMap.get(analysisId);
        if (summary == null) return;

        List<CommentToAnalyze> commentsPage = extractCommentsPage(
                summary.getVideoId(), existingInfo.getPageNumber(), summary.getPageSize());
        if (commentsPage.isEmpty()) {
            logger.warn("No comments found for retry of page {} in analysis {}", existingInfo.getPageNumber(), analysisId);
            return;
        }

        UUID newChunkId = UUID.randomUUID();
        SentimentAnalysisChunkRequest retryRequest = new SentimentAnalysisChunkRequest(
                analysisId, summary.getVideoId(), summary.getVideoTitle(),
                summary.getSentimentObject(), summary.getMoreInfo(),
                summary.getTotalCommentsToAnalyze(), newChunkId,
                commentsPage, summary.getPageSize(), existingInfo.getPageNumber());

        callAiWorkerForChunkAnalysis(retryRequest);
        summary.getChunkTracking().put(
                newChunkId,
                new ChunkTrackingInfo(existingInfo.getPageNumber(), Instant.now(), existingInfo.getRetryCount() + 1));
    }

    void dropAnalysis(UUID analysisId) {
        CommentSentimentSummary summary = sentimentWorkerTrackMap.remove(analysisId);
        analysisLocks.remove(analysisId);
        if (summary == null) return;

        logger.warn("Dropping analysis {}", analysisId);
        summary.setAnalysisStatus(AnalysisStatus.FAILED);
        summary.setChunkTracking(null);

        VideoCommentsSummary commentsSummary = analysisSummaryPersistence.getCommentsAnalysisSummary(summary.getVideoId());
        if (commentsSummary != null) {
            commentsSummary.getSentimentAnalysisStatusMap().put(analysisId, summary);
            analysisSummaryPersistence.updateAnalysisSummary(summary.getVideoId(), commentsSummary);
        }
    }

    void stopAllAnalyses() {
        logger.error("Stopping ALL analyses — OpenAI budget exceeded");
        new HashSet<>(sentimentWorkerTrackMap.keySet()).forEach(this::dropAnalysis);
        quotaExceeded.set(true);
    }

    public void checkAndRetryStaleChunks(int staleThresholdSeconds) {
        Instant threshold = Instant.now().minusSeconds(staleThresholdSeconds);

        for (Map.Entry<UUID, CommentSentimentSummary> entry : sentimentWorkerTrackMap.entrySet()) {
            UUID analysisId = entry.getKey();
            Object lock = analysisLocks.get(analysisId);
            if (lock == null) continue;

            synchronized (lock) {
                CommentSentimentSummary summary = entry.getValue();
                Map<UUID, ChunkTrackingInfo> chunkTracking = summary.getChunkTracking();
                if (chunkTracking == null || chunkTracking.isEmpty()) continue;

                List<UUID> staleChunkIds = chunkTracking.entrySet().stream()
                        .filter(e -> e.getValue().getSentAt().isBefore(threshold))
                        .map(Map.Entry::getKey)
                        .toList();

                for (UUID staleChunkId : staleChunkIds) {
                    ChunkTrackingInfo staleInfo = chunkTracking.remove(staleChunkId);
                    if (staleInfo == null) continue;

                    logger.warn("@@@ Stale chunk detected: {} in analysis {}", staleChunkId, analysisId);

                    if (staleInfo.getRetryCount() >= maxRetries) {
                        logger.error("Max retries exceeded for stale chunk {}, dropping analysis {}", staleChunkId, analysisId);
                        dropAnalysis(analysisId);
                        break;
                    }
                    retryChunk(analysisId, staleInfo);
                }
            }
        }
    }

    private synchronized void updateCommentSentimentCounts(CommentSentimentSummary summary,
                                                            List<CommentSentimentResult> results) {
        int pos = summary.getPositiveComments();
        int neg = summary.getNegativeComments();
        int neu = summary.getNeutralComments();
        for (CommentSentimentResult r : results) {
            switch (r.getSentiment()) {
                case Sentiment.POSITIVE -> pos++;
                case Sentiment.NEGATIVE -> neg++;
                case Sentiment.NEUTRAL -> neu++;
            }
        }
        summary.setPositiveComments(pos);
        summary.setNegativeComments(neg);
        summary.setNeutralComments(neu);
    }

    private void handleCompleteAnalysis(CommentSentimentSummary commentSentimentSummary) {
        logger.info("@@@ Analysis complete for videoId: {} object: {}",
                commentSentimentSummary.getVideoId(), commentSentimentSummary.getSentimentObject());
        sentimentWorkerTrackMap.remove(commentSentimentSummary.getAnalysisId());
        analysisLocks.remove(commentSentimentSummary.getAnalysisId());
        commentSentimentSummary.setAnalysisStatus(AnalysisStatus.COMPLETED);
        VideoCommentsSummary commentsSummary = analysisSummaryPersistence
                .getCommentsAnalysisSummary(commentSentimentSummary.getVideoId());
        commentsSummary.getSentimentAnalysisStatusMap().put(commentSentimentSummary.getAnalysisId(), commentSentimentSummary);
        analysisSummaryPersistence.updateAnalysisSummary(commentSentimentSummary.getVideoId(), commentsSummary);
    }

    private List<CommentToAnalyze> extractCommentsPage(String videoId, int pageNumber, int pageSize) {
        Pageable pageable = Pageable.ofSize(pageSize).withPage(pageNumber);
        return commentsPersistence.getCommentsPageByVideoId(videoId, pageable).stream()
                .map(comment -> {
                    String text = comment.getTextDisplay();
                    if (text != null && text.length() > MAX_COMMENT_TEXT_LENGTH) {
                        text = text.substring(0, MAX_COMMENT_TEXT_LENGTH);
                    }
                    return new CommentToAnalyze(comment.getCommentId(), text,
                            comment.getLikeCount(), comment.getPublishedAt());
                })
                .toList();
    }

    private void callAiWorkerForChunkAnalysis(SentimentAnalysisChunkRequest analysisChunkRequest) {
        jmsTemplate.convertAndSend(analysisRequestQueue, analysisChunkRequest);
        logger.info("@@@ Sent chunk to AI Worker for videoId: {}", analysisChunkRequest.getVideoId());
    }

    private List<CommentSentimentResult> convertToAnalysisResultList(
            List<CommentToAnalyze> comments, String videoId, String sentimentObject) {
        return comments.stream()
                .map(cs -> new CommentSentimentResult(cs.getCommentId(), videoId, cs.getLikeCount(),
                        cs.getPublishedAt(), sentimentObject, cs.getSentiment(), cs.getSentimentReason()))
                .collect(Collectors.toList());
    }
}
```

- [ ] **Step 3: Compile**

```
mvn compile -pl common,myAppHandler -am -Dfrontend.skip=true
```

Expected: `BUILD SUCCESS`

- [ ] **Step 4: Commit**

```
git add myAppHandler/src/main/java/com/acme/services/SentimentHandlingService.java
git add myAppHandler/src/main/resources/application.yml
git commit -m "feat(myAppHandler): add error handling, retry/drop/stop logic and stale chunk detection"
```

---

## Task 6: `myAppHandler` — StaleChunkDetector + @EnableScheduling

**Files:**
- Create: `myAppHandler/src/main/java/com/acme/services/StaleChunkDetector.java`
- Modify: `myAppHandler/src/main/java/com/acme/configuration/AsyncConfig.java`
- Modify: `myAppHandler/src/main/resources/application.yml`

- [ ] **Step 1: Add @EnableScheduling to AsyncConfig**

In `AsyncConfig.java`, add the annotation to the class:

```java
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableAsync
@EnableScheduling
public class AsyncConfig {
    // ... existing content unchanged
}
```

- [ ] **Step 2: Add stale detection config to application.yml**

Extend the `analysis.chunk` block added in Task 5:

```yaml
analysis:
  chunk:
    max-retries: 3
    stale-threshold-seconds: 120
    stale-check-interval-ms: 30000
```

- [ ] **Step 3: Create StaleChunkDetector**

```java
package com.acme.services;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class StaleChunkDetector {

    private final Logger logger = LoggerFactory.getLogger(StaleChunkDetector.class);
    private final SentimentHandlingService sentimentHandlingService;

    @Value("${analysis.chunk.stale-threshold-seconds}")
    private int staleThresholdSeconds;

    public StaleChunkDetector(SentimentHandlingService sentimentHandlingService) {
        this.sentimentHandlingService = sentimentHandlingService;
    }

    @Scheduled(fixedDelayString = "${analysis.chunk.stale-check-interval-ms}")
    public void detectAndRetryStaleChunks() {
        logger.debug("Scanning for stale chunks (threshold: {}s)", staleThresholdSeconds);
        sentimentHandlingService.checkAndRetryStaleChunks(staleThresholdSeconds);
    }
}
```

- [ ] **Step 4: Compile**

```
mvn compile -pl myAppHandler -Dfrontend.skip=true
```

Expected: `BUILD SUCCESS`

- [ ] **Step 5: Commit**

```
git add myAppHandler/src/main/java/com/acme/services/StaleChunkDetector.java
git add myAppHandler/src/main/java/com/acme/configuration/AsyncConfig.java
git add myAppHandler/src/main/resources/application.yml
git commit -m "feat(myAppHandler): add StaleChunkDetector with scheduled stale chunk scanning"
```

---

## Task 7: `aiWorker` — Exception classification in SentimentAnalysisService

**Files:**
- Modify: `aiWorker/src/main/java/com/acme/services/SentimentAnalysisService.java`

- [ ] **Step 1: Write the failing tests**

Create `aiWorker/src/test/java/com/acme/services/SentimentAnalysisServiceTest.java`:

```java
package com.acme.services;

import com.fasterxml.jackson.core.JsonProcessingException;
import common.model.analysisrequest.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.net.SocketTimeoutException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SentimentAnalysisServiceTest {

    @Mock
    private ChatModel chatModel;

    @Mock
    private JmsTemplate jmsTemplate;

    @InjectMocks
    private SentimentAnalysisService service;

    private SentimentAnalysisChunkRequest request;

    @BeforeEach
    void setUp() throws Exception {
        // inject the prompt template resource via reflection
        var field = SentimentAnalysisService.class.getDeclaredField("sentimentAnalysisPrompt");
        field.setAccessible(true);
        field.set(service, new ClassPathResource("templates/comments-sentiment-analysis-prompt.st"));

        request = new SentimentAnalysisChunkRequest(
                UUID.randomUUID(), "videoId", "Video Title", "product", "more info",
                10, UUID.randomUUID(),
                List.of(new CommentToAnalyze("c1", "great product")),
                10, 0);
    }

    @Test
    void analyzeCommentsChunk_timeout_returnsTimeoutError() {
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new ResourceAccessException("timeout", new SocketTimeoutException("timed out")));

        SentimentAnalysisChunkResponse response = service.analyzeCommentsChunk(request);

        assertTrue(response.isError());
        assertEquals(ChunkErrorType.TIMEOUT, response.getErrorType());
    }

    @Test
    void analyzeCommentsChunk_rateLimited_returnsRateLimitedError() {
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(HttpClientErrorException.create(
                        org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,
                        "Too Many Requests", null, "rate limited".getBytes(), null));

        SentimentAnalysisChunkResponse response = service.analyzeCommentsChunk(request);

        assertTrue(response.isError());
        assertEquals(ChunkErrorType.RATE_LIMITED, response.getErrorType());
    }

    @Test
    void analyzeCommentsChunk_quotaExceeded_returnsBudgetExceededError() {
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(HttpClientErrorException.create(
                        org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,
                        "Too Many Requests", null, "insufficient_quota exceeded".getBytes(), null));

        SentimentAnalysisChunkResponse response = service.analyzeCommentsChunk(request);

        assertTrue(response.isError());
        assertEquals(ChunkErrorType.BUDGET_EXCEEDED, response.getErrorType());
    }

    @Test
    void analyzeCommentsChunk_badJson_returnsBadFormattingError() {
        ChatResponse mockResponse = mockChatResponse("not valid json at all {{{{");
        when(chatModel.call(any(Prompt.class))).thenReturn(mockResponse);

        SentimentAnalysisChunkResponse response = service.analyzeCommentsChunk(request);

        assertTrue(response.isError());
        assertEquals(ChunkErrorType.BAD_FORMATTING, response.getErrorType());
    }

    @Test
    void analyzeCommentsChunk_genericException_returnsGenericError() {
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new RuntimeException("unexpected"));

        SentimentAnalysisChunkResponse response = service.analyzeCommentsChunk(request);

        assertTrue(response.isError());
        assertEquals(ChunkErrorType.GENERIC, response.getErrorType());
    }

    @Test
    void communicateAnalysisResponseFromRequest_alwaysSendsResponse() {
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new RuntimeException("network error"));

        service.communicateAnalysisResponseFromRequest(request);

        verify(jmsTemplate, times(1)).convertAndSend(any(String.class), any(SentimentAnalysisChunkResponse.class));
    }

    private ChatResponse mockChatResponse(String content) {
        var output = mock(org.springframework.ai.chat.messages.AssistantMessage.class);
        when(output.getContent()).thenReturn(content);
        var generation = mock(Generation.class);
        when(generation.getOutput()).thenReturn(output);
        var metadata = mock(org.springframework.ai.chat.model.ChatResponseMetadata.class);
        when(metadata.getUsage()).thenReturn(null);
        var chatResponse = mock(ChatResponse.class);
        when(chatResponse.getResult()).thenReturn(generation);
        when(chatResponse.getMetadata()).thenReturn(metadata);
        return chatResponse;
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

```
mvn test -pl aiWorker -Dtest=SentimentAnalysisServiceTest
```

Expected: compile errors — `classifyException`, new error-returning paths don't exist yet.

- [ ] **Step 3: Update SentimentAnalysisService**

Replace the full content of `aiWorker/src/main/java/com/acme/services/SentimentAnalysisService.java`:

```java
package com.acme.services;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import common.model.analysisrequest.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class SentimentAnalysisService {

    private final Logger logger = LoggerFactory.getLogger(SentimentAnalysisService.class);
    private final ChatModel chatModel;
    private final JmsTemplate jmsTemplate;

    @Value("classpath:templates/comments-sentiment-analysis-prompt.st")
    private Resource sentimentAnalysisPrompt;

    @Value("${jms.queues.analysis-response}")
    private String analysisResponseQueue;

    public SentimentAnalysisService(ChatModel chatModel, JmsTemplate jmsTemplate) {
        this.chatModel = chatModel;
        this.jmsTemplate = jmsTemplate;
    }

    public void communicateAnalysisResponseFromRequest(SentimentAnalysisChunkRequest analysisRequest) {
        SentimentAnalysisChunkResponse response = analyzeCommentsChunk(analysisRequest);
        jmsTemplate.convertAndSend(analysisResponseQueue, response);
        if (response.isError()) {
            logger.error("Sent error response for chunk {}: {}", analysisRequest.getAnalysisChunkId(), response.getErrorType());
        } else {
            logger.info("Sentiment analysis completed for videoId: {}", analysisRequest.getVideoId());
        }
    }

    public SentimentAnalysisChunkResponse analyzeCommentsChunk(SentimentAnalysisChunkRequest analysisChunkRequest) {
        List<CommentToAnalyze> commentsToAnalyze = analysisChunkRequest.getComments();

        String allComments = commentsToAnalyze.stream()
                .map(c -> "\"" + c.getCommentId() + "\": \"" + c.getCommentText() + "\"")
                .reduce((c1, c2) -> c1 + "\n" + c2)
                .orElse("");

        String analysisObject = analysisChunkRequest.getAnalysisObject() != null
                ? analysisChunkRequest.getAnalysisObject() : "the content";
        String moreInfo = analysisChunkRequest.getMoreInfo() != null
                ? analysisChunkRequest.getMoreInfo() : "";
        String videoTitle = analysisChunkRequest.getVideoTitle() != null
                ? analysisChunkRequest.getVideoTitle() : "Unknown Video";

        PromptTemplate promptTemplate = new PromptTemplate(sentimentAnalysisPrompt);
        Prompt prompt = promptTemplate.create(Map.of(
                "object", analysisObject,
                "commentsNumber", commentsToAnalyze.size(),
                "moreInfo", moreInfo,
                "videoTitle", videoTitle,
                "comments", allComments));

        try {
            ChatResponse response = chatModel.call(prompt);
            Usage usage = response.getMetadata().getUsage();
            int inputTokens = usage != null ? usage.getPromptTokens().intValue() : 0;
            int outputTokens = usage != null ? usage.getGenerationTokens().intValue() : 0;
            String commentAnalysisListString = response.getResult().getOutput().getContent();

            ObjectMapper mapper = new ObjectMapper();
            List<CommentSentiment> sentiments = mapper.readValue(
                    commentAnalysisListString, new TypeReference<>() {});
            Map<String, CommentSentiment> sentimentMap = sentiments.stream()
                    .collect(Collectors.toMap(CommentSentiment::getCommentId, s -> s));

            for (CommentToAnalyze comment : commentsToAnalyze) {
                CommentSentiment cs = sentimentMap.get(comment.getCommentId());
                if (cs == null) {
                    logger.warn("No sentiment for commentId: {}", comment.getCommentId());
                } else {
                    comment.setSentiment(cs.getSentiment());
                    comment.setSentimentReason(cs.getSentimentReason());
                }
            }

            return new SentimentAnalysisChunkResponse(
                    analysisChunkRequest.getAnalysisId(),
                    analysisChunkRequest.getAnalysisChunkId(),
                    commentsToAnalyze,
                    inputTokens,
                    outputTokens);

        } catch (JsonProcessingException e) {
            logger.error("Bad JSON from LLM for chunk {}: {}", analysisChunkRequest.getAnalysisChunkId(), e.getMessage());
            return SentimentAnalysisChunkResponse.error(
                    analysisChunkRequest.getAnalysisId(),
                    analysisChunkRequest.getAnalysisChunkId(),
                    ChunkErrorType.BAD_FORMATTING,
                    e.getMessage());
        } catch (Exception e) {
            ChunkErrorType type = classifyException(e);
            logger.error("Error during AI call for chunk {} — type: {}: {}",
                    analysisChunkRequest.getAnalysisChunkId(), type, e.getMessage());
            return SentimentAnalysisChunkResponse.error(
                    analysisChunkRequest.getAnalysisId(),
                    analysisChunkRequest.getAnalysisChunkId(),
                    type,
                    e.getMessage());
        }
    }

    private ChunkErrorType classifyException(Exception e) {
        if (e instanceof ResourceAccessException) {
            return ChunkErrorType.TIMEOUT;
        }
        if (e instanceof HttpClientErrorException httpEx) {
            int status = httpEx.getStatusCode().value();
            if (status == 429) {
                String body = httpEx.getResponseBodyAsString();
                if (body.contains("quota") || body.contains("insufficient")) {
                    return ChunkErrorType.BUDGET_EXCEEDED;
                }
                return ChunkErrorType.RATE_LIMITED;
            }
            if (status == 402) {
                return ChunkErrorType.BUDGET_EXCEEDED;
            }
        }
        return ChunkErrorType.GENERIC;
    }
}
```

- [ ] **Step 4: Run tests to verify they pass**

```
mvn test -pl aiWorker -Dtest=SentimentAnalysisServiceTest
```

Expected: `BUILD SUCCESS`, 6 tests pass.

- [ ] **Step 5: Verify existing integration test still compiles (won't run without OPENAI_API_KEY)**

```
mvn test-compile -pl aiWorker
```

Expected: `BUILD SUCCESS`

- [ ] **Step 6: Commit**

```
git add aiWorker/src/main/java/com/acme/services/SentimentAnalysisService.java
git add aiWorker/src/test/java/com/acme/services/SentimentAnalysisServiceTest.java
git commit -m "feat(aiWorker): classify exceptions and always send error responses to JMS queue"
```

---

## Task 8: `myAppHandler` — Unit tests for SentimentHandlingService

**Files:**
- Create: `myAppHandler/src/test/java/com/acme/services/SentimentHandlingServiceTest.java`

- [ ] **Step 1: Create the test class**

```java
package com.acme.services;

import com.acme.model.comment.*;
import com.acme.services.persistence.AnalysisResultPersistence;
import com.acme.services.persistence.AnalysisSummaryPersistence;
import com.acme.services.persistence.CommentsPersistence;
import common.model.analysisrequest.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SentimentHandlingServiceTest {

    @Mock private AnalysisSummaryPersistence analysisSummaryPersistence;
    @Mock private CommentsPersistence commentsPersistence;
    @Mock private AnalysisResultPersistence analysisResultPersistence;
    @Mock private JmsTemplate jmsTemplate;

    @InjectMocks
    private SentimentHandlingService service;

    private UUID analysisId;
    private CommentSentimentSummary summary;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "maxRetries", 3);
        ReflectionTestUtils.setField(service, "analysisRequestQueue", "test-queue");

        analysisId = UUID.randomUUID();
        summary = buildSummary(analysisId, "video1");

        // inject the summary into the service's private maps
        Map<UUID, CommentSentimentSummary> trackMap = getTrackMap();
        trackMap.put(analysisId, summary);
        Map<UUID, Object> lockMap = getLockMap();
        lockMap.put(analysisId, new Object());
    }

    @Test
    void handleChunkAnalysisResponse_errorTimeout_retriesChunk() {
        UUID chunkId = firstChunkId();
        SentimentAnalysisChunkResponse errorResponse = SentimentAnalysisChunkResponse.error(
                analysisId, chunkId, ChunkErrorType.TIMEOUT, "timed out");

        when(commentsPersistence.getCommentsPageByVideoId(eq("video1"), any()))
                .thenReturn(List.of(buildComment("c1")));

        service.handleChunkAnalysisResponse(errorResponse);

        // old chunk removed, new chunk queued via JMS
        assertFalse(summary.getChunkTracking().containsKey(chunkId));
        verify(jmsTemplate, times(1)).convertAndSend(eq("test-queue"), any(SentimentAnalysisChunkRequest.class));
        // new entry has retryCount = 1
        ChunkTrackingInfo newInfo = summary.getChunkTracking().values().iterator().next();
        assertEquals(1, newInfo.getRetryCount());
    }

    @Test
    void handleChunkAnalysisResponse_errorAfterMaxRetries_dropsAnalysis() {
        UUID chunkId = firstChunkId();
        // set retryCount to maxRetries
        summary.getChunkTracking().get(chunkId).setRetryCount(3);

        SentimentAnalysisChunkResponse errorResponse = SentimentAnalysisChunkResponse.error(
                analysisId, chunkId, ChunkErrorType.GENERIC, "fail");

        service.handleChunkAnalysisResponse(errorResponse);

        // analysis marked FAILED and removed from tracking
        verify(analysisSummaryPersistence).updateAnalysisSummary(eq("video1"), any());
        assertEquals(AnalysisStatus.FAILED, summary.getAnalysisStatus());
        assertFalse(getTrackMap().containsKey(analysisId));
    }

    @Test
    void handleChunkAnalysisResponse_budgetExceeded_stopsAllAnalyses() {
        // add a second analysis
        UUID analysisId2 = UUID.randomUUID();
        CommentSentimentSummary summary2 = buildSummary(analysisId2, "video2");
        getTrackMap().put(analysisId2, summary2);
        getLockMap().put(analysisId2, new Object());

        UUID chunkId = firstChunkId();
        SentimentAnalysisChunkResponse errorResponse = SentimentAnalysisChunkResponse.error(
                analysisId, chunkId, ChunkErrorType.BUDGET_EXCEEDED, "quota gone");

        when(analysisSummaryPersistence.getCommentsAnalysisSummary(any())).thenReturn(
                new VideoCommentsSummary("job", "video1", "title", 5, new LinkedHashMap<>()));

        service.handleChunkAnalysisResponse(errorResponse);

        // both analyses removed from track map
        assertTrue(getTrackMap().isEmpty());
        // quotaExceeded flag set — new analysis request should be rejected
        assertNull(service.handleVideoSentimentAnalysisReq(new SentimentAnalysisRequest()));
    }

    @Test
    void handleChunkAnalysisResponse_duplicateChunkId_isDiscarded() {
        UUID unknownChunkId = UUID.randomUUID();
        SentimentAnalysisChunkResponse response = SentimentAnalysisChunkResponse.error(
                analysisId, unknownChunkId, ChunkErrorType.GENERIC, "late response");

        service.handleChunkAnalysisResponse(response);

        // nothing changed — no JMS, no persistence
        verifyNoInteractions(jmsTemplate, analysisResultPersistence, analysisSummaryPersistence);
    }

    @Test
    void checkAndRetryStaleChunks_staleChunk_retriesIt() {
        UUID chunkId = firstChunkId();
        // backdate sentAt so it's definitely stale
        summary.getChunkTracking().get(chunkId).setSentAt(Instant.now().minusSeconds(200));

        when(commentsPersistence.getCommentsPageByVideoId(eq("video1"), any()))
                .thenReturn(List.of(buildComment("c1")));

        service.checkAndRetryStaleChunks(120);

        // old chunk replaced with new one
        assertFalse(summary.getChunkTracking().containsKey(chunkId));
        verify(jmsTemplate, times(1)).convertAndSend(eq("test-queue"), any(SentimentAnalysisChunkRequest.class));
    }

    @Test
    void checkAndRetryStaleChunks_notStale_doesNothing() {
        // sentAt is fresh (default from buildSummary uses Instant.now())
        service.checkAndRetryStaleChunks(120);

        verifyNoInteractions(jmsTemplate);
    }

    // ---- helpers ----

    private CommentSentimentSummary buildSummary(UUID id, String videoId) {
        CommentSentimentSummary s = new CommentSentimentSummary(videoId, id, "title", "product", "info");
        s.setAnalysisStatus(AnalysisStatus.IN_PROGRESS);
        s.setTotalCommentsToAnalyze(10);
        s.setPageSize(10);
        s.setCurrentPage(0);
        Map<UUID, ChunkTrackingInfo> tracking = new HashMap<>();
        tracking.put(UUID.randomUUID(), new ChunkTrackingInfo(0, Instant.now(), 0));
        s.setChunkTracking(tracking);
        return s;
    }

    private UUID firstChunkId() {
        return summary.getChunkTracking().keySet().iterator().next();
    }

    private ConciseComment buildComment(String id) {
        ConciseComment c = new ConciseComment();
        c.setCommentId(id);
        c.setTextDisplay("some comment text");
        return c;
    }

    @SuppressWarnings("unchecked")
    private Map<UUID, CommentSentimentSummary> getTrackMap() {
        return (Map<UUID, CommentSentimentSummary>)
                ReflectionTestUtils.getField(service, "sentimentWorkerTrackMap");
    }

    @SuppressWarnings("unchecked")
    private Map<UUID, Object> getLockMap() {
        return (Map<UUID, Object>)
                ReflectionTestUtils.getField(service, "analysisLocks");
    }
}
```

- [ ] **Step 2: Run tests**

```
mvn test -pl myAppHandler -Dtest=SentimentHandlingServiceTest -Dfrontend.skip=true
```

Expected: `BUILD SUCCESS`, all 7 tests pass. Fix any compile errors (e.g., `ConciseComment` import from `com.acme.model.comment`).

- [ ] **Step 3: Commit**

```
git add myAppHandler/src/test/java/com/acme/services/SentimentHandlingServiceTest.java
git commit -m "test(myAppHandler): add unit tests for SentimentHandlingService retry/drop/stop logic"
```

---

## Task 9: `frontend` — Handle FAILED analysis status

**Files:**
- Modify: `frontend/src/components/videoStats/SentimentAnalysis.js`

- [ ] **Step 1: Stop polling on FAILED and render an error slot**

In `SentimentAnalysis.js`, make two changes:

**Change 1** — in `startPolling` (line ~161), extend the condition that stops polling:

```js
// before
if (summaryData.analysisStatus === "COMPLETED") {

// after
if (summaryData.analysisStatus === "COMPLETED" || summaryData.analysisStatus === "FAILED") {
```

**Change 2** — in the render block for each analysis slot (inside `analyses.map`), add a FAILED branch after the `isAnalyzing` check:

```jsx
{analysis.isAnalyzing ? (
    <div className="sentiment-analyzing-indicator">
        Analyzing <strong>"{analysis.word}"</strong>…
    </div>
) : analysis.sentimentSummary?.analysisStatus === "FAILED" ? (
    <div className="sentiment-analyzing-indicator" style={{ color: '#f44336' }}>
        Analysis failed for <strong>"{analysis.sentimentSummary.analysisObject || analysis.word}"</strong>.
        Please try again.
    </div>
) : analysis.sentimentSummary ? (
    // ... existing summary/chart block unchanged
```

- [ ] **Step 2: Also update `isAnyAnalyzing` so the "Add more" button re-enables after a failure**

The current check (line ~259) treats any non-COMPLETED status as "still analyzing":

```js
// before
(a.sentimentSummary && a.sentimentSummary.analysisStatus !== "COMPLETED")

// after
(a.sentimentSummary &&
    a.sentimentSummary.analysisStatus !== "COMPLETED" &&
    a.sentimentSummary.analysisStatus !== "FAILED")
```

- [ ] **Step 3: Verify in the browser**

Start the dev server:
```
cd frontend && npm run dev
```

Trigger a sentiment analysis request. To test the FAILED path without a real failure, temporarily mock the polling response in browser devtools Network tab — override the `sentimentOngoingAnalysis` response to return `{"analysisStatus":"FAILED","analysisObject":"test"}` and confirm:
- The progress bar disappears
- The red "Analysis failed" message appears
- The "AI sentiment analysis" button re-enables

- [ ] **Step 4: Commit**

```
git add frontend/src/components/videoStats/SentimentAnalysis.js
git commit -m "fix(frontend): stop polling and show error message on FAILED analysis status"
```

---

## Task 10: Full build verification

- [ ] **Step 1: Build the whole project**

```
mvn compile -pl common,aiWorker,myAppHandler -am -Dfrontend.skip=true
```

Expected: `BUILD SUCCESS`

- [ ] **Step 2: Run all unit tests**

```
mvn test -pl common,aiWorker,myAppHandler -am -Dfrontend.skip=true -Dskip.integration.tests=true
```

Expected: `BUILD SUCCESS`, all tests pass. The integration test `SentimentAnalysisServiceITest` is skipped because `OPENAI_API_KEY` env var is absent.

- [ ] **Step 3: Final commit**

```
git commit --allow-empty -m "chore: retry-policy implementation complete"
```