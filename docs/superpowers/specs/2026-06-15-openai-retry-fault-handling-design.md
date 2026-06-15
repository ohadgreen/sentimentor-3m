# OpenAI Retry & Fault Handling Design

**Date:** 2026-06-15
**Branch:** vite-migration
**Status:** Approved

---

## Context

The `aiWorker` service calls the OpenAI API (via Spring AI `ChatModel`) to classify sentiment for chunks of YouTube comments. Chunks are dispatched by `myAppHandler` via ActiveMQ JMS queues. Currently:

- If `chatModel.call()` throws, the exception propagates to the JMS listener unhandled.
- If JSON parsing fails, `null` is returned and no response is sent back.
- In both cases, `myAppHandler` waits forever — the chunk ID stays in `processingChunkIds` and the analysis never completes.
- If an `aiWorker` instance crashes while processing a chunk, the JMS message (already ACK'd at pickup) is gone and the chunk is silently lost.

---

## Goals

1. `aiWorker` classifies all failures by type and always sends a response back — success or error.
2. `myAppHandler` makes all retry/drop/stop decisions based on error type.
3. `myAppHandler` detects stale in-flight chunks (aiWorker crash/hang) and retries them using the same retry path.

---

## Out of Scope

- PARTIAL_COMPLETE analysis status (analyses are either COMPLETED or FAILED).
- Circuit breaker (can be layered on top later).
- JMS `SESSION_TRANSACTED` mode (avoided intentionally — see Section 4).

---

## Section 1 — Data Model Changes

### `common` module

**New enum `ChunkErrorType`:**

```java
public enum ChunkErrorType {
    TIMEOUT,
    RATE_LIMITED,
    BAD_FORMATTING,
    BUDGET_EXCEEDED,
    GENERIC
}
```

**`SentimentAnalysisChunkResponse` — new fields:**

```java
private boolean error;
private ChunkErrorType errorType;
private String errorMessage;
```

Existing constructor is used for success responses. A new static factory method covers error responses:

```java
public static SentimentAnalysisChunkResponse error(
    UUID analysisId, UUID analysisChunkId,
    ChunkErrorType errorType, String errorMessage)
```

### `myAppHandler` — `CommentSentimentSummary`

Replace `Set<UUID> processingChunkIds` with:

```java
Map<UUID, ChunkTrackingInfo> chunkTracking;
```

**New inner class `ChunkTrackingInfo`:**

```java
public class ChunkTrackingInfo {
    int pageNumber;   // used to re-extract comments on retry
    Instant sentAt;   // used for stale detection
    int retryCount;   // shared cap across error retries and stale retries
}
```

`processingChunkIds` is derivable as `chunkTracking.keySet()` — callers that currently use the set are updated to use the map keyed view. No other model changes needed.

---

## Section 2 — `aiWorker` Changes

### `SentimentAnalysisService`

`analyzeCommentsChunk` is refactored to return `SentimentAnalysisChunkResponse` (not nullable) in all paths:

**Exception classification (`classifyException`):**

| Exception | `ChunkErrorType` |
|---|---|
| `ResourceAccessException` (connect/read timeout) | `TIMEOUT` |
| `HttpClientErrorException` HTTP 429 | `RATE_LIMITED` |
| `HttpClientErrorException` HTTP 402 or message contains "quota" | `BUDGET_EXCEEDED` |
| `JsonProcessingException` | `BAD_FORMATTING` |
| Anything else | `GENERIC` |

**`analyzeCommentsChunk` structure:**

```
try {
    call chatModel
    parse JSON
    return success response
} catch (Exception e) {
    ChunkErrorType type = classifyException(e)
    return SentimentAnalysisChunkResponse.error(analysisId, chunkId, type, e.getMessage())
}
```

**`communicateAnalysisResponseFromRequest`:**

Always sends the response (success or error) to the JMS response queue. No null check needed after the refactor.

No retry logic in `aiWorker` — classification only.

---

## Section 3 — `myAppHandler` Decision Logic

### Decision table

| `errorType` | `retryCount < maxRetries` | `retryCount >= maxRetries` |
|---|---|---|
| `TIMEOUT` | retry chunk | drop analysis |
| `RATE_LIMITED` | retry chunk | drop analysis |
| `GENERIC` | retry chunk | drop analysis |
| `BAD_FORMATTING` | retry chunk | drop analysis |
| `BUDGET_EXCEEDED` | stop all analyses (system-wide) | stop all analyses |

`maxRetries` is configurable (default: 3). All error types share the same cap.

### New methods in `SentimentHandlingService`

**`retryChunk(UUID analysisId, UUID oldChunkId)`**
1. Read `ChunkTrackingInfo` for `oldChunkId` from `chunkTracking`.
2. Call `extractCommentsPage(videoId, pageNumber, pageSize)`.
3. Generate a new `UUID newChunkId`.
4. Build and send a new `SentimentAnalysisChunkRequest` to the JMS queue.
5. Remove `oldChunkId` from `chunkTracking`, insert `newChunkId` with `retryCount + 1` and fresh `sentAt`.

**`dropAnalysis(UUID analysisId)`**
1. Remove from `sentimentWorkerTrackMap` and `analysisLocks`.
2. Set `analysisStatus = FAILED` on the summary.
3. Persist the updated summary.

**`stopAllAnalyses()`**
1. Iterate `sentimentWorkerTrackMap`, call `dropAnalysis` on each entry.
2. Set `AtomicBoolean quotaExceeded = true` on the service.
3. `handleVideoSentimentAnalysisReq` checks this flag at the top and returns `null` immediately if set.

### `handleChunkAnalysisResponseInternal` — error path

After the existing duplicate-chunk guard:

```
if (chunkAnalysisResponse.isError()) {
    ChunkTrackingInfo info = chunkTracking.get(oldChunkId)
    if (errorType == BUDGET_EXCEEDED) {
        stopAllAnalyses()
    } else if (info.retryCount < maxRetries) {
        retryChunk(analysisId, oldChunkId)
    } else {
        dropAnalysis(analysisId)
    }
    return
}
```

---

## Section 4 — Stale Chunk Detection

### Why not `SESSION_TRANSACTED` JMS?

Switching to transacted sessions would cause the broker to redeliver a message if `aiWorker` crashes. But if the crash happens *after* the OpenAI call but *before* sending the JMS response, the message is redelivered and OpenAI is called a second time — wasting quota and potentially producing inconsistent results. Stale detection in `myAppHandler` is safer: only `myAppHandler` retries, and it generates a new chunk ID each time.

### `StaleChunkDetector` component

New `@Component` in `myAppHandler` with a `@Scheduled` method:

```
every staleCheckIntervalMs:
  for each (analysisId, summary) in sentimentWorkerTrackMap:
    for each (chunkId, info) in summary.chunkTracking:
      if now - info.sentAt > staleThresholdSeconds:
        retryChunk(analysisId, chunkId)   // same path as error retry
```

Stale retries consume the same `retryCount` cap as error retries.

If a stale chunk's aiWorker eventually recovers and sends a late response for the original chunk ID, `handleChunkAnalysisResponseInternal` will not find the old ID in `chunkTracking` (it was replaced by the retry) and will discard the response via the existing duplicate-chunk guard. This is correct — the retry's response will arrive separately.

### Configuration (`application.yml`)

```yaml
analysis:
  chunk:
    stale-threshold-seconds: 120
    max-retries: 3
    stale-check-interval-ms: 30000
```

---

## Component Interaction Summary

```
myAppHandler                      JMS queues              aiWorker
─────────────────────────────     ──────────────────      ──────────────────────
SentimentHandlingService          analysis-request   →    AnalysisRequestListener
  sendChunk() → records                                     → SentimentAnalysisService
    ChunkTrackingInfo                                           classifyException()
                                  analysis-response  ←        return success/error response
  handleChunkResponse()
    success → process results
    error   → retryChunk / dropAnalysis / stopAll

StaleChunkDetector (@Scheduled)
  scan chunkTracking for stale
    → retryChunk() (same path)
```