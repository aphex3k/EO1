package com.aphex3k.eo1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The reading rules for a video display that produced no frame, stated as a table.
 *
 * <p>Pinned because the same line — {@code no frame within 12s … pos=0} — has been read as one diagnosis on
 * this repository's own hardware twice, and the two readings point at different halves of the system. A
 * measured {@code pos=0} on the Kitchen EO1 (2026-12-06, release 23, 1920x1080 avc1 at 17.1 Mbps) says
 * something different from the {@code pos=3349} rows AGENTS.md records, and which of the two a position
 * <em>is</em> depends on a property of the ROM the media API never exposes.
 *
 * <p>What every row must keep doing is stating the observation and its limit rather than a cause: the app
 * cannot see inside the codec, so a sentence that names one would be a guess with a period at the end of it.
 */
public class NoFrameEvidenceTest {

    private static final String[] PLAYERS = new String[]{
            MediaRuntime.PLAYER_STAGEFRIGHT, MediaRuntime.PLAYER_NUPLAYER, MediaRuntime.PLAYER_UNKNOWN};
    private static final int[] AUDIO = new int[]{
            VideoHeaderProbe.Probe.HAS_AUDIO, VideoHeaderProbe.Probe.NO_AUDIO,
            VideoHeaderProbe.Probe.AUDIO_UNKNOWN};

    @Test
    public void aNegativePositionIsThePlayersRefusalNotTheClips() {
        for (String player : PLAYERS) {
            for (int audio : AUDIO) {
                assertEquals(NoFrameEvidence.SHAPE_UNANSWERABLE,
                        NoFrameEvidence.shape(player, audio, -1));
            }
        }
    }

    /**
     * The stalled-consumer shape. That some clock ran is player-independent; what a running position proves
     * about the <em>decoder</em> is not, and the two players differ exactly where it matters. On Stagefright
     * the field is the last video sample's timestamp, so a frame left the decoder at some point during this
     * source — which is as far as the field speaks, and it does not say which stage stopped afterwards. On
     * NuPlayer the audio track can carry that clock with the video decoder stuck, so the same number proves
     * nothing about video at all. A report that named the compositor as the culprit, or the decoder as
     * ongoing, would send an operator to the wrong half of the system either way. This is the 2026-11-29 and
     * 2026-12-03 EO1 case.
     */
    @Test
    public void aPositivePositionMeansTheClockRanAndSaysOnlyWhatThePlayerProves() {
        for (String player : PLAYERS) {
            for (int audio : AUDIO) {
                assertEquals("a moving position is the same observation on either player",
                        NoFrameEvidence.SHAPE_CLOCK_RAN,
                        NoFrameEvidence.shape(player, audio, 792));
            }
        }
        String stagefright = NoFrameEvidence.explain(MediaRuntime.PLAYER_STAGEFRIGHT,
                VideoHeaderProbe.Probe.NO_AUDIO, 792);
        assertTrue("a video-timestamp player may say a sample left the source: " + stagefright,
                stagefright.contains("the last sample read from the source"));
        assertTrue("and must flag that end-of-stream video hands the field to audio: " + stagefright,
                stagefright.contains("the same field is the audio clock"));
        assertTrue("and never name the stage that stopped: " + stagefright,
                stagefright.contains("it never says which stage stopped"));
        String nuPlayerLine = NoFrameEvidence.explain(MediaRuntime.PLAYER_NUPLAYER,
                VideoHeaderProbe.Probe.HAS_AUDIO, 792);
        assertTrue(nuPlayerLine,
                nuPlayerLine.contains("not evidence that video samples are being produced"));
        assertTrue("an extrapolation measures time, not frames: " + nuPlayerLine,
                nuPlayerLine.contains("extrapolation from the anchor"));
        assertFalse("the audio-anchored player must not speak for the video source: " + nuPlayerLine,
                nuPlayerLine.contains("left the source"));
        assertTrue(NoFrameEvidence.explain(MediaRuntime.PLAYER_UNKNOWN,
                VideoHeaderProbe.Probe.AUDIO_UNKNOWN, 792)
                .contains("proves neither the decoder nor the draw pass"));
    }

