# Sentimentor — Architecture Talk Notes

> Talk-track for a senior SWE architecture interview. Each section has: what to **say**, what's **in the code** (so you can show it), and the **honest gaps / next steps** (the part that shows seniority).

---

## 1. System overview (≈3 min)

**One-liner:** "Sentimentor lets a user pick a YouTube video, or a search topic over a date range, and get LLM-based sentiment *toward a specific subject* (e.g. 'the iPhone camera') across hundreds of comments, plus a day-by-day trend."

### Components

```mermaid
flowchart LR
    UI[React + Vite SPA<br/>Google sign-in] -->|REST + JWT| H
    subgraph H[myAppHandler :8081 - orchestrator]
      API[Controllers + RateLimitFilter]
      SHS[SentimentHandlingService<br/>chunking + in-flight tracking]
      TAS[TrendAnalysisOrchestrationService<br/>@Async job runner]
    end
    H -->|commentThreads / search / videos| YT[(YouTube Data API v3)]
    H <--> M[(MongoDB)]
    H -->|sentiment.analysis.request| Q[[ActiveMQ Classic]]
    Q --> W[aiWorker :8082<br/>Spring AI]
    W -->|chat completion| OAI[(OpenAI)]
    W -->|sentiment.analysis.response| Q
    Q --> H
    P[Prometheus + Grafana] -.scrape.-> H & W & Q
```

| Piece | Tech | Responsibility |
|---|---|---|
| `frontend` | React, Vite, Chart.js | Search, video view, trend chart. Polls for progress. |
| `myAppHandler` | Java 21, Spring Boot 3.4 | API, auth (Google ID token → own JWT), YouTube ingestion, chunk orchestration, trend jobs, **sole writer to Mongo**. |
| `aiWorker` | Spring Boot + Spring AI 1.0.0-M5 | Stateless consumer: prompt template → OpenAI → JSON → reply message. Reports token usage. |
| `common` | Maven module | Message contracts (`SentimentAnalysisChunkRequest/Response`). |
| ActiveMQ | OpenWire, KahaDB | Decouples slow, rate-limited LLM work from the request path. |
| MongoDB | 4 main collections | `concise_comments`, `video_comments_summary`, `comment_sentiments`, `trend_analysis_jobs`. |

### Two flows

**Ad-hoc analysis**
1. `POST /api/sentiment/getRawVideoComments` → fetch comments from YouTube (50/page), compute top words, store. **Fetched once per video** — later requests hit Mongo (`RawCommentsService.getRawVideoComments`, double-checked lock per videoId).
2. `POST /api/sentiment/analyzeRequest` → returns an `analysisId` immediately.
3. `SentimentHandlingService` splits comments into **chunks of 10** (text truncated to 300 chars) and sends **at most 2 chunks in flight per analysis** — a sliding window.
4. aiWorker answers each chunk; on every response the handler persists results, updates counts, and sends the next chunk. When nothing is in flight and the target is reached → `COMPLETED`.
5. The UI polls `/sentimentOngoingAnalysis/{videoId}/{analysisId}`.

**Trend analysis**
1. `POST /api/trend/start` → creates `TrendAnalysisJob` (PENDING), returns `jobId`.
2. `@Async` on a bounded pool (`trendAnalysisExecutor`: 2 core / 5 max / 50 queue) walks each day: YouTube search for that day → videos with ≥100 comments → reuses the ad-hoc pipeline per video → aggregates daily pos/neg/neutral.
3. **Checkpoint after every day** (`daysCompleted` + `dailyResults` saved).

### Design choices worth saying out loud
- **Async messaging for the LLM step**: a chunk takes seconds and is rate-limited. A queue gives buffering, backpressure, and lets aiWorker scale on its own.
- **Sliding window of 2 chunks per analysis**: a 500-comment analysis can't take over the worker pool, so concurrent users get fair throughput, and it caps burst load on OpenAI.
- **Dedup at two levels**: comments per video fetched once (saves YouTube quota); the same `(video, sentimentObject)` isn't analyzed twice (saves OpenAI cost). Unique index `(commentId, sentimentObject)` on results.
- **Strategy pattern for persistence** (`*PersistInMongo` / `*PersistInMemory` by Spring profile) — fast tests without Mongo.
- **Late/duplicate responses ignored**: a response whose `analysisChunkId` isn't in the in-flight set is dropped.

---

## 2. Distributed-systems thinking — persistence, DLQ, retry (≈6 min)

Frame it as **current state → known failure modes → designed fix → trade-offs**. Being upfront about the gaps is a strength here.

### 2.1 What is durable vs. in-memory

