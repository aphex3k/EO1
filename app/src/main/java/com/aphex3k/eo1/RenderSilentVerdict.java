package com.aphex3k.eo1;

/**
 * What "no frame reached the screen within the deadline" means, given what the media clock did meanwhile.
 *
 * <p>The paint watchdog's evidence is that {@code onSurfaceTextureUpdated} never fired. That is a fact
 * about a <em>draw pass</em>, and on this platform the draw pass is run by the main thread — so the
 * observation cannot by itself tell "this file produces nothing" from "nothing is compositing". The
 * second is what an EO1 measured on 2026-11-29: two clips whose {@code position} had reached 792 ms and
 * 797 ms after the full 12 s window, both reporting no frame. Their decoders were working; the looper
 * that hands a {@code TextureView} its buffers was not.
 *
 * <p>That distinction is load-bearing because of what the verdict does. A confirmed silent clip goes into
 * {@code MediaManager.renderSilentVideoKeys} and is thereafter shown as its still preview, decoded
 * never — an in-memory but process-long decision that AGENTS.md insists is <em>not</em> written to the
 * server precisely because it states what this device did with a file rather than what the file is.
 * Making it from a stalled consumer retires every clip in a frame's library during the length of one
 * wedge, silently, with nothing in the log naming the cause.
 *
 * <p>So: a media clock that <em>moved</em> inside the window is positive evidence against silence, and
 * takes the still preview for this one cycle without any durable verdict. Everything else keeps the
 * behaviour this class inherits.
 */
public final class RenderSilentVerdict {

    public enum Decision {
        /** Not the last rung: descend, and form no opinion about the file. */
        DESCEND,
        /** Last rung, and nothing about the media clock argues otherwise: remember it as silent. */
        MARK_RENDER_SILENT,
        /** Last rung, but the clock advanced — the pixels are the frame's problem, not the file's. */
        STILL_WITHOUT_VERDICT,
    }

    private RenderSilentVerdict() {
    }

    /**
     * @param lastRung           whether the ladder has run out (the {@code FALLBACK} stage)
     * @param positionAtArmMs    the player's position at the start of the window being counted — stamped at
     *                           {@code prepared}, not when the deadline was armed — or {@code -1} when
     *                           nothing had been read yet. A caller must not substitute the {@code 0} an
     *                           unprepared player answers with: this method's {@code >= 0} guard reads that
     *                           as a baseline, and the verdict below then states an advance nobody measured.
     * @param positionNowMs      its position now, or {@code -1}
     */
    public static Decision decide(boolean lastRung, int positionAtArmMs, int positionNowMs) {
        if (!lastRung) {
            return Decision.DESCEND;
        }
        // Both readings have to be real to compare. A player that could not answer at either instant is
        // not evidence of anything, and the direction of that ignorance matters: it keeps today's
        // verdict rather than suppressing one that has no alternative explanation. An unmarked silent
        // clip is re-decoded on every cycle, which is the failure mode the ladder exists to stop.
        if (positionAtArmMs >= 0 && positionNowMs > positionAtArmMs) {
            return Decision.STILL_WITHOUT_VERDICT;
        }
        return Decision.MARK_RENDER_SILENT;
    }

    /** One clause for the log, naming which of the three it chose and on what evidence. */
    public static String explain(Decision decision, int positionAtArmMs, int positionNowMs) {
        switch (decision) {
            case DESCEND:
                return "descending one rung";
            case STILL_WITHOUT_VERDICT:
                return "media clock advanced " + position(positionAtArmMs) + " -> "
                        + position(positionNowMs) + " with no composited frame: a stalled consumer,"
                        + " not a silent file — showing the still for this cycle only, nothing remembered";
            case MARK_RENDER_SILENT:
            default:
                // Worded as what was observed, never as what is true of the file: this branch is also
                // the one a backwards step and an unreadable clock land in, and neither of those shows
                // that nothing was produced — they show that no advance could be seen. The verdict is
                // still taken (that is the conservative direction this class documents), and the
                // sentence says which of the three kinds of evidence it rests on.
                return "media clock at " + position(positionNowMs) + " (was "
                        + position(positionAtArmMs) + ") across the whole window: " + whyNoAdvance(
                        positionAtArmMs, positionNowMs)
                        + " — remembered as render-silent for this process";
        }
    }

    /** Why the clock ruled nothing out — named by which reading failed, since they fail differently. */
    private static String whyNoAdvance(int positionAtArmMs, int positionNowMs) {
        if (positionAtArmMs < 0) {
            // The window opened on a player that would not answer — pre-prepare, or a torn-down one.
            // Nothing about movement is knowable, which is not the same as knowing it did not move.
            return "the clock could not be read when the window opened, so movement was unmeasurable";
        }
        if (positionNowMs < 0) {
            return "the player stopped answering the position read, so nothing further is known";
        }
        if (positionNowMs < positionAtArmMs) {
            return "the position stepped backwards, which is a rewind rather than a pipeline that"
                    + " produced nothing";
        }
        return "no forward advance was observed";
    }

    /** A position, in milliseconds, or the reason there is not one. */
    private static String position(int positionMs) {
        return positionMs < 0 ? "unreadable" : positionMs + "ms";
    }
}
