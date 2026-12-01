package com.aphex3k.eo1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * That a slow clip can be told from a healthy one in the durable log, from the numbers the app already
 * keeps.
 *
 * <p>The failure this pins is a reading, not an arithmetic error. AGENTS.md records an EO2 lap in which
 * ~6 s of wall produced 255 ms of media while every field around it looked normal — including the seam
 * line's own {@code rate=1.00x}, which is one 5 s window that re-anchors on every backwards step and so
 * never spanned the interval it appeared to describe. Across 99 seam lines from 14 clip identities that
 * single value printed anywhere from 0.00x to 1.74x and excluded nothing. A reader is entitled to
 * conclude "uniformly slow" from a minimum and "one odd window" from a maximum; they are not entitled
 * to either conclusion from the freshest sample alone, which is all this line used to carry.
 */
public class PlaybackRateReportTest {

    @Test
    public void theFreshestWindowIsNeverTheWholeAnswer() {
        String line = PlaybackRateReport.describe(100, 6, 102, 48);
        assertTrue("the leading value is the freshest window", line.startsWith("1.00x"));
        assertTrue("and the minimum is what actually indicts a lap", line.contains("min 0.06x"));
        assertTrue(line.contains("max 1.02x"));
        assertTrue("the count states how much of the attempt any of it covers",
                line.contains("48 window(s)"));
    }

    /**
     * The EO1 case from 2026-11-29: a clip whose media clock advanced at roughly a twentieth of
     * realtime. The old line read {@code rate=1.00x} beside it, because the window it measures had
     * re-anchored at the restart.
     */
    @Test
    public void aStalledConsumerReadsAsStalled() {
        assertEquals("0.06x/min 0.06x/max 0.07x/over 3 window(s)",
                PlaybackRateReport.describe(6, 6, 7, 3));
    }

    @Test
    public void aFreshAttemptSaysItHasNoWindowRatherThanZero() {
        // "0.00x" would be a false statement about a clip that had simply not been sampled yet — and
        // the one value an operator most reliably acts on.
        assertEquals("no window yet", PlaybackRateReport.describe(-1, -1, -1, 0));
        assertEquals("no window yet", PlaybackRateReport.describe(100, 100, 100, 0));
    }

    @Test
    public void anUnanswerablePlayerIsNotReportedAsASlowOne() {
        assertEquals("n/a/min n/a/max n/a/over 1 window(s)",
                PlaybackRateReport.describe(-1, -1, -1, 1));
    }

    @Test
    public void valuesAreFixedPointSoALineGreps() {
        // Two decimal places, a trailing x, and Locale.ROOT: a French or German default locale would
        // otherwise print "1,00x" and every grep in docs breaks silently on someone else's JVM args.
        assertEquals("1.00x", PlaybackRateReport.rate(100));
        assertEquals("0.06x", PlaybackRateReport.rate(6));
        assertEquals("1.74x", PlaybackRateReport.rate(174));
        assertEquals("0.00x", PlaybackRateReport.rate(0));
        assertEquals("n/a", PlaybackRateReport.rate(-1));
    }

    @Test
    public void oneWindowStatesItsOwnWeakness() {
        String line = PlaybackRateReport.describe(45, 45, 45, 1);
        assertTrue("the min and max cannot mean anything yet, and the line has to admit that rather"
                + " than look like a settled measurement", line.contains("over 1 window(s)"));
    }
}
