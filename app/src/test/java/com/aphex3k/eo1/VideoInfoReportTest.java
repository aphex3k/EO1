package com.aphex3k.eo1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Calendar;
import java.util.Locale;

/**
 * The gate that decides when a {@code MediaPlayer} info callback earns a line in
 * {@code files/eo1-app.log}, and what the ones that did not get said.
 *
 * <p>Pinned on the Kitchen EO1's own numbers: release 21 (2026-12-03) had <b>213 of a report's 400 log
 * lines</b> and <b>200 of {@code /log/file}'s 200</b> as {@code video: rendering start extra=0}, ~40 a
 * minute, which put the durable record 5.5 minutes deep — a quarter of what logcat holds, inverting the rule
 * AGENTS.md uses to send an operator to the file instead. The tests below are the reason that stopped, and
 * the fold line is the reason the rate is still measurable afterwards: a fix that only deleted the rows
 * would have traded a flood for silence about the same starved pipeline.
 *
 * <p>Unlike the sibling rules in this package this one is a stateful object rather than a pure predicate, so
 * the <em>sequence</em> is under test, not only the decision — which is the point. The gap this closes is
 * that nothing here was reachable from a JVM before, because the decision lived in an anonymous listener
 * inside an {@code Activity}: there is no reference to {@code onInfo} or {@code describeMediaInfo} anywhere
 * under {@code app/src/test}.
 */
public class VideoInfoReportTest {

    /** One second between signals: round numbers, so a wrong window boundary shows up as an odd span. */
    private static final long STEP_MS = 1_000L;

    /** A rate above anything the frames have shown, so a test is not merely testing a short run. */
    private static final int MEASURED_EVENTS_PER_MINUTE = 40;

    /**
     * A wall clock deliberately unrelated to the monotonic one. A label must never be able to influence a
     * decision, and the two arguments are adjacent — which is how a later edit would quietly collapse them.
     */
    private static final long WALL_LABEL_MS = 1_796_356_446_687L;

    private static long epochAt(int hour, int minute, int second) {
        Calendar calendar = Calendar.getInstance();
        calendar.set(Calendar.HOUR_OF_DAY, hour);
        calendar.set(Calendar.MINUTE, minute);
        calendar.set(Calendar.SECOND, second);
        calendar.set(Calendar.MILLISECOND, 0);
        return calendar.getTimeInMillis();
    }

