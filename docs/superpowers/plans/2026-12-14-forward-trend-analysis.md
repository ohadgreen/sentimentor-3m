# Forward Trend Analysis Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let a trend analysis keep tracking the same query + sentiment object for N future days (from the form, or by extending an existing job), processing each day automatically once its videos are ≥1 day old.

**Architecture:** Forward-schedule state lives on the `TrendAnalysisJob` Mongo document (new `MONITORING` status, `nextForwardDate`, `forwardEndDate`, …). An hourly `@Scheduled` tick processes due days using a day processor extracted from `TrendAnalysisOrchestrationService`. All the schedule rules are pure methods on the job and on a `TrendDateRules` helper, and are unit-tested with a fixed `Clock`. The frontend gets a pure series/status helper (tested with `node --test`), plus updates to the form, results page and latest-cards.

**Tech Stack:** Java 21, Spring Boot 3.4.0, Spring Data MongoDB, JUnit 5 + Mockito + AssertJ (spring-boot-starter-test); React 18, Vite 6, Chart.js 4 / react-chartjs-2.

**Spec:** `docs/superpowers/specs/2026-12-14-forward-trend-analysis-design.md`

## Global Constraints

- Branch: `feature/forward-trend-analysis`, created from `origin/main`. Commit the spec and this plan as the first commit.
- Maven is not on PATH on this machine. Use `MVN="/c/Users/ohad.green_novidea/.m2/wrapper/dists/apache-maven-3.9.9-bin/4nf9hui3q3djbarqar9g711ggc/apache-maven-3.9.9/bin/mvn.cmd"`, and always pass `-Dskip.npm -Dskip.installnodenpm` so `frontend-maven-plugin` doesn't rebuild the UI during backend tests.
- Backend test command shape: `"$MVN" -q test -pl myAppHandler -am -Dskip.npm -Dskip.installnodenpm -Dsurefire.failIfNoSpecifiedTests=false -Dtest=<Class>`.
- Frontend tests: `node --test src/utils/<file>.test.mjs`, run from `frontend/`. Build check: `npm run build`, run from `frontend/`.
- All dates are UTC. Persisted date fields are `String` in `yyyy-MM-dd`, and backend logic uses `LocalDate`. Never use `LocalDate.now()` without the injected `Clock`.
- Ranges: `daysBack` 0–30, `daysForward` 0–30, `daysBack + daysForward ≥ 1`, extension `days` 1–30. Invalid input → HTTP 400.
- Day D is **due** when `today ≥ D + 2 days`.
- Forward days start today. Extension start = `lastCovered + 1` if `lastCovered ≥ today − 2`, otherwise `today`.
- Max 3 attempts per forward day (`TrendDateRules.MAX_FORWARD_ATTEMPTS = 3`). `YouTubeQuotaExceededException` never counts as an attempt and ends the whole tick.
- Scheduler tick: `fixedDelay` 1 h (`trend.forward.tick-ms`, default `3600000`), initial delay 1 min (`trend.forward.initial-delay-ms`, default `60000`).
- Frontend polling: 10 s while `PENDING`/`IN_PROGRESS`, 10 min while `MONITORING`, none when `COMPLETED`/`FAILED`.
- **Spec deviation (builder's call, allowed by spec "Left to the builder"/review):** concurrency between the scheduler and the extend endpoint uses a per-job in-process lock (`TrendJobStore`) instead of `@Version`. Adding `@Version` to existing documents whose version is null risks Spring Data treating them as new (insert → duplicate key). The spec already rules out multi-instance deployment.

## Review Focus

1. **Legacy documents** without the new fields (`daysForward=0`, `backwardEndDate=null`, `nextForwardDate=null`) must still load, display, resume and extend correctly. `effectiveBackwardEndDate()` falls back to `createDate − 1 day`. Test: Task 1 `legacyJobDerivesBackwardEndFromCreateDate`.
2. **An extension lands while a forward day is being processed.** The result is applied against the freshly loaded job, so the new `forwardEndDate` isn't overwritten and the job doesn't complete early. Test: Task 1 `applyAfterExtensionKeepsMonitoring`.
3. **Forward-only job** (`daysBack = 0`) goes straight to `MONITORING` without processing anything, and the chart shows only pending dates. Tests: Task 3 `forwardOnlyJobGoesStraightToMonitoring`, Task 6 `pendingDatesAreNullPadded`.
4. **Browser east of UTC** (the user is in Israel): date labels must not shift by a day or skip one across DST. Test: Task 6 `labelsAreTimezoneIndependent`.
5. **Bad input / wrong state:** `0+0` days, 31 days, extending a `FAILED` or `IN_PROGRESS` job, extending someone else's job. Tests: Task 3 `startRejectsInvalidRanges`, Task 5 `extendRejects…`.

---

### Task 0: Branch

- [ ] **Step 1:** `git fetch origin && git switch -c feature/forward-trend-analysis origin/main`
- [ ] **Step 2:** Move the untracked spec and plan along (they're untracked, so they carry over). Then `git add docs/superpowers && git commit -m "docs: forward trend analysis spec and plan"`. Don't add `docs/interview` or `.claude/`.

---

### Task 1: Job model, date rules, DTO

**Files:**
- Modify: `myAppHandler/src/main/java/com/acme/model/trend/TrendJobStatus.java`
- Modify: `myAppHandler/src/main/java/com/acme/model/trend/TrendAnalysisRequest.java`
- Modify: `myAppHandler/src/main/java/com/acme/model/trend/TrendAnalysisJob.java`
- Modify: `myAppHandler/src/main/java/com/acme/model/trend/TrendAnalysisJobDto.java`
- Create: `myAppHandler/src/main/java/com/acme/model/trend/TrendDateRules.java`
- Create: `myAppHandler/src/main/java/com/acme/model/trend/DayOutcome.java`
- Test: `myAppHandler/src/test/java/com/acme/model/trend/TrendDateRulesTest.java`
- Test: `myAppHandler/src/test/java/com/acme/model/trend/TrendAnalysisJobTest.java`

**Interfaces:**
- Produces:
  - `TrendJobStatus.MONITORING` (added between `IN_PROGRESS` and `COMPLETED`)
  - `TrendAnalysisRequest`: `int getDaysForward()` / `setDaysForward(int)`
  - `public record DayOutcome(DailyTrendResult result, boolean failed)`
  - `final class TrendDateRules`:
    - `static final int MAX_DAYS = 30`
    - `static final int MAX_FORWARD_ATTEMPTS = 3`
    - `static boolean isDue(LocalDate day, LocalDate today)`
    - `static LocalDate extensionStart(LocalDate lastCovered, LocalDate today)`
  - `TrendAnalysisJob` new fields, each with a getter and setter:
    - `int daysForward`
    - `String nextForwardDate`
    - `String forwardEndDate`
    - `int forwardDayAttempts`
    - `String backwardEndDate`
  - `TrendAnalysisJob` constructor gains `int daysForward`, added as the last parameter.
  - `TrendAnalysisJob` new methods:
    - `void initSchedule(LocalDate today)`
    - `LocalDate effectiveBackwardEndDate()`
    - `void extendForward(int days, LocalDate today)`
    - `boolean applyForwardOutcome(LocalDate day, DayOutcome outcome)`
  - `TrendAnalysisJobDto` new getters: `getDaysForward()`, `getNextForwardDate()`, `getForwardEndDate()`

- [ ] **Step 1: Write the failing tests**

`TrendDateRulesTest`:
```java
@Test void dayIsDueOnlyTwoDaysLater() {
    LocalDate d = LocalDate.parse("2026-12-14");
    assertThat(TrendDateRules.isDue(d, LocalDate.parse("2026-12-15"))).isFalse();
    assertThat(TrendDateRules.isDue(d, LocalDate.parse("2026-12-16"))).isTrue();
    assertThat(TrendDateRules.isDue(d, LocalDate.parse("2026-12-20"))).isTrue();
}
@Test void extensionContinuesWhenLastCoveredIsRecentOrFuture() {
    LocalDate today = LocalDate.parse("2026-12-14");
    assertThat(TrendDateRules.extensionStart(LocalDate.parse("2026-12-12"), today)).isEqualTo("2026-12-13");
    assertThat(TrendDateRules.extensionStart(LocalDate.parse("2026-12-23"), today)).isEqualTo("2026-12-24");
}
@Test void extensionStartsTodayWhenLastCoveredIsOld() {
    LocalDate today = LocalDate.parse("2026-12-14");
    assertThat(TrendDateRules.extensionStart(LocalDate.parse("2026-12-11"), today)).isEqualTo(today);
}
```

`TrendAnalysisJobTest`:
- Use a helper `job(daysBack, daysForward)` that builds the job via the constructor with
  `("j1", "u1", "q", "obj", daysBack, 100, 1, daysForward)`.
- `TODAY = LocalDate.parse("2026-12-14")`.
- `ok(date)` builds a `DayOutcome(new DailyTrendResult(date), false)`.

```java
@Test void initScheduleForMixedJob() {
    var j = job(7, 10); j.initSchedule(TODAY);
    assertThat(j.getBackwardEndDate()).isEqualTo("2026-12-13");
    assertThat(j.getNextForwardDate()).isEqualTo("2026-12-14");
    assertThat(j.getForwardEndDate()).isEqualTo("2026-12-23");
    assertThat(j.getTotalDays()).isEqualTo(17);
}
@Test void initScheduleForBackwardOnlyJobHasNoForwardWindow() {
    var j = job(7, 0); j.initSchedule(TODAY);
    assertThat(j.getNextForwardDate()).isNull();
    assertThat(j.getForwardEndDate()).isNull();
}
@Test void legacyJobDerivesBackwardEndFromCreateDate() {
    var j = new TrendAnalysisJob(); j.setCreateDate(LocalDateTime.parse("2026-10-05T09:00:00"));
    assertThat(j.effectiveBackwardEndDate()).isEqualTo("2026-10-04");
}
@Test void applySuccessAppendsAndAdvances() {
    var j = job(0, 3); j.initSchedule(TODAY); j.setJobStatus(TrendJobStatus.MONITORING);
    assertThat(j.applyForwardOutcome(TODAY, ok("2026-12-14"))).isTrue();
    assertThat(j.getDailyResults()).extracting(DailyTrendResult::getDate).containsExactly("2026-12-14");
    assertThat(j.getNextForwardDate()).isEqualTo("2026-12-15");
    assertThat(j.getDaysCompleted()).isEqualTo(1);
}
@Test void applyLastDayCompletesJob() { /* job(0,1): apply TODAY → nextForwardDate null, status COMPLETED */ }
@Test void failedOutcomeIsRetriedThenSavedOnThirdAttempt() {
    // job(0,3) MONITORING; failed outcome (failed=true)
    // 1st apply → returns false, dailyResults empty, forwardDayAttempts 1
    // 2nd apply → returns false, forwardDayAttempts 2
    // 3rd apply → returns true, dailyResults has 2026-12-14, forwardDayAttempts 0, nextForwardDate 2026-12-15
}
@Test void applyForWrongDayIsIgnored() { /* nextForwardDate 2026-12-14, apply 2026-12-15 → false, nothing changes */ }
@Test void applyAfterExtensionKeepsMonitoring() {
    var j = job(0, 1); j.initSchedule(TODAY); j.setJobStatus(TrendJobStatus.MONITORING);
    j.extendForward(5, TODAY);                       // extension lands while day 12-14 is in flight
    j.applyForwardOutcome(TODAY, ok("2026-12-14"));
    assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.MONITORING);
    assertThat(j.getNextForwardDate()).isEqualTo("2026-12-15");
    assertThat(j.getForwardEndDate()).isEqualTo("2026-12-19");
}
@Test void extendCompletedOldJobStartsTodayWithGap() {
    var j = job(7, 0); j.setBackwardEndDate("2026-10-04"); j.setTotalDays(7); j.setJobStatus(TrendJobStatus.COMPLETED);
    j.extendForward(7, TODAY);
    assertThat(j.getNextForwardDate()).isEqualTo("2026-12-14");
    assertThat(j.getForwardEndDate()).isEqualTo("2026-12-20");
    assertThat(j.getDaysForward()).isEqualTo(7);
    assertThat(j.getTotalDays()).isEqualTo(14);
    assertThat(j.getJobStatus()).isEqualTo(TrendJobStatus.MONITORING);
}
@Test void extendJustCompletedForwardJobContinuesWithoutGap() {
    // forwardEndDate 2026-12-12, nextForwardDate null, COMPLETED, today 2026-12-14 → nextForwardDate 2026-12-13, forwardEndDate 2026-12-15 (days=3)
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `"$MVN" -q test -pl myAppHandler -am -Dskip.npm -Dskip.installnodenpm -Dsurefire.failIfNoSpecifiedTests=false -Dtest='TrendDateRulesTest,TrendAnalysisJobTest'`
Expected: compilation failure (`TrendDateRules`, `DayOutcome` and the new methods are missing).

- [ ] **Step 3: Implement**

- `TrendDateRules`: `isDue` is `!today.isBefore(day.plusDays(2))`. `extensionStart` is `lastCovered.isBefore(today.minusDays(2)) ? today : lastCovered.plusDays(1)`.
- `initSchedule(today)`:
  - `backwardEndDate = today − 1`
  - `totalDays = daysBack + daysForward`
  - if `daysForward > 0`: `nextForwardDate = today` and `forwardEndDate = today + daysForward − 1`
- `effectiveBackwardEndDate()` returns `backwardEndDate` if set, otherwise `createDate.toLocalDate().minusDays(1)`.
- `extendForward(days, today)`:
  - `lastCovered = forwardEndDate != null ? forwardEndDate : effectiveBackwardEndDate()`
  - `start = extensionStart(lastCovered, today)`
  - `forwardEndDate = start + days − 1`, `daysForward += days`, `totalDays += days`
  - if `nextForwardDate == null`, set it to `start`
  - `jobStatus = MONITORING`
  - It doesn't validate `days`; the service does that.
- `applyForwardOutcome(day, outcome)`:
  - Return false and change nothing unless `day` equals `nextForwardDate`.
  - If `outcome.failed()` and `forwardDayAttempts + 1 < MAX_FORWARD_ATTEMPTS`: increment `forwardDayAttempts` and return false.
  - Otherwise:
    - append `outcome.result()`, `daysCompleted++`, `forwardDayAttempts = 0`
    - if `day` equals the current `forwardEndDate`: set `nextForwardDate = null` and `jobStatus = COMPLETED`
    - otherwise set `nextForwardDate = day + 1`
    - return true
- DTO: copy the three new fields in `from()`.

- [ ] **Step 4: Run the tests to verify they pass.** Same command. Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add myAppHandler/src/main/java/com/acme/model/trend myAppHandler/src/test/java/com/acme/model/trend
git commit -m "feat(trend): forward schedule state and date rules on trend job"
```

---

### Task 2: Day processor with a failure signal

**Files:**
- Create: `myAppHandler/src/main/java/com/acme/exceptions/YouTubeSearchFailedException.java`
- Modify: `myAppHandler/src/main/java/com/acme/services/GetYouTubeVideoSnippets.java` (the 4-arg `searchVideos`, lines ~50–86)
- Create: `myAppHandler/src/main/java/com/acme/services/TrendDayProcessor.java`
- Modify: `myAppHandler/src/main/java/com/acme/services/TrendAnalysisOrchestrationService.java`. Remove `processSingleDay`, `processVideoForDay`, `findExistingAnalysisId`, `pollUntilComplete`, `buildVideoCardInfo` and `hasEnoughComments` (they move to the processor), and the now-unused constructor dependencies.
- Test: `myAppHandler/src/test/java/com/acme/services/TrendDayProcessorTest.java`

**Interfaces:**
- Consumes: `DayOutcome`, `DailyTrendResult` (Task 1).
- Produces:
  - `class YouTubeSearchFailedException extends RuntimeException` (cause-wrapping constructor)
  - `GetYouTubeVideoSnippets.searchVideosOrThrow(String searchTerm, String pageToken, Instant publishedAfter, Instant publishedBefore)` returns `VideoSearchResult`, throws `YouTubeSearchFailedException` on `IOException`/`URISyntaxException`, and still throws `YouTubeQuotaExceededException` on 403.
    - The existing 4-arg `searchVideos` delegates to it and catches `YouTubeSearchFailedException`, returning `null`, so other callers behave as before.
  - `@Service TrendDayProcessor`:
    - `DayOutcome processDay(TrendAnalysisJob job, LocalDate day)`
    - Constructor: `(GetYouTubeVideoSnippets, RawCommentsService, SentimentHandlingService, AnalysisSummaryPersistence, @Value("${trend.analysis.poll-interval-ms:2000}") long pollIntervalMs, @Value("${trend.analysis.timeout-ms:300000}") long timeoutMs)`

- [ ] **Step 1: Write the failing tests** (Mockito mocks for the four services, `pollIntervalMs = 1`, `timeoutMs = 20`, day `2026-12-10`)

```java
@Test void searchFailureMarksDayFailed()          // searchVideosOrThrow throws YouTubeSearchFailedException → outcome.failed()==true, result.getVideoCount()==0, result.getDate()=="2026-12-10"
@Test void noQualifyingVideosIsAValidEmptyDay()  // search returns items all with commentCount "5" → failed()==false, videoCount 0
@Test void allVideosSucceedSumsCounts()           // 2 videos (commentCount "500"), videosPerDay 2, getOngoingSentimentAnalysis → COMPLETED summary pos 3/neg 1/neu 2/total 6 each → failed()==false, positive 6, negative 2, neutral 4, total 12, videoCount 2, firstVideo.videoId == first id
@Test void videoTimeoutMarksDayFailed()           // getOngoingSentimentAnalysis never COMPLETED → failed()==true, other video's counts still summed
@Test void videoExceptionMarksDayFailed()         // rawCommentsService.getRawVideoComments throws RuntimeException → failed()==true
@Test void missingAnalysisIdMarksDayFailed()      // handleVideoSentimentAnalysisReq returns null and no existing summary → failed()==true
@Test void quotaExceptionPropagates()             // rawCommentsService throws YouTubeQuotaExceededException → assertThatThrownBy(...).isInstanceOf(YouTubeQuotaExceededException.class)
@Test void searchWindowIsTheUtcDay()              // verify searchVideosOrThrow(eq("q"), isNull(), eq(Instant.parse("2026-12-10T00:00:00Z")), eq(Instant.parse("2026-12-11T00:00:00Z")))
```

- [ ] **Step 2: Run to verify failure.** `-Dtest=TrendDayProcessorTest` → compilation failure.

- [ ] **Step 3: Implement**

- Move the existing logic into `processDay` unchanged except for:
  - the day window comes from `day` (UTC start/end) and the label from `day.toString()`
  - search through `searchVideosOrThrow`
  - track `failed`: search exception, `processVideoForDay` returning false (null analysis id or poll timeout), or a per-video exception
  - rethrow `YouTubeQuotaExceededException` from the per-video catch
- `processVideoForDay` returns `boolean`.
- Update `runTrendJob` to call `dayProcessor.processDay(job, day).result()` for now. Task 3 rewrites the loop.

- [ ] **Step 4: Run** `-Dtest='TrendDayProcessorTest,WordCountServiceTest'` → PASS.

- [ ] **Step 5: Commit** `feat(trend): extract TrendDayProcessor and report failed days`

---

### Task 3: Start validation, resumable backward phase, startup recovery

**Files:**
- Create: `myAppHandler/src/main/java/com/acme/configuration/SchedulingConfig.java`, with `@Configuration @EnableScheduling` and `@Bean Clock clock()` returning `Clock.systemUTC()`
- Modify: `myAppHandler/src/main/java/com/acme/services/TrendAnalysisOrchestrationService.java`
- Modify: `myAppHandler/src/main/java/com/acme/repositories/TrendAnalysisJobRepository.java`
- Test: `myAppHandler/src/test/java/com/acme/services/TrendAnalysisOrchestrationServiceTest.java`

**Interfaces:**
- Consumes: Task 1 job methods; `TrendDayProcessor.processDay` (Task 2).
- Produces:
  - Repository: `List<TrendAnalysisJob> findByJobStatusIn(Collection<TrendJobStatus> statuses)`
  - Service constructor: `(TrendAnalysisJobRepository, TrendDayProcessor, Clock)`. Task 5 adds `TrendJobStore` as the third parameter, giving `(TrendAnalysisJobRepository, TrendDayProcessor, TrendJobStore, Clock)`.
  - `String startTrendJob(TrendAnalysisRequest request, String userId)`: throws `ResponseStatusException(HttpStatus.BAD_REQUEST, …)` on invalid ranges, otherwise saves a `PENDING` job after `initSchedule(today)`.
  - `@Async("trendAnalysisExecutor") void runTrendJob(String jobId)`:
    - processes backward days `effectiveBackwardEndDate() − (daysBack − 1)` … `effectiveBackwardEndDate()` in order, skipping dates already in `dailyResults`
    - ends with `MONITORING` if `nextForwardDate != null`, otherwise `COMPLETED`
    - any exception → `FAILED` (as today)
  - `@EventListener(ApplicationReadyEvent.class) void resumeInterruptedJobs()`: calls `self.runTrendJob(id)` for each job with status `PENDING` or `IN_PROGRESS`.

- [ ] **Step 1: Write the failing tests**
  - Mock the repo so that `findById` returns the held job and `save` returns its argument.
  - Mock the processor so it returns `new DayOutcome(new DailyTrendResult(day.toString()), false)`.
  - Use `Clock.fixed(Instant.parse("2026-12-14T10:00:00Z"), ZoneOffset.UTC)`.
  - `ReflectionTestUtils.setField(service, "self", service)`.

```java
@Test void startRejectsInvalidRanges()               // (back,fwd) = (0,0), (31,0), (0,31), (-1,5) → ResponseStatusException with status 400; repo.save never called
@Test void startSetsScheduleFromClock()              // (7,10) → saved job backwardEndDate 2026-12-13, nextForwardDate 2026-12-14, forwardEndDate 2026-12-23, totalDays 17, PENDING
@Test void backwardOnlyJobCompletes()                // (3,0) after start+run → processDay called for 2026-12-11, 12-12, 12-13 in order; status COMPLETED; daysCompleted 3
@Test void mixedJobEndsInMonitoring()                // (2,5) → processDay for 12-12, 12-13 only; status MONITORING
@Test void forwardOnlyJobGoesStraightToMonitoring()  // (0,10) → processDay never called; status MONITORING; totalDays 10
@Test void resumeSkipsAlreadyProcessedDays()         // IN_PROGRESS job, daysBack 3, backwardEndDate 2026-12-10, dailyResults [2026-12-08] → processDay for 12-09, 12-10 only
@Test void resumeInterruptedJobsRunsPendingAndInProgress() // findByJobStatusIn returns 2 jobs → runTrendJob invoked for both ids (spy on service or verify processDay/save per job)
```

- [ ] **Step 2: Run to verify failure.** `-Dtest=TrendAnalysisOrchestrationServiceTest`.
- [ ] **Step 3: Implement** the signatures above. The backward phase may save with `trendJobRepository.save(job)` directly: nothing else writes `PENDING`/`IN_PROGRESS` jobs. The final status transition also saves directly.
- [ ] **Step 4: Run** `-Dtest='TrendAnalysisOrchestrationServiceTest,TrendDayProcessorTest,TrendAnalysisJobTest'` → PASS.
- [ ] **Step 5: Commit** `feat(trend): days-forward on start, resumable backward phase, startup recovery`

---

### Task 4: Per-job store and the hourly forward scheduler

**Files:**
- Create: `myAppHandler/src/main/java/com/acme/services/TrendJobStore.java`
- Create: `myAppHandler/src/main/java/com/acme/services/ForwardTrendScheduler.java`
- Modify: `myAppHandler/src/main/java/com/acme/repositories/TrendAnalysisJobRepository.java`
- Test: `myAppHandler/src/test/java/com/acme/services/ForwardTrendSchedulerTest.java`

**Interfaces:**
- Consumes: `TrendDateRules`, `applyForwardOutcome` (Task 1); `TrendDayProcessor.processDay` (Task 2); `Clock` bean (Task 3).
- Produces:
  - Repository: `List<TrendAnalysisJob> findByJobStatusAndNextForwardDateLessThanEqual(TrendJobStatus status, String date)`
  - `@Service TrendJobStore`:
    - `Optional<TrendAnalysisJob> update(String jobId, Consumer<TrendAnalysisJob> mutation)`
    - Holds a per-jobId lock (`ConcurrentHashMap<String, Object>`); `findById`, apply the mutation, `save`, return the saved job.
    - An exception from the mutation propagates and nothing is saved.
  - `@Component ForwardTrendScheduler(TrendAnalysisJobRepository, TrendDayProcessor, TrendJobStore, Clock)`:
    - `@Scheduled(fixedDelayString = "${trend.forward.tick-ms:3600000}", initialDelayString = "${trend.forward.initial-delay-ms:60000}") public void tick()`

**Tick algorithm** (the tests pin this behavior):
```
today = LocalDate.now(clock)
for job in repo.findByJobStatusAndNextForwardDateLessThanEqual(MONITORING, today.minusDays(2).toString()):
    loop:
        day = job.nextForwardDate (re-read from latest saved job); stop if null or !isDue(day, today)
        try outcome = processor.processDay(job, day)
        catch YouTubeQuotaExceededException → log, return (end whole tick)
        catch RuntimeException → outcome = DayOutcome(new DailyTrendResult(day), failed=true)
        advanced = false
        job = store.update(id, j -> advanced = j.applyForwardOutcome(day, outcome))  // fresh job, under lock
        stop this job if !advanced (failed attempt — retry next tick)
```

- [ ] **Step 1: Write the failing tests.** Mock the repo and processor and use a real `TrendJobStore` over the mocked repo. The clock is fixed at `2026-12-20T10:00:00Z`.

```java
@Test void processesAllDueDaysInOrderThenStops()     // MONITORING job next 12-14, end 12-23 → processDay for 12-14..12-18 in order; nextForwardDate 12-19; still MONITORING; 5 dailyResults
@Test void completesJobAfterLastDay()                // next 12-17, end 12-18 → processes 12-17, 12-18; status COMPLETED; nextForwardDate null
@Test void failedDayIsNotAppendedAndRetriedNextTick()// processor returns failed outcome → dailyResults empty, forwardDayAttempts 1, processDay called once for this job
@Test void thirdFailureSavesDayAndContinues()        // forwardDayAttempts already 2, failed outcome → day appended, next advances, processing continues to next due day
@Test void unexpectedExceptionCountsAsFailedAttempt()// processor throws IllegalStateException → forwardDayAttempts 1
@Test void quotaExceptionEndsTickWithoutCountingAttempt() // two jobs, first throws YouTubeQuotaExceededException → second job's processDay never called; first job forwardDayAttempts 0
@Test void queriesOnlyJobsDueByCutoff()              // verify repo called with (MONITORING, "2026-12-18")
```

- [ ] **Step 2: Run to verify failure.** `-Dtest=ForwardTrendSchedulerTest`.
- [ ] **Step 3: Implement** as specified.
- [ ] **Step 4: Run** all backend tests: `"$MVN" -q test -pl myAppHandler -am -Dskip.npm -Dskip.installnodenpm` → PASS.
- [ ] **Step 5: Commit** `feat(trend): hourly forward-day scheduler with per-job store`

---

### Task 5: Extend endpoint and monitoring-first latest list

**Files:**
- Create: `myAppHandler/src/main/java/com/acme/model/trend/ExtendTrendRequest.java` (`int days`, getter and setter)
- Modify: `myAppHandler/src/main/java/com/acme/services/TrendAnalysisOrchestrationService.java`
- Modify: `myAppHandler/src/main/java/com/acme/controllers/TrendAnalysisController.java`
- Modify: `myAppHandler/src/main/java/com/acme/repositories/TrendAnalysisJobRepository.java`
- Test: `myAppHandler/src/test/java/com/acme/services/TrendAnalysisOrchestrationServiceTest.java` (add to it)

**Interfaces:**
- Consumes: `TrendJobStore.update` (Task 4); `extendForward` (Task 1).
- Produces:
  - Repository: `List<TrendAnalysisJob> findByUserIdAndJobStatusOrderByCreateDateDesc(String userId, TrendJobStatus status)`
  - `TrendAnalysisJob extendJob(String jobId, String userId, int days)`. Uses `ResponseStatusException`:
    - 400 if `days` is outside 1–30 (checked before loading)
    - 404 if the job is missing
    - 403 if `userId` isn't the owner
    - 409 unless the status is `MONITORING` or `COMPLETED`
  - `List<TrendAnalysisJob> latestJobsForUser(String userId)`: all `MONITORING` jobs (newest first), then `findTop10ByUserIdOrderByCreateDateDesc` minus those already included.
  - `POST /api/trend/{jobId}/extend` with body `ExtendTrendRequest`, returns `TrendAnalysisJobDto`.
  - `GET /api/trend/latest` now uses `latestJobsForUser`.

- [ ] **Step 1: Write the failing tests** (same fixtures as Task 3)

```java
@Test void extendRejectsOutOfRangeDays()      // days 0 and 31 → 400
@Test void extendRejectsMissingJob()          // findById empty → 404
@Test void extendRejectsOtherUsersJob()       // owner "u1", caller "u2" → 403, save never called
@Test void extendRejectsFailedAndRunningJobs()// FAILED → 409; IN_PROGRESS → 409
@Test void extendMonitoringJobContinuesWithoutGap() // MONITORING, forwardEndDate 2026-12-23, days 7 → forwardEndDate 2026-12-30, saved
@Test void latestPutsMonitoringFirstWithoutDuplicates() // monitoring [m1(old)], top10 [a, m1, b] → [m1, a, b]
```

- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Implement.** Add `TrendJobStore` to the service constructor (see Task 3 Interfaces) and update the test fixture: use a real `TrendJobStore` over the mocked repo. Do the ownership and status checks inside the `store.update` mutation so they run on the locked, fresh job.
- [ ] **Step 4: Run all backend tests** → PASS.
- [ ] **Step 5: Commit** `feat(trend): extend endpoint and monitoring-first latest list`

---

### Task 6: Frontend series and status helper

**Files:**
- Create: `frontend/src/utils/trendSeries.js`
- Test: `frontend/src/utils/trendSeries.test.mjs`

**Interfaces:**
- Produces (named exports):
  - `GAP_LABEL = "…"`
  - `addDays(dateStr: string, n: number): string`: UTC-only arithmetic on `yyyy-MM-dd`
  - `buildTrendSeries(job): { labels: string[], positive: (number|null)[], negative: (number|null)[], neutral: (number|null)[], totals: (number|null)[] }`
    - Start with `job.dailyResults` in order.
    - Between two consecutive results that aren't one day apart, insert one `GAP_LABEL` entry with null values.
    - If `job.jobStatus === "MONITORING"` and `job.nextForwardDate` is set, append every date from `nextForwardDate` to `forwardEndDate` with null values, preceded by `GAP_LABEL` if `nextForwardDate` isn't the day after the last result.
  - `formatDay(dateStr): string`, e.g. `"Dec 16"` (`en-US`, `{month:"short", day:"numeric", timeZone:"UTC"}`)
  - `monitoringStatusText(job): string | null`: returns null unless the status is `MONITORING`. Exact copy: `` `Monitoring until ${formatDay(forwardEndDate)} · next update ~${formatDay(addDays(nextForwardDate, 2))} (adds ${formatDay(nextForwardDate)})` ``
  - `pollDelayMs(status): number | null`: `PENDING`/`IN_PROGRESS` → `10000`, `MONITORING` → `600000`, otherwise `null`

- [ ] **Step 1: Write the failing tests** (`node:test`, `assert/strict`, like `wordsFrequency.test.mjs`)

```js
test('addDays crosses month and year', () => { assert.equal(addDays('2026-12-31', 1), '2027-01-01'); assert.equal(addDays('2026-03-01', -1), '2026-02-28'); });
test('labelsAreTimezoneIndependent', () => {
  process.env.TZ = 'Asia/Jerusalem';
  assert.equal(addDays('2026-03-26', 1), '2026-03-27');   // Israel DST starts 2026-03-27
  assert.equal(addDays('2026-03-27', 1), '2026-03-28');
  assert.equal(formatDay('2026-03-27'), 'Mar 27');
});
test('pendingDatesAreNullPadded', () => {
  const s = buildTrendSeries({ jobStatus: 'MONITORING', nextForwardDate: '2026-12-14', forwardEndDate: '2026-12-16', dailyResults: [] });
  assert.deepEqual(s.labels, ['2026-12-14', '2026-12-15', '2026-12-16']);
  assert.deepEqual(s.positive, [null, null, null]);
});
test('processed then pending days are contiguous', () => { /* results 12-12,12-13 (pos 1,2) + next 12-14..12-15 → labels 4 dates, positive [1,2,null,null] */ });
test('gap between non-consecutive days gets one marker', () => { /* results 10-03,10-04, then 12-14 → labels ['2026-10-03','2026-10-04','…','2026-12-14'], positive[2] === null */ });
test('completed job shows no pending dates', () => { /* COMPLETED with nextForwardDate null → labels only results */ });
test('monitoringStatusText', () => {
  assert.equal(monitoringStatusText({ jobStatus: 'MONITORING', nextForwardDate: '2026-12-14', forwardEndDate: '2026-12-23' }),
    'Monitoring until Dec 23 · next update ~Dec 16 (adds Dec 14)');
  assert.equal(monitoringStatusText({ jobStatus: 'COMPLETED' }), null);
});
test('pollDelayMs', () => { assert.equal(pollDelayMs('IN_PROGRESS'), 10000); assert.equal(pollDelayMs('MONITORING'), 600000); assert.equal(pollDelayMs('COMPLETED'), null); });
```

- [ ] **Step 2: Run** `node --test src/utils/trendSeries.test.mjs` from `frontend/` → FAIL (module not found).
- [ ] **Step 3: Implement.** Use `Date.UTC` and `toISOString().slice(0, 10)` only, never local `Date` getters.
- [ ] **Step 4: Run** again → PASS. Also run `node --test src/utils/wordsFrequency.test.mjs` → PASS.
- [ ] **Step 5: Commit** `feat(trend-ui): series and monitoring-status helpers`

---

### Task 7: Results page: monitoring state, chart window, Continue forward

**Files:**
- Modify: `frontend/src/components/TrendAnalysisResult.jsx`
- Modify: `frontend/src/components/TrendAnalysisResult.css`

**Interfaces:**
- Consumes: `buildTrendSeries`, `monitoringStatusText`, `pollDelayMs`, `formatDay` (Task 6); `POST /api/trend/{jobId}/extend` → `TrendAnalysisJobDto` (Task 5); DTO fields `daysForward`, `nextForwardDate`, `forwardEndDate`.

- [ ] **Step 1: Update the status handling and polling**
  - `STATUS_LABELS` gets `IN_PROGRESS: "Running"` and `MONITORING: "Monitoring"`.
  - Add CSS `.trend-result__badge--in_progress` (same colors as `--running`) and `.trend-result__badge--monitoring` (purple family, e.g. `#f3e5f5` / `#7b1fa2` / `#e1bee7`).
  - Replace `setInterval` with a `setTimeout` chain. After each fetch, schedule the next fetch with `pollDelayMs(data.jobStatus)`, or stop when it's null. Clear it on unmount and on `jobId` change.
- [ ] **Step 2: Update the chart and table**
  - Build datasets from `buildTrendSeries(job)` and set `spanGaps: false` on each dataset.
  - The tooltip `afterLabel` reads `series.totals[ctx.dataIndex]` and returns nothing when that's null.
  - The table renders when the status is `COMPLETED` or `MONITORING` and `dailyResults.length > 0`, using the existing processed-days-only rows.
- [ ] **Step 3: Update the meta and status line**
  - Meta "Days:" shows `${daysBack} back + ${daysForward} forward` when `daysForward > 0`, otherwise `daysBack` as today.
  - When `monitoringStatusText(job)` is non-null, render it under the header (`.trend-result__monitoring`).
  - Hide the progress bar while `MONITORING`. It stays for `PENDING`/`IN_PROGRESS` only.
- [ ] **Step 4: Add the Continue forward control**
  - Visible when the status is `COMPLETED` or `MONITORING`.
  - A number input (`min 1`, `max 30`, default `7`) and a button labeled `Continue forward`. While the request is in flight the button reads `Extending…` and is disabled.
  - It calls `apiFetch(\`${API_BASE}/${jobId}/extend\`, { method: "POST", headers: {"Content-Type":"application/json"}, body: JSON.stringify({ days }) })`.
  - On ok: `setJob(await res.json())` and restart the poll chain.
  - On 409, show `This analysis can't be extended right now.` On any other failure, show `Failed to extend analysis.` Both go inline under the control.
- [ ] **Step 5: Verify:** run `npm run build` from `frontend/` and expect the build to succeed with no errors.
- [ ] **Step 6: Commit** `feat(trend-ui): monitoring state, full-window chart and continue-forward on results`

---

### Task 8: Form "Days Forward" and latest cards

**Files:**
- Modify: `frontend/src/components/TrendAnalysisForm.jsx`, `frontend/src/components/TrendAnalysisForm.css` (only if the 4-field row needs a layout tweak)
- Modify: `frontend/src/components/LatestTrendAnalysis.jsx`, `frontend/src/components/LatestTrendAnalysis.css`

**Interfaces:**
- Consumes: `buildTrendSeries` (Task 6); `/api/trend/latest` ordering (Task 5); DTO `totalDays`, `jobStatus`.

- [ ] **Step 1: Form**
  - `DEFAULT_FORM.daysForward = 0`.
  - The "Days Back" input gets `min={0}`.
  - Add a "Days Forward" input (`id="tf-daysForward"`, `name="daysForward"`, `min 0`, `max 30`) right after Days Back.
  - `isValid` also requires `0 ≤ daysBack ≤ 30`, `0 ≤ daysForward ≤ 30` and `daysBack + daysForward ≥ 1`.
  - The body already sends the whole `form`, so it includes `daysForward`.
- [ ] **Step 2: Cards**
  - The "Days" stat shows `item.totalDays`.
  - When `item.jobStatus === "MONITORING"`, render `<span className="lta__card-monitoring">Monitoring</span>` in the title row.
  - The line chart uses `buildTrendSeries(item)` with `spanGaps: false`, and its tooltip reads `series.totals[ctx.dataIndex]`, as in Task 7.
- [ ] **Step 3: Verify:** run `npm run build` → success, and `node --test src/utils/trendSeries.test.mjs` → PASS.
- [ ] **Step 4: Commit** `feat(trend-ui): days-forward in form, monitoring marker on latest cards`

---

### Task 9: End-to-end check

- [ ] **Step 1:** Run all backend tests (`"$MVN" -q test -pl myAppHandler -am -Dskip.npm -Dskip.installnodenpm`) → PASS. Run the frontend tests (`node --test src/utils/*.test.mjs`) → PASS.
- [ ] **Step 2:** Run the stack locally (Mongo, ActiveMQ, aiWorker, myAppHandler with `trend.forward.initial-delay-ms=5000`, `npm run dev`).
  - Start a job with `daysBack 1`, `daysForward 3`. Confirm the backward day is processed and the badge becomes **Monitoring**.
  - Check that the status line reads `Monitoring until … · next update ~… (adds …)`, and that the chart shows 3 empty future dates.
- [ ] **Step 3:** In Mongo, set that job's `nextForwardDate` to two days before yesterday, then restart myAppHandler.
  - Within about 5 s, the tick processes the due days.
  - Refresh the results page and confirm the points appear.
- [ ] **Step 4:** Click **Continue forward** with 2 days. Confirm `forwardEndDate` grows by 2 with no gap. Then confirm the job still appears first in Latest Trend Analyses after starting 10 other short jobs (or after setting `createDate` back in Mongo).
- [ ] **Step 5:** Report the results. Don't push or open a PR unless asked.
