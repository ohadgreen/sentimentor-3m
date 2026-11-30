import { test } from 'node:test';
import assert from 'node:assert/strict';
import { sortWordsFrequency } from './wordsFrequency.js';

test('integer-like keys are ordered by count, not hoisted to the front', () => {
    const { words, frequencies } = sortWordsFrequency({ great: 50, song: 40, 1: 10, love: 30 });
    assert.deepEqual(words, ['great', 'song', 'love', '1']);
    assert.deepEqual(frequencies, [50, 40, 30, 10]);
});

test('ties are broken alphabetically', () => {
    const { words } = sortWordsFrequency({ zebra: 5, apple: 5, mango: 7 });
    assert.deepEqual(words, ['mango', 'apple', 'zebra']);
});

test('handles empty and missing input', () => {
    assert.deepEqual(sortWordsFrequency({}), { words: [], frequencies: [] });
    assert.deepEqual(sortWordsFrequency(undefined), { words: [], frequencies: [] });
});
