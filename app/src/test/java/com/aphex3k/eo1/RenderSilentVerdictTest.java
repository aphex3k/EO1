package com.aphex3k.eo1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The line between "this file renders nothing" and "this frame is not drawing", which is decided from
 * two integers and had been decided from neither.
 *
 * <p>The case that produced it: an EO1 whose main looper had stopped, displaying a clip whose
 * {@code position} had reached 792 ms while no buffer ever reached the compositor. Under the previous
 * rule — the last rung plus no frame within 12 s — that is a render-silent verdict, so the asset is
 * remembered and never decoded again for the life of the process. Walk a wedged frame through its
 * library and it files every clip under that verdict, and the wall ends up showing stills while the
 * log explains nothing. A media clock that moved is positive evidence the decoder produced frames;
 * that is all this rule needs, and all it is allowed to use.
 */
public class RenderSilentVerdictTest {

    private static final int UNKNOWN = -1;

    @Test
    public void anEarlierRungDescendsAndFormsNoOpinion() {
        assertEquals(RenderSilentVerdict.Decision.DESCEND,
                RenderSilentVerdict.decide(false, 0, 0));
        assertEquals(RenderSilentVerdict.Decision.DESCEND,
                RenderSilentVerdict.decide(false, 0, 8000));
    }

    /** The whole point: frames existed, so nothing about the file was observed. */
    @Test
    public void anAdvancingClockIsNotEvidenceAboutTheFile() {
        assertEquals(RenderSilentVerdict.Decision.STILL_WITHOUT_VERDICT,
                RenderSilentVerdict.decide(true, 0, 792));
    }

    @Test
    public void aParkedClockIsStillAQuietFile() {
        assertEquals(RenderSilentVerdict.Decision.MARK_RENDER_SILENT,
                RenderSilentVerdict.decide(true, 792, 792));
        assertEquals("a decoder hung at end of file is the case this verdict exists for",
                RenderSilentVerdict.Decision.MARK_RENDER_SILENT,
                RenderSilentVerdict.decide(true, 37000, 37000));
    }

    /**
     * Both readings have to be real to compare. A player that cannot answer is <em>not</em> evidence
     * of an advancing clock, and suppressing the verdict there would mean a genuinely silent clip is
     * re-decoded on every cycle forever — the failure the marking exists to stop. So the unknowns fall
     * the same way the code fell before this class existed, which is the conservative direction and
     * the one worth pinning: it is what stops the rule being widened by someone who finds it
     * inconvenient.
     */
    @Test
    public void anUnreadableClockKeepsTodaysVerdict() {
        assertEquals(RenderSilentVerdict.Decision.MARK_RENDER_SILENT,
                RenderSilentVerdict.decide(true, UNKNOWN, 792));
        assertEquals(RenderSilentVerdict.Decision.MARK_RENDER_SILENT,
                RenderSilentVerdict.decide(true, 792, UNKNOWN));
        assertEquals(RenderSilentVerdict.Decision.MARK_RENDER_SILENT,
                RenderSilentVerdict.decide(true, UNKNOWN, UNKNOWN));
    }

    /** A clip that starts partway in — a resume, or a seek — must not read as "advanced" by itself. */
    @Test
    public void onlyMovementWithinTheWindowCounts() {
        assertEquals(RenderSilentVerdict.Decision.MARK_RENDER_SILENT,
                RenderSilentVerdict.decide(true, 792, 792));
        assertEquals(RenderSilentVerdict.Decision.STILL_WITHOUT_VERDICT,
                RenderSilentVerdict.decide(true, 792, 793));
        assertEquals("backwards is not forwards: a rewind is the seam, not a moving pipeline",
                RenderSilentVerdict.Decision.MARK_RENDER_SILENT,
                RenderSilentVerdict.decide(true, 792, 0));
    }

    @Test
    public void eachVerdictStatesItsEvidence() {
        // The sentence is the product here: an operator reading files/eo1-app.log has no other way to
        // learn that a clip was NOT retired, and a bare "not marked" would read as a bug in the marking.
        assertTrue(RenderSilentVerdict.explain(
                RenderSilentVerdict.Decision.STILL_WITHOUT_VERDICT, 0, 792).contains("0ms -> 792ms"));
        assertTrue(RenderSilentVerdict.explain(
                RenderSilentVerdict.Decision.STILL_WITHOUT_VERDICT, 0, 792).contains("nothing remembered"));
        assertTrue(RenderSilentVerdict.explain(RenderSilentVerdict.Decision.DESCEND, 0, 0)
                .contains("descending one rung"));
    }

    /**
     * That the MARK clause never claims a file produced nothing, because three of the four ways into
     * that branch say only that this frame could not <em>see</em> production: an unreadable start (a
     * pre-{@code prepare} player), a player that stopped answering, and a backwards step, which is the
     * seam rather than silence. All four still take the verdict — that is the conservative direction
     * this class states in {@link #anUnreadableClockKeepsTodaysVerdict()} — so the sentence is the only
     * place the difference between them can live.
     *
     * <p>"nothing was produced to draw" was the previous wording and it is a claim about the file that
     * none of the first three readings support.
     */
    @Test
    public void theMarkedVerdictNeverClaimsMoreThanTheClockShowed() {
        String parked = RenderSilentVerdict.explain(
                RenderSilentVerdict.Decision.MARK_RENDER_SILENT, 792, 792);
        assertTrue(parked, parked.contains("remembered as render-silent"));
        assertTrue(parked, parked.contains("no forward advance was observed"));
        assertFalse("an overstatement, and the only case where it happens to be supportable",
                parked.contains("nothing was produced"));

        assertTrue("the window opened on a player that would not answer",
                RenderSilentVerdict.explain(
                        RenderSilentVerdict.Decision.MARK_RENDER_SILENT, -1, 792)
                        .contains("movement was unmeasurable"));
        assertTrue(RenderSilentVerdict.explain(
                        RenderSilentVerdict.Decision.MARK_RENDER_SILENT, 792, -1)
                        .contains("stopped answering the position read"));
        assertTrue("a rewind is the seam, not a quiet decoder",
                RenderSilentVerdict.explain(
                        RenderSilentVerdict.Decision.MARK_RENDER_SILENT, 792, 0)
                        .contains("stepped backwards"));
        assertTrue("an unreadable position says so rather than printing -1 as a timestamp",
                RenderSilentVerdict.explain(
                        RenderSilentVerdict.Decision.MARK_RENDER_SILENT, -1, -1).contains("unreadable"));
    }

}
