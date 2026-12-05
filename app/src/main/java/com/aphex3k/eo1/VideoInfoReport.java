package com.aphex3k.eo1;

/**
 * How often a {@code MediaPlayer} info callback is worth a line in {@code files/eo1-app.log}, and what
 * the ones that were not worth one said.
 *
 * <p>This exists because of a measurement. On the Kitchen EO1 (192.168.1.80, release 21, 2026-12-03),
 * {@code GET /log/file}'s 200-line window spanned <b>5.5 minutes and was 100 % one row</b> —
 * {@code video: rendering start extra=0} — and inside a diagnostics report's 400-line window it was
 * <b>213 of 400 lines</b>. It comes from one statement in {@code MainActivity.onInfo}, and it is a
 * second instance of the defect {@code BrightnessReportRule} records for the light sensor, from a
 * producer roughly twenty times busier: at ~40 lines a minute the durable transcript — the only record
 * that outlives logcat's ~13 minutes, which is the whole reason AGENTS.md sends an operator to the file
 * instead — reached back a quarter as far as logcat did. That inverts the rule it exists to serve.
 *
 * <p>What the row means is not settled and is not claimed here. {@code MEDIA_INFO_VIDEO_RENDERING_START}
 * normally arrives once between {@code prepare} and the first frame; a repeat says the player re-signalled
 * first frame, and on this frame it did so ~40 times a minute while {@code frameGapMs} sat at ~6600 ms —
 * so ten signals a second about pictures reaching the screen roughly once every six seconds. Two readings
 * fit that (a renderer restarting, or a sink recovering one buffer at a time) and nothing in this repo
 * distinguishes them. What matters for the log is that a repeat adds no information about the <em>file</em>
 * — the three events this handler sees feed no state, no watchdog and no decision anywhere, they only log —
 * while their <em>rate</em> is a genuine second measurement of how starved the pipeline is, taken from
 * inside the player rather than from a draw pass. So repeats are counted rather than written, and the
 * count is what gets reported: folding must not throw the rate away, or silencing the flood would also
 * destroy the evidence the flood was carrying.
 *
 * <p>The clock contract is {@code SystemClock.elapsedRealtime()}, never the wall clock, for gate 4 of
 * {@code docs/TRUST.md}: these frames do no time sync and are power-cycled routinely, so a forward
 * correction would fire the heartbeat early and a backward one would suppress it. Wall time appears only
 * as the label on the folded line, which a human reads against a file whose own stamps are wall time —
 * the same split {@code BrightnessReportRule.foldedLine} documents, and it borrows that class's
 * {@code clockText} rather than re-typing a formatter, for the reason {@code LogWindow.HALF_BYTES} quotes
 * {@code AppLogger.MAX_FILE_BYTES} for. The two classes' <em>rules</em> stay separate: this one counts
 * player events, that one quantises a lamp.
 *
 * <p>Free of {@code android.*} by design — the standing reason in this package ({@code VideoRoutingRule},
 * {@code VideoLoopSeamRule}, {@code FrameGapWindow}): the whole product rule is arithmetic, and its caller
 * is an {@code Activity} behind a live player. Unlike those pure functions this one is deliberately
 * <b>stateful</b>, because the gap it closes is not the decision but the wiring: no test in this repo
 * exercised a producer being gated before it reached {@code AppLogger} (there is no reference to
 * {@code onInfo} or {@code describeMediaInfo} anywhere under {@code app/src/test}). Putting the window and
 * the verdict in one object makes both halves testable without a looper, which is what
 * {@code BrightnessManagerTest} has to reach through a manager double.
 *
 * <p>Thread note: one {@code MediaPlayer} delivers event callbacks on the looper of the thread that
 * created it, which here is the main thread ({@code TextureVideoView} forwards {@code onInfo} with no
 * handler hop), and {@code TsVideoView} never calls it at all — so in practice this object has a single
 * writer, the UI thread, and {@code TsPlayer} frames never reach it. No field is volatile for that reason,
 * and none is read off-thread: the folded line goes straight out to the log rather than into a report.
 */
public final class VideoInfoReport {

