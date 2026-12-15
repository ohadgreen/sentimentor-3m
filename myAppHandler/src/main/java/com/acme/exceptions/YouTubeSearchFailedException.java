package com.acme.exceptions;

/** A YouTube search call failed (network error, 5xx, bad URI) — distinct from "no videos found". */
public class YouTubeSearchFailedException extends RuntimeException {
    public YouTubeSearchFailedException(Throwable cause) {
        super("YouTube search failed: " + cause.getMessage(), cause);
    }
}