    /**
     * A zero on the default player is <b>not one reading</b>. {@code AwesomePlayer::getPosition} answers the
     * video timestamp while video is running and the audio clock once video has reported end of stream — and
     * a first video read that fails outright is exactly what end of stream looks like, so the case this line
     * exists for can be reporting either stream. The file's track kinds are therefore what tells them apart,
     * which is why {@code audioTrack} is load-bearing on this player too and not only on the alternative one.
     * None of the three readings may claim the codec produced nothing: a file's first sample normally carries
     * {@code t=0}.
     */
    @Test
    public void zeroOnStagefrightIsThreeReadingsSplitByWhetherTheFileHasAudio() {
        assertEquals("with no audio track the video timestamp is the only thing it can have been reading",
                NoFrameEvidence.SHAPE_VIDEO_CLOCK_UNMOVED,
                NoFrameEvidence.shape(MediaRuntime.PLAYER_STAGEFRIGHT,
                        VideoHeaderProbe.Probe.NO_AUDIO, 0));
        assertEquals("with audio, an unmoved video clock and an unstarted audio clock print the same number",
                NoFrameEvidence.SHAPE_ZERO_EITHER_CLOCK,
                NoFrameEvidence.shape(MediaRuntime.PLAYER_STAGEFRIGHT,
                        VideoHeaderProbe.Probe.HAS_AUDIO, 0));
        assertEquals("and an unread track kind is a third answer, never collapsed into either",
                NoFrameEvidence.SHAPE_ZERO_UNQUALIFIED,
                NoFrameEvidence.shape(MediaRuntime.PLAYER_STAGEFRIGHT,
                        VideoHeaderProbe.Probe.AUDIO_UNKNOWN, 0));
        assertTrue(NoFrameEvidence.explain(MediaRuntime.PLAYER_STAGEFRIGHT,
                VideoHeaderProbe.Probe.NO_AUDIO, 0)
                .contains("a first sample at t=0 reads the same as none at all"));
        assertTrue(NoFrameEvidence.explain(MediaRuntime.PLAYER_STAGEFRIGHT,
                VideoHeaderProbe.Probe.HAS_AUDIO, 0)
                .contains("is evidence about neither decoder"));
    }

    /**
     * The finding, stated as a refusal: the audio-present zero and the silent zero must not share a shape.
     * A table that collapsed them would print one sentence for two different faults, which is the defect this
     * class was written to end — arriving here through a player-side branch nobody had read.
     */
    @Test
    public void aZeroWithAudioIsNotTheSameClaimAsAZeroWithout() {
        assertFalse("a video-only zero and an either-clock zero cannot be one sentence",
                NoFrameEvidence.shape(MediaRuntime.PLAYER_STAGEFRIGHT,
                        VideoHeaderProbe.Probe.HAS_AUDIO, 0)
                        .equals(NoFrameEvidence.shape(MediaRuntime.PLAYER_STAGEFRIGHT,
                                VideoHeaderProbe.Probe.NO_AUDIO, 0)));
    }

    @Test
    public void zeroOnNuPlayerDependsOnWhetherThereWasAnythingToAnchorWith() {
        assertEquals(NoFrameEvidence.SHAPE_UNANCHORED, NoFrameEvidence.shape(
                MediaRuntime.PLAYER_NUPLAYER, VideoHeaderProbe.Probe.HAS_AUDIO, 0));
        assertEquals(NoFrameEvidence.SHAPE_NO_ANCHOR_SOURCE, NoFrameEvidence.shape(
                MediaRuntime.PLAYER_NUPLAYER, VideoHeaderProbe.Probe.NO_AUDIO, 0));
        assertEquals("an unread track kind is not the same claim as no track",
                NoFrameEvidence.SHAPE_ANCHOR_UNREADABLE, NoFrameEvidence.shape(
                        MediaRuntime.PLAYER_NUPLAYER, VideoHeaderProbe.Probe.AUDIO_UNKNOWN, 0));
    }

