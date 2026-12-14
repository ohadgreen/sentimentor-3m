package com.acme.services;

import com.acme.exceptions.YouTubeQuotaExceededException;
import com.acme.exceptions.YouTubeSearchFailedException;
import com.acme.model.ytsearch.VideoSearchResult;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runs the YouTube client against a local fake server: the search succeeds, the statistics call varies. */
class GetYouTubeVideoSnippetsTest {

    private static final String SEARCH_JSON = "{\"items\":[{\"id\":{\"videoId\":\"a\"}}]}";
    private static final String STATS_JSON = "{\"items\":[{\"id\":\"a\",\"statistics\":{\"commentCount\":\"500\"}}]}";
    private static final Instant FROM = Instant.parse("2026-12-10T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-11T00:00:00Z");

    private HttpServer server;
    private int statsStatus = 200;
    private final GetYouTubeVideoSnippets client = new GetYouTubeVideoSnippets();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/search", ex -> respond(ex, 200, SEARCH_JSON));
        server.createContext("/videos", ex -> respond(ex, statsStatus, statsStatus == 200 ? STATS_JSON : "{}"));
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        ReflectionTestUtils.setField(client, "apiKey", "test");
        ReflectionTestUtils.setField(client, "searchBaseUrl", base + "/search");
        ReflectionTestUtils.setField(client, "videosBaseUrl", base + "/videos");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    void strictSearchEnrichesStatistics() {
        VideoSearchResult result = client.searchVideosOrThrow("q", null, FROM, TO);
        assertThat(result.getItems().get(0).getStatistics().getCommentCount()).isEqualTo("500");
    }

    @Test
    void strictSearchFailsWhenStatisticsCallFails() {
        statsStatus = 500;
        assertThatThrownBy(() -> client.searchVideosOrThrow("q", null, FROM, TO))
                .isInstanceOf(YouTubeSearchFailedException.class);
    }

    @Test
    void strictSearchReportsQuotaOnStatisticsCall() {
        statsStatus = 403;
        assertThatThrownBy(() -> client.searchVideosOrThrow("q", null, FROM, TO))
                .isInstanceOf(YouTubeQuotaExceededException.class);
    }

    @Test
    void lenientSearchStillReturnsResultsWithoutStatistics() {
        statsStatus = 500;
        VideoSearchResult result = client.searchVideos("q", null, FROM, TO);
        assertThat(result).isNotNull();
        assertThat(result.getItems()).hasSize(1);
    }
}
