# Forward Trend Analysis — Design

Date: 2026-12-14
Status: Draft, awaiting approval

## Intent

Today a trend analysis only looks **back**: it walks the last N days, analyzes the
sentiment of comments on that day's videos toward a sentiment object, and finishes.

The user wants to **set up an analysis for the next N days and walk away**, then come
back on day 3, 4, 7, 10 and see the trend chart building up as each day is added.
Two entry points:

1. **Trend analysis form** — a "Days Forward" option, using the same
   Comments / Video and Videos / Day parameters.
2. **Trend analysis results** — a "Continue forward" control that keeps analyzing the
   same query + sentiment object for X more days on an existing job.

This is ongoing monitoring of real future days, **not** forecasting/prediction.

## Goals

- A job can cover past days, future days, or both, shown as one continuous chart.
- Forward days are processed automatically without the user keeping a page open.
- Every video analyzed for a day is **at least one day old** at analysis time (user requirement),
  so comment counts have had time to accumulate.
- Jobs survive backend restarts and redeploys (single Hetzner CX22 box, redeployed by Docker).
- Revisiting the results page shows what has been processed so far and what is still pending.

## Non-goals

- Predicting future sentiment.
- Notifications (email/push) when a day is added.
- Multiple myAppHandler instances / distributed locking. Deployment is a single instance.
- Per-job URLs / routing (the user picked "monitoring jobs pinned in the latest list" instead).
- Re-analyzing a day that was already processed.
- Changing backward-day timing: the "≥1 day old" rule applies to forward days only.

## Anti-goals (would be a failure even if it "works")

- Losing a 10-day monitoring job because of a restart, a redeploy, or one transient error.
- A forward day processed with videos less than a day old.
- The results page polling every 10 s for days.
- Burning the YouTube quota by retrying in a tight loop.

## Constraints (from the current code)

- `TrendAnalysisOrchestrationService.runTrendJob` runs on the `trendAnalysisExecutor`
  (core 2 / max 5 threads) and processes days sequentially via `processSingleDay(job, dayStart, dayEnd, dateLabel)`.
  Forward days reuse `processSingleDay`. It gains a failure signal (see "Failure handling"),
  and backward jobs ignore that signal, so their behavior doesn't change.
- No scheduling is enabled (`@EnableAsync` only; no `@EnableScheduling`, no `@Scheduled`).
- `TrendAnalysisJob` is a Mongo document saved with whole-document `save()`; there is no
  `@Version`, so concurrent writers overwrite each other.
- `processSingleDay` keeps only videos with ≥100 comments (`hasEnoughComments`).
- YouTube search costs 100 quota units per call; one call per job per day. `YouTubeQuotaExceededException` exists.
- Frontend `TrendAnalysisResult` polls `/api/trend/{jobId}` every 10 s until `COMPLETED`/`FAILED`.
  Its `STATUS_LABELS` uses `RUNNING`, but the backend sends `IN_PROGRESS` (pre-existing mismatch).
- `GET /api/trend/{jobId}` does not check that the job belongs to the caller (pre-existing).
- All dates are UTC, `yyyy-MM-dd` labels.

## Approaches considered

| | Approach | Trade-off |
|---|---|---|
| **A (chosen)** | Persist forward-schedule state on the job; an hourly `@Scheduled` task processes due days | All state is on the job (visible, restart-safe), no new infra. Up to ~1 h latency after a day becomes due, which is irrelevant at day granularity. |
| B | ActiveMQ scheduled (delayed) message per forward day | Exact timing, but requires enabling the broker scheduler, and pending work lives in broker storage rather than on the job — harder to see and repair. |
| C | Long-lived async thread sleeping until each day is due | Simplest code, but lost on every restart/redeploy and holds one of 2 core executor threads for up to N days. Ruled out. |

The user picked **A**.

## Design

### Day timing (the "at least one day old" rule)

Forward day **D** covers videos published in `[D 00:00, D+1 00:00)` UTC — the same window
as backward days. D becomes **due** once **D+2 00:00 UTC** has passed, so even a video
published at 23:59 on D is ≥24 h old.

