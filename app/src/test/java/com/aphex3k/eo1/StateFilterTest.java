package com.aphex3k.eo1;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The rule behind {@code GET /state?skip=…}, pinned as a truth table.
 *
 * <p>{@link StateFilter} has two failure modes and they are not equal, which is the whole reason it is a
 * denylist. A forgotten {@code skip} entry costs a few bytes in a poll nobody needed. A forgotten
 * {@code only} entry — or any edit that turns "I did not understand this parameter" into "leave things
 * out" — removes a block from a page that should be showing it, and a missing key reads as an answer
 * because its absence looks like a value. Every test here therefore reads in one direction: an
 * unrecognised, blank or absent parameter must produce the <em>whole</em> document, and a recognised one
 * must withhold exactly what it named and nothing else.
 *
 * <p>The specific edits these catch:
 * <ul>
 *   <li>{@link #anAbsentOrBlankValueSkipsNothing}: a validation edit that answers a missing
 *       or blank {@code skip} with an empty document (or a "skip everything" default) takes the
 *       operator's whole status page down over a request that asked for nothing.</li>
 *   <li>{@link #aNewerPagesUnknownNameDoesNotWithholdAnything}: the forward-compatibility half. A page
 *       built against a newer frame names a block this frame never had; if that ever stopped being
 *       ignored, the older frame would start withholding real blocks to satisfy a name it does not
 *       know.</li>
 *   <li>{@link #aCapitalisedOrPaddedSkipStillWithholdsItsBlock}: a name normalised on one side only
 *       silently means "skip nothing", which is the direction no one notices — the census and the two
 *       directory listings keep running every ten seconds on one of three web threads, and the page
 *       looks like it asked.</li>
 *   <li>{@link #everyGuardedBlockCanBeWithheldAtOnce} and
 *       {@link #aCommaListWithholdsEveryNamedBlock}: the two shapes the page actually sends. A list that
 *       withheld one name and silently stopped at the next is invisible from the page — the response is
 *       shorter than it was, which is also what a successful skip looks like.</li>
 * </ul>
 *
 * <p><b>What this class cannot pin, and no edit should pretend otherwise.</b> {@link
 * StateFilter#want(String)} is the whole public surface, so the only thing observable here is which
 * guarded blocks survive. There is deliberately no accessor for the parsed set of names: nothing in
 * product code reads one, and an earlier version of this file asserted against a {@code skipped()} that
 * {@code /state} never printed — a test holding an accessor open so that it could assert the accessor
 * itself, which is the dead-field shape this repo deletes rather than annotates. Two consequences for
 * whoever reads this next: an absent parameter and a wholly-unrecognised one are now <em>observationally
 * identical</em> (both keep every block), so those two tests pin different intents against different
 * future edits rather than different outputs; and the set's contents — that an unknown name is kept
 * rather than dropped, that a repeat is one name — are out of reach on purpose. If a later build ever
 * does report the skipped names in the document, the rule to pin then is the one this file cannot state
 * as a fact today: what the document says it left out must be exactly what it left out.
 */
public class StateFilterTest {

    /**
     * The blocks {@code MainActivity} actually guards — every {@code filter.want(…)} call site in
     * {@code buildStateJson}. The cheap inline blocks ({@code device}, {@code capabilities}, {@code app},
     * {@code brightness}, {@code config}, {@code network}, {@code media}, {@code input}) are deliberately
     * absent: they are emitted whatever this parameter says, which is why the parameter is a denylist.
     */
    private static final String[] GUARDED_BLOCKS = {
            "update", "mqtt", "watchdog", "crash", "trust", "font",
            "diagnostics", "telemetry", "video", "debug",
    };

    /**
     * Every guarded block is still in the document — which, through {@link StateFilter#want(String)}, is
     * the <em>only</em> thing "the whole document" means. A second half used to live here, asserting that
     * the filter also reported having withheld nothing; it went with the accessor that reported it, which
     * nothing in product code ever read and which no response ever carried (see the class note).
     */
    private static void assertWholeDocument(StateFilter filter) {
        for (String block : GUARDED_BLOCKS) {
            assertTrue("nothing recognisable was named in this skip value, so '" + block
                    + "' must still be in the document", filter.want(block));
        }
    }

    /** Everything except the one name a test has just withheld is still emitted. */
    private static void assertWholeDocumentExcept(StateFilter filter, String withheld) {
        for (String block : GUARDED_BLOCKS) {
            if (!block.equals(withheld)) {
                assertTrue("'" + block + "' was not named and must be in the document",
                        filter.want(block));
            }
        }
    }

    /**
     * An absent, empty, whitespace-only or punctuation-only parameter means "skip nothing". The edit this
     * catches is the plausible one — adding validation, or treating a blank value as "the client asked
     * for something, give it the minimum" — which turns a malformed request into a status page with
     * holes in it rather than a heavier response.
     */
    @Test
    public void anAbsentOrBlankValueSkipsNothing() {
        assertWholeDocument(StateFilter.parse(null));
        assertWholeDocument(StateFilter.parse(""));
        assertWholeDocument(StateFilter.parse("   "));
        assertWholeDocument(StateFilter.parse("\t "));
        // Commas with nothing between them are a blank value wearing a list, not a list.
        assertWholeDocument(StateFilter.parse(","));
        assertWholeDocument(StateFilter.parse(" , , ,"));
    }

    /**
     * A name this frame does not have withholds nothing, and is not an error. <b>It is not "dropped"
     * either</b>: {@code parse()} filters nothing out of the input — an unrecognised name goes into the
     * set and is simply never the name of any block, so no {@link StateFilter#want(String)} call ever
     * matches it. That difference is the whole rule, because the two readings support opposite "fixes":
     * kept-and-unmatched is forward compatibility, while an input filter is a hidden allowlist of block
     * names that has to be kept current somewhere and fails, when it goes stale, by quietly withholding
     * (or quietly admitting) a real block.
     *
     * <p>The forward-compatibility case this exists for: a page from a newer build asking this frame to
     * skip a block it never had must still get a document — and must not get one with the real blocks
     * missing because a stranger name rode in the list beside them.
     */
    @Test
    public void aNewerPagesUnknownNameDoesNotWithholdAnything() {
        assertWholeDocument(StateFilter.parse("notablock"));
        assertWholeDocument(StateFilter.parse("sensorHealth"));
        // Unknown beside known: the known half is honoured, the unknown half costs nothing and decides
        // nothing about its neighbours.
        StateFilter mixed = StateFilter.parse("trust,sensorHealth");
        assertFalse("the named block must still be withheld", mixed.want("trust"));
        for (String block : GUARDED_BLOCKS) {
            if (!block.equals("trust")) {
                assertTrue("an unknown name in the same list must not spill onto '" + block + "'",
                        mixed.want(block));
            }
        }
        // Stated precisely, because the sloppy version of this sentence has already been written here
        // once: an unrecognised name is <em>kept</em> in the parsed set — parse() drops nothing — and it
        // is simply never the name of a block, so it never matches a later want() call. It is not
        // filtered out of the input, and nothing about the response shows that it was ever there. Both
        // halves matter to the next edit: an input-filtering version ("drop names that are not in the
        // known-block list") would also drop any block this file's GUARDED_BLOCKS list has not caught up
        // with, which turns a stale test list into a frame that stops skipping the expensive census; and
        // an "unknown name means skip everything" version would take the document down over one
        // bookmark from a newer build.
    }

    /**
     * Naming one block withholds that block and only that block. Pinning each guarded name individually
     * (rather than one name twice) is what catches an edit that keys the guard off the wrong value — e.g.
     * comparing against the raw query parameter after a refactor, which would withhold everything or
     * nothing depending on how the request was typed.
     */
    @Test
    public void namingOneBlockWithholdsOnlyThatBlock() {
        for (String named : GUARDED_BLOCKS) {
            StateFilter f = StateFilter.parse(named);
            assertFalse("'" + named + "' was named, so it must be withheld", f.want(named));
            for (String other : GUARDED_BLOCKS) {
                if (!other.equals(named)) {
                    assertTrue("naming '" + named + "' must not touch '" + other + "'", f.want(other));
                }
            }
        }
    }

    /** A comma-list withholds each block it names — the shape the page actually sends. */
    @Test
    public void aCommaListWithholdsEveryNamedBlock() {
        StateFilter f = StateFilter.parse("trust,crash,diagnostics,telemetry,video");
        for (String named : new String[] {"trust", "crash", "diagnostics", "telemetry", "video"}) {
            assertFalse("'" + named + "' is in the list", f.want(named));
        }
        // The blocks left in are exactly the ones nobody named.
        for (String kept : new String[] {"update", "mqtt", "watchdog", "font", "debug"}) {
            assertTrue("'" + kept + "' was not named", f.want(kept));
        }
    }

    /**
     * Asking for every guarded block at once is legal and is what a monitor polling only the cheap core
     * sends. It must not be read as "everything including the blocks this parameter cannot reach": the
     * cheap blocks are built inline by the caller whatever this says, so a caller that skips every name it
     * knows still gets a usable document.
     */
    @Test
    public void everyGuardedBlockCanBeWithheldAtOnce() {
        StringBuilder all = new StringBuilder();
        for (String block : GUARDED_BLOCKS) {
            if (all.length() > 0) {
                all.append(',');
            }
            all.append(block);
        }
        StateFilter f = StateFilter.parse(all.toString());
        for (String block : GUARDED_BLOCKS) {
            assertFalse(block + " was named", f.want(block));
        }
    }

    /**
     * Case and surrounding whitespace are tolerated on both sides of the comparison. The failure this
     * pins is one-sided normalisation: {@code ?skip=Trust} (a page that capitalises its block labels, or
     * a hand-typed curl) arriving at a filter that lowercases only its own set answers "withhold
     * nothing", which is silent — the poll keeps paying for the cipher census it asked to skip, and the
     * page has no way to see that its request had no effect.
     */
    @Test
    public void aCapitalisedOrPaddedSkipStillWithholdsItsBlock() {
        assertFalse(StateFilter.parse("TRUST").want("trust"));
        assertFalse(StateFilter.parse("trust").want("TRUST"));
        StateFilter padded = StateFilter.parse("  trust ,  DEBUG ,Video");
        assertFalse(padded.want("trust"));
        assertFalse("the block name is matched case-insensitively, the board included",
                padded.want("debug"));
        assertFalse(padded.want("video"));
        assertTrue("the tolerance is padding around a name, not a name-wide match: a block nobody named"
                + " is still emitted", padded.want("update"));
    }

    /**
     * Repeated names, empty parts and a trailing comma are all well-formed. The concrete risk is an edit
     * that parses with {@code split(",")} and indexes, or that treats an empty token as a name: a page
     * that emits {@code 'trust,'} — which a list joined from an array does naturally — would then either
     * throw, which is a 500 on the operator's status page, or stop honouring the name that came before
     * the comma, which is silent. The list the page sends today ({@code 'trust,crash,diagnostics,debug'})
     * has no empty parts; the one a future edit emits from an array may.
     */
    @Test
    public void repeatedAndEmptyListPartsAreHarmless() {
        StateFilter f = StateFilter.parse("trust,,trust,");
        assertFalse("the name the list carries is still honoured", f.want("trust"));
        assertWholeDocumentExcept(f, "trust");

        // And a list that is nothing but empty parts is a blank parameter, not a filter.
        assertWholeDocument(StateFilter.parse(",,  ,"));
    }

    /**
     * A name with interior whitespace is a name this frame does not have. Pinning it separately from
     * {@link #aCapitalisedOrPaddedSkipStillWithholdsItsBlock} keeps trimming honest: the tolerance is for
     * padding around a name, not for fuzzy matching inside one, and a filter that stripped every space
     * would answer "skip nothing" to {@code "tra st"} and also to a block genuinely named with a space in
     * a later build.
     */
    @Test
    public void aNameWithInteriorWhitespaceIsJustAnotherUnknownName() {
        assertWholeDocument(StateFilter.parse("tra st"));
        StateFilter mixed = StateFilter.parse("trust,vi deo");
        assertFalse(mixed.want("trust"));
        assertTrue("'vi deo' is not 'video' and must not withhold it", mixed.want("video"));
    }

    /**
     * {@code want(null)} answers true. No caller passes null today — every guard is a literal — so this
     * pins the defensive half rather than a live path, and it matters for what it prevents: a refactor
     * that let a null block name fall through to {@code null.contains(…)} or to a set lookup that misses
     * would make a guarded block disappear from the document rather than throw, which is the failure this
     * file exists to keep impossible.
     */
    @Test
    public void aBlockThatNamesNothingIsAlwaysEmitted() {
        assertTrue(StateFilter.parse(null).want(null));
        assertTrue(StateFilter.parse("trust").want(null));
    }

    /**
     * Two live requests must not decide each other's document. This server has three worker threads and
     * one {@code /state} builder, so the shape to fear is {@code parse()} storing the names somewhere the
     * class can reach without being handed them ("so {@code buildStateJson} doesn't have to thread it
     * through") — a monitor or {@code volatile} field would make the page's cheap poll withhold the blocks
     * a {@code curl} that arrived beside it asked for, and the {@code curl} would answer a document with
     * holes in it while asking for none. Each filter is read against every guarded block while the other
     * is read too, so any state shared between them shows up as a disagreement.
     *
     * <p>It replaces a test that asserted what the filter <em>reported</em> it had withheld; that accessor
     * is gone (class note), and this is the half of the old concern that is still a fact about behaviour.
     */
    @Test
    public void oneRequestsSkipDoesNotLeakIntoAnotherRequestsDocument() {
        // The page's own list, spelled as app.js spells it (WebUiContractTest is what keeps that one
        // honest against MainActivity's guards; here it is only a realistic second filter).
        String[] pollSkips = {"trust", "crash", "diagnostics", "debug"};
        StateFilter cheapPoll = StateFilter.parse("trust,crash,diagnostics,debug");
        StateFilter fullDocument = StateFilter.parse(null);
        for (int round = 0; round < 3; round++) {
            for (String block : GUARDED_BLOCKS) {
                boolean named = false;
                for (String skip : pollSkips) {
                    named |= skip.equals(block);
                }
                if (named) {
                    assertFalse("round " + round + ": the poll named '" + block + "' and got it anyway",
                            cheapPoll.want(block));
                } else {
                    assertTrue("round " + round + ": the poll never named '" + block + "'",
                            cheapPoll.want(block));
                }
                assertTrue("round " + round + ": the document that named nothing lost '" + block
                        + "' — a skip set is being shared between requests", fullDocument.want(block));
            }
        }
    }
}
