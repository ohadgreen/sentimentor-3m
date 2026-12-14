import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
    GAP_LABEL,
    addDays,
    buildTrendSeries,
    formatDay,
    monitoringStatusText,
    pollDelayMs,
} from './trendSeries.js';

const day = (date, pos = 0, neg = 0, neu = 0) => ({
    date,
    positiveComments: pos,
    negativeComments: neg,
    neutralComments: neu,
    totalCommentsAnalyzed: pos + neg + neu,
});

test('addDays crosses month and year', () => {
    assert.equal(addDays('2026-12-31', 1), '2027-01-01');
    assert.equal(addDays('2026-03-01', -1), '2026-02-28');
});

test('labelsAreTimezoneIndependent', () => {
    const previous = process.env.TZ;
    process.env.TZ = 'Asia/Jerusalem';
    try {
        assert.equal(addDays('2026-03-26', 1), '2026-03-27'); // Israel DST starts 2026-03-27
        assert.equal(addDays('2026-03-27', 1), '2026-03-28');
        assert.equal(formatDay('2026-03-27'), 'Mar 27');
    } finally {
        process.env.TZ = previous;
    }
});

test('pendingDatesAreNullPadded', () => {
    const s = buildTrendSeries({ jobStatus: 'MONITORING', nextForwardDate: '2026-12-14', forwardEndDate: '2026-12-16', dailyResults: [] });
    assert.deepEqual(s.labels, ['2026-12-14', '2026-12-15', '2026-12-16']);
    assert.deepEqual(s.positive, [null, null, null]);
    assert.deepEqual(s.totals, [null, null, null]);
});

test('processed then pending days are contiguous', () => {
    const s = buildTrendSeries({
        jobStatus: 'MONITORING',
        nextForwardDate: '2026-12-14',
        forwardEndDate: '2026-12-15',
        dailyResults: [day('2026-12-12', 1, 0, 1), day('2026-12-13', 2, 1, 0)],
    });
    assert.deepEqual(s.labels, ['2026-12-12', '2026-12-13', '2026-12-14', '2026-12-15']);
    assert.deepEqual(s.positive, [1, 2, null, null]);
    assert.deepEqual(s.negative, [0, 1, null, null]);
    assert.deepEqual(s.totals, [2, 3, null, null]);
});

test('gap between non-consecutive days gets one marker', () => {
    const s = buildTrendSeries({
        jobStatus: 'COMPLETED',
        dailyResults: [day('2026-10-03', 1), day('2026-10-04', 2), day('2026-12-14', 3)],
    });
    assert.deepEqual(s.labels, ['2026-10-03', '2026-10-04', GAP_LABEL, '2026-12-14']);
    assert.deepEqual(s.positive, [1, 2, null, 3]);
});

test('gap before pending window gets one marker', () => {
    const s = buildTrendSeries({
        jobStatus: 'MONITORING',
        nextForwardDate: '2026-12-14',
        forwardEndDate: '2026-12-14',
        dailyResults: [day('2026-10-04', 2)],
    });
    assert.deepEqual(s.labels, ['2026-10-04', GAP_LABEL, '2026-12-14']);
});

test('completed job shows no pending dates', () => {
    const s = buildTrendSeries({ jobStatus: 'COMPLETED', nextForwardDate: null, forwardEndDate: '2026-12-13', dailyResults: [day('2026-12-13', 1)] });
    assert.deepEqual(s.labels, ['2026-12-13']);
});

test('handles missing results', () => {
    assert.deepEqual(buildTrendSeries({ jobStatus: 'PENDING' }).labels, []);
});

test('monitoringStatusText', () => {
    assert.equal(
        monitoringStatusText({ jobStatus: 'MONITORING', nextForwardDate: '2026-12-14', forwardEndDate: '2026-12-23' }),
        'Monitoring until Dec 23 · next update ~Dec 16 (adds Dec 14)'
    );
    assert.equal(monitoringStatusText({ jobStatus: 'COMPLETED' }), null);
});

test('pollDelayMs', () => {
    assert.equal(pollDelayMs('PENDING'), 10000);
    assert.equal(pollDelayMs('IN_PROGRESS'), 10000);
    assert.equal(pollDelayMs('MONITORING'), 600000);
    assert.equal(pollDelayMs('COMPLETED'), null);
    assert.equal(pollDelayMs('FAILED'), null);
});
