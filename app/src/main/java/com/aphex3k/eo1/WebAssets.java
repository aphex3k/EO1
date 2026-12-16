package com.aphex3k.eo1;

import android.content.res.AssetManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * The frame's bundled web UI: three files under {@code assets/web/}, read once and served from memory.
 *
 * <p><b>Why real files rather than Java string literals.</b> The page used to be ~700 lines of HTML and
 * JavaScript concatenated inside {@code WebServer}, which made it unauthorable (every quote escaped, every
 * line a {@code +}) and — worse — uncheckable: a {@code <script>} element is parsed whole before any of it
 * runs, so one stray token left every handler undefined on a page that still rendered and whose buttons
 * still looked pressable. The only guard that existed was a JVM test asserting on fragments of the Java
 * string, which is a test of the concatenation, not of the program. As files they can be handed to
 * {@code node --check}, opened in a browser, and read by a person — hence {@code check-web-ui.sh}, which
 * does the first of those as a release gate.
 *
 * <p><b>Why {@code assets/} and not generated constants.</b> AGENTS.md emits the CA roots as compile-time
 * constants rather than {@code assets/}/{@code res/raw} because release builds set
 * {@code shrinkResources = true} and an anchor a shrinker decides is unreferenced is the wrong thing to
 * discover behind glass. That argument is about {@code res/} — the resource shrinker works on resource
 * entries and {@code resources.arsc}, and {@code assets/} is packaged verbatim — but it is not worth
 * trusting a build-system detail with the frame's entire control plane, so {@code check-web-ui.sh}
 * asserts against the built APK that all three files shipped. If that check ever fails, the answer is
 * the constants fallback, not a skipped gate.
 *
 * <p><b>Why cached, and why revalidated.</b> This server has three worker threads and closes every
 * connection, so each request is a thread and a TCP handshake; the page's cost to the frame is therefore
 * mostly request count. Each asset is read from the {@link AssetManager} at most once per {@code
 * WebAssets} instance into a {@code byte[]}, and both the read and the hit travel through the one
 * instance monitor in {@link #load} — deliberately not a lock-free read of a {@code volatile} field,
 * which is the shape {@link #get} explains — and served with an {@code ETag} that carries the build
 * <em>and</em> a digest of the bytes plus {@code Cache-Control: no-cache} — so a repeat visit costs
 * three {@code 304}s with no body, and a new APK, or one new byte of the page, changes the tag rather
 * than serving a stale shell forever. See {@link #etagFor} for why the build alone was not enough.
 * URL versioning is deliberately absent: the revalidation already transfers nothing, and a versioned URL
 * would have to be written into the static HTML by someone.
 */
public final class WebAssets {

    /** The bundled UI directory inside {@code assets/}. */
    private static final String DIR = "web/";

    /** Asset path of the page shell. */
    public static final String INDEX = DIR + "index.html";
    /** Asset path of the stylesheet. */
    public static final String CSS = DIR + "app.css";
    /** Asset path of the application. */
    public static final String JS = DIR + "app.js";

    /** Cache validator for every bundled asset: it changes exactly when the APK does. */
    private static final String ETAG = buildEntityTag();

    private final AssetManager assets;
    /**
     * Path → bytes. Every read and write goes through the monitor in {@link #load}, including a hit —
     * see {@link #get} for why a lock-free hit is not free the way it looks. The map only ever grows by
     * three entries and nothing replaces or removes one, so it needs no eviction and no snapshot.
     */
    private final Map<String, byte[]> cache = new HashMap<String, byte[]>();

    /**
     * Path → that path's current {@code ETag}, filled alongside {@link #cache} under the same monitor.
     * Separate from the bytes only because a validator is derived from them, not stored in them.
     */
    private final Map<String, String> tags = new HashMap<String, String>();

    public WebAssets(AssetManager assets) {
        this.assets = assets;
    }

    /**
     * The one place a request path becomes an asset path — an <b>allowlist</b>, not a prefix mapping, so
     * traversal is not something this code has to survive: there is no string to escape into a path,
     * because a path that is not one of these five strings answers {@code null}.
     *
     * <p>{@code /logs}, {@code /crashes} and {@code /reports} used to be three server-rendered pages.
     * They are the same shell now, so the URLs people have bookmarked (and that
     * {@code docs/WEBSERVER.md} links to) keep working — {@code app.js} opens the Diagnostics view from
     * {@code location.pathname}.
     */
    public static String assetPathFor(String path) {
        if (path == null) {
            return null;
        }
        if (path.equals("/") || path.equals("/index.html")
                || path.equals("/logs") || path.equals("/crashes") || path.equals("/reports")) {
            return INDEX;
        }
        if (path.equals("/app.css")) {
            return CSS;
        }
        if (path.equals("/app.js")) {
            return JS;
        }
        return null;
    }

    /** Content type for a bundled asset. Every one of them is UTF-8 text. */
    public static String contentTypeForAsset(String assetPath) {
        if (assetPath == null) {
            return "text/plain; charset=utf-8";
        }
        if (assetPath.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (assetPath.endsWith(".js")) {
            return "text/javascript; charset=utf-8";
        }
        return "text/html; charset=utf-8";
    }

    /**
     * The {@code ETag} every asset is served under. Built from the same provenance {@code /state} and the
     * About tab print — {@code versionCode} and {@code gitSha}, plus {@code gitDirty} so a hand-built
     * working tree cannot be cached as though it were the commit it names.
     */
    static String buildEntityTag() {
        return "\"" + BuildConfig.VERSION_CODE + "-" + BuildFacts.gitSha()
                + ("true".equals(BuildFacts.gitDirty()) ? "-dirty" : "") + "\"";
    }

    /** The validator every response carries. */
    public static String entityTag() {
        return ETAG;
    }

    /**
     * Whether a request's {@code If-None-Match} already holds this build's bytes. A {@code *} or a
     * mismatch is a plain {@code 200}; anything else about the header (a list, a {@code W/} prefix) is
     * treated as no match, which is always safe — the worst case is transferring an asset that was
     * already cached, never serving a page the browser did not ask for.
     */
    public static boolean notModified(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null) {
            return false;
        }
        String want = ifNoneMatch.trim();
        if (want.equals("*")) {
            return true;
        }
        for (String candidate : want.split(",")) {
            String c = candidate.trim();
            if (c.startsWith("W/")) {
                c = c.substring(2);
            }
            if (c.equals(etag)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The bytes of one bundled asset, read once and cached.
     *
     * <p>Delegates to the synchronized {@link #load} even on a hit, which looks like needless locking
     * until you ask what publishes the array. A cache hit that reads the map without the monitor has no
     * happens-before edge to the writes that filled the {@code byte[]}, so a second reader can be handed
     * a reference to a 65 KB script whose tail is still zero — and {@code Content-Length} states the real
     * length, so the browser parses a truncated file and shows a page that renders with every handler
     * undefined. That is the exact silent failure this layer exists to remove, arriving on the second
     * page load on a frame. Three files and one monitor read per request is not the cost worth trading
     * that for.
     *
     * @throws IOException the asset is missing from the APK or could not be read — the caller answers
     *         with a plain-text reason rather than a bare 500, because a control plane that cannot
     *         explain why it is blank is worse than one that says so.
     */
    public byte[] get(String assetPath) throws IOException {
        return load(assetPath);
    }

    private synchronized byte[] load(String assetPath) throws IOException {
        byte[] cached = cache.get(assetPath);
        if (cached != null) {
            return cached;
        }
        AssetManager am = assets;
        if (am == null) {
            throw new IOException("no AssetManager (controller unavailable)");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        InputStream in = null;
        try {
            // The asset path already carries the directory — AssetManager.open() takes it as given, and
            // re-deriving it here would be one more place for a name to stop matching its own file.
            in = am.open(assetPath);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            // Do not cache the failure: a transient read error must not make the UI blank for the
            // rest of the process, and the next request costs nothing it would not have cost anyway.
            throw new IOException("read " + assetPath + ": " + e.getMessage(), e);
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // nothing useful to do with a close failure on a read we already have
                }
            }
        }
        byte[] bytes = out.toByteArray();
        if (bytes.length == 0) {
            throw new IOException("asset " + assetPath + " is empty");
        }
        cache.put(assetPath, bytes);
        tags.put(assetPath, buildAssetTag(bytes));
        return bytes;
    }

    /**
     * The validator for one asset's bytes, computed once with them.
     *
     * <p>The tag carries the build <em>and</em> a digest of the content, because the build alone is not
     * enough and that was demonstrated on hardware, not in review: the page is served with
     * {@code Cache-Control: no-cache}, so a browser revalidates with the tag it holds, and a tag derived
     * only from {@code versionCode-gitSha} is <b>identical</b> between two builds of the same commit —
     * which is every development build, since a working tree is dirty. The frame answered
     * {@code 304 Not Modified} to a script it had just changed, the browser kept the old one, and the
     * page on screen silently kept rendering code that was no longer in the APK. A released build cannot
     * hit that (a release is clean, and its commit changes), but a developer iterating on the page
     * could never see their own edit without a hard reload, and a stale control page is precisely the
     * failure mode this file exists to prevent.
     */
    public String etagFor(String assetPath) throws IOException {
        load(assetPath);
        String tag;
        synchronized (this) {
            tag = tags.get(assetPath);
        }
        return tag != null ? tag : entityTag();
    }

    /** The build stamp plus enough of a SHA-1 to tell two builds of one commit apart. */
    static String buildAssetTag(byte[] bytes) {
        String hex;
        try {
            hex = toHex(java.security.MessageDigest.getInstance("SHA-1").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            // SHA-1 is required to exist on every Android; if it somehow does not, fall back to the
            // build tag rather than fail to serve the page at all.
            return entityTag();
        }
        return "\"" + BuildConfig.VERSION_CODE + "-" + BuildFacts.gitSha()
                + ("true".equals(BuildFacts.gitDirty()) ? "-dirty" : "")
                + "-" + hex.substring(0, 10) + "\"";
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (int i = 0; i < b.length; i++) {
            sb.append(Character.forDigit((b[i] >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b[i] & 0xF, 16));
        }
        return sb.toString();
    }

}
