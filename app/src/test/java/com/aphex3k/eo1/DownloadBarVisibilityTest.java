package com.aphex3k.eo1;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.aphex3k.eo1.MainActivity.DownloadBarAction;
import com.aphex3k.eo1.MainActivity.DownloadBarSignal;

/**
 * Every cell of the download bar's rule, plus the three interleavings that produced it.
 *
 * <p>The bar is one view shared by whichever transfer happens to be streaming, so each of these
 * verdicts exists because of a concrete ordering someone found:
 * <ul>
 *   <li>a prefetch's bytes reaching the UI thread after the counted download that let them through
 *       the gate failed — which re-showed a bar nothing would ever hide again;</li>
 *   <li>a close arriving after another thread started a new download — which blanked a transfer that
 *       was genuinely running;</li>
 *   <li>and the guard added for the second case hiding behind itself, so a chunked download left the
 *       previous file's fill frozen on screen, which is the stalled bar all over again.</li>
 * </ul>
 *
 * <p>What a JVM test cannot reach is that the callers consult this table at all: all three call sites
 * run on the UI thread through {@code runOnUiThread}, so that half is held by structure rather than by
 * a case here — the same caveat the TsPlayer gate documents.
 */
public class DownloadBarVisibilityTest {

    // --- a progress event, which is the only one that can legitimately fill the bar --------------