    /** A ROM that would not say is its own answer, and must never default into one of the specific ones. */
    @Test
    public void anUnknownPlayerClaimsNothingSpecific() {
        assertEquals(NoFrameEvidence.SHAPE_UNSPECIFIED,
                NoFrameEvidence.shape(MediaRuntime.PLAYER_UNKNOWN, VideoHeaderProbe.Probe.HAS_AUDIO, 0));
        assertTrue(NoFrameEvidence.explain(MediaRuntime.PLAYER_UNKNOWN,
                VideoHeaderProbe.Probe.AUDIO_UNKNOWN, 0).contains("rules out nothing"));
    }

    /**
     * Every shape has to be reachable from the table, and no shape may be reachable from a row it does not
     * belong to. A constant nobody can produce means the classifier lost a branch, which is how the frozen
     * {@code video.generation} field in this file's history read as a measurement.
     */
    @Test
    public void theTableCoversEveryShapeAndNothingElse() {
        java.util.Set<String> produced = new java.util.HashSet<>();
        for (String player : PLAYERS) {
            for (int audio : AUDIO) {
                for (int pos : new int[]{-1, 0, 4000}) {
                    produced.add(NoFrameEvidence.shape(player, audio, pos));
                }
            }
        }
        String[] all = new String[]{NoFrameEvidence.SHAPE_UNANSWERABLE, NoFrameEvidence.SHAPE_CLOCK_RAN,
                NoFrameEvidence.SHAPE_VIDEO_CLOCK_UNMOVED, NoFrameEvidence.SHAPE_ZERO_EITHER_CLOCK,
                NoFrameEvidence.SHAPE_ZERO_UNQUALIFIED, NoFrameEvidence.SHAPE_UNANCHORED,
                NoFrameEvidence.SHAPE_NO_ANCHOR_SOURCE, NoFrameEvidence.SHAPE_ANCHOR_UNREADABLE,
                NoFrameEvidence.SHAPE_UNSPECIFIED};
        assertEquals("a shape no input produces is a branch that went missing",
                all.length, produced.size());
        for (String shape : all) {
            assertTrue("unreachable shape: " + shape, produced.contains(shape));
        }
    }

    /**
     * The wording rule, asserted rather than reviewed: the clause states what was seen and what cannot be
     * ruled out, and never names a cause the app cannot observe.
     */
    @Test
    public void noSentenceClaimsACauseTheAppCannotSee() {
        for (String player : PLAYERS) {
            for (int audio : AUDIO) {
                for (int pos : new int[]{-1, 0, 1200}) {
                    String line = NoFrameEvidence.explain(player, audio, pos);
                    assertFalse(line, line.contains("corrupt"));
                    assertFalse(line, line.contains("because the decoder"));
                    assertFalse(line, line.contains("unsupported"));
                    // The two causal claims this class has already had to take back, banned by wording so
                    // they cannot be reinstated by the next plausible sentence: a position says a sample
                    // arrived at some point, never that the decoder is producing them now; and nothing in
                    // this app can see which stage stopped, so it may not name the compositor either.
                    assertFalse("ongoing-production claim: " + line,
                            line.contains("samples are coming out of the decoder"));
                    assertFalse("component verdict: " + line,
                            line.contains("the draw pass is not presenting"));
                    assertFalse("zero is not proof of nothing decoded: " + line,
                            line.contains("emitted nothing"));
                    // The claim about audio that the end-of-stream branch destroys, and the decoder/source
                    // distinction the timestamp is stamped at: both were asserted confidently once, in this
                    // file, on the strength of nobody having read the player's branch.
                    assertFalse("audio cannot be excluded from that field: " + line,
                            line.contains("would not have shown here"));
                    assertFalse("the stamp is at the source read: " + line,
                            line.contains("left the video decoder"));
                    assertTrue("every reading names its inputs", line.contains("player="));
                }
            }
        }
    }

    /** The three-way track kind prints three ways, with unread distinct from none in the document too. */
    @Test
    public void theTrackKindIsNeverCollapsedToABit() {
        assertEquals("yes", NoFrameEvidence.describeAudio(VideoHeaderProbe.Probe.HAS_AUDIO));
        assertEquals("none", NoFrameEvidence.describeAudio(VideoHeaderProbe.Probe.NO_AUDIO));
        assertEquals("unread", NoFrameEvidence.describeAudio(VideoHeaderProbe.Probe.AUDIO_UNKNOWN));
    }
}