Consequence the user accepted: the newest point on the chart trails today by ~2 days.
With 10 days forward starting today, the user sees ~1–2 points on day 3 and ~8 on day 10,
and the final day fills in 2 days after the window ends.

Forward days **start today (UTC)**, continuing seamlessly from backward days, which end
yesterday.

### Data model — `TrendAnalysisJob`

New fields:

- `int daysForward` — total forward days requested (sum of the initial value and any extensions).
- `String nextForwardDate` — `yyyy-MM-dd` of the next forward day to process; `null` when none pending.
- `String forwardEndDate` — `yyyy-MM-dd` of the last forward day (inclusive); `null` if no forward days.
- `int forwardDayAttempts` — failed attempts for `nextForwardDate`; reset to 0 on each successful day.
- `String backwardEndDate` — `yyyy-MM-dd` of the last backward day (yesterday at creation).
  Anchors restart recovery and extension; for old documents without it, derive it from `createDate`.
- `@Version Long version` — optimistic locking, so the scheduler and the extend endpoint can't silently overwrite each other.

`totalDays` becomes `daysBack + daysForward` and grows on extension. `daysCompleted` keeps
counting processed days of both kinds, so the existing progress math still works.

Existing documents have no new fields → `daysForward = 0`, `nextForwardDate = null`,
which behaves exactly as today. No migration.

`TrendAnalysisRequest` gains `int daysForward` (default 0). `TrendAnalysisJobDto` exposes
`daysForward`, `nextForwardDate`, `forwardEndDate`.

### Job status

Add `MONITORING` to `TrendJobStatus`.

```
PENDING → IN_PROGRESS (backward days) ─┬─ daysForward == 0 → COMPLETED
                                       └─ daysForward  > 0 → MONITORING
MONITORING → (last forward day processed) → COMPLETED
COMPLETED  → (extend) → MONITORING
any        → FAILED (only for backward-phase failures, as today)
```

`daysBack = 0` with `daysForward > 0` is valid: the job goes straight to `MONITORING`.
Validation: `daysBack` 0–30, `daysForward` 0–30, `daysBack + daysForward ≥ 1`.

### Scheduler

- Enable scheduling (`@EnableScheduling`) on a config class.
- New `ForwardTrendScheduler` (or a method on the orchestration service) with
  `@Scheduled(fixedDelay = 1h, initialDelay ≈ 1 min)`. The short initial delay means a restart
  catches up quickly.
- Each tick: load jobs with `jobStatus == MONITORING` and `nextForwardDate ≤ today − 2 days`.
  For each, process due days **in order, one at a time**, until the next day is not yet due
  or the window ends:
  1. `processSingleDay(job, D start, D+1 start, D)` → append to `dailyResults`, `daysCompleted++`.
  2. Advance `nextForwardDate` to D+1, reset `forwardDayAttempts`; if D == `forwardEndDate`,
     set `nextForwardDate = null` and status `COMPLETED`.
  3. Save after each day (with `@Version`, so a conflicting extend shows up as an
     `OptimisticLockingFailureException`; reload and retry that save once).
- Ticks run on Spring's default single scheduler thread, so ticks never overlap each other.
  The tick does the work inline on that thread rather than sending it to `trendAnalysisExecutor`,
  which keeps the processing strictly sequential.
- Repository query: add something like
  `findByJobStatusAndNextForwardDateLessThanEqual(TrendJobStatus, String)`. ISO date strings sort lexically.

### Failure handling for forward days

A monitoring job must not die from one bad day.

Today, transient errors are invisible: `GetYouTubeVideoSnippets.searchVideos` catches
`IOException` (network errors, 5xx) and returns `null`, and `processSingleDay` treats `null` as
"no videos found". Per-video exceptions and 5-minute analysis timeouts (`pollUntilComplete`
returning `null`) are also swallowed, so the day just comes out partial. For forward days, a
saved bad day is permanent, so these cases must count as failures:

- `processSingleDay` reports failures separately from "no videos". For example, it returns the
  day result plus a flag or count for "search failed" and "videos failed or timed out", or
  `searchVideos` stops mapping I/O errors to `null` and lets them propagate. The builder picks
  the mechanism. **Backward jobs keep their current behavior:** they ignore the signal and save
  the day as today.
