package com.aphex3k.eo1;

import android.view.View;

/**
 * Unified video playback surface used by {@link MainActivity} so TsPlayer and
 * platform MediaPlayer can be swapped with a shared lifecycle.
 */
public interface VideoPlayerController {

    View getView();

    void setListener(VideoPlayerListener listener);

    void setDataSource(String path);

    /**
     * Set the known duration (ms) before {@link #setDataSource(String)}. The TsPlayer path uses
     * this instead of a system {@code MediaMetadataRetriever} (which would grab the Amlogic
     * video-buffer node and starve the in-process codec). Implementations that derive their own
     * duration (platform MediaPlayer) may ignore it.
     */
    void setDurationHint(int durationMs);

    /**
     * Set the display rotation in clockwise degrees (0/90/180/270, or -1 when unknown) before
     * {@link #setDataSource(String)}. Implementations that cannot apply a rotation may no-op.
     */
    void setDisplayRotation(int rotationDeg);

    void play();

    void stop();

    void setLooping(boolean looping);

    void setVolume(int leftVolume, int rightVolume);

    void setFocusable(boolean focusable);

    void setVisibility(int visibility);

    int getVisibility();

    int getCurrentPosition();

    int getDuration();

    /**
     * Age of the last composited frame when the engine cannot see one at all — TsPlayer, and any caller
     * reporting a clip that is not on the panel. Distinct from {@code 0}, which is a real age: a frame that
     * arrived this instant.
     */
    long NO_FRAME = -1L;

    /**
     * Whether this engine can prove that a frame reached the screen. Where it cannot, every reading of
     * {@link #getLastFrameAgeMs()} is {@link #NO_FRAME} forever — there is nothing behind it, so a caller
     * must not arm anything that waits for that value to change.
     */
    boolean supportsPaintSignal();

    /**
     * Milliseconds since the last composited video frame, or {@link #NO_FRAME} when none has arrived since
     * the current data source was set. Meaningless unless {@link #supportsPaintSignal()} is true.
     *
     * <p>Polled rather than delivered as a callback on purpose: {@link #release()} detaches the listener,
     * so a callback-only signal would go quiet during exactly the handoffs that need it.
     *
     * <p>An age, not a timestamp, and measured against {@code SystemClock.elapsedRealtime()}: a caller that
     * received a stamp would have to pick a clock to subtract from, and this app's rules — gate 4 of
     * docs/TRUST.md, and the threshold in {@code MainActivity.runVideoWatchdogCheck} — say that no interval
     * this app decides on may be wall-clock. The value is computed where the stamp is taken, so the choice
     * is not available to be made wrongly.
     */
    long getLastFrameAgeMs();

    /**
     * The frame-spacing pair in the single word it was published in: latest interval in the high half,
     * retained maximum in the low. Decode with {@link FrameGapWindow#latestOf(long)} and
     * {@link FrameGapWindow#maxOf(long)}; an engine with no per-frame signal returns
     * {@link FrameGapWindow#emptySnapshot()}.
     *
     * <p>There used to be a {@code getLastFrameGapMs()} and a {@code getMaxFrameGapMs()} alongside this,
     * and they are gone on purpose: two loads of an atomic value are still two samples, and a surface reset
     * — which {@code onSurfaceTextureDestroyed()} performs without touching the panel record or which
     * controller is compositing — can land between them and hand a report a worst gap beside a cleared
     * record's {@code -1}, past every staleness check there is. A caller cannot get that wrong through an
     * interface that only offers one sample, which is why the pair is not exposed as two numbers.
     *
     * <p>Where {@link #getLastFrameAgeMs()} says how long ago the last buffer arrived, this says whether buffers kept
     * arriving at an even rate. Read it narrowly: a wide interval is positive evidence that nothing arrived,
     * a small one is <em>not</em> evidence the picture changed, and neither says what the panel showed.
     * {@link FrameGapWindow} carries the account.
     */
    long getGapSnapshot();

    void seekTo(int positionMs);

    /**
     * Tear down native resources when switching away from this controller.
     */
    void release();
}
