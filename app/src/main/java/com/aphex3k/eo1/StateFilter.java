package com.aphex3k.eo1;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Which top-level blocks of the {@code /state} document a caller asked to leave out — the rule behind
 * {@code GET /state?skip=trust,debug}, kept out of {@link MainActivity} for the standing reason
 * {@link LogWindow}, {@link BrightnessReportRule} and friends exist: the caller is an {@code Activity},
 * and a rule nobody can run is a rule that quietly stops being true.
 *
 * <p><b>Why the parameter exists.</b> {@code /state} is built on one of the web server's three worker
 * threads, and the page polls it every ten seconds while it is in front. Most blocks are field reads; a
 * few are not — {@code trust} enumerates this platform's cipher suites and diffs two anchor stores,
 * {@code crash} and {@code diagnostics} each list a directory, {@code video} reads the live player,
 * {@code debug} copies the board map. Skipping those four is the difference between a poll that costs
 * the frame nothing and one that costs a directory scan and an anchor census, ten seconds at a time, on
 * a board whose main thread is the thing the page exists to watch.
 *
 * <p><b>A denylist, not an allowlist, and that is deliberate.</b> The cheap core ({@code device},
 * {@code capabilities}, {@code app}, {@code brightness}, {@code config}, {@code network}, {@code media},
 * {@code input}) is always present, so a parameter named {@code only} would be a lie. More load-bearing:
 * the two failure modes are not equal. A forgotten {@code skip} entry means one new block arrives in a
 * poll it did not need — a few bytes, self-evident in the response. A forgotten {@code only} entry means
 * a block is silently <em>missing</em> from a page that should be showing it, which is this repo's
 * recurring dead-field shape: a key that reads as an answer because its absence looks like a value.
 *
 * <p>Two rules a future edit must keep:
 * <ul>
 *   <li><b>Unknown names are ignored, never an error.</b> A page from a newer build naming a block this
 *       frame does not have must still get a document, not a 400 — and not an empty one.</li>
 *   <li><b>An absent, blank or wholly-unrecognised value means skip nothing</b>, i.e. the whole document,
 *       exactly what every script and the diagnostics report already get. A client bug then degrades to
 *       the heavier answer rather than to a page with holes in it.</li>
 * </ul>
 */
final class StateFilter {

    private static final StateFilter ALL = new StateFilter(Collections.<String>emptySet());

    private final Set<String> skip;

    private StateFilter(Set<String> skip) {
        this.skip = skip;
    }

    /**
     * @param skip comma-separated block names. Whitespace and case are ignored. A name that matches no
     *             block this frame has is kept in the set and simply never matches a later
     *             {@link #want} call — "ignored" describes the effect, not a filter applied to the input,
     *             and the difference matters to whoever next writes a test about it.
     * @return the filter to apply — {@link #ALL} when nothing recognisable was named.
     */
    static StateFilter parse(String skip) {
        if (skip == null) {
            return ALL;
        }
        String trimmed = skip.trim();
        if (trimmed.isEmpty()) {
            return ALL;
        }
        Set<String> names = new HashSet<String>();
        for (String part : trimmed.split(",")) {
            String name = part.trim().toLowerCase(Locale.US);
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        if (names.isEmpty()) {
            return ALL;
        }
        return new StateFilter(names);
    }

    /** Whether the named block belongs in this response. */
    boolean want(String block) {
        return !skip.contains(block == null ? "" : block.toLowerCase(Locale.US));
    }
}
