package com.aphex3k.eo1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

/**
 * The static-asset layer, without an {@code AssetManager}.
 *
 * <p>Every method here is static and android-free on purpose (the same reason {@code LogWindow},
 * {@code VideoRoutingRule} and {@code BrightnessReportRule} are): the decisions are the whole product,
 * and their caller is a socket-owning thread inside {@code WebServer} that no JVM test can drive.
 * {@link WebAssets#get(String)} is <b>not</b> covered here and no amount of fiddling would make it so —
 * it needs a real {@code AssetManager}, so it is covered only by {@code check-web-ui.sh} asserting that
 * the three files shipped inside the built APK. What this class can and does pin is everything that
 * decides <i>which</i> bytes and <i>under what labels</i> they go out, plus that the names in the source
 * still name files that exist in the source tree.
 */
public class WebAssetsTest {

    /** The five accepted request paths, each mapped to exactly one of the three asset paths. */
    @Test
    public void theFiveAcceptedPathsMapToTheThreeAssets() {
        assertEquals(WebAssets.INDEX, WebAssets.assetPathFor("/"));
        assertEquals(WebAssets.INDEX, WebAssets.assetPathFor("/index.html"));
        assertEquals("the bookmarked URL must keep working as the shell",
                WebAssets.INDEX, WebAssets.assetPathFor("/logs"));
        assertEquals(WebAssets.INDEX, WebAssets.assetPathFor("/crashes"));
        assertEquals(WebAssets.INDEX, WebAssets.assetPathFor("/reports"));
        assertEquals(WebAssets.CSS, WebAssets.assetPathFor("/app.css"));
        assertEquals(WebAssets.JS, WebAssets.assetPathFor("/app.js"));
        // The three constants must stay distinguishable: one value for all of them would serve the
        // stylesheet as the page and the page as the stylesheet.
        assertFalse(WebAssets.INDEX.equals(WebAssets.CSS));
        assertFalse(WebAssets.INDEX.equals(WebAssets.JS));
        assertFalse(WebAssets.CSS.equals(WebAssets.JS));
    }

    /**
     * {@code assetPathFor} is an <b>allowlist</b>, and this test is not checking an escape function — it
     * is checking that no such function is reachable. That distinction matters to the next edit: a
     * traversal "fix" (strip {@code ..}, decode {@code %2f}, canonicalise before comparing) would add a
     * normaliser whose job is to turn an unwanted string into a wanted one, which is precisely the
     * machinery that can be talked into {@code web/app.js}. With only exact string comparisons there is
     * no path for traversal to escape <i>from</i>: anything that is not one of the five strings answers
     * {@code null}, so a rewrite of this method into a prefix mapping or a sanitise-then-look-up is the
     * failure it catches, not a missing {@code ../} filter.
     */
    @Test
    public void nothingOutsideTheAllowlistMapsToAnAsset() {
        String[] rejected = {
                // Each of these is one accepted path with one extra character, i.e. one plausible
                // "trim the trailing slash / extension-case-insensitive" convenience away from being
                // served. They must stay unserved.
                "", "/app.css/", "/app.js/", "/index.html/", "/logs/",
                "/APP.JS", "/App.CSS", "/index.HTML",
                "/app.js?x=1", "/app.css?v=2", "/index.html#top",
                // Traversal and encoded traversal, in every spelling that could survive a naive
                // substring check for the asset name.
                "/web/app.js", "web/app.js", "..%2fweb/app.js", "/../assets/web/app.js",
                "/../web/app.js", "/app.js/../../etc/passwd", "/./app.js", "%2fapp.js",
                "//app.js", "//evil.example/app.js",
                // Nearby names that are nothing at all, or are JSON routes the shell must not swallow.
                "/index", "/log.json", "/state", "/boot", "/files", "/health", "/crash/a.txt",
                " /app.js", "/app.js ",
        };
        for (String path : rejected) {
            assertNull("must not map: " + path, WebAssets.assetPathFor(path));
        }
        assertNull("a missing request target is not the root page", WebAssets.assetPathFor(null));
    }

