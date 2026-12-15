package com.acme.model.trend;

/**
 * Result of processing one trend day. {@code failed} is true when the YouTube search failed or any
 * selected video could not be analyzed (exception, missing analysis id, timeout); the result then
 * holds whatever was collected.
 */
public record DayOutcome(DailyTrendResult result, boolean failed) {
}