- Forward day D is a **failed attempt** if the search failed, or if any selected video failed
  or timed out. Then `forwardDayAttempts++`, the day is **not** appended, save, and move on to
  the next job. On the retry, videos that already finished are cheap: the existing
  duplicate-analysis guard (`findExistingAnalysisId`) reuses their completed analysis.
- After **3** failed attempts, save whatever the last attempt produced (possibly partial or
  empty), log a warning, and advance. The job keeps going.
- `YouTubeQuotaExceededException` → stop the **whole tick** (later jobs would hit the quota
  too). It doesn't count as an attempt; it retries on the next tick.
- A genuine "search succeeded, 0 videos with ≥100 comments" is a valid empty day, not a failure.

### Restart recovery for the backward phase

A redeploy while a job is processing its past days would leave it `IN_PROGRESS` forever and
lose its forward days too. On application startup (`ApplicationReadyEvent`):

- Find all jobs with `jobStatus == IN_PROGRESS`. They were interrupted, because the app just started.
- For each, resume `runTrendJob` (async, as today) from the first backward day that isn't in
  `dailyResults` yet, using the same `today − daysBack … yesterday` window **based on the job's
  creation date** (`createDate`, UTC), not today's date. When the backward days finish, the job
  moves to `MONITORING` or `COMPLETED` as usual.
- `PENDING` jobs that never started are restarted the same way.

This also fixes the same gap for plain backward-only jobs. To support it, `runTrendJob` takes
its anchor date from the job (e.g. store `String backwardEndDate` = yesterday at creation)
instead of `LocalDate.now()`.

### Extend endpoint (results page "Continue forward")

`POST /api/trend/{jobId}/extend` with body `{ "days": N }`, where N is 1–30.

