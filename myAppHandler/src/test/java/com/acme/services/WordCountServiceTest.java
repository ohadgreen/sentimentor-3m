package com.acme.services;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class WordCountServiceTest {

    private static final WordCountService service = new WordCountService();

    @BeforeAll
    static void loadStopWords() throws Exception {
        service.loadStopWordsForLanguage();
    }

    @Test
    void stopWordsAreLoadedFromClasspath() {
        assertThat(WordCountService.STOP_WORDS_SET).isNotEmpty().contains("the");
    }

    @Test
    void tokenizeStripsHtmlLinksAndEntities() {
        String html = "<a href=\"https://www.youtube.com/watch?v=qSyo5d-dVzA&amp;t=83\">1:23</a> great part";

        assertThat(service.tokenize(html)).containsExactly("great", "part");
    }

    @Test
    void tokenizeRemovesPlainTextUrls() {
        assertThat(service.tokenize("see https://youtu.be/qSyo5d-dVzA?t=5 and www.example.com/page amazing"))
                .containsExactly("see", "and", "amazing");
    }

    @Test
    void tokenizeNeverProducesEmptyTokens() {
        assertThat(service.tokenize("@someone \"quoted\" 🔥🔥 ...wow")).doesNotContain("").contains("quoted", "wow");
        assertThat(service.tokenize("")).isEmpty();
        assertThat(service.tokenize(null)).isEmpty();
    }

    @Test
    void tokenizeDropsNumbersAndSingleLetters() {
        assertThat(service.tokenize("1:23 2024 x top 10 song")).containsExactly("top", "song");
    }

    @Test
    void tokenizeKeepsApostrophesAndNonLatinWords() {
        assertThat(service.tokenize("Don&#39;t STOP שלום")).containsExactly("don't", "stop", "שלום");
        assertThat(service.tokenize("I don’t know")).containsExactly("don't", "know");
    }

    @Test
    void wordsCountSkipsStopWordsHtmlAndBlanks() {
        Map<String, Integer> counts = new HashMap<>();
        TreeMap<Integer, List<String>> sorted = new TreeMap<>(Collections.reverseOrder());

        service.wordsCount(counts, sorted, Arrays.asList(
                "<a href=\"https://www.youtube.com/watch?v=qSyo5d-dVzA&amp;t=83\">1:23</a> the song is great",
                "!!! great song",
                "great",
                null));

        assertThat(counts).containsOnlyKeys("song", "great");
        assertThat(counts).containsEntry("great", 3).containsEntry("song", 2);
        assertThat(sorted.firstEntry().getKey()).isEqualTo(3);
        assertThat(sorted.firstEntry().getValue()).containsExactly("great");
    }
}
