package com.aphex3k.eo1;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The gate above a window relayout, and the shape of the comparison that makes it safe.
 *
 * <p>What these cases protect is not the saving — nobody counts relayouts on a healthy frame — it is
 * the direction of the error. Every one of them asks whether a level that <em>needs</em> to reach the
 * panel could be argued away by an "unchanged" test. An epsilon, or a comparison against what this
 * instance remembers applying, both do that, and both were the previous behaviour's failure mode: the
 * EO1 whose panel sat at the ROM's standby dim while {@code /state} printed {@code applied=floor} and
 * the log said the frame was fine.
 */
public class BrightnessWriteRuleTest {

    /** The platform's {@code BRIGHTNESS_OVERRIDE_NONE}: what fresh window attributes read as. */
    private static final float OVERRIDE_NONE = -1.0f;

    @Test
    public void aLevelTheWindowAlreadyHasIsNotWritten() {
        assertFalse(BrightnessWriteRule.shouldWrite(0.40730852f, 0.40730852f));
    }

    @Test
    public void anyOtherLevelIsWritten() {
        assertTrue(BrightnessWriteRule.shouldWrite(0.4f, 0.40730852f));
        assertTrue(BrightnessWriteRule.shouldWrite(0.4f, 0.3f));
    }

    /**
     * The recreated-window case, which is the one that must never regress. A new {@code Activity}
     * hands back attributes at {@code BRIGHTNESS_OVERRIDE_NONE}; a rule keyed on the app's own memory
     * of the last level would call that "unchanged" and leave a panel that has been reset to the
     * standby dim sitting there for the rest of the process — the exact state AGENTS.md refuses to let
     * a report describe as healthy.
     */
    @Test
    public void aWindowThatWasResetIsWrittenEvenWhenTheLevelIsUnchanged() {
        assertTrue("the comparison is against the window, not against what we last applied",
                BrightnessWriteRule.shouldWrite(OVERRIDE_NONE, 0.4f));
    }

    /**
     * Deliberately exact equality rather than an approximate one. Two levels one ulp apart get
     * written, which costs one relayout; a false "unchanged" costs a wrong panel. The asymmetry is the
     * reason there is no tolerance constant in this class, and a future edit that adds one should have
     * to delete this case to do it.
     */
    @Test
    public void aDifferenceOfOneUlpIsWritten() {
        float a = 0.4f;
        float b = Math.nextAfter(a, Float.POSITIVE_INFINITY);
        assertTrue(a != b);
        assertTrue(BrightnessWriteRule.shouldWrite(a, b));
    }

    @Test
    public void positiveAndNegativeZeroAreOneLevel() {
        // `==` says equal, so no relayout for a sign bit the panel cannot express. The alternative —
        // Float.compare — would call them different and add a write per sample at the dimmest step.
        assertFalse(BrightnessWriteRule.shouldWrite(0.0f, -0.0f));
    }

    @Test
    public void anUncomputableLevelIsAlwaysWritten() {
        // NaN never compares equal to itself, so the gate falls open. That is the safe direction and
        // unreachable in practice (BrightnessManager clamps its curve into 0..1); it is pinned here so
        // the next person to reach for Float.compare notices which way this would move.
        assertTrue(BrightnessWriteRule.shouldWrite(Float.NaN, Float.NaN));
        assertTrue(BrightnessWriteRule.shouldWrite(0.4f, Float.NaN));
    }

    @Test
    public void theFloorAndTheTopOfTheRangeAreOrdinaryLevels() {
        assertTrue(BrightnessWriteRule.shouldWrite(OVERRIDE_NONE, 0.3f));
        assertFalse(BrightnessWriteRule.shouldWrite(1.0f, 1.0f));
        assertFalse(BrightnessWriteRule.shouldWrite(0.3f, 0.3f));
    }
}
