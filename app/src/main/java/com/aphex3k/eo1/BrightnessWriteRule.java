package com.aphex3k.eo1;

/**
 * Whether asking the window for a brightness it already has is worth a relayout.
 *
 * <p>A sibling to {@link BrightnessReportRule}, deliberately a different class: that one decides how
 * often a sensor sample earns a <em>line</em> in the durable log, this one decides how often a sample
 * earns a <em>window write</em>. Conflating them is the mistake that would dim a frame behind a green
 * suite — the rows are cheap and can be folded, the level cannot be gated without gating the panel.
 *
 * <p>Why this half needs gating at all: {@code WindowManager.setAttributes()} is not a field
 * assignment. It is a synchronous relayout through WindowManager, on the calling thread, and on an EO1
 * the calling thread is the main one — the same thread that has to run a {@code TextureView}'s draw
 * pass, so every skipped draw is a video frame that never reaches the wall.
 * {@code BrightnessManager} reaches this from every light-sensor sample by design, and
 * {@code files/eo1-app.log} from the Kitchen EO1 (2026-11-29, 2.1.3.20) measured the consequence: one
 * line reading {@code 138 folded … level 0.40 unchanged} — 138 samples in 15 minutes, one every ~6.5 s,
 * each one relaying out a window whose level had not moved. Roughly 13 000 no-op relayouts a day on a
 * single-core board, on the only path in the app whose rate the app does not control. An EO2 cannot
 * produce that sentence at all: {@code capabilities.lightSensor} is false there, which is exactly why
 * the identical stall restarted an EO1's process and left an EO2 looking healthy.
 *
 * <p><b>It compares the window's own value, not the app's memory of it.</b> A recreated window, a
 * configuration push, or the framework resetting the attribute hands back the platform's
 * {@code BRIGHTNESS_OVERRIDE_NONE} (-1.0f); a rule keyed on what this
 * instance last applied would then skip the one write the frame needs and leave the panel at the ROM's
 * standby dim while {@code /state} reported a level. Reading {@code getAttributes()} costs a field load
 * and cannot be stale, which is the whole reason the check is phrased this way.
 *
 * <p>Plain {@code ==}, no epsilon, and that is the safe direction: a false "unchanged" is the only way
 * to leave a panel wrong. Two levels that differ by one ulp get written, which is merely the behaviour
 * this had before. A {@code NaN} therefore never compares equal to itself and writes every sample —
 * unreachable, because {@code BrightnessManager} clamps its curve into 0..1, and correct if it ever
 * were reached.
 *
 * <p>Free of {@code android.*} for the standing reason in this repository: the caller needs a live
 * window, and this is the decision, not the plumbing.
 */
public final class BrightnessWriteRule {

    private BrightnessWriteRule() {
    }

    /**
     * @param onWindow   the level the window's attributes hold right now
     * @param requested  the level the caller wants
     * @return whether {@code setAttributes()} is worth calling
     */
    public static boolean shouldWrite(float onWindow, float requested) {
        return !(onWindow == requested);
    }
}