    private static String clockOf(long epochMs) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(epochMs);
        return String.format(Locale.US, "%02d:%02d:%02d", calendar.get(Calendar.HOUR_OF_DAY),
                calendar.get(Calendar.MINUTE), calendar.get(Calendar.SECOND));
    }

    /** The line's shape, derived by a second route rather than by calling the renderer under test. */
    private static String expectedLine(int count, long openedEpochMs, long spanMs,
                                       int first, int last, String subject) {
        return (subject == null || subject.isEmpty() ? "" : subject + " ")
                + count + " folded since " + clockOf(openedEpochMs) + " over " + (spanMs / 1000L) + "s: pos "
                + (first == VideoInfoReport.NO_POSITION ? "unknown"
                : first == last ? first + " unchanged" : first + "-" + last);
    }

    // ---------------------------------------------------------------- what earns a line

    /**
     * The first {@code rendering start} of an attempt is the one thing this callback genuinely reports: a
     * frame exists. It must be written whatever the object remembers, including right after a handoff.
     */
    @Test
    public void theFirstRenderingStartOfAnAttemptIsAlwaysWritten() {
        VideoInfoReport report = new VideoInfoReport();
        assertTrue(report.noteRenderingStart(0L, WALL_LABEL_MS, 0));
        assertFalse("a second signal in the same attempt is not a second fact",
                report.noteRenderingStart(STEP_MS, WALL_LABEL_MS + STEP_MS, 40));

        report.startAttempt("next.mp4");
        assertTrue("a new attempt must report its own first frame",
                report.noteRenderingStart(2 * STEP_MS, WALL_LABEL_MS, 0));
    }

    /**
     * The flood itself: repeats inside one attempt are counted, not written. Asserted at a length the frames
     * actually produced rather than at three events, because a gate that only holds for a short run is a
     * gate a real clip walks straight out of.
     */
    @Test
    public void aRepeatedRenderingStartIsCountedNotWritten() {
        VideoInfoReport report = new VideoInfoReport();
        int written = 0;
        for (int i = 0; i < MEASURED_EVENTS_PER_MINUTE; i++) {
            if (report.noteRenderingStart(i * STEP_MS, WALL_LABEL_MS + i * STEP_MS, i * 100)) {
                written++;
            }
        }
        assertEquals("40 signals in a minute must cost one line, not forty", 1, written);
        assertTrue(report.hasFoldedEvents());
    }

    /**
     * A renderer that <em>only</em> ever restarts must still leave a trace: silence readable as health is the
     * standing failure mode in this repository, and it is the reason a heartbeat exists rather than a plain
     * once-per-attempt gate. The window opens at the first suppressed event, so the ceiling is measured from
     * there — not from the attempt, and not from the last written line.
     */
    @Test
    public void aRendererThatOnlyRestartsStillWritesEveryHeartbeat() {
        VideoInfoReport report = new VideoInfoReport();
        assertTrue(report.noteRenderingStart(0L, WALL_LABEL_MS, 0));

        long windowOpenedAt = STEP_MS;
        int folded = 0;
        for (long now = windowOpenedAt; now < windowOpenedAt + VideoInfoReport.HEARTBEAT_MS;
             now += STEP_MS) {
            assertFalse("nothing may be written inside a window",
                    report.noteRenderingStart(now, WALL_LABEL_MS + now, (int) (now / 4L)));
            folded++;
        }
        assertEquals("one event per second for a whole window",
                VideoInfoReport.HEARTBEAT_MS / STEP_MS, folded);
        assertTrue("the window is full, so the next signal is written",
                report.noteRenderingStart(windowOpenedAt + VideoInfoReport.HEARTBEAT_MS,
                        WALL_LABEL_MS, (int) (windowOpenedAt / 4L)));
    }

    /**
     * The heartbeat is a monotonic question. These frames run no time sync (gate 4 of
     * {@code docs/TRUST.md}), so a caller that passed the wall clock here would fire the heartbeat on a
     * correction — or, stepped backwards, hold it off for the life of the attempt.
     */
    @Test
    public void theHeartbeatIsMeasuredOnTheMonotonicClockAlone() {
        VideoInfoReport report = new VideoInfoReport();
        assertTrue(report.noteRenderingStart(0L, 1_000_000_000_000L, 0));
        report.noteRenderingStart(STEP_MS, 1_796_356_446_687L, 40);
        assertFalse("an enormous wall-clock jump is not an interval",
                report.noteRenderingStart(2 * STEP_MS, 9_999_999_999_999L, 80));
    }

    // ---------------------------------------------------------------- what happens to the rest

    /**
     * A handoff flushes. An attempt whose entire record was a folded window must not lose it — that attempt
     * is precisely the one nobody else will ever describe.
     */
    @Test
    public void aNewAttemptFlushesWhatThePreviousOneFolded() {
        VideoInfoReport report = new VideoInfoReport();
        long opened = epochAt(19, 16, 2);
        report.startAttempt("IMG_0247.mp4");
        assertTrue(report.noteRenderingStart(0L, opened, 3_368));
        for (int i = 1; i <= 38; i++) {
            report.noteRenderingStart(i * STEP_MS, opened + i * STEP_MS, 3_368 + i * 1_400);
        }
        // The window is the interval of the <em>suppressed</em> events: it opens at i=1, not at the attempt.
        assertEquals(expectedLine(38, opened + STEP_MS, 37 * STEP_MS, 4_768, 3_368 + 38 * 1_400,
                "IMG_0247.mp4"), report.startAttempt("IMG_0248.mp4"));
        assertEquals("and a flush is a take, not a peek", "", report.takeFoldedLine());
    }

    /**
     * The flush names the attempt the events came from, never the one that happens to be on the wall when
     * somebody finally asks: {@code startAttempt} moves the subject at the only moment it can change, so a
     * handoff cannot label the previous clip's evidence with the next clip's name.
     */
    @Test
    public void theFoldedLineNamesTheAttemptItWasCollectedFrom() {
        VideoInfoReport report = new VideoInfoReport();
        report.startAttempt("first.mp4");
        assertTrue(report.noteRenderingStart(0L, epochAt(10, 0, 0), 0));
        report.noteRenderingStart(STEP_MS, epochAt(10, 0, 1), 500);
        assertTrue(report.startAttempt("second.mp4").startsWith("first.mp4 1 folded"));
        assertTrue("the new attempt's own first signal is an event, not a fold",
                report.noteRenderingStart(2 * STEP_MS, epochAt(10, 0, 2), 900));
        report.noteRenderingStart(3 * STEP_MS, epochAt(10, 0, 3), 1_400);
        assertTrue(report.takeFoldedLine().startsWith("second.mp4 1 folded"));
    }

    /**
     * The flush that precedes a written row is the placement the sensor gate uses: the suppressed evidence
     * goes <em>above</em> the line that closes the window, so a reader meeting the pair sees the interval
     * before its endpoint. A buffering edge is such a close — an edge is an event, not a sample.
     */
    @Test
    public void aBufferingEdgeCarriesItsFoldAboveItsOwnRow() {
        VideoInfoReport report = new VideoInfoReport();
        long opened = epochAt(9, 4, 1);
        report.startAttempt("clip.mov");
        report.noteRenderingStart(0L, opened, 100);
        report.noteRenderingStart(STEP_MS, opened + STEP_MS, 260);
        String folded = report.takeFoldedLine();
        assertTrue(folded, folded.startsWith("clip.mov 1 folded since " + clockOf(opened + STEP_MS)));
        assertEquals("a second flush is empty, so no row is ever preceded by a phantom",
                "", report.takeFoldedLine());
    }

    /** A window with nothing in it is not a line: the caller writes nothing, and must not be handed "". */
    @Test
    public void aWindowWithNothingFoldedIsNoLineAtAll() {
        VideoInfoReport report = new VideoInfoReport();
        report.startAttempt("a.mp4");
        report.noteRenderingStart(0L, epochAt(12, 0, 0), 0);
        assertEquals("", report.takeFoldedLine());
        assertEquals("", report.startAttempt("b.mp4"));
        assertEquals("", VideoInfoReport.foldedLine(0, epochAt(12, 0, 0), 60_000L, 0, 10, "a.mp4"));
    }

    /**
     * The count is only half the evidence; the positions are what tell a restarting renderer (a whole lap)
     * from a stuttering one (the same 40 ms), so the window has to carry both ends. ASCII hyphen, plain
     * {@code s}: this string lands in a greppable line, not in prose.
     */
    @Test
    public void theFoldedLineNamesCountSpanAndPositions() {
        long opened = epochAt(19, 16, 2);
        assertEquals("IMG_0247.mp4 38 folded since " + clockOf(opened) + " over 563s: pos 3368-56096",
                VideoInfoReport.foldedLine(38, opened, 563_000L, 3_368, 56_096, "IMG_0247.mp4"));
        assertEquals("a clock that never moved between two events says unchanged, not a range",
                "4 folded since " + clockOf(opened) + " over 1s: pos 900 unchanged",
                VideoInfoReport.foldedLine(4, opened, 1_000L, 900, 900, null));
        assertEquals("and a clock that could not be read is admitted, not guessed",
                "4 folded since " + clockOf(opened) + " over 1s: pos unknown",
                VideoInfoReport.foldedLine(4, opened, 1_000L,
                        VideoInfoReport.NO_POSITION, VideoInfoReport.NO_POSITION, null));
    }

    /**
     * A position the caller could not read must neither extend a range nor erase one: the readings that came
     * from the watchdog stand, and the gap in the middle is invisible rather than a false {@code -1} end.
     */
    @Test
    public void anUnreadablePositionLeavesTheRangeTheOtherReadingsEstablished() {
        VideoInfoReport report = new VideoInfoReport();
        long opened = epochAt(8, 0, 0);
        assertTrue(report.noteRenderingStart(0L, opened, 1_000));                       // written
        report.noteRenderingStart(STEP_MS, opened + STEP_MS, 9_000);                    // opens the window
        report.noteRenderingStart(2 * STEP_MS, opened + 2 * STEP_MS, VideoInfoReport.NO_POSITION);
        report.noteRenderingStart(3 * STEP_MS, opened + 3 * STEP_MS, 12_000);
        assertEquals(expectedLine(3, opened + STEP_MS, 2 * STEP_MS, 9_000, 12_000, null),
                report.takeFoldedLine());
    }

    /**
     * The measured case stated as the reduction, because line count is this class's whole product and
     * everything else about it is a comment: fifteen minutes of the Kitchen EO1's flooding must cost one
     * line, not six hundred.
     */
    @Test
    public void theMeasuredFloodBecomesOneLinePerWindow() {
        VideoInfoReport report = new VideoInfoReport();
        int written = 0;
        int events = MEASURED_EVENTS_PER_MINUTE * 15;
        for (int i = 0; i < events; i++) {
            if (report.noteRenderingStart((long) i * (60_000L / MEASURED_EVENTS_PER_MINUTE),
                    epochAt(19, 0, 0) + (long) i * (60_000L / MEASURED_EVENTS_PER_MINUTE), i * 100)) {
                written++;
            }
        }
        assertEquals(events, MEASURED_EVENTS_PER_MINUTE * 15);
        assertEquals("600 signals over fifteen minutes cost one line, and one folded window", 1, written);
        assertTrue("the count of what was suppressed is still there to be read",
                report.hasFoldedEvents());
    }

    /**
     * The key the fold is written under is declared here and listed in the board's frame-scoped set. Drift
     * on either side puts the row back under the asset filter, where it cannot be read.
     */
    @Test
    public void theFoldedKeyIsDeclaredWhereTheBoardListsIt() {
        assertTrue("DebugBoard.FRAME_SCOPED must name VideoInfoReport.FOLDED_KEY",
                DebugBoard.FRAME_SCOPED.contains(VideoInfoReport.FOLDED_KEY));
        assertFalse("a fold spans attempts, so it is a frame fact and never a video measurement",
                DebugBoard.videoScoped(VideoInfoReport.FOLDED_KEY, false));
    }
}