    /**
     * A wrong MIME type here is a silent failure, which is the whole reason it gets a test. A browser
     * that receives the stylesheet as {@code text/plain} drops every rule and paints an unstyled page
     * with no error a person would notice from the wall; one that receives the script as
     * {@code text/plain} or {@code text/html} runs nothing at all, and a page whose handlers are all
     * undefined looks exactly like a page that is working. Every answer therefore names a text type and
     * carries {@code charset=utf-8} — the frame's own Chromium-33 falls back to a locale default when the
     * parameter is missing, which mangles any non-ASCII label in the shell.
     */
    @Test
    public void everyServedAssetGetsATextContentTypeWithACharset() {
        assertEquals("text/css; charset=utf-8", WebAssets.contentTypeForAsset(WebAssets.CSS));
        assertEquals("text/javascript; charset=utf-8", WebAssets.contentTypeForAsset(WebAssets.JS));
        assertEquals("text/html; charset=utf-8", WebAssets.contentTypeForAsset(WebAssets.INDEX));
        // The mapping and the type must agree for every accepted request path: a new shell path whose
        // extension nobody thought about would otherwise go out as whatever the default happens to be.
        String[] accepted = {"/", "/index.html", "/logs", "/crashes", "/reports", "/app.css", "/app.js"};
        for (String path : accepted) {
            String asset = WebAssets.assetPathFor(path);
            assertNotNull(path, asset);
            String type = WebAssets.contentTypeForAsset(asset);
            assertTrue(path + " -> " + type, type.startsWith("text/"));
            assertTrue(path + " -> " + type, type.contains("charset=utf-8"));
        }
        // The fallback is HTML, not {@code application/octet-stream}: an unrecognised asset is a
        // document, and a download prompt on a control plane reads as a broken frame.
        assertEquals("text/html; charset=utf-8", WebAssets.contentTypeForAsset("web/mystery.txt"));
        assertEquals("text/html; charset=utf-8", WebAssets.contentTypeForAsset("web/index"));
        // {@code null} is the one answer that must not claim to be a document.
        assertEquals("text/plain; charset=utf-8", WebAssets.contentTypeForAsset(null));
    }

    /**
     * The tag is built once, from the build. If it were recomputed per request from anything that moves —
     * a wall clock, {@code System.nanoTime()}, a request id — every {@code If-None-Match} would mismatch,
     * every request would re-transfer the whole page on a server whose cost is one thread per connection,
     * and {@code Cache-Control: no-cache} would be a promise the frame cannot keep. Conversely a tag that
     * is a constant across builds would serve a stale shell forever, which is why it must carry
     * {@code versionCode} and the git sha. {@code gitDirty} has to be folded in too: a hand-built working
     * tree must not be cacheable as the commit it names.
     */
    @Test
    public void theEntityTagIsQuotedAndDerivedFromTheBuildOnce() {
        String tag = WebAssets.entityTag();
        assertNotNull(tag);
        assertTrue("an ETag must be a quoted-string, got " + tag, tag.length() > 2);
        assertTrue("starts quoted: " + tag, tag.startsWith("\""));
        assertTrue("ends quoted: " + tag, tag.endsWith("\""));
        String inner = tag.substring(1, tag.length() - 1);
        assertFalse("no quotes inside the validator", inner.contains("\""));
        assertFalse("no whitespace, or a comma-separated If-None-Match parses wrong",
                inner.matches(".*\\s.*"));
        // {@code <versionCode>-<sha>[-dirty]} and nothing else: no date, no clock, no counter.
        assertTrue("expected \"<versionCode>-<sha>[-dirty]\", got " + tag,
                inner.matches("\\d+-[0-9a-zA-Z]+(-dirty)?"));
        assertTrue("the tag must name this build's versionCode: " + tag,
                inner.startsWith(BuildConfig.VERSION_CODE + "-"));
        // Two calls answer the same object-level value, and a fresh call recomputes the same string.
        assertEquals(tag, WebAssets.entityTag());
        assertEquals(tag, WebAssets.buildEntityTag());
    }

    /**
     * A browser's echoed validator, matched back against ours. The two halves live in different methods —
     * one builds and quotes the tag, the other splits and un-prefixes the header — so the cross-check
     * that matters is that a client echoing exactly what we sent is recognised. If it is not, no response
     * is ever a 304 and the page re-transfers on every load while everything still looks correct; if the
     * comparison were loosened the other way, a stale entry could be answered with a 304 that renders a
     * blank page, so every ambiguous input falls to {@code false}.
     */
    @Test
    public void aClientEchoingOurOwnTagIsToldNotModified() {
        String tag = WebAssets.entityTag();
        assertTrue("a revalidation with our own tag must be a 304", WebAssets.notModified(tag, tag));
        assertTrue(WebAssets.notModified(" " + tag + " ", tag));
    }