    @Test
    public void bytesFromACountedDownloadWithAKnownLengthShowTheirFraction() {
        assertEquals(DownloadBarAction.SHOW, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, 620, true, true));
    }

    /** The first race: the event passed the socket-thread gate, but the cycle closed behind it. */
    @Test
    public void bytesFromADownloadThatIsNoLongerCountedCannotReopenTheBar() {
        assertEquals(DownloadBarAction.HIDE, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, 620, false, true));
    }

    /**
     * The second race's counterpart. A chunked transfer has no denominator, so there is nothing to
     * draw — and the fill already on the bar belongs to a transfer that has ended. Showing nothing is
     * less false than showing someone else's progress.
     */
    @Test
    public void bytesWithNoFractionClearThePreviousTransfersFillRatherThanKeepIt() {
        assertEquals(DownloadBarAction.HIDE, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, -1, true, true));
    }

    @Test
    public void bytesWithNoFractionAndNothingCountedHideTheBar() {
        assertEquals(DownloadBarAction.HIDE, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, -1, false, true));
    }

    // --- the rotation's licence to draw, which is the bar's whole meaning ------------------------

    /**
     * A counted download that the panel is not waiting on draws nothing. This is the report the bar used
     * to answer with: a white strip for every transfer, so an operator could not tell a frame that is
     * behind from one merely staging its next asset early — which is the normal, healthy case.
     */
    @Test
    public void bytesFromADownloadTheRotationIsNotWaitingOnDrawNothing() {
        assertEquals(DownloadBarAction.HIDE, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, 620, true, false));
    }

    /**
     * The same bytes after the tick expired draw. Nothing else about the transfer changed: what changed is
     * that the panel is now overdue for the asset this download is the reason for.
     */
    @Test
    public void bytesFromADownloadStillRunningWhenTheTimerExpiredDraw() {
        assertEquals(DownloadBarAction.SHOW, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, 620, true, true));
    }

    /**
     * A licence that closes while bytes are still moving takes the bar with it, rather than leaving a
     * fraction of a superseded wait standing on the wall. A progress event is what notices, and reads
     * arrive continuously for as long as a body is open.
     */
    @Test
    public void theBarComesDownWhenThePanelStopsBeingLateEvenThoughBytesStillMove() {
        assertEquals(DownloadBarAction.SHOW, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, 400, true, true));
        assertEquals(DownloadBarAction.HIDE, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, 420, true, false));
    }

    // --- terminal events, which speak for a transfer and not for the one on screen ---------------

    /** A's end-of-body must not blank B, which is counted and streaming. */
    @Test
    public void aFinishedTransferCannotBlankOneStillRunning() {
        // UNCHANGED, deliberately: the finish carries no new information (the last data read already said
        // contentLength/contentLength), and with the fill clamped to a maximum, letting a small transfer's end
        // draw 100% would pin the bar at full for the rest of a window a larger one is still filling.
        assertEquals(DownloadBarAction.UNCHANGED, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_FINISHED, 1000, true, true));
        // And not with the licence off either. The licence lives inside the progress branch on purpose: a
        // finish that hid would zero the in-flight clocks of the transfer still streaming, which is the
        // bug this cell and AGENTS.md's "downloadBytesCounted does not consult it" both forbid.
        assertEquals(DownloadBarAction.UNCHANGED, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_FINISHED, 1000, true, false));
    }

    /** With nothing else up, the finish is the end of the window. */
    @Test
    public void aFinishedTransferWithNothingElseCountedHidesTheBar() {
        assertEquals(DownloadBarAction.HIDE, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_FINISHED, 1000, false, true));
    }

    /** A close is an edge, not a verdict: if another transfer is counted, this is not the last. */
    @Test
    public void aCloseThatFindsANewerDownloadCountedStandsAside() {
        assertEquals(DownloadBarAction.UNCHANGED, MainActivity.downloadBarAction(
                DownloadBarSignal.CYCLE_CLOSED, 0, true, true));
        assertEquals("the licence grants no close power over a transfer that is still counted",
                DownloadBarAction.UNCHANGED, MainActivity.downloadBarAction(
                        DownloadBarSignal.CYCLE_CLOSED, 0, true, false));
    }

    @Test
    public void theLastCloseEndsTheWindow() {
        assertEquals(DownloadBarAction.HIDE, MainActivity.downloadBarAction(
                DownloadBarSignal.CYCLE_CLOSED, 0, false, true));
    }

    // --- the orderings, walked ------------------------------------------------------------------

    /**
     * Standing aside cannot strand the bar. A close only declines while a download is counted, and
     * every counted download retires the count in its {@code finally}, so the close that finds the
     * count at zero is whichever download ends last.
     */
    @Test
    public void aStoodAsideCloseIsFollowedByTheLastDownloadsOwn() {
        assertEquals(DownloadBarAction.UNCHANGED, MainActivity.downloadBarAction(
                DownloadBarSignal.CYCLE_CLOSED, 0, true, true));
        assertEquals(DownloadBarAction.SHOW, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, 400, true, true));
        assertEquals(DownloadBarAction.HIDE, MainActivity.downloadBarAction(
                DownloadBarSignal.CYCLE_CLOSED, 0, false, true));
    }

    /**
     * The case the guard for the previous test would otherwise allow: A shows 62%, its close stands
     * aside because B started in the gap, and B has no {@code Content-Length}. A's fill must not
     * survive B's first event.
     */
    @Test
    public void aChunkedDownloadFollowingAFinishedKnownLengthOneDoesNotKeepItsFill() {
        assertEquals(DownloadBarAction.SHOW, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, 620, true, true));
        assertEquals(DownloadBarAction.UNCHANGED, MainActivity.downloadBarAction(
                DownloadBarSignal.CYCLE_CLOSED, 0, true, true));
        assertEquals(DownloadBarAction.HIDE, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, -1, true, true));
    }

    // --- the in-flight clocks, which answer the same two questions differently -------------------

    @Test
    public void bytesFromACountedTransferAreEvidenceTheDownloadIsInFlight() {
        assertTrue(MainActivity.downloadBytesCounted(DownloadBarSignal.TRANSFER_PROGRESS, true));
    }

    /**
     * The fourth round's race. A prefetch passes the forwarding gate while a counted download is up,
     * stops, and resumes after that download's close has cleared the clocks. Stamping there reports a
     * transfer that has ended, and the next download inherits a start time that is not its own.
     */
    @Test
    public void bytesArrivingAfterTheCloseAreNotEvidenceOfAnything() {
        assertFalse(MainActivity.downloadBytesCounted(DownloadBarSignal.TRANSFER_PROGRESS, false));
    }

    /** A finish and a close both say the window is ending, not that bytes are moving now. */
    @Test
    public void aTerminalEventDoesNotStampTheClocks() {
        assertFalse(MainActivity.downloadBytesCounted(DownloadBarSignal.TRANSFER_FINISHED, true));
        assertFalse(MainActivity.downloadBytesCounted(DownloadBarSignal.CYCLE_CLOSED, true));
    }

    /**
     * Bytes with no declared length: they keep the transfer alive in the clocks, and still draw no
     * bar. The two rules differ here on purpose — an undeclared {@code Content-Length} is a missing
     * denominator, not a missing download.
     */
    @Test
    public void undeclaredLengthBytesStillStampEvenThoughTheyDrawNothing() {
        assertTrue(MainActivity.downloadBytesCounted(DownloadBarSignal.TRANSFER_PROGRESS, true));
        assertEquals(DownloadBarAction.HIDE, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, -1, true, true));
    }

    // --- the value, not just the action ----------------------------------------------------------

    /**
     * The table decides <em>whether</em> to draw; this decides <em>what</em>, and the rule is that a window
     * fills forward only. The report this pins is "the bar animates backwards and forwards" from a frame
     * whose download was never restarting at all: a retry inside one counted acquisition opens a second
     * response body, and every body counts its bytes from zero — so attempt 2 of a 400 MB clip redraws the
     * bar at 2% while the transfer it belongs to is 60% done. Attribution fixes which transfer speaks; only
     * a carried high-water fixes a transfer that restarts itself.
     */
    @Test
    public void aWindowFillsForwardOnlyAndNeverLessThanTheLastEventSaid() {
        assertEquals(20, MainActivity.downloadBarFill(20, -1));
        assertEquals(620, MainActivity.downloadBarFill(620, 20));
        assertEquals("a retried body restarts at 20 of its own count; the bar does not",
                620, MainActivity.downloadBarFill(20, 620));
        assertEquals("a full transfer stays full, it does not exceed its own window",
                1000, MainActivity.downloadBarFill(1000, 999));
        assertEquals("and if a caller ever hands it no denominator, it hands back no value rather than "
                + "inventing the previous one", -1, MainActivity.downloadBarFill(-1, 620));
    }

    /**
     * "It never fills to 100%" was the other half of the report, and the cause was never the terminal row: the
     * read that carries a body's last bytes is an ordinary data read, so full is drawn by the same cell as
     * every other fraction. What kept the bar low was the mixing of transfers (attribution's job) and a retry
     * re-zeroing one transfer's own counter (the clamp's job). This pins the arithmetic so a future edit
     * cannot rediscover the "fix" of drawing {@code done} — and checks the clamp stops at full rather than
     * above it.
     */
    @Test
    public void fullIsReachedByDataAndTheClampStopsThere() {
        long length = 400L * 1024 * 1024;
        assertEquals("the last data read is the one that says 100%",
                1000, MainActivity.downloadBarPermille(length, length));
        assertEquals(DownloadBarAction.SHOW, MainActivity.downloadBarAction(
                DownloadBarSignal.TRANSFER_PROGRESS, 1000, true, true));
        assertEquals("the terminal -1 read repeats those totals and changes nothing",
                DownloadBarAction.UNCHANGED, MainActivity.downloadBarAction(
                        DownloadBarSignal.TRANSFER_FINISHED, 1000, true, true));
        assertEquals(1000, MainActivity.downloadBarFill(1000, 994));
        assertEquals("and a fill cannot exceed the window it belongs to",
                1000, MainActivity.downloadBarFill(1000, 1000));
    }

    /**
     * Reset is the other half of a monotone rule: without it, a bar would open at the last big file's 90%
     * for a thumbnail. {@link MainActivity}'s only reset is the hide, so an event sequence that ends in a
     * hide starts clean and one that never hides cannot go backwards.
     */
    @Test
    public void theHighWaterEndsWithTheWindowThatOpenedIt() {
        int shown = -1;
        shown = MainActivity.downloadBarFill(900, shown);
        assertEquals(900, shown);
        assertEquals(DownloadBarAction.HIDE, MainActivity.downloadBarAction(
                DownloadBarSignal.CYCLE_CLOSED, 0, false, true));
        shown = -1;                                       // hideDownloadBar()'s reset
        assertEquals("the next transfer starts from nothing, not from the last one's 90%",
                5, MainActivity.downloadBarFill(5, shown));
    }
}