    /**
     * The longest a flooding player may go without a line of any kind. Milliseconds.
     *
     * <p>This is the change's own failure mode, and it is the standing rule in this repository: a mechanism
     * that can go quiet must not be readable as health. Without a ceiling, a renderer that restarts forever
     * with no buffering edge in between would leave <em>nothing</em> in the durable log about the ten
     * minutes it spent doing it — a strictly worse record than the flood it replaced. On the heartbeat the
     * ordinary row is written again, so the worst case is one pair of lines per window per clip instead of
     * one line every 1.5 seconds.
     */
    public static final long HEARTBEAT_MS = 15L * 60L * 1000L;

    /**
     * Key of the row that carries what the suppressed events said. Declared here because
     * {@code MainActivity} writes it and {@code DebugBoard.FRAME_SCOPED} lists it; the two must stay in
     * step.
     *
     * <p>Frame-scoped rather than {@code VIDEO_SCOPED} on purpose. By the time a window closes the panel may
     * hold the next asset, and a video-scoped row is then filtered out as not-about-the-panel — the exact
     * mistake {@code MainActivity.noteDisplayFailure} records for the other row that has to outlive its
     * subject. The asset it describes is named <em>inside</em> the text, which is the only combination that
     * both survives the handoff and does not print one clip's numbers over another's photograph.
     */
    public static final String FOLDED_KEY = "video renderer restarts";

    /** The media clock could not be read for that event, so the folded line says so rather than guessing. */
    public static final int NO_POSITION = -1;

    private boolean haveRenderingStart;
    private int foldedCount;
    /** Monotonic: opens the window and drives the heartbeat. */
    private long windowOpenedElapsedMs;
    /** Label only: never used for an interval. */
    private long windowOpenedEpochMs;
    private long windowClosedElapsedMs;
    private int firstPositionMs = NO_POSITION;
    private int lastPositionMs = NO_POSITION;
    /**
     * The file this window belongs to, remembered rather than passed per flush: the row is frame-scoped (see
     * {@link #FOLDED_KEY}), so it has to name its own subject, and a caller that flushes from four different
     * places would otherwise have four chances to name the <em>wrong</em> one — which is the stale-report
     * shape this repository keeps rediscovering. {@link #startAttempt(String)} moves it at the only moment
     * the answer can change.
     */
    private String subject;

    /**
     * A new display attempt, which is the only boundary that makes a fresh count meaningful: two clips'
     * restarts in one number describes neither.
     *
     * <p>Returns the line the <em>previous</em> attempt folded, named with that attempt's file, or
     * {@code ""} — the caller writes it before anything about the new attempt is logged, so an attempt that
     * ended without ever earning another line still leaves its evidence behind. It is the return value
     * rather than a separate {@code flush()} call because the flush is easy to forget and impossible to
     * skip when it is the only way to start over.
     *
     * @param newSubject the file name this attempt is showing, or {@code null} when unknown
     */
    public String startAttempt(String newSubject) {
        String line = takeFoldedLine();
        haveRenderingStart = false;
        subject = newSubject;
        return line;
    }

    /**
     * A {@code MEDIA_INFO_VIDEO_RENDERING_START} arrived.
     *
     * @param monotonicNowMs {@code SystemClock.elapsedRealtime()} at the callback
     * @param wallNowMs      {@code System.currentTimeMillis()} at the callback — label only
     * @param positionMs     where the media clock stood, taken from a value the caller <b>already holds</b>
     *                       (the position watchdog's own last reading). It must never be a fresh
     *                       {@code getCurrentPosition()}: this callback fires ~40 times a minute on the
     *                       thread that draws, and a native player read per event is precisely the hazard
     *                       the stall snapshots exist to find. Held by structure and comment, not by a test.
     * @return {@code true} when this event earns its own row — the first of the attempt, or a heartbeat.
     *         The caller then writes {@link #takeFoldedLine(String)} (if non-empty) <em>above</em> the row,
     *         the placement {@code BrightnessManager} uses for the same reason.
     */
    public boolean noteRenderingStart(long monotonicNowMs, long wallNowMs, int positionMs) {
        if (!haveRenderingStart) {
            haveRenderingStart = true;
            return true;
        }
        if (foldedCount > 0 && monotonicNowMs - windowOpenedElapsedMs >= HEARTBEAT_MS) {
            return true;
        }
        noteFolded(monotonicNowMs, wallNowMs, positionMs);
        return false;
    }

