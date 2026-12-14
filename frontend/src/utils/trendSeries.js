// Helpers for trend analysis charts and monitoring status.
// All dates are "yyyy-MM-dd" UTC days; never use local-time Date getters here.

export const GAP_LABEL = "…";

const MS_PER_DAY = 24 * 60 * 60 * 1000;

const toUtcMs = (dateStr) => {
  const [y, m, d] = dateStr.split("-").map(Number);
  return Date.UTC(y, m - 1, d);
};

export const addDays = (dateStr, n) =>
  new Date(toUtcMs(dateStr) + n * MS_PER_DAY).toISOString().slice(0, 10);

export const formatDay = (dateStr) =>
  new Date(toUtcMs(dateStr)).toLocaleDateString("en-US", {
    month: "short",
    day: "numeric",
    timeZone: "UTC",
  });

/**
 * Chart series for a trend job: processed days in order, a single gap marker between
 * non-consecutive days, and (while monitoring) the pending forward dates as null points.
 */
export const buildTrendSeries = (job) => {
  const series = { labels: [], positive: [], negative: [], neutral: [], totals: [] };
  let lastDate = null;

  const push = (label, pos, neg, neu, total) => {
    series.labels.push(label);
    series.positive.push(pos);
    series.negative.push(neg);
    series.neutral.push(neu);
    series.totals.push(total);
  };
  const pushDate = (date, pos, neg, neu, total) => {
    if (lastDate !== null && date !== addDays(lastDate, 1)) {
      push(GAP_LABEL, null, null, null, null);
    }
    push(date, pos, neg, neu, total);
    lastDate = date;
  };

  for (const d of job?.dailyResults ?? []) {
    pushDate(d.date, d.positiveComments, d.negativeComments, d.neutralComments, d.totalCommentsAnalyzed);
  }

  if (job?.jobStatus === "MONITORING" && job.nextForwardDate && job.forwardEndDate) {
    for (let date = job.nextForwardDate; date <= job.forwardEndDate; date = addDays(date, 1)) {
      pushDate(date, null, null, null, null);
    }
  }

  return series;
};

export const monitoringStatusText = (job) => {
  if (job?.jobStatus !== "MONITORING" || !job.nextForwardDate || !job.forwardEndDate) return null;
  const next = job.nextForwardDate;
  return `Monitoring until ${formatDay(job.forwardEndDate)} · next update ~${formatDay(addDays(next, 2))} (adds ${formatDay(next)})`;
};

export const pollDelayMs = (status) => {
  if (status === "PENDING" || status === "IN_PROGRESS") return 10000;
  if (status === "MONITORING") return 600000;
  return null;
};