- Returns 404 if the job doesn't exist, and 403 if `job.userId != auth.getName()`.
- Allowed only when status is `MONITORING` or `COMPLETED`. Otherwise returns 409
  (`PENDING`/`IN_PROGRESS` are still running, and a `FAILED` job shouldn't be extended).
- **Where the new days start (user's decision):** let `lastCovered` be the last day the job
  covers: `forwardEndDate` if set, otherwise `backwardEndDate`, the last backward day.
  - If `lastCovered ≥ today − 2`, the new days start at `lastCovered + 1`, so there is no gap.
    This covers a monitoring job (whose `lastCovered` is in the future) and a job that only just
    completed, since a forward job completes 2 days after its last day.
  - Otherwise, the new days start **today**. The chart shows a gap between the old days and the
    new ones, and the old window is not backfilled. "7 more days" means the next 7 days.
- The new forward window is `[start, start + N − 1]`. Set `forwardEndDate` to its last day,
  `daysForward += N`, `totalDays += N`. If `nextForwardDate` is null, set it to `start`.
  Status becomes `MONITORING`.
- Because of a gap, forward days aren't always contiguous with earlier days. The chart and the
  "days" counts work from `dailyResults` and the window bounds, never by assuming contiguous
  dates (see the frontend section).
- Returns the updated `TrendAnalysisJobDto`.

### Frontend

**`TrendAnalysisForm`**
- Add a "Days Forward" number input (0–30, default 0) in the existing params row, next to "Days Back".
- Allow "Days Back" to be 0 (min becomes 0).
- Valid when query and object are filled in and `daysBack + daysForward ≥ 1`.
- The submit body includes `daysForward`.

**`TrendAnalysisResult`**
- `STATUS_LABELS`: add `IN_PROGRESS: "Running"` (fixes the existing mismatch) and `MONITORING: "Monitoring"`, plus a badge style.
- Polling: every 10 s only while `PENDING`/`IN_PROGRESS`. While `MONITORING`, fetch once on
  load, then refresh every 10 min; no polling once the job is `COMPLETED`/`FAILED`.
- When `MONITORING`, show a status line such as:
  *"Monitoring until Dec 23 · next update ~Dec 16 (adds Dec 14)"*.
  Compute it from `nextForwardDate` + 2 days.
- Meta: show "Days: 7 back + 10 forward" when `daysForward > 0`.
- **Chart spans the full window:** the x-axis is every date in `dailyResults` plus every
  not-yet-processed date from `nextForwardDate` to `forwardEndDate`. Pending dates have `null`
  values, so the user sees the window filling in (this is the "watch it build" experience). An
  extension gap (days that were never part of the job) is left out of the x-axis, or shown as
  null with `spanGaps: false`, so the line visibly breaks. The builder picks one.
- The daily table currently renders only for `COMPLETED`. It should also render for `MONITORING`
  and list processed days only.
- **Continue forward control**, visible when status is `COMPLETED` or `MONITORING`: a number input
  (1–30, default 7) and a "Continue forward" button. It calls the extend endpoint, replaces `job`
  with the response, and shows an inline error on failure.

**`LatestTrendAnalysis` cards: how the user gets back to a monitoring job (user's decision)**
- `GET /api/trend/latest` returns **all of the user's `MONITORING` jobs first** (newest first),
  then the 10 most recent other jobs, with no duplicates. A monitoring job never drops off the
  list, however many analyses the user starts meanwhile. A recently completed forward job is
  among the "10 most recent" only by its creation date. That's accepted.
- Repository: add `findByUserIdAndJobStatusOrderByCreateDateDesc(userId, MONITORING)` next to
  the existing `findTop10ByUserIdOrderByCreateDateDesc`, and merge the two in the controller.
- The "Days" stat shows `totalDays`, not `daysBack`.
- Show a small "Monitoring" marker on cards whose status is `MONITORING`.
- No per-job URL/routing (non-goal).

## Testing

- Backend unit tests (JUnit, like `WordCountServiceTest`):
  - due-date rule: D is due only when `today ≥ D+2`
  - status transitions, including a backward-only job, a forward-only job, a mixed job, and extending a `COMPLETED` job
  - extend start-date computation:
    - continuing from a monitoring job's `forwardEndDate`
    - continuing from a just-completed job (`lastCovered = today − 2`)
    - starting today for an old job (`lastCovered < today − 2`), including an old backward-only job
  - forward day failures:
    - search failure, video failure or timeout → not appended and retried; saved after 3 attempts
    - "0 qualifying videos" is a valid empty day
    - a quota exception doesn't count as an attempt
  - restart recovery: an `IN_PROGRESS` job resumes at the first missing backward day, anchored on `backwardEndDate`
  - latest list: monitoring jobs first, then the top 10 others, deduplicated
  - Inject a `Clock` so the date logic is testable.
- Frontend: a pure helper that builds the full-window date labels and the null-padded series, tested the way `wordsFrequency.test.mjs` is.
- Manual: start a forward-only job, set the clock or `nextForwardDate` in Mongo to a past date, and watch a tick process it.

## Left to the builder

- Class and method names, and whether the scheduler is a new class or lives on the orchestration service.
- Exact CSS and wording of the status line and the badge colors.
- Whether the 10-min `MONITORING` refresh uses the same interval mechanism or a separate effect.
- Logging detail.

## Decided by the user

- Approach A (persisted schedule + hourly check).
- Forward video must be ≥1 day old → day D processed after D+2 00:00 UTC.
- Monitoring jobs always shown first in the latest list; no per-job URLs.
- Extending an old job starts from today (gap); a recent/monitoring job continues without a gap.

## Calls I made (not discussed with the user)

- Forward days start today (UTC).
- Extensions append to the same job, not a new linked job.
- The ≥1-day-old rule applies to forward days only; backward-day timing is unchanged.
- Forward-day transient failures (search I/O error, video failure/timeout) are retried, not saved as empty/partial.
- Startup recovery resumes interrupted `IN_PROGRESS`/`PENDING` jobs (also fixes backward-only jobs).
- Tick every 1 h; 3 attempts before a day is saved as-is.
- 30-day cap per request and per extension (it matches the existing `daysBack` max).
- Ownership check on the new extend endpoint. The existing `GET /{jobId}` is left as is.
- The chart shows pending future dates as empty points.
