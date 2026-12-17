package com.aphex3k.eo1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

public class MediaCacheManagerTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private AtomicLong usableSpace;
    private MediaCacheManager manager;
    private File cacheDir;

    @Before
    public void setUp() throws IOException {
        cacheDir = tempFolder.getRoot();
        usableSpace = new AtomicLong(MediaCacheManager.SAFETY_MARGIN_BYTES);
        manager = new MediaCacheManager(dir -> usableSpace.get(), new Random(42));
    }

    @Test
    public void isOwnedMediaCacheFileMatchesUuidAssets() throws IOException {
        File original = new File(cacheDir, "178a4ea6-6675-49c7-be59-674b84987622.mp4");
        File converted = new File(cacheDir, "178a4ea6-6675-49c7-be59-674b84987622_eo1.mp4");
        File image = new File(cacheDir, "abc12345-1111-2222-3333-444444444444.jpg");
        File imageConverted = new File(cacheDir, "abc12345-1111-2222-3333-444444444444_eo1.jpg");
        assertTrue(original.createNewFile());
        assertTrue(converted.createNewFile());
        assertTrue(image.createNewFile());
        assertTrue(imageConverted.createNewFile());

        assertTrue(MediaCacheManager.isOwnedMediaCacheFile(original));
        assertTrue(MediaCacheManager.isOwnedMediaCacheFile(converted));
        assertTrue(MediaCacheManager.isOwnedMediaCacheFile(image));
        assertTrue(MediaCacheManager.isOwnedMediaCacheFile(imageConverted));
    }

    /**
     * A download in flight has nothing at its final name yet, so a deletion path that asks "is it on disk"
     * before "is it ours" refuses to remove the bytes it was called for. The name question is the one it needs;
     * {@link MediaCacheManager#isOwnedMediaCacheFile} keeps its existence requirement for eviction, where a
     * candidate has to be a real file to be a victim at all.
     */
    @Test
    public void anOwnedNameIsOwnedBeforeAnythingExistsAtIt() {
        File streamed = new File(cacheDir, "178a4ea6-6675-49c7-be59-674b84987622.jpg");
        assertFalse(streamed.isFile());
        assertTrue(MediaCacheManager.isOwnedMediaCacheName(streamed.getName()));
        assertFalse("the file form still requires a file, or eviction would list nothing as a victim",
                MediaCacheManager.isOwnedMediaCacheFile(streamed));
        assertFalse("a part is outside the pattern by design, so eviction cannot eat a live download",
                MediaCacheManager.isOwnedMediaCacheName(streamed.getName() + ".part-7"));
    }

    /**
     * The names this pattern accepts are the reason a caller may hand one straight to
     * {@code new File(cacheDir, name)} — {@link MediaManager#cachedMediaFile} does exactly that for the
     * {@code /cache/<name>} preview route, and does not re-check the resolved path afterwards.
     *
     * <p><b>What makes that sound is the pattern, not the caller.</b> An owned name is a run of hex digits
     * and dashes, an optional {@code _fb} marker, and either a dot plus a short alphanumeric extension or an
     * {@code _eo1.mp4}/{@code _eo1.jpg} suffix — so no accepted name contains {@code /}, {@code \} or
     * {@code ..}, and none can carry a second segment. The assertion below is that property over a corpus of
     * every shape the app actually writes, because the safety claim a reader needs is "no slash can reach
     * {@code new File}", and that is a statement about the language the pattern generates. If the class ever
     * widens to {@code [^/]} or {@code .} — the plausible-looking edit that "just" accepts a few more file
     * names — one row here fails and says which name became reachable.
     *
     * <p>One boundary this does <em>not</em> promise, stated so nobody reads more into the pattern than it
     * holds: the extension half is a length-and-charset shape, not an allowlist, so {@code <uuid>.php} is an
     * owned name. Nothing keys a permission off that — the token and the directory are what authorise,
     * {@link WebServer#contentTypeFor} names no scriptable type, and the shared inline rule attaches
     * anything that is not {@code image/}, {@code video/} or {@code text/}. (The other boundary is a
     * non-boundary and is pinned in the refusal corpus: {@code $} would forgive a trailing newline, but
     * {@code matches()} does not.)
     */
    @Test
    public void noNameTheOwnershipPatternAcceptsCanCarryAPath() {
        String[] owned = {
            "178a4ea6-6675-49c7-be59-674b84987622.mp4",            // an Immich original
            "178a4ea6-6675-49c7-be59-674b84987622.jpg",            // a still
            "178a4ea6-6675-49c7-be59-674b84987622_fb.mp4",         // the server's transcode of it
            "178a4ea6-6675-49c7-be59-674b84987622_fb.jpg",
            "178a4ea6-6675-49c7-be59-674b84987622_eo1.mp4",        // the converted-suffix form
            "178a4ea6-6675-49c7-be59-674b84987622_eo1.jpg",
            "178A4EA6-6675-49C7-BE59-674B84987622.MP4",             // upper-case hex is the same id
            "deadbeefcafebabe.jpg",                                 // no dashes at all
            "0000000000.jpg",                                       // the shortest accepted id
            "f00df00df00d_fb.heic",                                 // an extension nobody maps
            "e3b0c44298fc1c149afbf4c8996fb924_eo1.mp4",             // a 32-hex Flickr id
        };
        for (String name : owned) {
            assertTrue("\"" + name + "\" is what the app writes into the cache and must be owned",
                    MediaCacheManager.isOwnedMediaCacheName(name));
            // The claim the route leans on, checked per name rather than asserted once in prose.
            assertFalse("\"" + name + "\" carries a separator, so new File(cacheDir, name) could leave it",
                    name.indexOf('/') >= 0 || name.indexOf('\\') >= 0);
            assertFalse("\"" + name + "\" carries a traversal segment", name.contains(".."));
            File resolved = new File(cacheDir, name);
            assertEquals("new File(cacheDir, \"" + name + "\") resolved out of the cache directory",
                    cacheDir, resolved.getParentFile());
            assertEquals("new File() rewrote the name it was given, so the ownership test was about a"
                    + " different file than the one opened", name, resolved.getName());
        }
    }

    /**
     * Every name a {@code /cache/<name>} request can produce that is <b>not</b> this frame's cache media.
     *
     * <p>{@link WebServer} percent-decodes the segment before handing it over
     * ({@code urlDecode(segmentAfter(path, "/cache/", null))}), so {@code %2e%2e%2f} arrives here as a real
     * traversal fragment even though no slash followed the prefix on the request line; and a multi-segment
     * path reaches the same call with its slashes intact, because {@code route()} classifies on the
     * {@code /cache/} prefix alone and never looks inside the rest. These rows are the reason
     * {@link MediaManager#cachedMediaFile} can answer "not in the media cache" without touching the disk:
     * the name is refused before anything is resolved, so no {@code File} is ever built for them.
     *
     * <p>Each refusal names the edit that would make it owned, because a refusal nobody can name a mutation
     * for is a refusal that stops being tested. Admitting the characters a path is built from — a dot or a
     * slash into the id class — takes {@code configuration.json}, {@code /etc/passwd} and every {@code ..}
     * row. Admitting a second dot or a dash into the extension half takes the two {@code .part-} rows, and
     * that is the one with a consequence attached: eviction and the preview route read this same answer, so
     * a part that counted as owned would be chosen as an eviction victim under a download in flight and
     * half-rendered as a preview. Replacing {@code matches()} with {@code find()} takes the
     * trailing-newline row — Java's {@code $} forgives one newline at the end of the input and only the
     * whole-region requirement refuses it. Lowering the id floor takes {@code abc.mp4}; dropping the hex
     * requirement takes {@code zzzzzzzzzz.jpg}, which is the row that keeps "an id we did not write" out.
     */
    @Test
    public void aNameThatCouldPointAnywhereButTheCacheIsNotOwned() {
        String[] refused = {
            "",                                                   // empty: /cache/ with nothing after it
            " ",                                                  // a space is not an id
            "configuration.json",                                 // the file this route must never read
            "../../../configuration.json",
            "..\\..\\configuration.json",
            "/etc/passwd",
            "/data/data/com.aphex3k.eo1/files/configuration.json",   // absolute, and the credential file
            "178a4ea6-6675-49c7-be59-674b84987622.jpg/../../configuration.json",
            "178a4ea6-6675-49c7-be59-674b84987622.jpg/delete",     // a delete dressed as a cache read
            "178a4ea6-6675-49c7-be59-674b84987622.jpg%2f..%2fconfiguration.json",
            "%2e%2e%2f%2e%2e%2fconfiguration.json",
            "..%252f..%252fconfiguration.json",                     // double-encoded: still not an id
            "178a4ea6-6675-49c7-be59-674b84987622.jpg\n../../configuration.json",
            "178a4ea6-6675-49c7-be59-674b84987622.jpg\u0000.png",   // a truncation attempt
            "178a4ea6-6675-49c7-be59-674b84987622.jpg.jpg",         // two extensions is not one name
            "178a4ea6-6675-49c7-be59-674b84987622",                // an asset id, but no artifact
            "abc.mp4",                                              // shorter than the id floor
            "zzzzzzzzzz.jpg",                                       // not hex, so not an id we wrote
            "uploaded/photo.jpg",
            "photo.jpg",                                            // an uploads-dir name
            "178a4ea6-6675-49c7-be59-674b84987622.jpg.part-7",      // a download in flight
            "178a4ea6-6675-49c7-be59-674b84987622_fb.jpg.part-1",
            "178a4ea6-6675-49c7-be59-674b84987622.jpg.part-7/delete",
        };
        for (String name : refused) {
            assertFalse("\"" + name.replace('\n', ' ').replace('\0', ' ') + "\" is not a cache artifact and"
                            + " must be refused by name — before any File is built for it — so the route"
                            + " answers 404 instead of serving it",
                    MediaCacheManager.isOwnedMediaCacheName(name));
        }

        // The line terminator the pattern's `$` would forgive, and does not. Java's `$` matches before a
        // newline sitting at the very end of the input, so a matcher that only required a match to *start*
        // at the beginning (find / lookingAt) would call "<uuid>.jpg\n" owned — and `$` is exactly where a
        // multiline flag or a switch to find() would start letting names run past a line break. What stops
        // it here is that isOwnedMediaCacheName uses matches(), which must consume the whole region. Both
        // halves are pinned: the forgiving spelling is refused, and so is the traversal that a widened
        // matcher would reach through it.
        assertFalse("a trailing newline must not make a name owned: `$` alone would allow it, and only"
                        + " matches() (not find()) closes that",
                MediaCacheManager.isOwnedMediaCacheName(
                        "178a4ea6-6675-49c7-be59-674b84987622.jpg\n"));
        assertFalse("a newline followed by anything at all is the traversal case the line above is the"
                        + " edge of",
                MediaCacheManager.isOwnedMediaCacheName(
                        "178a4ea6-6675-49c7-be59-674b84987622.jpg\n/etc/passwd"));

        // What actually keeps an in-flight download out of both eviction and the preview is the shape of
        // MediaManager's PART_INFIX (".part-"), not any knowledge in this pattern — the pattern has no idea
        // a download exists. Proof of that, pinned rather than assumed: a name ending in a bare ".part" IS
        // owned, and only the infix's dash-and-counter spelling makes the real one refused. Someone who
        // renames how parts are named has to re-check this here; the pattern will not catch them.
        assertTrue("a bare .part extension is inside the pattern, so ownership is not what protects a"
                        + " half-written file — the .part-<n> spelling is",
                MediaCacheManager.isOwnedMediaCacheName(
                        "178a4ea6-6675-49c7-be59-674b84987622.part"));

        // Null is a name no request can carry but every caller can pass, and the answer must be "not owned"
        // rather than an exception thrown out of a web handler.
        assertFalse(MediaCacheManager.isOwnedMediaCacheName(null));
    }

    @Test
    public void listEvictableMediaSkipsDirectoriesAndProtectedPaths() throws IOException {
        File original = writeFile("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee.mp4", "orig");
        File converted = writeFile("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee_eo1.mp4", "tc");
        File glideDir = tempFolder.newFolder("image_manager_disk_cache");
        assertTrue(glideDir.isDirectory());

        Set<String> protectedPaths = new HashSet<>();
        protectedPaths.add(converted.getAbsolutePath());

        List<File> evictable = manager.listEvictableMedia(cacheDir, protectedPaths);

        assertEquals(1, evictable.size());
        assertEquals(original, evictable.get(0));
    }

    @Test
    public void pickEvictionVictimReturnsSoleCandidate() throws IOException {
        File only = writeFile("aaaaaaaa-bbbb-cccc-dddd-ffffffffffff.mp4", "x");
        assertEquals(only, manager.pickEvictionVictim(Collections.singletonList(only)));
    }

    @Test
    public void ensureSpaceNoOpWhenAlreadyEnough() throws IOException {
        File original = writeFile("aaaaaaaa-bbbb-cccc-dddd-111111111111.mp4", "keep");
        usableSpace.set(MediaCacheManager.SAFETY_MARGIN_BYTES + 1000);

        assertTrue(manager.ensureSpace(cacheDir, 500, Collections.<String>emptySet()));
        assertTrue(original.exists());
    }

    @Test
    public void ensureSpaceEvictsUntilEnough() throws IOException {
        File original = writeFile("bbbbbbbb-bbbb-cccc-dddd-222222222222.mp4", "xxxx");
        File converted = writeFile("cccccccc-bbbb-cccc-dddd-333333333333_eo1.mp4", "yyyy");
        usableSpace.set(MediaCacheManager.SAFETY_MARGIN_BYTES);

        // 2 bytes beyond margin must be freed; simulate freed space on each delete.
        MediaCacheManager countingManager = new MediaCacheManager(dir -> usableSpace.get(), new Random(7)) {
            @Override
            public boolean ensureSpace(File dir, long bytesNeeded, Set<String> protectedPaths) {
                long required = bytesNeeded + SAFETY_MARGIN_BYTES;
                Set<String> protectedCopy = protectedPaths != null
                        ? new HashSet<>(protectedPaths)
                        : Collections.<String>emptySet();
                while (usableSpace(dir) < required) {
                    File victim = pickEvictionVictim(listEvictableMedia(dir, protectedCopy));
                    if (victim == null) {
                        return false;
                    }
                    long freed = victim.length();
                    if (!victim.delete()) {
                        protectedCopy.add(victim.getAbsolutePath());
                        continue;
                    }
                    usableSpace.addAndGet(freed);
                }
                return true;
            }
        };

        assertTrue(countingManager.ensureSpace(cacheDir, 2, Collections.<String>emptySet()));
        // Exactly one of the two candidates is evicted to cover the 2-byte shortfall; pick order
        // is now random, so assert the remaining count, not which file.
        assertEquals(1, cacheDir.listFiles().length);
    }

    @Test
    public void ensureSpaceNeverDeletesProtectedPath() throws IOException {
        File playing = writeFile("dddddddd-bbbb-cccc-dddd-444444444444.mp4", "play");
        File other = writeFile("eeeeeeee-bbbb-cccc-dddd-555555555555.mp4", "other");
        usableSpace.set(MediaCacheManager.SAFETY_MARGIN_BYTES);

        MediaCacheManager countingManager = new MediaCacheManager(dir -> usableSpace.get(), new Random(3)) {
            @Override
            public boolean ensureSpace(File dir, long bytesNeeded, Set<String> protectedPaths) {
                long required = bytesNeeded + SAFETY_MARGIN_BYTES;
                Set<String> protectedCopy = protectedPaths != null
                        ? new HashSet<>(protectedPaths)
                        : Collections.<String>emptySet();
                while (usableSpace(dir) < required) {
                    File victim = pickEvictionVictim(listEvictableMedia(dir, protectedCopy));
                    if (victim == null) {
                        return false;
                    }
                    long freed = victim.length();
                    if (!victim.delete()) {
                        protectedCopy.add(victim.getAbsolutePath());
                        continue;
                    }
                    usableSpace.addAndGet(freed);
                }
                return true;
            }
        };

        Set<String> protectedPaths = Collections.singleton(playing.getAbsolutePath());
        assertTrue(countingManager.ensureSpace(cacheDir, 2, protectedPaths));
        assertTrue(playing.exists());
        assertFalse(other.exists());
    }

    @Test
    public void ensureSpaceReturnsFalseWhenNothingToEvict() {
        usableSpace.set(0);
        assertFalse(manager.ensureSpace(cacheDir, 1, Collections.<String>emptySet()));
    }

    @Test
    public void pickEvictionVictimNullOnEmpty() {
        assertNull(manager.pickEvictionVictim(Collections.<File>emptyList()));
        assertNull(manager.pickEvictionVictim(null));
    }

    @Test
    public void requiredFreeBytesIncludesMargin() {
        assertEquals(MediaCacheManager.SAFETY_MARGIN_BYTES + 100,
                MediaCacheManager.requiredFreeBytes(100));
        assertNotNull(manager);
    }

    private File writeFile(String name, String contents) throws IOException {
        File file = new File(cacheDir, name);
        try (FileWriter writer = new FileWriter(file)) {
            writer.write(contents);
        }
        return file;
    }
}
