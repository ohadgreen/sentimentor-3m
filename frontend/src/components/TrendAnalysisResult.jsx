import React, { useState, useEffect, useRef } from "react";
import {
  Chart as ChartJS,
  CategoryScale,
  LinearScale,
  PointElement,
  LineElement,
  Title,
  Tooltip,
  Legend,
} from "chart.js";
import { Line } from "react-chartjs-2";
import "./TrendAnalysisResult.css";
import { apiFetch } from "../utils/api";
import { buildTrendSeries, monitoringStatusText, pollDelayMs } from "../utils/trendSeries";

ChartJS.register(
  CategoryScale,
  LinearScale,
  PointElement,
  LineElement,
  Title,
  Tooltip,
  Legend
);

const API_BASE = "/api/trend";
const DEFAULT_EXTEND_DAYS = 7;
const MAX_EXTEND_DAYS = 30;

const STATUS_LABELS = {
  PENDING: "Pending",
  IN_PROGRESS: "Running",
  MONITORING: "Monitoring",
  COMPLETED: "Completed",
  FAILED: "Failed",
};

const formatCount = (val) => {
  const num = typeof val === "string" ? parseInt(val, 10) : val;
  if (!num || Number.isNaN(num)) return "—";
  return num.toLocaleString();
};

const TrendAnalysisResult = ({ jobId, initialParams, onBack }) => {
  const [job, setJob] = useState(null);
  const [error, setError] = useState(null);
  const [extendDays, setExtendDays] = useState(DEFAULT_EXTEND_DAYS);
  const [extending, setExtending] = useState(false);
  const [extendError, setExtendError] = useState(null);
  const timerRef = useRef(null);
  const activeRef = useRef(true);

  // Polls at a rate that depends on the job status (fast while running, slow while monitoring).
  const scheduleNext = (status) => {
    clearTimeout(timerRef.current);
    const delay = pollDelayMs(status);
    if (activeRef.current && delay !== null) {
      timerRef.current = setTimeout(fetchJob, delay);
    }
  };

  const fetchJob = async () => {
    try {
      const res = await apiFetch(`${API_BASE}/${jobId}`);
      if (!res.ok) throw new Error("Failed to fetch job status");
      const data = await res.json();
      if (!activeRef.current) return;
      setJob(data);
      scheduleNext(data.jobStatus);
    } catch (err) {
      if (activeRef.current) setError(err.message);
    }
  };

  useEffect(() => {
    activeRef.current = true;
    fetchJob();
    return () => {
      activeRef.current = false;
      clearTimeout(timerRef.current);
    };
  }, [jobId]); // eslint-disable-line

  const handleExtend = async () => {
    setExtendError(null);
    setExtending(true);
    try {
      const res = await apiFetch(`${API_BASE}/${jobId}/extend`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ days: extendDays }),
      });
      if (res.status === 409) throw new Error("This analysis can't be extended right now.");
      if (!res.ok) throw new Error("Failed to extend analysis.");
      const data = await res.json();
      if (!activeRef.current) return;
      setJob(data);
      scheduleNext(data.jobStatus);
    } catch (err) {
      if (activeRef.current) setExtendError(err.message);
    } finally {
      if (activeRef.current) setExtending(false);
    }
  };

  const isRunning = job && (job.jobStatus === "PENDING" || job.jobStatus === "IN_PROGRESS");
  const canExtend = job && (job.jobStatus === "COMPLETED" || job.jobStatus === "MONITORING");
  const showTable =
    (job?.jobStatus === "COMPLETED" || job?.jobStatus === "MONITORING") && job.dailyResults?.length > 0;
  const statusText = monitoringStatusText(job);
  const extendDaysValid = Number.isInteger(extendDays) && extendDays >= 1 && extendDays <= MAX_EXTEND_DAYS;
  const progressPct =
    job && job.totalDays > 0
      ? Math.round((job.daysCompleted / job.totalDays) * 100)
      : 0;

  const series = job ? buildTrendSeries(job) : null;

  const chartData = (() => {
    if (!series || series.labels.length === 0) return null;
    return {
      labels: series.labels,
      datasets: [
        {
          label: "Positive",
          data: series.positive,
          spanGaps: false,
          borderColor: "#4caf50",
          backgroundColor: "rgba(76, 175, 80, 0.12)",
          tension: 0.3,
          pointRadius: 5,
          pointHoverRadius: 7,
        },
        {
          label: "Negative",
          data: series.negative,
          spanGaps: false,
          borderColor: "#f44336",
          backgroundColor: "rgba(244, 67, 54, 0.12)",
          tension: 0.3,
          pointRadius: 5,
          pointHoverRadius: 7,
        },
        {
          label: "Neutral",
          data: series.neutral,
          spanGaps: false,
          borderColor: "#9e9e9e",
          backgroundColor: "rgba(158, 158, 158, 0.1)",
          tension: 0.3,
          pointRadius: 5,
          pointHoverRadius: 7,
        },
      ],
    };
  })();

  const chartOptions = {
    responsive: true,
    maintainAspectRatio: false,
    plugins: {
      legend: {
        position: "top",
        labels: { font: { size: 13 } },
      },
      title: {
        display: true,
        text: job
          ? `Sentiment trend for "${job.sentimentObject}" — "${job.searchQuery}"`
          : "",
        font: { size: 15, weight: "600" },
        color: "#333",
      },
      tooltip: {
        callbacks: {
          afterLabel: (ctx) => {
            const total = series?.totals[ctx.dataIndex];
            return total == null ? "" : `Total analyzed: ${total}`;
          },
        },
      },
    },
    scales: {
      y: {
        beginAtZero: true,
        ticks: { stepSize: 1 },
        title: { display: true, text: "Comments", font: { size: 12 } },
      },
      x: {
        title: { display: true, text: "Date", font: { size: 12 } },
      },
    },
  };

  const params = job || initialParams;

  return (
    <div className="trend-result">
      <div className="trend-result__header">
        <button className="trend-result__back" onClick={onBack}>
          ← Back
        </button>
        <div className="trend-result__meta">
          <span className="trend-result__meta-item">
            <span className="trend-result__meta-label">Query:</span>{" "}
            <strong>{params?.searchQuery}</strong>
          </span>
          <span className="trend-result__meta-sep">·</span>
          <span className="trend-result__meta-item">
            <span className="trend-result__meta-label">Object:</span>{" "}
            <strong>{params?.sentimentObject}</strong>
          </span>
          {job && (
            <>
              <span className="trend-result__meta-sep">·</span>
              <span className="trend-result__meta-item">
                <span className="trend-result__meta-label">Days:</span>{" "}
                <strong>
                  {job.daysForward > 0
                    ? `${job.daysBack} back + ${job.daysForward} forward`
                    : job.daysBack}
                </strong>
              </span>
            </>
          )}
        </div>
        {job && (
          <span className={`trend-result__badge trend-result__badge--${job.jobStatus.toLowerCase()}`}>
            {STATUS_LABELS[job.jobStatus] ?? job.jobStatus}
          </span>
        )}
      </div>

      {error && (
        <div className="trend-result__error">{error}</div>
      )}

      {statusText && <div className="trend-result__monitoring">{statusText}</div>}

      {!error && isRunning && (
        <div className="trend-result__progress-wrap">
          <div className="trend-result__progress-bar">
            <div
              className="trend-result__progress-fill"
              style={{ width: `${progressPct}%` }}
            />
          </div>
          <span className="trend-result__progress-text">
            {job.daysCompleted} / {job.totalDays} days processed — polling every 10s…
          </span>
        </div>
      )}

      {!error && !job && (
        <div className="trend-result__loading">Starting job…</div>
      )}

      {job?.jobStatus === "FAILED" && (
        <div className="trend-result__error">
          Job failed{job.errorMessage ? `: ${job.errorMessage}` : "."}
        </div>
      )}

      {chartData && (
        <div className={`trend-result__body${showTable ? " trend-result__body--with-table" : ""}`}>
          <div className="trend-result__chart-wrap">
            <Line data={chartData} options={chartOptions} />
          </div>

          {showTable && (
            <div className="trend-result__table-wrap">
              <table className="trend-result__table">
                <thead>
                  <tr>
                    <th>Date</th>
                    <th>Comments</th>
                    <th>Positive</th>
                    <th>Negative</th>
                  </tr>
                </thead>
                <tbody>
                  {job.dailyResults.map((d) => {
                    const total = d.totalCommentsAnalyzed || 0;
                    const posPct = total > 0 ? Math.round((d.positiveComments / total) * 100) : 0;
                    const negPct = total > 0 ? Math.round((d.negativeComments / total) * 100) : 0;
                    const [, month, day] = d.date.split("-");
                    const mmdd = `${month}/${day}`;
                    return (
                      <tr key={d.date}>
                        <td>{mmdd}</td>
                        <td>{total}</td>
                        <td className="trend-result__td--positive">{posPct}%</td>
                        <td className="trend-result__td--negative">{negPct}%</td>
                      </tr>
                    );
                  })}
                </tbody>
                {(() => {
                  const sum = (key) => job.dailyResults.reduce((acc, d) => acc + (d[key] || 0), 0);
                  const total = sum("totalCommentsAnalyzed");
                  const pct = (n) => (total > 0 ? Math.round((n / total) * 100) : 0);
                  return (
                    <tfoot>
                      <tr>
                        <td>Total</td>
                        <td>{total.toLocaleString()}</td>
                        <td className="trend-result__td--positive">{pct(sum("positiveComments"))}%</td>
                        <td className="trend-result__td--negative">{pct(sum("negativeComments"))}%</td>
                      </tr>
                    </tfoot>
                  );
                })()}
              </table>
            </div>
          )}
        </div>
      )}

      {canExtend && (
        <div className="trend-result__extend">
          <label className="trend-result__extend-label" htmlFor="tr-extendDays">
            Keep analyzing for
          </label>
          <input
            id="tr-extendDays"
            className="trend-result__extend-input"
            type="number"
            min={1}
            max={MAX_EXTEND_DAYS}
            value={extendDays}
            onChange={(e) => setExtendDays(Number(e.target.value))}
          />
          <span className="trend-result__extend-label">more days</span>
          <button
            className="trend-result__extend-btn"
            onClick={handleExtend}
            disabled={extending || !extendDaysValid}
          >
            {extending ? "Extending…" : "Continue forward"}
          </button>
          {extendError && <span className="trend-result__extend-error">{extendError}</span>}
        </div>
      )}

      {job?.dailyResults?.some((d) => d.firstVideo) && (
        <div className="trend-result__video-section">
          <span className="trend-result__video-section-label">Videos by day</span>
          <div className="trend-result__video-grid">
            {job.dailyResults
              .filter((d) => d.firstVideo)
              .map((d) => {
                const v = d.firstVideo;
                const [, month, day] = d.date.split("-");
                return (
                  <div key={d.date} className="trend-result__video-card">
                    <div className="trend-result__video-date">{`${month}/${day}`}</div>
                    <img
                      src={v.thumbnailUrl}
                      alt=""
                      className="trend-result__video-thumb"
                    />
                    <div className="trend-result__video-info">
                      <div className="trend-result__video-title">{v.title}</div>
                      <div className="trend-result__video-stats">
                        <span>{formatCount(v.viewCount)} views</span>
                        <span>{formatCount(v.likeCount)} likes</span>
                        <span>{formatCount(v.commentCount)} comments</span>
                      </div>
                    </div>
                  </div>
                );
              })}
          </div>
        </div>
      )}
    </div>
  );
};

export default TrendAnalysisResult;
