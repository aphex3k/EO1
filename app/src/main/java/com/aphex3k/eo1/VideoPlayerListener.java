package com.aphex3k.eo1;

/**
 * Callbacks shared by TsPlayer and MediaPlayer video controllers.
 *
 * <p>Events, not telemetry. There used to be an {@code onInfo} here as well, and on an EO1 it fired ~40
 * times a minute on the main thread for a signal the app only printed — an informational callback that
 * decides nothing is a message in the queue of the thread that has to draw the next frame, so it is gone
 * rather than gated. The buffering edges it also carried are visible elsewhere: {@code painted},
 * {@code frameGapMs} and {@code downloadInFlightMs} say what a buffering edge was ever telling an
 * operator, and they cost nothing to ask for.
 */
public interface VideoPlayerListener {

    void onVideoPrepared();

    void onVideoEnd();

    boolean onError(int what, int extra);
}