    /**
     * The truth table, with the safe direction pinned on every row: a wrong {@code true} is a browser
     * showing a page it never re-fetched — blank after an APK update — while a wrong {@code false} only
     * costs one transfer. So {@code null}, an empty value and any non-matching member answer {@code false},
     * and only {@code *} and an actual match (exact, {@code W/}-prefixed, or one member of a list) answer
     * {@code true}.
     */
    @Test
    public void notModifiedFailsClosedOnAnythingAmbiguous() {
        String tag = "\"1234-abcd\"";
        // No header at all is a plain 200, not a match.
        assertFalse(WebAssets.notModified(null, tag));
        // Empty and whitespace-only are not validators; a client that sent nothing must not get a 304.
        assertFalse(WebAssets.notModified("", tag));
        assertFalse(WebAssets.notModified("   ", tag));
        assertFalse(WebAssets.notModified(",", tag));
        // The wildcard is the one unconditional match in RFC 7232.
        assertTrue(WebAssets.notModified("*", tag));
        assertTrue(WebAssets.notModified(" * ", tag));
        // Exact match, and a weak validator for the same bytes is a match for revalidation.
        assertTrue(WebAssets.notModified(tag, tag));
        assertTrue(WebAssets.notModified("W/" + tag, tag));
        // Lowercase is not a weak validator: RFC 7232 spells the prefix {@code W/}, and treating a
        // misspelling as a match is the unsafe direction, so it falls to a plain 200 like any mismatch.
        assertFalse(WebAssets.notModified("w/" + tag, tag));
        // A list: any member matching is a match; a list that merely contains something else is not.
        assertTrue(WebAssets.notModified("\"9999-ffff\", " + tag, tag));
        assertTrue(WebAssets.notModified(tag + ",\"9999-ffff\"", tag));
        assertTrue(WebAssets.notModified(" W/\"a\", " + tag + " ,\"b\" ", tag));
        // The one row where only the {@code W/} strip can produce the match: a proxy that revalidated
        // once already holds a weak validator, and if it is not accepted every repeat visit re-transfers.
        assertTrue(WebAssets.notModified("\"9999-ffff\", W/" + tag, tag));
        // Mismatches of every shape a sloppy comparison would accept.
        assertFalse(WebAssets.notModified("\"1234-abce\"", tag));
        assertFalse("a substring is not a match", WebAssets.notModified("1234-abcd", tag));
        assertFalse("nor is a superstring", WebAssets.notModified("\"1234-abcd5\"", tag));
        assertFalse(WebAssets.notModified("\"1234-abcd\"-dirty", tag));
        // A different tag than the one asked about: the argument, not the constant, decides.
        assertFalse(WebAssets.notModified(tag, "\"5555-0000\""));
    }

    /**
     * The three asset paths name files that exist, in the tree that Gradle packages. This is the
     * silent-total-failure case this layer has: {@code WebAssets} reads its names from its own constants
     * and {@code AssetManager.open()} only fails at runtime on a frame, so a constant that drifts from a
     * file name — a rename under {@code assets/web/}, a typo in {@code DIR}, an asset left out of
     * {@code .gitignore}'s opposite — produces a control plane that answers a plain-text 500 for its own
     * page on every request, on hardware, with the entire JVM suite green. The companion check
     * ({@code check-web-ui.sh} against the built APK) covers "was it packaged"; this covers "does the
     * name in the code match a file a person can open".
     */
    @Test
    public void theThreeAssetPathsExistAsFilesInTheSourceTree() throws IOException {
        assertAssetOnDisk(WebAssets.INDEX);
        assertAssetOnDisk(WebAssets.CSS);
        assertAssetOnDisk(WebAssets.JS);
    }

    /**
     * Resolve an asset path the way {@code AssetManager} would, i.e. relative to {@code src/main/assets/},
     * and require a non-empty regular file. The {@code app} module directory is the unit-test working
     * directory, but the fallback costs nothing and means a future {@code workingDir} change fails on a
     * missing asset rather than on a wrong path.
     */
    private static void assertAssetOnDisk(String assetPath) throws IOException {
        File file = findAsset(assetPath);
        assertTrue("asset " + assetPath + " is not a file (looked for " + candidate(assetPath)
                        + " and app/" + candidate(assetPath) + ")",
                file != null && file.isFile());
        long length = file.length();
        assertTrue("asset " + assetPath + " is empty", length > 0);
        // Read it for real: {@code File.length()} can be right about a file this process cannot open,
        // and {@code WebAssets.load} treats an empty read exactly as it treats an empty file — a throw.
        FileInputStream in = new FileInputStream(file);
        try {
            long read = 0;
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                read += n;
            }
            assertEquals("asset " + assetPath + " read short of its length", length, read);
        } finally {
            in.close();
        }
    }

    private static File findAsset(String assetPath) {
        File here = new File(candidate(assetPath));
        if (here.isFile()) {
            return here;
        }
        File module = new File("app/" + candidate(assetPath));
        return module.isFile() ? module : null;
    }

    private static String candidate(String assetPath) {
        return "src/main/assets/" + assetPath;
    }
}