| State | Where | Survives handler restart? |
|---|---|---|
| Comments, results, video summary | MongoDB | ✅ |
| Trend job progress | MongoDB, checkpointed per day | ✅ (but no auto-resume, see below) |
| Messages in queues | ActiveMQ KahaDB, `JmsTemplate` sends PERSISTENT by default | ✅ survives broker restart |
| **In-flight analysis tracking** (`sentimentWorkerTrackMap`, `analysisLocks`, running counts) | Handler JVM memory | ❌ (planned fix: Mongo journal, section 2.4) |
| Rate-limit buckets | Handler JVM memory | ❌ (resets, acceptable) |

The summary is persisted at **start** and at **completion** only. If the handler restarts mid-analysis, responses come back, hit `"No lock found for analysis ID"` and are dropped → the analysis stays `IN_PROGRESS` forever. Trend jobs keep their checkpoint, but the `@Async` thread is gone and nothing picks the job up again.

### 2.2 Delivery semantics today — and why there's no DLQ yet

- Both listener containers are `DefaultJmsListenerContainerFactory` with the default `AUTO_ACKNOWLEDGE`, not transacted. With Spring's DMLC that means **the message is acked before the listener runs**. In practice it's **at-most-once**: if the listener throws, or the worker dies mid-call, the message is gone.
- ActiveMQ Classic has a default `ActiveMQ.DLQ` plus a redelivery policy (6 redeliveries), but that only applies when a consumer **rolls back**. With auto-ack nothing ever rolls back, so the DLQ is effectively unused.
- aiWorker returns `null` on bad JSON and sends **no reply**. The handler waits forever because the chunk never leaves the in-flight set.

### 2.3 The designed retry policy (branch `retry-policy`, spec `docs/superpowers/specs/2026-06-15-openai-retry-fault-handling-design.md`)

> Say it plainly: "designed and planned, implementation is the next step." Don't present it as shipped.

**Principle: the worker classifies, the orchestrator decides.**

1. aiWorker **always replies**, with success or with `error=true` plus a `ChunkErrorType`:

   | Cause | Type | Handler decision |
   |---|---|---|
   | connect/read timeout | `TIMEOUT` | retry (≤ maxRetries=3), then FAIL the analysis |
   | HTTP 429 | `RATE_LIMITED` | retry, then FAIL |
   | unparseable LLM output | `BAD_FORMATTING` | retry, then FAIL |
   | other | `GENERIC` | retry, then FAIL |
   | 402 / "quota" | `BUDGET_EXCEEDED` | **global kill switch**: fail all running analyses, reject new ones |

2. Retry = **re-extract the same page, send it under a NEW `chunkId`**, carrying `retryCount+1`. The old id is removed, so a late reply to the old id is discarded by the existing guard. That's the idempotency mechanism.
3. **Stale-chunk detector** (`@Scheduled`, every 30s): any chunk in flight longer than 120s goes through the same retry path. This covers a crashed or hung worker, which can't send an error.
4. A shared retry cap across error and stale retries prevents infinite loops.

**Why not just `sessionTransacted=true` + broker redelivery + DLQ?** (expect this question)
- If the worker crashes *after* paying for the OpenAI call but *before* replying, broker redelivery calls OpenAI again. That's paid, rate-limited, and the second answer may differ. Retrying from the orchestrator with a timeout keeps **one decision maker** and keeps the policy in business terms (error type → action).
- Trade-off: retries now depend on the handler's in-memory state, so this design gets stronger once that state is externalized (section 3).