    /**
     * Flush any folded window and clear it: the line to write, or {@code ""} when nothing was suppressed.
     *
     * <p>Buffering edges are transitions and always earn their row — a press is not a sample, and a stall
     * that starts and ends is not noise — but the suppressed events that happened between that row and the
     * last one belong immediately above it, not lost behind it.
     */
    public String takeFoldedLine() {
        String line = foldedLine(foldedCount, windowOpenedEpochMs,
                windowClosedElapsedMs - windowOpenedElapsedMs,
                firstPositionMs, lastPositionMs, subject);
        clearFold();
        return line;
    }

    /** True while events are being counted without a line of their own. For callers and tests, not for the log. */
    public boolean hasFoldedEvents() {
        return foldedCount > 0;
    }

    private void noteFolded(long monotonicNowMs, long wallNowMs, int positionMs) {
        if (foldedCount == 0) {
            windowOpenedElapsedMs = monotonicNowMs;
            windowOpenedEpochMs = wallNowMs;
            firstPositionMs = positionMs;
        }
        foldedCount++;
        // A monotonic clock does not go backwards; clamping costs nothing and keeps a caller that passed
        // the wrong one of its two stamps from producing a negative span, which would read as a duration.
        windowClosedElapsedMs = monotonicNowMs < windowOpenedElapsedMs
                ? windowOpenedElapsedMs : monotonicNowMs;
        if (positionMs != NO_POSITION) {
            lastPositionMs = positionMs;
        }
    }

    private void clearFold() {
        foldedCount = 0;
        windowOpenedElapsedMs = 0L;
        windowOpenedEpochMs = -1L;
        windowClosedElapsedMs = 0L;
        firstPositionMs = NO_POSITION;
        lastPositionMs = NO_POSITION;
    }

    /**
     * The folded window as one physical line, or {@code ""} when {@code count <= 0}.
     *
     * <pre>
     * "IMG_0247.mp4 38 folded since 19:16:02 over 563s: pos 3368-56096"
     * "IMG_0247.mp4 38 folded since 19:16:02 over 563s: pos unknown"
     * "38 folded since 19:16:02 over 563s: pos 3368-56096"
     * </pre>
     *
     * <p>ASCII hyphen for the position range and a plain {@code s} suffix: this string lands in a line
     * formatted {@code yyyy-MM-dd HH:mm:ss I [EO1] <key>: <value>} that an operator greps at 3 a.m. The
     * positions are the media clock at the first and last suppressed event, so a reader can tell "the
     * renderer re-signalled 38 times across a whole lap" from "…38 times inside the same 40 ms", which is
     * the difference between a restarting player and a stuttering one. {@code pos unknown} is said rather
     * than omitted: the count came from somewhere, and a line that silently drops half its evidence is how
     * the next reader starts guessing.
     *
     * <p>{@code subject} is the file name the attempt was showing — inside the text, because the row itself
     * is frame-scoped (see {@link #FOLDED_KEY}) and a frame-scoped row about one asset that does not name it
     * is anonymous by the time anyone reads it.
     */
    static String foldedLine(int count, long openedEpochMs, long spanMs,
                             int firstPositionMs, int lastPositionMs, String subject) {
        if (count <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(96);
        if (subject != null && !subject.isEmpty()) {
            sb.append(subject).append(' ');
        }
        sb.append(count).append(" folded since ").append(BrightnessReportRule.clockText(openedEpochMs))
                .append(" over ").append(spanMs < 0L ? 0L : spanMs / 1000L).append("s: ");
        if (firstPositionMs == NO_POSITION) {
            sb.append("pos unknown");
        } else if (lastPositionMs == NO_POSITION || lastPositionMs == firstPositionMs) {
            sb.append("pos ").append(firstPositionMs).append(" unchanged");
        } else {
            sb.append("pos ").append(firstPositionMs).append('-').append(lastPositionMs);
        }
        return sb.toString();
    }
}
