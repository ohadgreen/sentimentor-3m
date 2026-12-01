package com.acme.services;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class WordCountService {
    Logger logger = LoggerFactory.getLogger(WordCountService.class);

    protected static final Set<String> STOP_WORDS_SET = new HashSet<>();

    private static final Pattern HTML_TAG = Pattern.compile("<[^>]*>");
    private static final Pattern HTML_ENTITY = Pattern.compile("&(#\\d+|#x[0-9a-fA-F]+|[a-zA-Z]+);");
    private static final Pattern URL = Pattern.compile("(?i)\\b(?:https?://|www\\.)\\S+");
    // A word starts with a letter and may contain letters, combining marks and inner apostrophes.
    private static final Pattern WORD = Pattern.compile("\\p{L}[\\p{L}\\p{M}]*(?:'[\\p{L}\\p{M}]+)*");
    private static final int MIN_WORD_LENGTH = 2;

    @PostConstruct
    protected void loadStopWordsForLanguage() throws IOException {
        String fileName = "stop_words_en.txt";
        try (InputStream inputStream = Objects.requireNonNull(
                getClass().getClassLoader().getResourceAsStream(fileName), fileName + " not found on classpath");
             BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null; ) {
                String stopWord = line.trim().toLowerCase(Locale.ROOT);
                if (!stopWord.isEmpty()) {
                    STOP_WORDS_SET.add(stopWord);
                }
            }
        }
        logger.info("Stop Words Loaded {}", STOP_WORDS_SET.size());
    }

    public void wordsCount(Map<String, Integer> wordsCountMap, TreeMap<Integer, List<String>> sortedCountsMap, List<String> commentsToAnalyze) {

        for (String comment : commentsToAnalyze) {
            for (String cleanWord : tokenize(comment)) {
                if (STOP_WORDS_SET.contains(cleanWord)) {
                    continue;
                }
                int oldCount = wordsCountMap.getOrDefault(cleanWord, 0);
                int newCount = oldCount + 1;

                wordsCountMap.put(cleanWord, newCount);

                if (oldCount > 0) {
                    List<String> wordsList = sortedCountsMap.get(oldCount);
                    if (wordsList != null) {
                        wordsList.remove(cleanWord);
                        if (wordsList.isEmpty()) {
                            sortedCountsMap.remove(oldCount);
                        }
                    }
                }
                sortedCountsMap.computeIfAbsent(newCount, k -> new ArrayList<>()).add(cleanWord);
            }
        }
    }

    /**
     * Splits a comment into lower-case words. Handles both plain text and YouTube's HTML
     * {@code textDisplay}: tags, entities and URLs are removed, numbers and single letters are dropped.
     * Stop words are NOT filtered here.
     */
    protected List<String> tokenize(String comment) {
        if (comment == null || comment.isBlank()) {
            return List.of();
        }
        String text = HTML_TAG.matcher(comment).replaceAll(" ");
        text = decodeEntities(text);
        text = URL.matcher(text).replaceAll(" ");
        text = text.replace('’', '\'').replace('‘', '\'');

        List<String> words = new ArrayList<>();
        Matcher matcher = WORD.matcher(text);
        while (matcher.find()) {
            String word = matcher.group().toLowerCase(Locale.ROOT);
            if (word.length() >= MIN_WORD_LENGTH) {
                words.add(word);
            }
        }
        return words;
    }

    private static String decodeEntities(String text) {
        Matcher matcher = HTML_ENTITY.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(sb, Matcher.quoteReplacement(decodeEntity(matcher.group(1))));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String decodeEntity(String entity) {
        try {
            if (entity.startsWith("#x") || entity.startsWith("#X")) {
                return new String(Character.toChars(Integer.parseInt(entity.substring(2), 16)));
            }
            if (entity.startsWith("#")) {
                return new String(Character.toChars(Integer.parseInt(entity.substring(1))));
            }
        } catch (IllegalArgumentException e) {
            return " ";
        }
        return switch (entity) {
            case "amp" -> "&";
            case "quot" -> "\"";
            case "apos" -> "'";
            case "lt" -> "<";
            case "gt" -> ">";
            default -> " ";
        };
    }
}