**Where a DLQ still belongs** (what I'd add):
- **Poison messages**: deserialization/conversion failures can never succeed, so park them in a per-queue DLQ (`individualDeadLetterStrategy` → `DLQ.sentiment.analysis.request`) instead of dropping them.
- **Parking lot after max retries**: publish the failed chunk with its error history to `sentiment.analysis.failed`, so ops can inspect and replay it after an OpenAI outage. Alert on its depth.
- **Unexpected exceptions in the response listener**: with the current auto-ack they're lost silently.

**Other retry layers to mention:**
- Spring AI ships its own `RetryTemplate` (`spring.ai.retry.*`): exponential backoff on transient errors (5xx/IO). By default **4xx, including 429, is non-transient and not retried** unless configured (`on-http-codes`). Long in-client backoff also holds a listener thread, so its total time should stay **below** the 120s stale threshold, or the stale detector fires a duplicate. (Check the defaults for M5 in `SpringAiRetryAutoConfiguration` before quoting exact numbers.)
- Add jitter to retries so many chunks don't retry in sync after a 429.

### 2.4 Crash recovery for a single handler: a Mongo journal (planned)

> Goal: keep chunk orchestration **in memory** for low latency (no extra hop per response), but make a handler restart **resume** interrupted analyses instead of leaving them `IN_PROGRESS` forever.

**What a journal is:** a durable record of *intent* and *completion*. Write "I started X" before doing X, and "X is done" when it finishes. After a crash, anything with a start but no end is work to resume. It's the same idea as a database write-ahead log or ActiveMQ's KahaDB journal, applied at the business level.

**Collection `analysis_journal`**: one document per analysis, written only twice in its lifetime.

```json
{ "_id": "<analysisId>", "videoId": "...", "sentimentObject": "...",
  "targetCount": 200, "status": "STARTED",
  "startedAt": "...", "completedAt": null, "recoveryCount": 0 }
```

`status` is one of `STARTED`, `COMPLETED` or `FAILED`.

| When | Journal write |
|---|---|
| `analyzeRequest` accepted, **before the first chunk is sent** | insert `STARTED` (intent before action) |
| Last response processed and the summary persisted | `$set status: COMPLETED` |
| Retries exhausted / budget exceeded | `$set status: FAILED` |

Chunk progress is **not** journaled. It can be derived from `comment_sentiments`, which is written on every response anyway, so the hot path gets **zero extra writes**.

**Startup sequence**
1. Create the JMS listener container factory with `autoStartup=false`, so no response is consumed before state is rebuilt.
2. On `ApplicationReadyEvent`, find journal docs with `status: STARTED`.
3. For each one:
   - Count the results already stored for that analysis.
   - Rebuild the in-memory tracking entry under the **same analysisId**, so the UI keeps polling the same id.
   - Recompute the next page.
   - This needs a **deterministic comment order** (e.g. sort by `commentId`), so that "page N" means the same comments after a restart.
4. Re-send the missing pages with **new chunkIds**.
   - Replies to pre-crash chunkIds still waiting in the response queue are dropped by the existing unknown-chunkId guard.
   - Any duplicate result is absorbed by an **idempotent upsert** on `(commentId, sentimentObject)`.
5. Call `jmsListenerEndpointRegistry.start()`, and normal processing resumes.
6. Trend jobs follow the same pattern: `RUNNING` jobs are resubmitted to the executor and continue from `daysCompleted`.

**Details that make it robust**
- Compute final counts by **aggregation over `comment_sentiments`** at completion, not from in-memory counters that died with the JVM.
- `$inc recoveryCount` on every recovery. Above a cap (e.g. 3), mark the analysis `FAILED`. This stops a poison analysis from crash-looping the service.
- Use conditional updates (`{_id, status: "STARTED"}` → `COMPLETED`), so a late duplicate can't flip a terminal state.

**Limits (say them out loud):**
- This works because there is **exactly one** handler.
  - With two instances, a `STARTED` doc doesn't tell you whether its owner is dead or just busy.
  - You'd need an owner id plus a heartbeat or lease. At that point shared state (section 3.2) is the cleaner answer.
- Recovery only happens on restart, so downtime is the time to detect the failure and restart: Docker `restart: unless-stopped` plus a healthcheck.

---

## 3. Scalability — scaling `myAppHandler` (≈6 min)

**Key message:** "aiWorker already scales horizontally: it's stateless with competing consumers. myAppHandler is **stateful**, so it can't simply be replicated. Here's what blocks that and how I'd remove it, in order."

### 3.1 Blockers if you run 2+ handler instances today

1. **Response affinity**: all instances listen on the same `sentiment.analysis.response` queue. A reply can land on an instance that doesn't hold that analysis in memory → `"No lock found"` → dropped.
2. **JVM-local locking**: `synchronized(analysisLocks.get(id))` only protects one JVM.
3. **Lost updates on the video summary**: `updateAnalysisSummary` reads the whole `VideoCommentsSummary`, replaces the embedded `sentimentAnalysisStatusMap`, and saves it back. Two analyses on the same video from two instances means last write wins.
4. **Trend jobs pinned to a thread**: each job holds a pool thread for its whole run (`Thread.sleep` polling, up to 5 minutes per video). A restart loses it, and the pool size caps throughput.
5. **Per-instance rate limiting**: Bucket4j buckets live in memory, so N instances allow N× the limit.
6. **YouTube quota is global**, but no single component tracks how much has been used.

### 3.2 Target design: API gateway + shared Redis state

```mermaid
flowchart LR
    UI[SPA] --> GW[API gateway / LB<br/>TLS, health checks, routing]
    GW --> H1[handler #1] & H2[handler #2] & H3[handler #N]
    H1 & H2 & H3 <--> R[(Redis<br/>in-flight state, leases,<br/>rate limits, pub/sub)]
    H1 & H2 & H3 <--> M[(MongoDB<br/>results + journal)]
    H1 & H2 & H3 -->|requests| Q[[ActiveMQ]]
    Q -->|responses, competing consumers| H1 & H2 & H3
    Q <--> W[aiWorker x K]
```

**Principle:**
- Handlers become **stateless**, so any instance can process any response.
- **Redis** holds the hot orchestration state. It's sub-millisecond, the same latency class as today's `ConcurrentHashMap`.
- **Mongo** stays the source of truth for results and the journal.

**Redis data model**

| Key | Type | Content |
|---|---|---|
| `analysis:{id}` | hash | status, nextPage, totalPages, targetCount, pos/neg/neutral counts |
| `analysis:{id}:inflight` | hash | chunkId → page, retryCount |
| `chunks:deadlines` | sorted set | member = chunkId, score = deadline (epoch ms) |
| `trend:{jobId}:lease` | string with TTL | owning instance id |
| `rl:{user}:{path}` | Bucket4j bucket | shared rate limits |
| `quota:youtube:{ptDay}` | counter | YouTube units used today |

**Response handling is one Lua script.** Redis runs a script atomically, with no other command in between:
1. `HDEL inflight chunkId`. If it returns 0, the reply is a duplicate or late, so drop it. This is the dedup check.
2. `ZREM` the deadline and `HINCRBY` the counts.
3. If pages remain: `HINCRBY nextPage`, register the new chunkId in `inflight` and `deadlines`, and return the page to send.
4. If nothing is in flight and the target is reached: set `COMPLETED` and return "finish". Java then persists the summary and marks the journal entry.

The whole read-check-write is one atomic step, so **no distributed lock is needed**. It replaces `synchronized(analysisLocks...)`.

**Intent before action:** register the chunk in Redis first, *then* send the JMS message.
- If the instance dies in between, the deadline expires and the sweeper resends the chunk.
- In the opposite order, a reply could arrive for a chunk that nobody recognizes.

**Why Redis and not only Mongo?** The Mongo-only alternative also works: one `analysis` document, updated with atomic `$pull`/`$inc` via `findAndModify`. It has fewer moving parts but puts a write on Mongo for every response. I chose Redis for the per-response hot path, and Redis is also needed anyway for shared rate limits, leases and pub/sub.

### 3.3 Walkthrough: handler #1 dies with analyses in flight

| What #1 was doing | What recovers it |
|---|---|
| Two chunks out at aiWorker | Replies land on the **shared response queue**. #2 or #3 consumes them, runs the Lua script and sends the next chunk. The analysis doesn't notice. |
| Registered a chunk in Redis, crashed before sending it | The deadline passes. The **stale sweeper**, a `@Scheduled` job on every instance, claims the chunk atomically: `ZREM` returns 1 for exactly one instance. It resends under a new chunkId. |
| Inside the response listener (message already auto-acked) | Same as above: the chunk stays in `inflight`, its deadline expires and the sweeper resends it. Results written before the crash are harmless thanks to the idempotent upsert. |
| Running a trend job | The job holds a **lease** (`SET trend:{id}:lease <instance> NX PX 30000`) renewed by a heartbeat. When the lease expires, another instance claims it and resumes from the Mongo checkpoint `daysCompleted`. |
| User watching progress | **Polling:** the next poll goes through the gateway to a live instance, which reads Redis. **SSE (if added):** the stream drops and `EventSource` auto-reconnects to another instance. That instance sends a snapshot, then subscribes to the Redis Pub/Sub channel `analysis:{id}`, where every instance publishes progress. |

- **Gateway role:** health checks take #1 out of rotation within seconds. HTTP calls that were in progress on #1 fail and the client retries them. GETs are idempotent, and `analyzeRequest` already dedups on `(video, sentimentObject)`.
- **Optional affinity:** `JMSXGroupID = analysisId` (ActiveMQ message groups) sends all replies of one analysis to one consumer, which reduces contention. When that consumer dies, the broker reassigns the group. Correctness must not depend on it.

**What if Redis is lost?**
- Treat Redis as a fast, **rebuildable** copy of in-flight state. AOF `everysec` limits loss to about one second.
- The Mongo journal from 2.4 is still written at start and completion. The same recovery routine rebuilds Redis from Mongo: `STARTED` journal entries plus the results already stored.
- **Redis for latency, Mongo for durability.** The journal is the bridge between the single-instance design and the scaled one.

### 3.4 Remaining steps

| Step | Change |
|---|---|
| Targeted updates | `$set: {"sentimentAnalysisStatusMap.<id>": ...}` instead of rewriting the whole summary document. Later, move analyses to their own collection (the summary doc grows without bound). |
| Trend jobs as messages | `trend.day` messages (jobId, day): any instance processes a day, writes the checkpoint and enqueues the next. Completion becomes event-driven instead of `Thread.sleep` polling. This replaces long-held threads and leases. |
| Shared rate limits and quota | Bucket4j with the Redis (Lettuce) backend. A YouTube quota counter in Redis (`INCRBY quota:youtube:{ptDay}`), see section 5. |
| Push instead of poll | SSE plus Redis Pub/Sub, as in the walkthrough above. |
| Split by responsibility (when load justifies it) | API/BFF, ingestion (YouTube fetcher), orchestrator, trend scheduler. Serve the SPA from a CDN instead of the handler JAR. |

**What's already scale-friendly:** JWT auth means no server sessions, so a round-robin load balancer works; Mongo is the single source of truth; messages are JSON with a shared contract module.

**Scaling signals:** scale aiWorker on `activemq_queue_size{queue="sentiment.analysis.request"}` (KEDA/HPA). Scale the handler on CPU/latency of `http_server_requests`. Remember the real ceiling is **external quota** (OpenAI TPM, YouTube units/day), not CPU. Adding workers past the TPM limit only produces more 429s.

**Data layer:** indexes already exist on `videoId`, `commentId`, `(commentId, sentimentObject)` unique. Next steps: replica set (needed for HA and transactions), then shard by `videoId` if comment volume grows.

---

## 4. Observability — what's collected and why (≈4 min)

Stack: **Spring Boot Actuator + Micrometer → `/actuator/prometheus`** on both services, the **JMX Prometheus exporter** for ActiveMQ (port 9404), Prometheus scraping every 10s, Grafana on :3001. Every metric carries an `application` tag.

*(Verified against the running services.)*

| Area | Metrics | Purpose / question it answers |
|---|---|---|
| **API (RED)** | `http_server_requests_seconds{uri,status,method}` | Rate, errors, p95 latency per endpoint. `status="429"` shows rate-limit hits; on the handler, 429 also means YouTube quota exhausted (`GlobalExceptionHandler`). |
| **LLM** (aiWorker, Spring AI observations) | `gen_ai_client_operation_seconds`, `gen_ai_client_token_usage_total{token_type}` | OpenAI latency, and **tokens = cost**. Also the input for tuning chunk size against the TPM limit. |
| **Outbound HTTP** (aiWorker) | `http_client_requests_seconds` | Status codes from OpenAI (429/5xx trend). |
| **Messaging** | `jms_message_publish_seconds` (both) · `activemq_queue_size`, `activemq_enqueue_count`, `activemq_dequeue_count`, `activemq_consumer_count` per queue | **Backlog/lag** (queue size growing means workers can't keep up), throughput (enqueue vs dequeue rate), liveness (`consumer_count == 0` means no worker is listening, so alert). |
| **Database** | `mongodb_driver_commands_seconds`, `mongodb_driver_pool_*`, `spring_data_repository_invocations_seconds` | Slow queries and pool exhaustion (`waitqueuesize`, `checkoutfailed`). |
| **Async jobs** | `executor_active_threads`, `executor_queued_tasks`, `executor_pool_*` | Trend executor saturation: queued tasks > 0 means jobs are waiting. |
| **Runtime** | `jvm_memory_*`, `jvm_gc_pause_seconds`, `jvm_threads_*`, `process_cpu_usage` | Capacity planning for a 4 GB box; GC pauses. |
| **Security filters** | `spring_security_filterchains_*` (incl. `RateLimitFilter`, `JwtAuthFilter`) | Auth overhead and failures. |
| **Logs as metrics** | `logback_events_total{level="error"}` | Cheap error-rate alarm. |
| **Business (in Mongo, not Prometheus)** | `totalInputTokens` / `totalOutputTokens` per analysis | Cost per analysis/user, so pricing and budget decisions are possible. |

### Gaps I'd close next (shows you know what "good" looks like)
- **No listener-side JMS metrics**: the custom `DefaultJmsListenerContainerFactory` is built by hand, so Boot's observation wiring isn't applied, and `jms_message_process_*` is missing. Fix: build the factory with `DefaultJmsListenerContainerFactoryConfigurer`, or set the `ObservationRegistry`.
- **Distributed tracing** across HTTP → JMS → OpenAI → JMS: Micrometer Tracing + OTLP. Boot 3 propagates `traceparent` through JMS headers. Put `analysisId`/`chunkId` in the MDC for log correlation.
- **Custom business metrics**: `chunks_sent/succeeded/failed/retried{errorType}`, `analysis_duration_seconds`, `analyses_in_flight` gauge, `youtube_quota_units_used_total{endpoint}`, `openai_rate_limited_total`.
- **Alerts / SLOs**: e.g. "95% of 200-comment analyses complete in < 2 min"; alert on consumer_count=0, DLQ depth > 0, request-queue age, YouTube units > 80%.

---

## 5. External limits — YouTube quota & OpenAI rate limits (≈4 min)

### 5.1 YouTube Data API v3

- Default **10,000 units/day per Google Cloud project**, reset at midnight Pacific Time.
- Cost per call: `search.list` = **100**, `commentThreads.list` = 1 (50 comments/page), `videos.list` = 1.
- **Search dominates the cost**: one search costs as much as fetching 5,000 comments.

**Cost model (the numbers to put on the whiteboard):**

| Operation | Units |
|---|---|
| UI search page (search + stats enrichment) | 101 |
| Fetch 500 comments for a video (10 pages + details) | 11, **then 0**, cached in Mongo |
| Trend job, per day | 101 + videosPerDay × (⌈comments/50⌉ + 1) |
| Trend job 7 days × 3 videos × 100 comments | 7 × (101 + 3×3) = **770** |
| Trend job at max settings (30 days × 10 videos × 500) | 30 × (101 + 10×11) = **6,330**, i.e. 63% of the daily quota |

**What the code does today**
- Comments fetched once per video and reused (`RawCommentsService` + per-video lock prevents two concurrent fetches of the same video).
- Per-user Bucket4j limits: analyze 4/min, comments 10/min, **trend start 2/min** (the most expensive call gets the strictest limit).
- Trend inputs bounded (daysBack ≤ 30, videosPerDay ≤ 10, commentsPerVideo ≤ 500).
- `search` maps HTTP 403 to `YouTubeQuotaExceededException`, which becomes HTTP 429 `quota_exceeded` for the UI.

**Gaps / next steps**
- A 403 is not always a quota error (also `commentsDisabled`, `forbidden`). Parse `error.errors[0].reason == "quotaExceeded"`.
- `commentThreads` doesn't check the status code: on 403 it returns `null`, and `processAndSaveVideoComments` then calls `.getComments()` on null and throws an NPE.
- **Quota budget service**: count units per call in Mongo/Redis, keyed by PT day. **Estimate a trend job's cost up front** with the formula above, and reject or queue it if it doesn't fit. Reserve headroom for interactive users.
- **Cache search results per (query, day)**: past days don't change, so repeated trend jobs on the same topic become almost free.
- Per-user daily budgets, not only per-minute buckets. Request a quota increase from Google for production.
- 🔒 The API key goes in the query string and the full URL is logged at INFO (`"comment threads url: {}"`). Mask it, or send it as the `X-Goog-Api-Key` header.

### 5.2 OpenAI rate limits

- Limits are per org/model/tier: **RPM** (requests/min), **TPM** (tokens/min), sometimes RPD, plus the **monthly spend budget**. Responses carry `x-ratelimit-remaining-requests/tokens` and `x-ratelimit-reset-*` headers.

**How the design keeps usage bounded**
- **Small, predictable requests**: 10 comments/chunk, each ≤ 300 chars, so every request is a few hundred tokens of comments plus the template. That keeps per-request TPM predictable.
- **Global concurrency is bounded by the queue**: max concurrent OpenAI calls = aiWorker instances × listener concurrency (`1-5`). The queue absorbs bursts instead of firing them at OpenAI, so the queue *is* the rate limiter.
- **Per-analysis window of 2** for fairness and burst control.
- **Cheap model by default** (`OPENAI_CHAT_MODEL`, default `gpt-5-nano` in `application.yml`) and **token usage recorded** per chunk and per analysis, plus `gen_ai_client_token_usage_total` for dashboards.
- Rate-limited analysis endpoints protect the budget from a single user.

**Designed handling** (retry spec): 429 → `RATE_LIMITED` → retry from the handler with the shared cap; 402/quota → `BUDGET_EXCEEDED` → **system-wide stop** (no point retrying, protects the budget).

**Next steps**
- **Client-side token bucket sized to TPM** (shared via Redis when there are several workers), so the system **paces before** it gets a 429. Read `x-ratelimit-remaining-*` to adjust dynamically.
- Honor `Retry-After` / reset headers plus jitter instead of fixed retries.
- **Circuit breaker** (Resilience4j) around the OpenAI call: after repeated 429s/5xx, stop consuming briefly (pause the listener container), so messages wait in the queue instead of burning retries.
- **Structured outputs / JSON schema** response format to remove most `BAD_FORMATTING` errors.
- Batch API for trend jobs (not latency-sensitive, ~50% cheaper, separate limits).
- Priority: interactive analyses on a higher-priority queue than trend batch work.

---

## 6. Platform evolution: when Kubernetes, when Kafka (≈3 min, or keep for Q&A)

**Framing:** "Each of these is the answer to a specific problem. I'd bring each in when that problem shows up, not before."

### 6.1 Kubernetes

**Today:**
- A single Hetzner VM running `docker-compose.prod.yml` (branch `chore/prod-docker-deploy`).
- It has healthchecks, restart policies, named volumes on a Hetzner Volume, memory limits, and Caddy for TLS.
- That's right for the current load, because the ceiling is YouTube and OpenAI quotas, not CPU.

**What justifies it.** One trigger alone usually isn't enough; two or three together are:
1. **More than one node**, for HA or capacity. A single box is a single point of failure.
2. **Autoscaling that pays off:**
   - aiWorker on queue depth (KEDA ActiveMQ scaler), and the handler on CPU/latency (HPA).
   - Only worth it once the OpenAI TPM limit is high enough that more workers actually mean more throughput.
3. **Zero-downtime rolling deploys** across instances, with readiness probes gating traffic.
4. **More services, teams or environments** (the split in 3.4, staging + prod). At that point standard deploys, config, secrets and service discovery pay for themselves.

**Order matters: Kubernetes doesn't make a stateful service scalable.** Do the Redis work (3.2) first. Otherwise you get N pods that drop each other's JMS replies.

**What it would look like:**
- **Deployments** for handler and aiWorker.
  - Readiness probe on `/actuator/health/readiness`, liveness on `/actuator/health/liveness`.
  - `preStop` plus graceful shutdown, so in-flight JMS work finishes.
- **KEDA** on the depth of `sentiment.analysis.request`, with **maxReplicas derived from OpenAI TPM**. Pods beyond the limit only buy more 429s.
- **PodDisruptionBudget** and resource requests/limits, using the same numbers as the compose memory limits.
- **Stateful parts managed, outside the cluster** at first: MongoDB Atlas, managed Redis, Amazon MQ. Otherwise ActiveMQ becomes a StatefulSet with a PVC: the cloud-volume model again. Running databases on Kubernetes is a discipline of its own.
- An **Ingress or Gateway API** replaces Caddy, with cert-manager for TLS.

**Middle steps before Kubernetes:**
- Two VMs behind a load balancer, still using compose.
- Or a managed container platform (Cloud Run, ECS/Fargate, Azure Container Apps): autoscaling and rolling deploys without operating a cluster.

**One-liner:** "Kubernetes when I need several nodes and autoscaling for a *stateless* handler, not before. The prerequisite is the Redis work, and the stateful pieces go to managed services."

### 6.2 Kafka vs. the current ActiveMQ

**Core difference:**
- ActiveMQ is a **work queue**. Each chunk is a *command* for exactly one worker, deleted once acked.
- Kafka is a **distributed log**. Messages are *events*, kept for the retention period, and every consumer group reads the whole stream at its own offset.

| | ActiveMQ (today) | Kafka |
|---|---|---|
| After consumption | Deleted on ack | Retained; consumers track an offset |
| Multiple consumers | Competing consumers share the work | Each consumer group reads everything independently (fan-out) |
| Replay | No | Rewind the offset |
| Parallelism | Any number of consumers | **Capped by the partition count** |
| Ack / retry / DLQ | Per message; redelivery policy and DLQ built in | Offset commit; retry topics + dead-letter topic built in the client (`@RetryableTopic`) |
| Slow message | Blocks only its own consumer | **Blocks its whole partition** (head-of-line) |
| Ops | One small container | A cluster (3+ brokers, KRaft), usually managed |

**How the current flow would map to Kafka:**
- Topics `analysis.requests` and `analysis.responses`, **keyed by analysisId**.
  - The key gives natural affinity: all replies for one analysis go to one handler instance.
  - On a rebalance, though, partitions move to another instance, which still needs the state. So Redis (3.2) is needed either way.
- **aiWorker is a poor fit:**
  - OpenAI calls take seconds, so one slow call stalls its partition.
  - Worker count is capped by the partition count, so you'd over-partition.
  - Kafka share groups (KIP-932, "queues for Kafka") address this, but they're new.
- **No exactly-once gain:** Kafka transactions don't cover the OpenAI call, so you'd still rely on chunkId dedup and idempotent upserts.

**When Kafka is justified:**
1. **Several independent consumers** of the same domain events: `CommentsFetched`, `ChunkAnalyzed`, `AnalysisCompleted` → analytics, search index, notifications, billing, data warehouse.
2. **Replay / reprocessing**, e.g. re-running sentiment on all stored comments with a better model, or rebuilding a read model after a bug.
3. **Streaming-scale ingestion**: continuous comments from thousands of channels instead of on-demand fetches.
4. **Stream processing**: rolling sentiment per topic per hour with Kafka Streams or Flink. That's a natural evolution of the trend feature.
5. **Event sourcing or CDC**, e.g. Debezium streaming Mongo changes to other systems.

**Why not now:** today's flow is a low-volume, point-to-point task queue capped by external quotas, with no replay requirement. Kafka would add a cluster to run, partition planning, hand-built retries and head-of-line blocking on slow LLM calls, with no benefit we'd use.

**Common end state is both:** a task queue (ActiveMQ / RabbitMQ / SQS) for "do this chunk" commands, and Kafka for domain events the rest of the platform subscribes to.

**One-liner:** "ActiveMQ is a work queue: per-message acks and built-in DLQs, which fit slow, rate-limited LLM tasks. I'd add Kafka when the system becomes event-driven: multiple consumers of the same events, replay with new models, or streaming-scale ingestion. Even then I'd keep the task queue for chunk work."

---

## 7. Likely interviewer questions — short answers

- **"What happens if aiWorker crashes mid-chunk?"** Today the chunk is lost (acked before processing) and the analysis hangs. In the designed version, the stale detector retries it after 120s with a new chunkId, and a late reply to the old id is ignored.
- **"Exactly-once?"** No. At-least-once *processing* with **idempotent application**: chunkId dedup plus the unique `(commentId, sentimentObject)` index. I'd make the result write an upsert so a duplicate is harmless rather than a `DuplicateKeyException`.
- **"What if the handler crashes mid-analysis?"**
  - Today the analysis hangs in `IN_PROGRESS`.
  - With one instance: the Mongo journal (2.4). On restart, `STARTED` entries are rebuilt from stored results and the missing pages are re-sent under the same analysisId.
  - With N instances: the survivors consume the replies from the shared queue, and the stale sweeper resends lost chunks (3.3).
- **"Why Redis for the in-flight state and not Mongo?"** Per-response latency, plus atomic Lua scripts instead of distributed locks. Redis is also needed for shared rate limits, leases and pub/sub. Mongo remains the durable record (results + journal), so Redis can be rebuilt from it.
- **"Why ActiveMQ and not Kafka?"** Work-queue semantics: competing consumers, per-message ack, DLQ, message groups. Low ops cost on one box, and no need for replay or event history. Kafka is for when the system becomes event-driven (6.2).
- **"When would you move to Kubernetes?"** When I need several nodes and autoscaling for a *stateless* handler, so after the Redis work. Until then, compose on one VM, or a managed container platform (6.1).
- **"Why not call OpenAI synchronously from the handler?"** Seconds of latency per call, external rate limits, and failure isolation. The queue gives buffering and backpressure, and the worker scales independently.
- **"Biggest weakness?"** Orchestration state in handler memory. It blocks crash recovery and horizontal scaling. The plan has two steps: a Mongo journal for single-instance recovery (2.4), then shared Redis state for scale-out (3.2).
- **"How would you test the failure paths?"** Unit tests on the decision table (the plan includes them), the in-memory persistence profile, Testcontainers for ActiveMQ/Mongo, WireMock for OpenAI 429/timeout/garbage JSON, and chaos testing by killing the worker mid-chunk.

---

## 8. Suggested flow for the talk (~25 min)

1. Demo (2 min): search → analyze → watch progress → trend chart.
2. Overview diagram + two flows (3 min).
3. "Where it can break": durability table, at-most-once, retry design (5 min).
4. Crash recovery with the Mongo journal: intent before action, restart sequence (3 min).
5. Scaling: gateway + Redis, Lua script, the "handler #1 dies" walkthrough (5 min).
6. Observability: live Grafana panel of queue size + tokens (2 min).
7. External limits: quota math on the whiteboard (2 min).
8. Evolution: when Kubernetes, when Kafka (2–3 min, or hold for Q&A).

**The thread through 4 → 5 → 8:** "single instance + journal → stateless handlers on Redis → *then* Kubernetes for nodes and autoscaling → Kafka only when events need multiple consumers or replay." Each step removes the blocker for the next.
