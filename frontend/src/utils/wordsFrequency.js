/**
 * Converts the wordsFrequency map from the API into entries sorted by count (desc).
 *
 * Do not rely on Object.keys() order: JS always lists integer-like keys ("1", "23")
 * first in ascending order, regardless of the order the server sent them.
 * Ties are broken alphabetically so the chart order is stable.
 *
 * @param {Record<string, number>} wordsFrequency
 * @returns {{ words: string[], frequencies: number[] }}
 */
export const sortWordsFrequency = (wordsFrequency) => {
    const entries = Object.entries(wordsFrequency ?? {})
        .sort(([wordA, countA], [wordB, countB]) => countB - countA || wordA.localeCompare(wordB));
    return {
        words: entries.map(([word]) => word),
        frequencies: entries.map(([, count]) => count),
    };
};
