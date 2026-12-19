package com.aphex3k.eo1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The contract between the shipped page and the routes this server actually has.
 *
 * <p><b>Why this file exists.</b> Until now the page was Java string literals, so a JVM test could
 * assert on fragments of it — and what it actually asserted on was the concatenation, not the program:
 * {@code WebServerRoutingTest} checked that a {@code js} blob contained {@code '/fontscale?token='},
 * which said nothing about whether the browser-side code called a route that existed, sent the token,
 * or escaped what it printed. The page is now a real file under {@code app/src/main/assets/web/} that no
 * JVM test executes, so the drift that matters has to be checked by reading it. Three failures are the
 * ones this pins, and each is one an ordinary-looking edit causes:
 *
 * <ul>
 *   <li><b>A call to a route the server does not have.</b> Renaming a server path, or typing
 *       {@code '/reports/captur'}, produces a page whose button answers 404 forever. Nothing on the
 *       frame reports that — {@code route()} returns {@code "unknown"}, the handler answers a plain
 *       text line, and the page shows a toast that scrolls away. So every absolute path literal in the
 *       script is put through the real {@link WebServer#route}.</li>
 *   <li><b>A token-gated write called without its token.</b> The gate exists so a 403 reads as "no
 *       token in this browser" rather than as a frame fault ({@code req()}'s {@code tokenGate}); a call
 *       site that builds the URL by hand collects an unexplained refusal, and one that drops
 *       {@code withToken} entirely cannot work at all. Checked by walking the enclosing calls of each
 *       gated literal, so reformatting the file does not weaken it.</li>
 *   <li><b>Markup built from an operator-supplied name.</b> There is no escaping table in this page and
 *       that is the design — every dynamic string reaches the DOM through {@code textContent}. One
 *       {@code innerHTML} of a file name, a device name or an exception line re-opens it, and the old
 *       page had exactly that bug class in its header. Hence the comment-stripped scan: prose about the
 *       rule must not fail the test for the rule, and this file's comments do discuss
 *       {@code innerHTML}.</li>
 * </ul>
 *
 * <p>The reverse direction is asserted too, and deliberately: a route the server has that the page does
 * not reach is fine ({@code /health} is for a monitor, {@code /config/download} is a
 * {@code location.href} and {@code /config/import} a file picker, both of which a browser sends without
 * a fetch), but it has to be a decision. A route added without a line here — or a route the page stops
 * calling — fails, which is the only way this suite notices a new endpoint at all.
 *
 * <p>Every assertion is textual (regex and a character scanner over the file text). There is no
 * JavaScript parser here on purpose: a parser would be a second language implementation to keep current,
 * and the rules being pinned are all visible in the text. Where a literal is only the leading half of a
 * concatenation ({@code '/files/' + encodeURIComponent(name) + '/delete'}) that leading half is still a
 * real route prefix and is checked as one; the trailing fragments are named explicitly in
 * {@link #NON_ROUTE_PREFIXES} so that a <em>new</em> unknown literal is what fails, not a spelling. The
 * consequence of the same concatenation going the other way — a whole route that no literal names — is
 * handled in {@link #DELETE_CONSTRUCTIONS}, which matches the built URL rather than exempting it.
 */
public class WebUiContractTest {

    // ---------------------------------------------------------------- sources

    private static final String APP_JS = "app/src/main/assets/web/app.js";
    private static final String INDEX_HTML = "app/src/main/assets/web/index.html";
    private static final String WEBSERVER_JAVA = "app/src/main/java/com/aphex3k/eo1/WebServer.java";
    private static final String MAIN_ACTIVITY_JAVA =
            "app/src/main/java/com/aphex3k/eo1/MainActivity.java";

    private static String read(String repoPath) {
        File start = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        for (File dir = start; dir != null; dir = dir.getParentFile()) {
            File direct = new File(dir, repoPath);
            if (direct.isFile()) {
                return slurp(direct);
            }
            // A Gradle unit-test task runs with the module directory as its working directory, so
            // "app/src/..." is also legitimately "src/...".
            if (repoPath.startsWith("app/")) {
                File module = new File(dir, repoPath.substring("app/".length()));
                if (module.isFile()) {
                    return slurp(module);
                }
            }
        }
        throw new AssertionError("Could not find " + repoPath + " walking up from " + start
                + " — this test reads the shipped page and the server it talks to, so it cannot pass"
                + " without them. A moved or renamed asset must be a deliberate edit, not a green suite.");
    }

    private static String slurp(File f) {
        StringBuilder sb = new StringBuilder((int) Math.min(f.length(), 1 << 20));
        try {
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(new FileInputStream(f), "UTF-8"));
            try {
                char[] buf = new char[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    sb.append(buf, 0, n);
                }
            } finally {
                in.close();
            }
        } catch (IOException e) {
            throw new AssertionError("Cannot read " + f + ": " + e, e);
        }
        return sb.toString();
    }

    private static String appJs() {
        return read(APP_JS);
    }

    /**
     * {@code app.js} with its comments removed. Needed because the file documents the rules this test
     * enforces — it says "there is no innerHTML in this file by design" — and a substring check on the
     * raw text would fail for writing that sentence down. The scanner is string-aware: several string
     * literals here contain {@code //} (a placeholder URL like {@code 'http://immich:2283'}), and a
     * stripper that missed that would delete live code and report a clean file.
     */
    private static String jsCode() {
        String src = appJs();
        StringBuilder out = new StringBuilder(src.length());
        int i = 0;
        while (i < src.length()) {
            char c = src.charAt(i);
            if (c == '\'' || c == '"') {
                int end = endOfString(src, i);
                out.append(src, i, end);
                i = end;
                continue;
            }
            if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '/') {
                while (i < src.length() && src.charAt(i) != '\n') {
                    i++;
                }
                out.append('\n');
                continue;
            }
            if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '*') {
                int close = src.indexOf("*/", i + 2);
                i = close < 0 ? src.length() : close + 2;
                out.append(' ');
                continue;
            }
            out.append(c);
            i++;
        }
        String code = out.toString();
        // Cheap self-check: if the stripper had eaten code, one of these anchors would be gone, and a
        // vacuously clean "no innerHTML in the code" result is worse than no check at all.
        for (String anchor : new String[] {"function req(", "function uploadOne(", "XMLHttpRequest",
                "function withToken("}) {
            assertTrue("comment stripper destroyed " + anchor, code.contains(anchor));
        }
        return code;
    }

    // ---------------------------------------------------------------- string literals

    /** One string literal in a source file: its raw contents and where its opening quote sits. */
    private static final class Literal {
        final String value;
        final int start;

        Literal(String value, int start) {
            this.value = value;
            this.start = start;
        }
    }

    /** Index of the character just past the closing quote of the string opening at {@code open}. */
    private static int endOfString(String src, int open) {
        char q = src.charAt(open);
        int i = open + 1;
        while (i < src.length()) {
            char c = src.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == q) {
                return i + 1;
            }
            if (c == '\n') {
                break; // unterminated on this line: treat as no string
            }
            i++;
        }
        return open + 1;
    }

    /** Every single- or double-quoted literal outside a comment. */
    private static List<Literal> stringLiterals(String src) {
        List<Literal> out = new ArrayList<Literal>();
        int i = 0;
        while (i < src.length()) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '/') {
                while (i < src.length() && src.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '*') {
                int close = src.indexOf("*/", i + 2);
                i = close < 0 ? src.length() : close + 2;
                continue;
            }
            if (c == '\'' || c == '"') {
                int end = endOfString(src, i);
                if (end > i + 1) {
                    out.add(new Literal(src.substring(i + 1, end - 1), i));
                }
                i = end;
                continue;
            }
            i++;
        }
        return out;
    }

    /** The route a path literal names: everything before the query string. */
    private static String routePrefixOf(String literal) {
        int q = literal.indexOf('?');
        return q < 0 ? literal : literal.substring(0, q);
    }

    /** {@code p} when the literal names a route at all: a leading {@code /} and something after it. */
    private static String pathPrefixOf(String literal) {
        if (!literal.startsWith("/")) {
            return null;
        }
        String p = routePrefixOf(literal);
        return p.length() > 1 ? p : null;
    }

    // ---------------------------------------------------------------- enclosing calls

    /**
     * The call names enclosing {@code index}, innermost first. Textual, not a parse: walk backwards
     * counting parentheses, and name the identifier immediately left of each unmatched {@code (}.
     */
    private static List<String> enclosingCalls(String src, int index) {
        List<String> names = new ArrayList<String>();
        int depth = 0;
        for (int i = index - 1; i >= 0 && names.size() < 8; i--) {
            char c = src.charAt(i);
            if (c == ')') {
                depth++;
            } else if (c == '(') {
                if (depth == 0) {
                    int j = i;
                    while (j > 0 && (Character.isLetterOrDigit(src.charAt(j - 1))
                            || src.charAt(j - 1) == '_' || src.charAt(j - 1) == '$')) {
                        j--;
                    }
                    names.add(src.substring(j, i));
                    // Continue outward from the same point; an unmatched ')' left of here just nests.
                } else {
                    depth--;
                }
            }
        }
        return names;
    }

    /** Text of the argument list of the call whose {@code (} sits at {@code open}. */
    private static String argumentText(String src, int open) {
        int depth = 0;
        for (int i = open; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '\'' || c == '"') {
                i = endOfString(src, i) - 1;
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return src.substring(open, i + 1);
                }
            }
        }
        return src.substring(open);
    }

    private static int indexOfEnclosingOpenParen(String src, int index) {
        int depth = 0;
        for (int i = index - 1; i >= 0; i--) {
            char c = src.charAt(i);
            if (c == ')') {
                depth++;
            } else if (c == '(') {
                if (depth == 0) {
                    return i;
                }
                depth--;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- route inventory

    /**
     * Every path this server classifies, with the key it yields. The inventory is what the exhaustiveness
     * assertion needs; a new route (or a retargeted one) breaks it, which is the point — nothing else in
     * the repository notices a route being added.
     */
    private static final String[][] ROUTE_INVENTORY = {
        {"/", "uiShell"},
        {"/index.html", "uiShell"},
        {"/logs", "uiShell"},
        {"/crashes", "uiShell"},
        {"/reports", "uiShell"},
        {"/app.css", "uiAsset"},
        {"/app.js", "uiAsset"},
        {"/boot", "boot"},
        {"/state", "state"},
        {"/log.json", "logJson"},
        {"/log/file", "logFile"},
        {"/files", "fileList"},
        {"/files/a.jpg", "fileGet"},
        {"/files/a.jpg/delete", "fileDelete"},
        // The media cache, reached only by a URL the page assembles (see CONSTRUCTED_READ_URLS): the name
        // comes from /state, so no literal in app.js is ever a whole cache URL.
        {"/cache/178a4ea6-6675-49c7-be59-674b84987622.jpg", "cacheGet"},
        {"/cache/clear", "cacheClear"},
        {"/crash.json", "crashJson"},
        {"/crash/crash-1-a-java-9.txt", "crashGet"},
        {"/crash/crash-1-a-java-9.txt/delete", "crashDelete"},
        {"/reports.json", "reportJson"},
        {"/reports/capture", "reportCapture"},
        {"/report/report-1-000-reboot-9.txt", "reportGet"},
        {"/report/report-1-000-reboot-9.txt/delete", "reportDelete"},
        {"/upload", "upload"},
        {"/update", "update"},
        {"/control", "control"},
        {"/config", "config"},
        {"/config/download", "configDownload"},
        {"/config/import", "configImport"},
        {"/devicename", "deviceName"},
        {"/fontscale", "fontScale"},
        {"/forget", "forgetMedia"},
        {"/health", "health"},
    };

    /**
     * The three destructive deletes, which the page builds by concatenation — {@code req('POST', '/files/'
     * + encodeURIComponent(name) + '/delete')} — so <b>no single literal in {@code app.js} ever classifies
     * as {@code fileDelete}, {@code crashDelete} or {@code reportDelete}</b>. A reachability check that
     * reads only literals therefore reports all three as unreached by a page whose Delete buttons work.
     *
     * <p>Each row is {@code {route key, url prefix, url suffix, the verbs dispatch accepts}}. The fix is to
     * match the concatenated shape, not to name these keys in {@link #NOT_CALLED_BY_PAGE}: that would make
     * the same assertion pass and stay passing forever, which is worse than a wrong assertion — the next
     * edit that dropped a Delete button, or dropped only its {@code + '/delete'} suffix (turning a removal
     * into a read of the file, which answers 200 and deletes nothing), would be invisible from here.
     */
    private static final String[][] DELETE_CONSTRUCTIONS = {
        {"fileDelete", "/files/", "/delete", "POST|DELETE"},
        {"crashDelete", "/crash/", "/delete", "POST|DELETE"},
        {"reportDelete", "/report/", "/delete", "POST|DELETE"},
    };

    /**
     * The read-only twin of {@link #DELETE_CONSTRUCTIONS}: routes whose URL the page assembles, listed so
     * the reverse assertion is satisfied by the page actually <b>building</b> the URL rather than by any
     * literal that happens to start with the same characters.
     *
     * <p>{@code /cache/<name>} needs this for a reason the three deletes do not. Their blindness is obvious
     * — the route <em>is</em> the {@code /delete} suffix, so no literal can name it whole. The cache prefix
     * is a complete route on its own, so the literal scan in
     * {@link #everyRouteIsEitherReachedByThePageOrDeliberatelyNot} reports {@code cacheGet} reached by any
     * string starting {@code '/cache/'} — <b>including the one in {@code url.indexOf('/cache/') === 0}</b>,
     * a comparison that requests nothing. Delete the preview's URL builder, leave that comparison so the
     * gate note still renders, and the reverse assertion passes on the strength of a string test. This row
     * is what makes the reach real.
     *
     * <p>It also pins the half the generic token walk cannot: {@code cacheGet} is deliberately
     * <b>not</b> in {@link #TOKEN_GATED_KEYS}, because that check charges every literal of a gated route
     * with carrying the token, and the comparison literal above carries nothing — adding the key would fail
     * on a line that is correctly not attaching a secret, and the fix would be to loosen the check for
     * everything. So the token requirement is pinned where it is real: this row requires the build to go
     * through {@code withToken}, which is the only way an {@code <img>} or {@code <video>} can authenticate
     * at all, and without which a cache asset renders as a broken icon.
     *
     * <p>Rows are {@code {route key, regex matching the page's build, a whole URL standing for the finished
     * one, what the build is}}.
     */
    private static final String[][] CONSTRUCTED_READ_URLS = {
        {"cacheGet", "withToken\\(\\s*'/cache/'\\s*\\+\\s*[A-Za-z_$][\\w$]*\\s*\\)",
                "/cache/photo%20clip.jpg", "builds the preview's URL for a media-cache asset"},
    };

    /**
     * Routes the page does not call, each with the reason it does not. This is the half that makes the
     * forward direction meaningful: without it, a page that simply stopped calling {@code /files} would
     * still pass every "only known routes" check. Nothing destructive belongs on this list — the three
     * deletes are reached, and are reached through {@link #DELETE_CONSTRUCTIONS}.
     */
    private static final Map<String, String> NOT_CALLED_BY_PAGE = new HashMap<String, String>();

    static {
        NOT_CALLED_BY_PAGE.put("health", "a liveness probe for a monitor or an uptimer, not for a page"
                + " that already polls /state; nothing here should need it.");
    }

    /** Route keys whose handler demands the configuration token. */
    private static final Set<String> TOKEN_GATED_KEYS = new HashSet<String>();

    static {
        TOKEN_GATED_KEYS.add("config");
        TOKEN_GATED_KEYS.add("configDownload");
        TOKEN_GATED_KEYS.add("configImport");
        TOKEN_GATED_KEYS.add("update");
        TOKEN_GATED_KEYS.add("deviceName");
        TOKEN_GATED_KEYS.add("fontScale");
        TOKEN_GATED_KEYS.add("forgetMedia");
        TOKEN_GATED_KEYS.add("cacheClear");
    }

    /**
     * Absolute-looking literals in the script that are not routes. Each entry is a thing an editor might
     * plausibly add to the allowlist to make the test go away, so each carries its reason.
     */
    private static final Map<String, String> NON_ROUTE_PREFIXES = new HashMap<String, String>();

    static {
        NON_ROUTE_PREFIXES.put("/data", "the partition's label in a fact row, not a URL");
        // The three delete buttons concatenate their path as prefix + encoded name + suffix; the
        // prefixes (/files/, /report/, /crash/) are checked as routes, and this fragment alone is not
        // one. An absolute path appearing anywhere else is the failure this allowlist must not hide. The
        // pair together is not exempted from anything: DELETE_CONSTRUCTIONS requires the whole call.
        NON_ROUTE_PREFIXES.put("/delete", "the trailing half of a delete URL; its leading half is"
                + " checked as a route, and the joined URL is checked by DELETE_CONSTRUCTIONS");
    }

    // ---------------------------------------------------------------- route direction

    /**
     * A path literal in the page that the server does not classify is a silent 404: the handler answers
     * a plain-text line, the page shows a toast, and the frame logs nothing about it. Every absolute path
     * literal outside the two documented fragments must therefore be a route
     * {@link WebServer#route(String, String) route()} knows — which catches a typo, a server-side
     * rename, and a call to an endpoint another branch deleted.
     */
    @Test
    public void everyPathLiteralInTheScriptIsARouteTheServerHas() {
        List<String> seen = new ArrayList<String>();
        for (Literal lit : stringLiterals(appJs())) {
            String p = pathPrefixOf(lit.value);
            if (p == null) {
                continue;
            }
            seen.add(p);
            if (NON_ROUTE_PREFIXES.containsKey(p)) {
                continue;
            }
            String key = WebServer.route("GET", p);
            assertFalse("app.js calls '" + lit.value + "' (path " + p + "), which route() answers"
                    + " \"unknown\". Either the route was renamed on the server or this call is a typo;"
                    + " the page would get a 404 and the frame would say nothing. Known literals:"
                    + " " + seen, "unknown".equals(key));
        }
        assertTrue("no route literal found in app.js at all — the file moved or emptied",
                seen.size() > 8);
    }

    /**
     * The other direction, as a decision rather than an omission: every route in the inventory is either
     * reached by the shipped page or listed in {@link #NOT_CALLED_BY_PAGE} with a reason. A route added
     * without either is a route nobody wired up, and the page gives no sign that it exists.
     */
    @Test
    public void everyRouteIsEitherReachedByThePageOrDeliberatelyNot() {
        Set<String> reached = new HashSet<String>();
        for (Literal lit : stringLiterals(appJs())) {
            String p = pathPrefixOf(lit.value);
            if (p == null || NON_ROUTE_PREFIXES.containsKey(p)) {
                continue;
            }
            reached.add(WebServer.route("GET", p));
        }
        // The deletes are not literals (see DELETE_CONSTRUCTIONS), so they are matched as constructions —
        // the page's actual call shape — before anything is judged unreached.
        String code = jsCode();
        for (String[] row : DELETE_CONSTRUCTIONS) {
            String key = row[0];
            String shape = "req\\(\\s*'(?:" + row[3] + ")'\\s*,\\s*'" + Pattern.quote(row[1])
                    + "'\\s*\\+\\s*encodeURIComponent\\([^)]*\\)\\s*\\+\\s*'" + Pattern.quote(row[2])
                    + "'";
            assertTrue("'" + key + "' is not reached: app.js has no req() call with an accepted verb"
                    + " whose URL is '" + row[1] + "' + encodeURIComponent(name) + '" + row[2] + "'. A"
                    + " dropped suffix here is a read of the file wearing a Delete button, and a dropped"
                    + " call leaves a row nobody can remove from the phone page. Shape: " + shape,
                    Pattern.compile(shape).matcher(code).find());
            // And the concatenation still names the destructive route on this server — a rename of the
            // suffix or the prefix on one side only is the failure the page cannot see.
            assertEquals("'" + key + "': the page's concatenation " + row[1] + "<name>" + row[2]
                            + " no longer classifies as " + key + ", so the call above is not the delete"
                            + " this row thinks it is",
                    key, WebServer.route("POST", row[1] + "photo%20clip.mp4" + row[2]));
            assertFalse("'" + key + "' is a destructive route and cannot be listed as deliberately not"
                    + " called — that list is how a Delete button disappears quietly",
                    NOT_CALLED_BY_PAGE.containsKey(key));
            reached.add(key);
        }
        // Same reason, read-only shape: a prefix literal is not a call, so these are matched as builds.
        for (String[] row : CONSTRUCTED_READ_URLS) {
            String key = row[0];
            assertTrue("'" + key + "' is not reached: app.js never " + row[3] + " (required shape: "
                    + row[1] + "). A literal that merely starts with the route's prefix is not a request —"
                    + " without this row, a leftover string comparison would keep a route that nothing"
                    + " calls looking called.",
                    Pattern.compile(row[1]).matcher(code).find());
            assertEquals("'" + key + "': the URL the page assembles no longer classifies as " + key
                            + ", so the build above is not the read this row thinks it is",
                    key, WebServer.route("GET", row[2]));
            reached.add(key);
        }
        // Markup reaches routes too: the shell's own two assets and the noscript links to the raw
        // endpoints are href/src, not fetch calls.
        String html = read(INDEX_HTML);
        Matcher m = Pattern.compile("(?:href|src)=\"(/[^\"]*)\"").matcher(html);
        while (m.find()) {
            String key = WebServer.route("GET", m.group(1));
            assertFalse("index.html links to " + m.group(1) + ", which is not a route",
                    "unknown".equals(key));
            reached.add(key);
        }
        Map<String, String> inventory = new LinkedHashMap<String, String>();
        for (String[] row : ROUTE_INVENTORY) {
            assertEquals("the inventory says " + row[0] + " is " + row[1] + " but route() says "
                    + WebServer.route("GET", row[0]) + " — the page's contract with this path changed,"
                    + " so the reverse assertion has to be re-read.", row[1],
                    WebServer.route("GET", row[0]));
            inventory.put(row[1], row[0]);
        }
        for (Map.Entry<String, String> e : inventory.entrySet()) {
            if (reached.contains(e.getKey())) {
                assertFalse("route key " + e.getKey() + " is both called by the page and listed as"
                        + " deliberately not called", NOT_CALLED_BY_PAGE.containsKey(e.getKey()));
                continue;
            }
            assertTrue("route " + e.getValue() + " (key " + e.getKey() + ") is called by nothing in the"
                    + " page and carries no reason. If it is for a script or a monitor, name it in"
                    + " NOT_CALLED_BY_PAGE; if the page should use it, the page lost a call.",
                    NOT_CALLED_BY_PAGE.containsKey(e.getKey()));
        }
        for (String stale : NOT_CALLED_BY_PAGE.keySet()) {
            assertTrue("NOT_CALLED_BY_PAGE names " + stale + ", which route() no longer produces for"
                    + " any inventoried path", inventory.containsKey(stale));
        }
    }

    // ---------------------------------------------------------------- token gating

    /**
     * Every call to a token-gated route must go through the one helper that attaches the token
     * ({@code withToken}) or through {@code req}'s {@code tokenGate} refusal. A call site that builds a
     * gated URL by hand does not merely fail: it collects a 403 whose text ("trusted network is off")
     * reads like a frame fault, which is the false diagnosis this page's gate check was written to
     * prevent. Walking the enclosing calls — rather than checking a line — is what keeps a reformat, or a
     * multi-line {@code req(...)}, from hiding an ungated call.
     */
    @Test
    public void everyTokenGatedCallCarriesTheToken() {
        String src = appJs();
        int checked = 0;
        for (Literal lit : stringLiterals(src)) {
            String p = pathPrefixOf(lit.value);
            if (p == null || NON_ROUTE_PREFIXES.containsKey(p)) {
                continue;
            }
            if (!TOKEN_GATED_KEYS.contains(WebServer.route("GET", p))) {
                continue;
            }
            checked++;
            List<String> calls = enclosingCalls(src, lit.start);
            assertFalse("the gated path '" + lit.value + "' is passed straight to "
                    + (calls.isEmpty() ? "no call" : calls.get(0)) + "(); it must go through req()"
                    + " with tokenGate or through withToken(), or a tokenless browser gets a 403 it"
                    + " cannot explain",
                    (!calls.isEmpty() && ("fetch".equals(calls.get(0))
                            || "getText".equals(calls.get(0)) || "open".equals(calls.get(0)))));
            boolean wrapped = calls.contains("withToken");
            boolean gatedByReq = false;
            int open = indexOfEnclosingOpenParen(src, lit.start);
            if (open > 0 && "req".equals(nameLeftOf(src, open))) {
                gatedByReq = argumentText(src, open).contains("tokenGate");
            }
            assertTrue("the call using '" + lit.value + "' neither goes through withToken() nor passes"
                    + " tokenGate to req(). Gated routes (" + TOKEN_GATED_KEYS + ") must refuse locally"
                    + " with a sentence, not collect a 403. Enclosing calls: " + calls,
                    wrapped || gatedByReq);
        }
        assertEquals("expected nine call sites across the eight gated routes (/config is read and"
                + " saved, and each of the others appears once) — a drop here means a control lost its"
                + " only write, and a rise means a new gated call to review", 9, checked);
    }

    private static String nameLeftOf(String src, int parenIndex) {
        int j = parenIndex;
        while (j > 0 && (Character.isLetterOrDigit(src.charAt(j - 1)) || src.charAt(j - 1) == '_'
                || src.charAt(j - 1) == '$')) {
            j--;
        }
        return src.substring(j, parenIndex);
    }

    /**
     * The token is appended in exactly one place, under one spelling, and the browser's memory of it is
     * still the key the old page used — an operator who typed the token once before this rewrite must not
     * have to type it again, and a second key would mean two memories disagreeing. The per-endpoint
     * {@code '/fontscale?token='} concatenation the server-rendered page used is named as forbidden
     * because it is the shape this helper replaces: N copies of a secret-bearing URL, one of them easy to
     * forget.
     */
    @Test
    public void theTokenIsAttachedInOnePlaceAndUnderTheOldStorageKey() {
        String src = jsCode();
        assertTrue("the remembered-token key must stay eo1.cfg.token",
                src.contains("var TOKEN_KEY = 'eo1.cfg.token';"));
        assertTrue("the token must be read through TOKEN_KEY, not a second literal",
                src.contains("localStorage.getItem(TOKEN_KEY)"));
        assertTrue("and written through it", src.contains("localStorage.setItem(TOKEN_KEY"));
        assertFalse("no direct literal may be handed to localStorage",
                src.contains("localStorage.getItem('") || src.contains("localStorage.setItem('"));
        assertFalse("the old per-endpoint '?token=' concatenation must not come back",
                src.contains("?token='") || src.contains("&token='"));

        int helper = src.indexOf("function withToken(");
        int transportEnd = src.indexOf("var getText");
        assertTrue("withToken() and the transport section must both exist",
                helper >= 0 && transportEnd > helper);
        int at = -1;
        int occurrences = 0;
        while ((at = src.indexOf("token=", at + 1)) >= 0) {
            occurrences++;
            assertTrue("'token=' appears outside the transport section — a second place to attach a"
                    + " secret is a second place to attach it wrongly (at " + at + ")",
                    at >= helper && at < transportEnd);
        }
        assertEquals("exactly the helper's append and req()'s already-has-token test", 2, occurrences);
    }

    /**
     * What the page does with a cache asset it is <b>not</b> allowed to show — the case on nearly every
     * frame, because Trusted Network is off by design and {@code /cache/<name>} refuses without it.
     *
     * <p>Two defects live here, one per half, and neither is visible from the frame.
     *
     * <ul>
     *   <li><b>A gate that checks one of its two halves.</b> The route demands Trusted Network <em>and</em>
     *       the token. Derive {@code gateShut} from the switch alone and a frame with the switch on and no
     *       token remembered in this browser still builds the URL, and an {@code <img>} cannot authenticate
     *       any other way than by carrying it — so the operator sees a broken-image icon and the server's
     *       reason never reaches them. Both halves must be in the predicate.</li>
     *   <li><b>A refusal with no sentence attached.</b> Hiding the stage is not enough: a blank preview
     *       beside a photograph the frame genuinely has reads as a bug in this page, and the operator
     *       toggles the wrong thing. The branch has to name the store, the switch, and the token.</li>
     * </ul>
     *
     * <p>The assertions are substrings of the shipped sentence, which is the file's usual style and the
     * price of having no JavaScript engine here: rewording the message is allowed, dropping the facts in it
     * is not.
     */
    @Test
    public void aCacheAssetThePageMayNotFetchSaysWhyInsteadOfBreaking() {
        String code = jsCode();
        int decl = code.indexOf("var needsToken");
        int branch = decl >= 0 ? code.indexOf("if (gateShut", decl) : -1;
        int elseAt = branch >= 0 ? code.indexOf("else", branch) : -1;
        assertTrue("app.js no longer decides whether a preview URL needs the frame's token, or has no"
                + " branch for the case where it does and the caller has it not — so a cache asset is"
                + " rendered as a broken image with no reason on the page",
                decl >= 0 && branch > decl && elseAt > branch);

        String predicate = code.substring(decl, branch);
        assertTrue("the gate is Trusted Network AND the configuration token; checking only the switch"
                + " builds a URL this frame answers 403 to, which an <img> can only show as a broken icon",
                predicate.contains("trustedNetwork") && predicate.contains("token()"));
        assertTrue("and it must be keyed on the cache prefix, since an upload is served ungated and an"
                + " upload whose preview is hidden for a token it does not need is a new bug of the same"
                + " shape", predicate.contains("'/cache/'"));

        String refusal = code.substring(branch, elseAt);
        assertTrue("the refusal hides the stage — a leftover <img> from the previous asset would otherwise"
                + " sit there showing the last thing that did load", refusal.contains("stage.hidden = true"));
        for (String fact : new String[] {"media cache", "Trusted Network", "token"}) {
            assertTrue("the refusal no longer says \"" + fact + "\". A blank preview beside an asset the"
                    + " frame really does hold reads as a page fault, and the one thing the operator"
                    + " must not do is go toggle a switch that was not the problem.",
                    refusal.contains(fact));
        }
    }

    // ---------------------------------------------------------------- escaping & legibility

    /**
     * There is no escaping table in this page, so {@code innerHTML} is not "remember to escape first" —
     * it is the whole rule lost in one statement. A file name, a device name or an exception line
     * interpolated into markup executes, and every one of those three is text an operator or a remote
     * server controls. Comments are stripped first (see {@link #jsCode()}) because this file <em>describes
     * the rule</em>: the assertion is about code, and prose about it must not fail it.
     */
    @Test
    public void theScriptHasNoMarkupSinkAnywhere() {
        String code = jsCode();
        String[] sinks = {"innerHTML", "outerHTML", "insertAdjacentHTML", "document.write",
                "document.writeln", "createContextualFragment"};
        for (String sink : sinks) {
            assertFalse("app.js uses " + sink + " in code — the page's escaping rule is that dynamic"
                    + " text reaches the DOM only through textContent, and one interpolation of a"
                    + " frame- or operator-supplied string re-opens script execution",
                    code.contains(sink));
        }
        assertFalse("index.html itself must not carry markup built from anything",
                read(INDEX_HTML).contains("innerHTML"));
    }

    /**
     * The page is for a phone. It had no {@code viewport} meta at all, which is what made a phone lay it
     * out at desktop width and ask the operator to pinch the tables; dropping the tag again is a
     * one-line edit that nothing else would notice. The shell also loads exactly its own two assets, and
     * the script last, so the DOM exists before anything queries it.
     */
    @Test
    public void theShellIsPhoneLegibleAndLoadsItsOwnTwoAssetsLast() {
        String html = read(INDEX_HTML);
        Matcher viewport = Pattern.compile("(?i)<meta[^>]+name=[\"']viewport[\"'][^>]*>").matcher(html);
        assertTrue("index.html has no viewport meta — a phone renders this page at desktop width again",
                viewport.find());
        assertTrue("the viewport must ask for the device width, not a fixed one",
                viewport.group(0).contains("width=device-width"));

        Matcher css = Pattern.compile("<link[^>]+href=\"([^\"]*)\"").matcher(html);
        int cssCount = 0;
        while (css.find()) {
            cssCount++;
            assertEquals("the only stylesheet may be /app.css", "/app.css", css.group(1));
        }
        assertEquals("exactly one stylesheet", 1, cssCount);

        Matcher script = Pattern.compile("<script[^>]+src=\"([^\"]*)\"").matcher(html);
        int scripts = 0;
        int lastScriptEnd = -1;
        while (script.find()) {
            scripts++;
            assertEquals("the only script may be /app.js", "/app.js", script.group(1));
            // The match ends at the closing quote of src=, NOT at the tag's own ">". Measuring the tail of
            // the document from there charges every correct page for its own "></script>" — the assertion
            // fails on markup that is right, which is the one thing a legibility rule must never do. Walk
            // out to the end of the element instead, because that is what "after app.js" means: anything
            // still to be parsed once the app has loaded is markup the app never saw.
            int tagEnd = html.indexOf('>', script.end());
            assertTrue("the <script src=\"" + script.group(1) + "\"> tag is never closed", tagEnd >= 0);
            int close = html.indexOf("</script>", tagEnd);
            assertTrue("the <script> element for " + script.group(1) + " has no closing tag: an unclosed"
                    + " script swallows the rest of the document, so nothing below it is markup at all",
                    close >= 0);
            lastScriptEnd = close + "</script>".length();
        }
        assertEquals("exactly one script", 1, scripts);
        int bodyEnd = lastScriptEnd > 0 ? html.indexOf("</body>", lastScriptEnd) : -1;
        assertTrue("app.js must be loaded before </body>, or it runs against a half-built DOM",
                bodyEnd > lastScriptEnd);
        String tail = html.substring(lastScriptEnd, bodyEnd).trim();
        assertTrue("nothing but whitespace may sit between </script> and </body> — a script added there"
                + " loads after the app that owns this page, and anything else is markup no view in"
                + " app.js can see (found: \"" + tail + "\")", tail.isEmpty());

        assertTrue("the page must say in a <noscript> block that the frame's own browser cannot run it",
                html.contains("<noscript"));
        assertTrue("and name the browser that fails, rather than saying only 'needs JavaScript'",
                html.contains("Android 4.4"));

        // Behaviour lives in app.js. An inline handler would be markup built from a string, which is the
        // sink the test above refuses in the script.
        for (String handler : new String[] {"onclick=", "onload=", "onerror=", "onchange=",
                "onsubmit=", "onmouseover="}) {
            assertFalse("index.html carries an inline " + handler + " handler",
                    html.contains(" " + handler));
        }
    }

    /**
     * What the shell shows <b>before any request has answered</b> — which is also what it shows forever on
     * the path where nothing ever answers.
     *
     * <p>{@code start()} wires the page, then asks the frame for {@code /boot}. When that request does not
     * come back with the frame's own answer — a phone on guest Wi-Fi whose captive assistant rewrites every
     * request, a frame still associating, a proxy that swallowed it — the shipped shell is the entire
     * product for that operator, and every word it printed at load is something they will act on. Two
     * rules follow, and neither is visible from the frame, which is why they live here:
     *
     * <ul>
     *   <li><b>A debug-only section ships {@code hidden}.</b> {@code renderBoot()} is the only thing that
     *       opens those sections, and the only thing that closes them again. Ship one visible and a release
     *       build whose {@code /boot} never answered displays forced watchdog rungs and raw-JSON editing:
     *       the privileged surface appearing on exactly the build that must not have it, on the single path
     *       where no code ran to take it back away.</li>
     *   <li><b>A placeholder reads as a placeholder.</b> The header's slots ship as a question ("trusted
     *       net: ?"), not as one of the two answers. This repo's recurring failure is a report whose absence
     *       or default looks like a value; a shell that shipped "trusted net: off" sends an operator to
     *       toggle a switch on a frame they had not reached, and every diagnosis after that is built on the
     *       wrong premise.</li>
     * </ul>
     *
     * <p>What this does <b>not</b> assert, so that the gap is written down instead of implied: a {@code
     * /boot} that fails leaves no durable notice on the page — {@code start()} hands it to {@code fail()},
     * which is a toast that fades ({@code app.js:1618}, {@code app.js:188}). A header still reading
     * "connecting…" beside a frame that will never answer is the same absence-wearing-a-value shape as the
     * two rules above, and closing it needs a {@code app.js} change; whoever makes one should extend this
     * test to require the notice, not just the honest placeholder.
     */
    @Test
    public void theShellClaimsNothingAboutTheFrameUntilTheFrameAnswers() {
        String html = read(INDEX_HTML);
        String code = jsCode();

        // (1) Debug-only markup ships closed, and only the boot document opens it.
        Matcher dbg = Pattern.compile("<[a-zA-Z][^>]*class=\"[^\"]*\\bdebug-only\\b[^\"]*\"[^>]*>")
                .matcher(html);
        int debugNodes = 0;
        while (dbg.find()) {
            debugNodes++;
            assertTrue("a .debug-only section ships visible (" + dbg.group(0) + "). renderBoot() is what"
                    + " hides it, and renderBoot() only runs after /boot answered — so on a frame that"
                    + " never answered, a release build shows its debug controls",
                    dbg.group(0).contains("hidden"));
        }
        assertTrue("the shell has no .debug-only section, yet app.js still toggles that class — one of the"
                + " two halves was deleted, and the toggle surviving alone is how debug markup reappears"
                + " later without this check noticing", debugNodes >= 1);
        assertTrue("app.js must derive the debug sections' visibility from the boot document's own debug"
                + " flag; anything else (a second flag, or leaving them as shipped) makes the markup, not"
                + " the build, decide what a release frame shows",
                code.contains("hidden = !bool(boot.debug)"));

        // (2) The two header slots that carry a fact ship as unknowns.
        // Element-agnostic on purpose: the rule is that the slot's own text ships as a question, and the
        // shell has already rendered it as a <span> and as a <button> (it became expandable). Matching the
        // id and requiring the same tag to close it keeps both halves — a slot that never closes is not a
        // slot, it is the rest of the document swallowed — without charging this test for the spelling.
        Matcher pill = Pattern.compile("<(span|button)[^>]*id=\"trustedState\"[^>]*>([^<]*)</\\1>")
                .matcher(html);
        assertTrue("the trusted-network pill is missing from the shell — the test finds it by id, so an"
                + " id change is a different pill, not this one renamed", pill.find());
        assertTrue("the pill ships \"" + pill.group(2).trim() + "\", which reads as an answer. A phone"
                + " that never reached this frame tells the operator to go change a setting on the frame"
                + " — ship it as \"?\" and let renderBoot() replace it with on or off",
                pill.group(2).contains("?"));

        // (2b) The pill is a disclosure, not a badge. It opens the explanation of what the switch
        // implies, which is the only place that text now lives — the always-on boot banner it replaced
        // is gone, so if this control loses its wiring the explanation becomes unreachable rather than
        // merely less prominent, and nothing else in the suite would notice.
        assertTrue("the trusted-network pill is no longer a <button>; a <span> that toggles is not"
                        + " keyboard-reachable, and an operator who cannot open the explanation of what"
                        + " the switch costs is left deciding without it",
                pill.group(1).equals("button"));
        Matcher pillTag = Pattern.compile("<button[^>]*id=\"trustedState\"[^>]*>").matcher(html);
        assertTrue("cannot re-read the pill's own attributes", pillTag.find());
        String attrs = pillTag.group();
        assertTrue("the pill lost aria-expanded — the note's visibility is derived from it, so without"
                + " the attribute the disclosure is invisible to a screen reader and to any future test",
                attrs.contains("aria-expanded=\"false\""));
        Matcher controls = Pattern.compile("aria-controls=\"([A-Za-z0-9_-]+)\"").matcher(attrs);
        assertTrue("the pill lost aria-controls, so the thing it opens is unnamed", controls.find());
        String noteId = controls.group(1);
        assertTrue("aria-controls names #" + noteId + ", which is not in the shell — the pill would open"
                + " nothing", html.contains("id=\"" + noteId + "\""));
        assertTrue("app.js must derive the note's visibility from the pill's aria-expanded rather than a"
                + " private flag, or the two states drift apart and the note can be open while the pill"
                + " says it is closed",
                code.contains("getAttribute('aria-expanded')")
                        && code.contains("setAttribute('aria-expanded'"));
        assertTrue("the note must render what the switch implies in the frame's CURRENT state; a single"
                + " static paragraph cannot say that off means a few routes are closed and on means the"
                + " configuration, the fetched library and an APK are open to the LAN",
                code.contains("boot.trustedNetwork") && code.contains("renderTrustedNote"));

        Matcher meta = Pattern.compile("<span[^>]*id=\"deviceMeta\"[^>]*>([^<]*)</span>").matcher(html);
        assertTrue("the header's address slot is missing from the shell", meta.find());
        assertFalse("the address slot ships \"" + meta.group(1).trim() + "\" — anything shaped like an"
                + " address or a port is a fact the shell cannot know before /boot, and an operator reads"
                + " it as the frame's",
                Pattern.compile("\\d+\\.\\d+\\.\\d+\\.\\d+|port \\d").matcher(meta.group(1)).find());
    }

    // ---------------------------------------------------------------- upload

    /**
     * Two rules, one bug each. <b>Progress:</b> uploads use {@code XMLHttpRequest} because {@code fetch}
     * cannot report upload bytes, and a bar that never moves is the report this page received before it
     * had a real file. <b>Caps:</b> the frame's own limits (parts, bytes per file, bytes per request) are
     * read from {@code /boot}, never copied into the script — issue #133 was an operator learning the
     * 32-part limit from a markdown file and losing a batch to it, and a constant in two places is how
     * that happens again. So the cap names are taken from the server source and each one must be
     * referenced here, and no byte figure may appear in the code.
     */
    @Test
    public void uploadsGoOverXhrAndReadTheirCapsFromTheFrame() {
        String src = appJs();
        String code = jsCode();
        // The region is taken from the comment-stripped text: this function's own rationale comment says
        // "fetch cannot report upload progress", and a substring test on raw text would read that
        // sentence as a call.
        int at = code.indexOf("function uploadOne(");
        assertTrue("uploadOne() is gone — the page no longer uploads at all?", at >= 0);
        int next = code.indexOf("\nfunction ", at);
        String body = code.substring(at, next < 0 ? code.length() : next);
        assertTrue("the upload must use XMLHttpRequest; fetch() reports no upload progress, so the bar"
                + " would sit at zero through a multi-gigabyte file",
                body.contains("new XMLHttpRequest("));
        assertTrue("the upload must open POST /upload",
                body.contains(".open('POST', '/upload'"));
        assertTrue("and watch xhr.upload.onprogress, not onload",
                body.contains("xhr.upload.onprogress"));
        assertFalse("no fetch() inside the upload", body.contains("fetch("));
        assertEquals("/upload must be reached only from uploadOne()", 1, count(src, "'/upload'"));

        List<String> caps = new ArrayList<String>();
        Matcher m = Pattern.compile("caps\\.addProperty\\(\"(\\w+)\"").matcher(read(WEBSERVER_JAVA));
        while (m.find()) {
            caps.add(m.group(1));
        }
        assertTrue("no upload caps in /boot — the page cannot be expected to read them", !caps.isEmpty());
        assertTrue("/boot must carry the upload caps under an 'upload' object",
                read(WEBSERVER_JAVA).contains("add(\"upload\", caps)"));
        for (String cap : caps) {
            assertTrue("the frame publishes /boot upload." + cap + " and app.js never reads it. A cap the"
                    + " page cannot print is a cap the operator learns from a manual, which is #133; a"
                    + " name mismatch (the page reading some other spelling) prints \"?\" where a limit"
                    + " should be. Either read it here or delete it from bootJson — a published field"
                    + " with no reader is the dead-field shape this repo deletes rather than annotates."
                    + " Published: " + caps, code.contains("." + cap));
        }

        // fmtBytes' own GiB/TiB divisors (1073741824, 1048576) are not caps and are not listed here;
        // these are, in the two spellings a copied constant takes.
        for (String bytes : new String[] {"536870912", "2147483648", "524288000", "2L * 1024"}) {
            assertFalse("app.js hardcodes " + bytes + " — a byte cap in two places drifts from the one"
                    + " that enforces it, which is how #133 was lost", code.contains(bytes));
        }
        assertFalse("no 512 figure in the code (it belongs in /boot)", code.contains("512"));
        assertFalse("no 2 GB figure in the code", code.contains("2 GB") || code.contains("2GB"));
        Matcher parts = Pattern.compile("\\b32\\b").matcher(code);
        while (parts.find()) {
            String around = code.substring(Math.max(0, parts.start() - 40),
                    Math.min(code.length(), parts.end() + 2));
            assertTrue("the number 32 may only appear as the printed fallback inside"
                    + " num(caps.maxParts, 32); as an enforced comparison it is a cap the page owns"
                    + " instead of one it reports (found: \"" + around.trim() + "\")",
                    around.contains("num(caps.maxParts, 32"));
        }
    }

    // ---------------------------------------------------------------- /state?skip=

    /**
     * {@code StateFilter} ignores names it does not recognise — deliberately, so a newer page against an
     * older frame still gets a document — which means a {@code skip} entry naming a block that was
     * renamed is not an error anywhere. It is a poll that quietly rebuilds the anchor census and two
     * directory listings every ten seconds on one of the frame's three web threads, forever, while the
     * page looks fine. So every name in the page's skip list must be a block the server actually guards.
     */
    @Test
    public void thePollsSkipListNamesBlocksTheServerActuallyGuards() {
        Matcher m = Pattern.compile("var STATE_SKIP = '([^']*)'").matcher(appJs());
        assertTrue("app.js no longer declares its /state skip list", m.find());
        String activity = read(MAIN_ACTIVITY_JAVA);
        for (String name : m.group(1).split(",")) {
            String block = name.trim();
            if (block.isEmpty()) {
                continue;
            }
            assertTrue("/state?skip= names '" + block + "', but MainActivity guards no such block"
                    + " (no filter.want(\"" + block + "\")). Unknown skip names are ignored by design,"
                    + " so this costs the frame work on every poll and reports nothing.",
                    activity.contains("want(\"" + block + "\")"));
        }
    }

    // ---------------------------------------------------------------- misc helpers

    private static int count(String hay, String needle) {
        int n = 0;
        for (int i = hay.indexOf(needle); i >= 0; i = hay.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }
}
