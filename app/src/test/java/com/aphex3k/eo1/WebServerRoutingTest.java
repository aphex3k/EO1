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
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * What this server does with a request line, and what it must refuse.
 *
 * <p><b>What changed and why this file shrank.</b> The page used to be Java string literals, so most of
 * this file asserted on fragments of the page — that a {@code js} blob contained {@code '/fontscale?token='},
 * that a heading template closed its tag, that a {@code collectCfg()} re-read a field its renderer drew.
 * Those assertions were about the concatenation rather than the program: a blob could contain the literal
 * and still call a route that does not exist, and a heading could escape nothing while the name was
 * printed by a different method. The page is now a real file under {@code app/src/main/assets/web/}, so
 * the page half of the contract moved to {@link WebUiContractTest}, which reads that file and drives the
 * literals through the real {@link #route}. What stays here is everything that is a server rule and does
 * not depend on the page at all: the routing table, the method gate, the token comparison, the
 * same-origin matrix, and the content types.
 *
 * <p>The structural tests at the bottom ({@link #everyDestructiveRouteRefusesCrossOrigin},
 * {@link #noDestructiveRouteIsMissingFromTheGateTable}) exist because the interesting half of a gate is
 * not the predicate — {@link #WebServer#configWriteAllowed} is a pure function and is trivially correct — it is
 * <em>which handlers call it, and before doing the thing</em>. That is only visible in the dispatch, and
 * the failure is not subtle: a provenance check placed after the side effect answers 403 and deletes the
 * file anyway, and a fourth delete route added beside three gated ones looks like a finished change.
 * {@code /files/<name>/delete} gained its check in this change for exactly that reason — it had been the
 * one destructive route with neither a token nor a provenance check, which
 * {@code docs/WEBSERVER.md} recorded as an asymmetry until the phone page put a Delete button on every
 * row.
 */
public class WebServerRoutingTest {

    private static final String WEBSERVER_JAVA = "app/src/main/java/com/aphex3k/eo1/WebServer.java";

    // ------------------------------------------------------------------ routing table

    /**
     * The shell is one page now, so the three URLs that used to be three server-rendered pages are the
     * same route as {@code /}. They still have to route: the page opens the Diagnostics view from
     * {@code location.pathname}, and a bookmark or a link out of {@code docs/WEBSERVER.md} that stopped
     * resolving would land on a 404 with nothing on the frame to explain it.
     */
    @Test
    public void theShellOwnsEveryPageUrl() {
        assertEquals("uiShell", WebServer.route("GET", "/"));
        assertEquals("uiShell", WebServer.route("GET", "/index.html"));
        assertEquals("uiShell", WebServer.route("GET", "/logs"));
        assertEquals("uiShell", WebServer.route("GET", "/crashes"));
        assertEquals("uiShell", WebServer.route("GET", "/reports"));
        // The shell answers, it does not redirect — a redirect would be a second request for a frame
        // whose page is already deciding which view to open.
        assertEquals("uiShell", WebServer.route("POST", "/index.html"));
    }

    /**
     * The UI's own two files are a closed allowlist, not a directory. Pinning the exact names, and that
     * nothing else in that shape resolves, is what keeps {@code WebAssets} an allowlist rather than a
     * prefix: {@code /app.css/../configuration.json} must be unknown because the router never looks
     * inside a path.
     */
    @Test
    public void theUiAssetsAreNamedNotServedFromAPrefix() {
        assertEquals("uiAsset", WebServer.route("GET", "/app.css"));
        assertEquals("uiAsset", WebServer.route("GET", "/app.js"));
        assertEquals("unknown", WebServer.route("GET", "/app.css.map"));
        assertEquals("unknown", WebServer.route("GET", "/web/app.js"));
        assertEquals("unknown", WebServer.route("GET", "/app.css/../configuration.json"));
        assertEquals("unknown", WebServer.route("GET", "/assets/app.js"));
    }

    /**
     * {@code /boot} is the page's ungated first read — its own etag, the upload caps, whether a token is
     * expected. It must be reachable before anything else, which is why it is not behind the config gate.
     */
    @Test
    public void bootIsItsOwnRouteAndNotPartOfTheShell() {
        assertEquals("boot", WebServer.route("GET", "/boot"));
        assertEquals("boot", WebServer.route("POST", "/boot"));
        assertEquals("unknown", WebServer.route("GET", "/boot.json"));
        assertEquals("unknown", WebServer.route("GET", "/boo"));
    }

    /**
     * The raw endpoints the shell replaced are unchanged, and stay the way to read this frame from a
     * script. If one of these ever became part of the shell, {@code curl http frame/log.json} would get
     * HTML and a monitoring script would report success while showing nothing.
     */
    @Test
    public void theScriptFacingEndpointsStillAnswerThemselves() {
        assertEquals("state", WebServer.route("GET", "/state"));
        assertEquals("logJson", WebServer.route("GET", "/log.json"));
        assertEquals("logFile", WebServer.route("GET", "/log/file"));
        assertEquals("fileList", WebServer.route("GET", "/files"));
        assertEquals("crashJson", WebServer.route("GET", "/crash.json"));
        assertEquals("reportJson", WebServer.route("GET", "/reports.json"));
        assertEquals("reportCapture", WebServer.route("POST", "/reports/capture"));
        assertEquals("health", WebServer.route("GET", "/health"));
    }

    /**
     * The three file families are prefix routes, and the exact matches win over them. The pair worth
     * pinning is {@code /crash.json} against {@code /crash/} and {@code /reports/capture} against
     * {@code /report/}: both are the same letters with one character moved, and if a prefix were tested
     * first the listing or the capture would be served as a file name — {@code route()} would answer for
     * a path no store can name.
     */
    @Test
    public void fileFamiliesArePrefixesAndExactMatchesWin() {
        assertEquals("fileGet", WebServer.route("GET", "/files/photo.jpg"));
        assertEquals("fileGet", WebServer.route("GET", "/files/some%20name.mp4"));
        assertEquals("fileDelete", WebServer.route("DELETE", "/files/photo.jpg/delete"));
        assertEquals("fileDelete", WebServer.route("POST", "/files/photo.jpg/delete"));

        assertEquals("crashJson", WebServer.route("GET", "/crash.json"));
        assertEquals("crashGet", WebServer.route("GET", "/crash/crash-1-a-java-9.txt"));
        assertEquals("crashGet", WebServer.route("GET", "/crash/crash-1-a-java-9.txt%20"));
        assertEquals("crashDelete", WebServer.route("DELETE", "/crash/crash-1-a-java-9.txt/delete"));
        assertEquals("crashDelete", WebServer.route("POST", "/crash/crash-1-a-java-9.txt/delete"));

        assertEquals("reportJson", WebServer.route("GET", "/reports.json"));
        assertEquals("reportCapture", WebServer.route("POST", "/reports/capture"));
        assertEquals("reportGet", WebServer.route("GET", "/report/report-1794-reboot-21.txt"));
        assertEquals("reportDelete",
                WebServer.route("POST", "/report/report-1794-reboot-21.txt/delete"));

        // The listing pages' namespace does not leak into the file families.
        assertEquals("unknown", WebServer.route("GET", "/crash"));
        assertEquals("unknown", WebServer.route("GET", "/crashes/extra"));
        assertEquals("unknown", WebServer.route("GET", "/report"));
        assertEquals("unknown", WebServer.route("GET", "/reports/extra"));
        // A bare /files is the listing, not a prefix hit: the exact match sits above the prefix branch.
        assertEquals("fileList", WebServer.route("GET", "/files"));
    }

    /**
     * {@code /cache/<name>} is a prefix family with one read branch and one exact clear, and this is where
     * "no per-name delete" stops being a comment. The uploads family beside it splits into a get and a
     * delete on a {@code /delete} suffix; the cache family must not, because a deletion path named for one
     * file would be a second answer — per asset, with no owner — to "what may be unlinked here".
     * {@code /cache/clear} is the exception that is not a second answer: it is one whole-store route that
     * unlinks through {@code MediaManager.removeFromCache}, i.e. through the same ownership test eviction
     * applies, so the test itself stays singular.
     *
     * <p>Two rows do the work. {@code /cache/clear} must classify ahead of the prefix branch — placed
     * after it, the clear would be swallowed into {@code cacheGet}, whose handler refuses every verb, and
     * the page's button would silently do nothing. And {@code POST /cache/<name>/delete} still classifies
     * as {@code cacheGet}: the per-file half a future contributor would reach for if someone asked to
     * delete one asset off the wall is still not a route. Add a {@code cacheDelete} branch and that
     * assertion fails, which is the moment the gate tables above have to be re-read rather than left
     * behind. Case-sensitivity is pinned beside it for the same reason: {@code /Cache/x.jpg} routing to the
     * cache family would be an unauthenticated-looking spelling of a gated route.
     */
    @Test
    public void theCacheFamilyHasOneReadBranchAndOneExactClear() {
        // The clear is an exact match placed above the prefix branch, and route() classifies by path for
        // every verb — the dispatch is what refuses a GET of it.
        assertEquals("cacheClear", WebServer.route("POST", "/cache/clear"));
        assertEquals("cacheClear", WebServer.route("GET", "/cache/clear"));
        assertEquals("cacheGet", WebServer.route("GET",
                "/cache/178a4ea6-6675-49c7-be59-674b84987622.jpg"));
        assertEquals("cacheGet", WebServer.route("GET", "/cache/178a4ea6-6675-49c7-be59-674b84987622_fb.mp4"));
        // route() classifies by path for every verb; the dispatch refuses the wrong ones.
        assertEquals("cacheGet", WebServer.route("POST", "/cache/a.jpg"));
        assertEquals("cacheGet", WebServer.route("DELETE", "/cache/a.jpg"));
        // A bare prefix is still the family: the handler resolves "" and answers 404.
        assertEquals("cacheGet", WebServer.route("GET", "/cache/"));
        // There is no per-name delete half, and no near-miss spelling of the family. The clear above is a
        // whole-store route; a name still buys only a read.
        assertEquals("cacheGet", WebServer.route("POST", "/cache/a.jpg/delete"));
        assertEquals("unknown", WebServer.route("GET", "/cache"));
        assertEquals("unknown", WebServer.route("GET", "/cache2/a.jpg"));
        assertEquals("unknown", WebServer.route("GET", "/Cache/a.jpg"));
        // A traversal-shaped path stays in the cache family rather than being re-resolved into the uploads
        // one: route() matches the prefix and never looks inside the rest, so the name it hands the handler
        // carries the slashes and the ownership test refuses it. Re-routing here would be a second router
        // with different rules from the one the page talks to.
        assertEquals("cacheGet", WebServer.route("POST", "/cache/../files/a.jpg/delete"));
        assertEquals("fileDelete", WebServer.route("POST", "/files/a.jpg/delete"));
    }

    /**
     * {@code route()} classifies by path only, for every method: the verb gate lives in the dispatch, and
     * both halves are asserted here and at {@link #adminActionsArePostOnly}. A route key that quietly
     * became method-sensitive would break {@code WebUiContractTest}'s inventory (which asks {@code route}
     * about GET for everything) rather than fail loudly, so the indifference is pinned on the write
     * routes, where it is surprising.
     */
    @Test
    public void routingIgnoresTheMethodAndUnknownMeansUnknown() {
        assertEquals("unknown", WebServer.route("GET", "/nope"));
        assertEquals("unknown", WebServer.route("GET", null));
        assertEquals("unknown", WebServer.route("GET", "/filez"));
        assertEquals("state", WebServer.route("PATCH", "/state"));

        assertEquals("upload", WebServer.route("POST", "/upload"));
        assertEquals("upload", WebServer.route("GET", "/upload"));
        assertEquals("update", WebServer.route("POST", "/update"));
        assertEquals("update", WebServer.route("GET", "/update"));
        assertEquals("control", WebServer.route("GET", "/control"));
        assertEquals("control", WebServer.route("POST", "/control"));
        assertEquals("deviceName", WebServer.route("POST", "/devicename"));
        assertEquals("deviceName", WebServer.route("GET", "/devicename"));
        // The font-scale write is its own endpoint under the same gate as the device name, not a
        // /control action: /control is reachable without the token, and a change that persists is
        // exactly what that endpoint was narrowed away from.
        assertEquals("fontScale", WebServer.route("POST", "/fontscale"));
        assertEquals("fontScale", WebServer.route("GET", "/fontscale"));
        assertEquals("unknown", WebServer.route("GET", "/font-scale"));
        assertEquals("config", WebServer.route("GET", "/config"));
        assertEquals("config", WebServer.route("POST", "/config"));
        assertEquals("configDownload", WebServer.route("GET", "/config/download"));
        assertEquals("configImport", WebServer.route("POST", "/config/import"));
    }

    /**
     * A removal request is destructive and changes what the frame displays, so it is reachable only by
     * POST. The routing table deliberately maps the path for every method and the handler enforces the
     * verb — pinning both halves, because a route that silently answered GET would let any page the
     * operator visits delete the library through an {@code <img>} tag. Its enforcement half is
     * {@link #everyDestructiveRouteRefusesCrossOrigin}.
     */
    @Test
    public void forgetIsRoutedForBothMethodsAndEnforcedInHandler() {
        assertEquals("forgetMedia", WebServer.route("POST", "/forget"));
        assertEquals("forgetMedia", WebServer.route("GET", "/forget"));
        assertEquals("forgetMedia", WebServer.route("DELETE", "/forget"));
    }

    // ------------------------------------------------------------------ method and token gates

    @Test
    public void adminActionsArePostOnly() {
        assertTrue(WebServer.controlAllows("POST", "keyevent"));
        assertFalse(WebServer.controlAllows("GET", "keyevent"));
        // Forcing a watchdog rung can reboot the device, so it may not be GET-reachable either.
        assertTrue(WebServer.controlAllows("POST", "watchdog"));
        assertFalse(WebServer.controlAllows("GET", "watchdog"));
        // brightness walks the backlight step and persists it, so a cross-origin
        // <img src="/control?action=brightness"> from any page the operator visits would dim a frame
        // for good. It is on every build, not just debug ones, which is why it is named here beside the
        // two debug-only actions.
        assertTrue(WebServer.controlAllows("POST", "brightness"));
        assertFalse(WebServer.controlAllows("GET", "brightness"));
        // Every other action keeps its existing GET/POST behavior — including the by-ID display,
        // which only ever names an asset this frame's rotation already holds, so its debug-build
        // gate is its whole boundary.
        assertTrue(WebServer.controlAllows("GET", "show"));
        assertTrue(WebServer.controlAllows("GET", "next"));
        assertTrue(WebServer.controlAllows("POST", "next"));
        assertTrue(WebServer.controlAllows("GET", "check-updates"));
        assertFalse(WebServer.controlAllows("GET", null));
        assertFalse(WebServer.controlAllows("POST", null));
    }

    @Test
    public void configTokenOk() {
        assertTrue(WebServer.configTokenOk("abc123", "abc123"));
        assertFalse(WebServer.configTokenOk("abc124", "abc123"));
        assertFalse(WebServer.configTokenOk("", "abc123"));
        assertFalse(WebServer.configTokenOk(null, "abc123"));
        // Fail closed: an empty expected token (settings unavailable) rejects everything.
        assertFalse(WebServer.configTokenOk("abc123", ""));
        assertFalse(WebServer.configTokenOk("abc123", null));
    }

    @Test
    public void configWriteAllowsSameOriginAndNonBrowserClients() {
        // No provenance header at all (curl, tools): token-gated, so allowed here.
        assertTrue(WebServer.configWriteAllowed(new HashMap<String, String>(), 8080));

        // Same-origin browser POST: Origin matches Host + port.
        Map<String, String> ok = headers("host", "192.168.1.50:8080",
                "origin", "http://192.168.1.50:8080");
        assertTrue(WebServer.configWriteAllowed(ok, 8080));

        // Same host via an explicit-80 Host header, default-port origin, server on 80.
        Map<String, String> port80 = headers("host", "192.168.1.50",
                "origin", "http://192.168.1.50");
        assertTrue(WebServer.configWriteAllowed(port80, 80));

        // No Origin (older browser): a matching Referer is enough.
        Map<String, String> referer = headers("host", "192.168.1.50:8080",
                "referer", "http://192.168.1.50:8080/?page=cfg");
        assertTrue(WebServer.configWriteAllowed(referer, 8080));

        // Host header is case-insensitive for the host part.
        Map<String, String> hostCase = headers("host", "Frame.Local:8080",
                "origin", "http://frame.local:8080");
        assertTrue(WebServer.configWriteAllowed(hostCase, 8080));
    }

    @Test
    public void configWriteRejectsCrossOrigin() {
        // Attacker's page on another host.
        assertFalse(WebServer.configWriteAllowed(headers("host", "192.168.1.50:8080",
                "origin", "http://evil.example:8080"), 8080));
        // Attacker's page on the same port, different host.
        assertFalse(WebServer.configWriteAllowed(headers("host", "192.168.1.50:8080",
                "origin", "http://attacker.local:8080"), 8080));
        // Same host, different port.
        assertFalse(WebServer.configWriteAllowed(headers("host", "192.168.1.50:8080",
                "origin", "http://192.168.1.50:80"), 8080));
        // Default-port origin hitting a non-default port.
        assertFalse(WebServer.configWriteAllowed(headers("host", "192.168.1.50:8080",
                "origin", "http://192.168.1.50"), 8080));
        // Cross-origin referer (e.g. a page linking out and auto-submitting a form).
        assertFalse(WebServer.configWriteAllowed(headers("host", "192.168.1.50:8080",
                "referer", "http://evil.example/phish"), 8080));
        // Provenance header present but no Host header to attribute it to.
        assertFalse(WebServer.configWriteAllowed(headers(
                "origin", "http://192.168.1.50:8080"), 8080));
    }

    // --------------------------------------------------- gate placement inside the dispatch

    /**
     * One row per state-changing route: the key {@link WebServer#route} gives it, the call that does the
     * damage, and the request verbs the handler must accept. The list is the {@code docs/WEBSERVER.md}
     * route table's "gated" column in code.
     */
    private static final String[][] SAME_ORIGIN_ROUTES = {
        {"fileDelete", "controller.deleteUploadedFile(", "DELETE", "POST"},
        {"crashDelete", "controller.deleteCrashDump(", "DELETE", "POST"},
        {"reportDelete", "controller.deleteReport(", "DELETE", "POST"},
        {"reportCapture", "controller.captureReport(", "POST"},
        {"update", "handleUpdateUpload(", "POST"},
        {"config", "handleConfigPost(", "POST"},
        {"configImport", "handleConfigPost(", "POST"},
        {"deviceName", "handleDeviceNamePost(", "POST"},
        {"fontScale", "handleFontScalePost(", "POST"},
        {"forgetMedia", "handleForgetPost(", "POST"},
        {"cacheClear", "controller.clearMediaCache(", "POST"},
    };

    /**
     * Routes behind the configuration token as well as the provenance check, each with the call in its
     * handler that the token is the permission for.
     *
     * <p>Two rows name two anchors, and both are needed: {@code config}'s GET half discloses the
     * credentials through {@code configJson()} whether or not anyone ever POSTs, and
     * {@code configDownload}'s whole purpose is to put that same document on the wire — its disclosure
     * rung is {@code configJson()} feeding {@code writeHead()}, not a handler method with the route's name
     * on it. A row with no anchor would be the test this table replaces.
     *
     * <p><b>{@code cacheGet} is the read in this table, and the only gated read on the server.</b> Nothing
     * about it changes state, so there is no POST handler to anchor on; what the token authorises is the two
     * calls that put the operator's library on the wire — {@code cachedMediaFile(}, which decides that a
     * byte exists to serve, and {@code serveMedia(}, which sends them. It belongs here rather than in
     * {@link #SAME_ORIGIN_ROUTES} because a GET has no side effect for a provenance check to protect, and
     * because the two reads beside it that stay open ({@code crashGet}, {@code reportGet}) earn that by
     * holding evidence a frame must still answer with while it is down; a media cache holding the library
     * this frame fetched from Immich or Flickr does not. Position is the whole assertion for a read: a
     * handler that resolves and streams first and asks for the token last answers 403 over a response whose
     * body the client already holds, which is the same defect this test was widened to catch for the writes.
     */
    private static final String[][] TOKEN_GATED_ROUTES = {
        {"update", "handleUpdateUpload("},
        {"config", "configJson(", "handleConfigPost("},
        {"configImport", "handleConfigPost("},
        {"configDownload", "configJson(", "writeHead("},
        {"deviceName", "handleDeviceNamePost("},
        {"fontScale", "handleFontScalePost("},
        {"forgetMedia", "handleForgetPost("},
        {"cacheGet", "controller.cachedMediaFile(", "serveMedia(os,"},
        {"cacheClear", "controller.clearMediaCache("},
    };

    /**
     * Every state-changing handler must consult {@link #WebServer#configWriteAllowed}, and must do it
     * <em>and return</em> before the call that acts.
     *
     * <p>Three failures, none of which a unit test of {@link #WebServer#configWriteAllowed} can see, because the
     * predicate is fine in all of them:
     * <ul>
     *   <li><b>No call at all.</b> {@code /files/<name>/delete} was this row for its whole life: the only
     *       destructive route with neither a token nor a provenance check, so a plain cross-origin form
     *       could remove an operator's photograph while the crash-report delete a few lines below was
     *       refused. The asymmetry is what {@code docs/WEBSERVER.md} recorded, and it took the phone
     *       page — a Delete button on every row of a library — to make it unacceptable.</li>
     *   <li><b>A refusal that falls through.</b> {@code if (!configWriteAllowed(…)) sendJson(403);} with
     *       no {@code return;} answers 403 <em>and performs the action</em>. It looks gated in review and
     *       in the access log.</li>
     *   <li><b>A second authority.</b> A handler that compares {@code Origin} to {@code Host} by hand
     *       passes the request through a rule the shared predicate would refuse, and the shared one drifts
     *       because nothing enforces it any more — this repo's "a second authority is how the first one
     *       got missed".</li>
     * </ul>
     */
    @Test
    public void everyDestructiveRouteRefusesCrossOrigin() {
        String src = readWebServer();
        for (String[] row : SAME_ORIGIN_ROUTES) {
            String key = row[0];
            String action = row[1];
            String body = handlerBody(src, key);
            int gate = body.indexOf("configWriteAllowed(");
            assertTrue("case \"" + key + "\" never calls configWriteAllowed(). It changes state, and a"
                    + " cross-origin form (or the kiosk WebView rendering an arbitrary LAN page) is a"
                    + " simple POST away.", gate >= 0);
            int actionAt = body.indexOf(action);
            assertTrue("case \"" + key + "\" no longer performs its action via " + action
                    + " — the gate is asserted against a call that is gone, so re-read this row.",
                    actionAt >= 0);
            assertTrue("case \"" + key + "\" checks provenance AFTER " + action
                    + ": the 403 would be honest and the damage already done.",
                    gate < actionAt);
            assertTrue("case \"" + key + "\" rejects a cross-origin request but does not return before"
                    + " " + action + " — the response says no and the frame does it anyway.",
                    body.indexOf("return;", gate) >= 0 && body.indexOf("return;", gate) < actionAt);
            for (int v = 2; v < row.length; v++) {
                String verb = "\"" + row[v] + "\"";
                int verbAt = body.indexOf(verb);
                assertTrue("case \"" + key + "\" must test the \"" + row[v] + "\" verb: a destructive"
                        + " route reachable by GET is deletable by an <img> tag", verbAt >= 0);
                assertTrue("case \"" + key + "\" tests its verbs after acting; the method check belongs"
                        + " first so a wrong verb costs nothing", verbAt < actionAt);
            }
        }
    }

    /**
     * The gate table must cover every destructive route, not just the ones anyone remembered. This walks
     * the dispatch for calls that remove something ({@code controller.delete…}) and requires each one's
     * route key to be a row above.
     *
     * <p>The failure is the ordinary one: a fifth store gets an evidence-delete route, the three existing
     * deletes are gated so the change reads as consistent, and nobody notices the new one is not. The
     * floor assertion is here for the mirror failure — every delete renamed to something else would
     * otherwise make this test pass by finding nothing.
     */
    @Test
    public void noDestructiveRouteIsMissingFromTheGateTable() {
        String src = readWebServer();
        Set<String> tabled = new HashSet<String>();
        for (String[] row : SAME_ORIGIN_ROUTES) {
            tabled.add(row[0]);
        }
        // Every controller call that destroys something, named by its anchor rather than by a name
        // pattern: a purge does not start with "delete", and a scan that only looked for that prefix
        // would leave a whole-store clear sitting outside every gate assertion with this file green.
        String[] anchors = {"controller.delete", "controller.clearMediaCache("};
        Set<String> destructive = new HashSet<String>();
        for (String anchor : anchors) {
            int at = 0;
            while (true) {
                at = src.indexOf(anchor, at);
                if (at < 0) {
                    break;
                }
                destructive.add(enclosingCaseKey(src, at));
                at += anchor.length();
            }
        }
        assertTrue("found no destructive controller call at all — the dispatch was rewritten and this"
                + " table is now asserting nothing. Re-read the handlers.", destructive.size() >= 3);
        for (String key : destructive) {
            assertTrue("a delete route (" + key + ") is not in SAME_ORIGIN_ROUTES, so nothing checks"
                    + " that it refuses a cross-origin request", tabled.contains(key));
        }
    }

    /**
     * The credential- and configuration-changing routes sit behind the configuration token too, ahead of
     * the action, and <em>return</em> when it refuses. {@code /config} is the whole device configuration
     * with credentials in it, and {@code /forget} is a service's removal request; a provenance check alone
     * would let any page the frame's own kiosk WebView renders do both, since that page is same-origin by
     * definition.
     *
     * <p><b>Position, not presence.</b> This test used to ask only whether {@code configGateError(}
     * appeared somewhere in the case body, which is satisfied by a handler that imports the configuration,
     * writes it back, and <em>then</em> asks for the token and answers 403. That handler passes every
     * assertion this file had and is exactly the bug its sibling
     * {@link #everyDestructiveRouteRefusesCrossOrigin} was written for — the sibling already compared
     * positions for {@code configWriteAllowed}, so the asymmetry was visible from inside the same file. A
     * refusal the frame acts through is not a gate in either direction: on {@code /config} it means the
     * tokenless caller's POST was saved before being refused, and on {@code /forget} that the media is
     * gone and the ToU obligation was discharged by a page nobody authorised.
     *
     * <p>Each row is checked three ways: the gate is called; a {@code return;} follows it and precedes
     * every action anchor; and no action anchor precedes it.
     */
    @Test
    public void tokenGatedRoutesAskForTheTokenBeforeActing() {
        String src = readWebServer();
        for (String[] row : TOKEN_GATED_ROUTES) {
            String key = row[0];
            String body = handlerBody(src, key);
            int gate = body.indexOf("configGateError(");
            assertTrue("case \"" + key + "\" no longer asks configGateError() — it is documented as"
                    + " Trusted Network + token, and without it the same-origin check alone is the only"
                    + " thing between a kiosk page and the device's credentials", gate >= 0);
            int gateReturn = body.indexOf("return;", gate);
            assertTrue("case \"" + key + "\" refuses on the token but never returns: the 403 is sent and"
                    + " the handler carries on to the thing the token was supposed to authorise",
                    gateReturn >= 0);
            for (int i = 1; i < row.length; i++) {
                String action = row[i];
                int actionAt = body.indexOf(action);
                assertTrue("case \"" + key + "\" no longer performs its action via " + action
                        + " — the token gate is asserted against a call that is gone, so re-read this"
                        + " row and name whatever does it now.", actionAt >= 0);
                assertTrue("case \"" + key + "\" asks for the configuration token AFTER " + action
                        + ": a caller with no token gets a refusal and a device that already changed"
                        + " (or already disclosed its credentials).", gate < actionAt);
                assertTrue("case \"" + key + "\" checks the token after " + action
                        + " but its refusal does not return before it", gateReturn < actionAt);
            }
        }
    }

    /**
     * The half of {@code cacheGet} the token row above cannot see: once the token <em>is</em> present, what
     * may the caller read? Three rules, one per assertion group, and the failure each prevents is a
     * different one.
     *
     * <p><b>One resolver.</b> The name is the caller's, so the route must reach exactly one directory —
     * {@link MediaManager#cachedMediaFile}, whose first act is to refuse any name outside
     * {@code MediaCacheManager}'s owned-cache pattern (that pattern's own coverage is
     * {@code MediaCacheManagerTest#noNameTheOwnershipPatternAcceptsCanCarryAPath}). The reason this is
     * asserted as an absence rather than a presence is that the plausible refactor is the dangerous one:
     * "fall back to the uploads dir when it is not cached" is two lines, makes the preview work for more
     * assets, and turns a bounded lookup into a read of any file the app can name — {@code /files/} already
     * exists for uploads, so the fallback would buy nothing the page cannot already ask for.
     *
     * <p><b>A 404 that says which store it looked in.</b> "not found" would leave an operator holding the
     * wrong question — an asset that left the cache (evicted, or a different frame) needs a different next
     * move from one that was never fetched. And it must return: a 404 whose headers are followed by a body
     * is a corrupted response, and the mutation that removes the {@code return;} keeps the honest text.
     *
     * <p><b>GET only, and refused before the token is spent.</b> {@code route()} answers for every verb, so
     * the verb gate lives here; if it sat after {@code configGateError}, a wrong-verb request would have its
     * token compared first, which is the one check on this route that a wrong answer about is worth
     * logging a refusal over.
     */
    @Test
    public void theCacheRouteReadsOneDirectoryAndRefusesEverythingElse() {
        String body = handlerBody(readWebServer(), "cacheGet").replaceAll("\\s+", " ");

        // The name comes out of the path after the family prefix, percent-decoded once, and nowhere else.
        assertTrue("cacheGet no longer takes its name with urlDecode(segmentAfter(path, \"/cache/\", null))"
                + " — re-read this row: a name taken from a query parameter would bypass the prefix that"
                + " makes the ownership test meaningful.",
                body.contains("urlDecode(segmentAfter(path, \"/cache/\", null))"));

        assertTrue("cacheGet no longer resolves through controller.cachedMediaFile(name), so nothing"
                + " bounds the name it was given.", body.contains("controller.cachedMediaFile(name)"));
        // No second store, and no hand-built path that would skip the ownership test entirely.
        for (String elsewhere : new String[] {"controller.uploadedFile(", "controller.crashDumpFile(",
                "controller.reportFile(", "controller.uploadedDir(", "controller.crashDir(",
                "controller.reportDir(", "new File(", "new FileInputStream("}) {
            assertFalse("cacheGet now mentions " + elsewhere + " — a second directory or a hand-built path"
                    + " is a second lookup the owned-name test does not cover, which is what turns a"
                    + " preview route into an arbitrary read.", body.contains(elsewhere));
        }

        // The refusal names the store, and returns before anything is streamed.
        int notFound = body.indexOf("send(os, 404, \"text/plain\", \"not in the media cache\")");
        assertTrue("cacheGet's miss no longer says \"not in the media cache\": an operator comparing an"
                + " evicted asset with one the frame never fetched is reading two different problems out of"
                + " a bare \"not found\".", notFound >= 0);
        int served = body.indexOf("serveMedia(os,");
        assertTrue("cacheGet answers 404 and then falls through to the bytes — the client gets a 404 head"
                + " over a body, and the route stops being a decision",
                body.indexOf("return;", notFound) > notFound && body.indexOf("return;", notFound) < served);

        // The token refusal is a real response, not just an early return.
        assertTrue("cacheGet returns on the gate without sending the 403 that says why, so a page with no"
                + " token gets a closed connection and no sentence to act on.",
                body.contains("sendJson(os, 403, errorJson(cacheGate))"));

        // GET only, ahead of the gate.
        int verbCheck = body.indexOf("!method.equals(\"GET\")");
        int notAllowed = body.indexOf("send(os, 405, \"text/plain\", \"method not allowed\")");
        assertTrue("cacheGet no longer tests the GET verb — route() answers for every method, so without"
                + " this a POST to the cache family is handled by a read path that never asked for one",
                verbCheck >= 0);
        assertTrue("cacheGet's verb check has no 405 behind it", verbCheck < notAllowed);
        int gate = body.indexOf("configGateError(");
        assertTrue("cacheGet compares the configuration token before testing the verb: a wrong verb should"
                + " cost nothing, and a token-compared-then-refused request is the one log line an attacker"
                + " can make this frame emit at will", verbCheck < gate);
        assertTrue("the verb refusal must return before the gate",
                body.indexOf("return;", verbCheck) < gate);
    }

    // ------------------------------------------------------------------ content types

    @Test
    public void contentTypeForTextAndMedia() {
        assertEquals("text/plain; charset=utf-8", WebServer.contentTypeFor("report.txt"));
        assertEquals("text/plain; charset=utf-8", WebServer.contentTypeFor("a.jpg.incompat.txt"));
        assertEquals("image/jpeg", WebServer.contentTypeFor("photo.jpg"));
        assertEquals("video/mp4", WebServer.contentTypeFor("clip.mp4"));
        assertEquals("application/octet-stream", WebServer.contentTypeFor("data.bin"));
        assertEquals("application/octet-stream", WebServer.contentTypeFor("noextension"));
    }

    /**
     * Nothing an upload can carry may become a document at this frame's origin. Three independent halves
     * hold that, and this test names which failure each one prevents — because for a while the assertion
     * was only the first half plus a sentence claiming {@code application/octet-stream} was the guarantee,
     * and that sentence was false on its own.
     *
     * <p><b>(1) The extension table names no scriptable type.</b> The edit this catches is the reasonable
     * one: adding {@code html} or {@code svg} to {@link WebServer#contentTypeFor} "so previews work", which
     * would label attacker-chosen bytes as a document before any policy could object. Cheap, direct, and
     * — on its own — not a defence, which is what the next two halves are for.
     *
     * <p><b>(2) A type the browser cannot preview is sent as an attachment.</b> {@code /files/<name>}
     * decides inline-ness from the type it is about to emit and grants it only to {@code image/},
     * {@code video/} and {@code text/}. Without this half, an unmapped or extension-less upload goes out
     * as a bare {@code application/octet-stream} body at the frame's origin — and octet-stream is not
     * "opaque bytes", it is the type browsers are documented to <em>guess</em> at, which is how HTML
     * sniffing turns a {@code /files/payload} upload into a script next to the {@code localStorage}
     * configuration token. {@code POST /upload} checks no token and no header by design, so the bytes
     * arriving is not a signal anything authorised.
     *
     * <p><b>(3) Every response says {@code nosniff}.</b> The last line of defence, in the one place every
     * response's head is formatted: it tells the browser to take the declared type as the answer, which is
     * what makes half (2) a policy rather than a request. It is checked here because a header set in one
     * append cannot be forgotten per-route and can only be removed wholesale — so its absence means
     * someone decided to, and this test says out loud what that costs.
     */
    @Test
    public void noUploadExtensionMapsToATypeABrowserExecutes() {
        // (1) The table itself.
        String[] scriptable = {"html", "htm", "xhtml", "xht", "svg", "xml", "js", "mhtml", "htc", "hta"};
        for (String ext : scriptable) {
            String type = WebServer.contentTypeFor("payload." + ext);
            assertFalse("payload." + ext + " reports '" + type + "' — half (2) still attaches it, but a"
                    + " named document type is one more route to the frame's origin that a later"
                    + " 'preview this too' edit can reach",
                    type.contains("html") || type.contains("svg") || type.contains("xml")
                            || type.contains("javascript") || type.contains("ecmascript"));
            assertEquals("payload." + ext + " must stay unmapped", "application/octet-stream", type);
        }

        // (2) The inline rule, which now lives in one method that both media routes call — so it cannot
        // be applied one way to an upload and another way to a cache artifact, which is the only way the
        // sniffing hole can reopen while both routes still look correct in isolation.
        String src = readWebServer();
        String rule = serveMediaBody(src);
        assertTrue("the shared media rule no longer derives previewability from the content type it is"
                        + " about to send (image/, video/, text/ only). A hard-coded allowlist of"
                        + " extensions, or inlining by default, re-opens the sniffing hole half (3) alone"
                        + " cannot close.",
                rule.contains("boolean previewable = type.startsWith(\"image/\")"
                        + " || type.startsWith(\"video/\") || type.startsWith(\"text/\")"));
        int previewableAt = rule.indexOf("boolean previewable");
        int streamAt = rule.indexOf("streamFile(");
        assertTrue("the preview decision must be made before the bytes are streamed",
                previewableAt >= 0 && previewableAt < streamAt);
        assertTrue("the disposition argument must be conditioned on !previewable, so anything that is"
                + " not previewable carries Content-Disposition: attachment (?dl=1 forces it for the"
                + " rest) — found: " + rule.substring(streamAt,
                        Math.min(rule.length(), streamAt + 220)),
                rule.contains("(\"1\".equals(params.get(\"dl\")) || !previewable) ? f.getName() : null"));
        // Both routes must go through it. A second streamFile call in either case is a second decision.
        for (String key : new String[] {"fileGet", "cacheGet"}) {
            String body = handlerBody(src, key).replaceAll("\\s+", " ");
            assertTrue(key + " no longer routes its response through the shared inline rule, so the two"
                    + " media routes can now disagree about what is safe to render inline.",
                    body.contains("serveMedia(os,"));
            assertFalse(key + " streams bytes directly beside calling the shared rule — that second call"
                    + " is an inline decision the rule above does not cover.",
                    body.contains("streamFile(os,"));
        }

        // (3) writeHead: the header is appended, in live code, and outside every branch.
        String head = writeHeadBody(readWebServer());
        int nosniff = firstNosniffAppend(head);
        assertTrue("writeHead no longer APPENDS X-Content-Type-Options: nosniff in a statement of its"
                + " own — with it goes the guarantee that a browser takes the declared type as the"
                + " answer, and octet-stream is exactly the type it then guesses at. A commented-out or"
                + " moved append counts as gone here on purpose: \"temporarily\" is how a permanent"
                + " removal starts, and this header has no second producer.", nosniff >= 0);
        int optional = head.indexOf("if (attachmentName != null)");
        assertTrue("writeHead no longer has the Content-Disposition branch this row compares against —"
                + " re-read it and re-point this check at whatever makes a response optional now.",
                optional >= 0);
        assertTrue("nosniff must be emitted with the always-present headers, not after the optional"
                + " ones: a response that carries a disposition but not nosniff is the one this"
                + " protection exists for", nosniff < optional);
    }

    /** The body of the {@code writeHead} overload that formats a response head (not a delegating one). */
    private static String writeHeadBody(String src) {
        for (int at = src.indexOf("private void writeHead("); at >= 0;
                at = src.indexOf("private void writeHead(", at + 1)) {
            int brace = src.indexOf('{', at);
            int end = src.indexOf("\n    }", brace);
            String body = src.substring(at, end < 0 ? src.length() : end);
            if (body.contains("HTTP/1.1 ")) {
                return body;
            }
        }
        throw new AssertionError("WebServer.java has no writeHead overload that formats a status line —"
                + " the head is built somewhere else now, so every assertion about what every response"
                + " carries is asserting nothing. Re-read the transport.");
    }

    /**
     * Where {@code writeHead} appends the sniffing opt-out in <b>live code</b>: a statement that begins
     * with the append. A plain {@code indexOf} on the header name would be satisfied by a commented-out
     * one — which is the exact edit this must not survive, because a commented header is how "disable it
     * for a moment while I debug the preview" reaches a shipped build, silently and with the test still
     * green.
     */
    private static int firstNosniffAppend(String head) {
        String needle = "X-Content-Type-Options: nosniff";
        for (int at = head.indexOf(needle); at >= 0; at = head.indexOf(needle, at + 1)) {
            if (statementContaining(head, at).trim()
                    .startsWith("head.append(\"" + needle)) {
                return at;
            }
        }
        return -1;
    }

    /** The whole physical line of {@code src} that contains {@code index}. */
    private static String statementContaining(String src, int index) {
        if (index < 0) {
            return "";
        }
        int from = src.lastIndexOf('\n', index) + 1;
        int to = src.indexOf('\n', index);
        return src.substring(from, to < 0 ? src.length() : to);
    }

    /**
     * {@code /files/<name>} offers its bytes inline only under the {@code dl} condition the page's Save
     * buttons use, and the two evidence families keep the always-attachment form.
     *
     * <p>Both directions matter. Make the upload form unconditional and the preview stops working — an
     * attachment is exactly what an {@code <img>} cannot render, and the page would show a broken icon
     * for every photo. Make a crash or report inline and a browser that has always downloaded one now
     * paints it into the tab, which is the difference between a report an operator keeps and one they
     * lose when they navigate away to read the log.
     */
    @Test
    public void uploadsAreInlineAndEvidenceStillDownloads() {
        String rule = serveMediaBody(readWebServer());
        assertTrue("the media route must pass a disposition that depends on ?dl=1",
                rule.contains("\"1\".equals(params.get(\"dl\"))"));
        assertTrue("?dl=1 must be the argument to the stream call, not a decision made elsewhere",
                rule.indexOf("streamFile(") < rule.indexOf("\"1\".equals(params.get(\"dl\"))"));
        assertTrue("without the null branch the file is always an attachment and the preview cannot"
                + " render it", rule.contains(": null"));

        String crash = handlerBody(readWebServer(), "crashGet");
        String report = handlerBody(readWebServer(), "reportGet");
        assertTrue("crash bodies must keep the three-argument (attachment) form",
                crash.contains("streamFile(os, f, contentTypeFor(f.getName()))")
                        && !crash.contains("params.get(\"dl\")"));
        assertTrue("report bodies must keep the three-argument (attachment) form",
                report.contains("streamFile(os, f, contentTypeFor(f.getName()))")
                        && !report.contains("params.get(\"dl\")"));
    }

    // ------------------------------------------------------------------ helpers

    /**
     * The body of {@code serveMedia}, the one place that decides whether media is served inline. Read
     * from source rather than reimplemented, like {@link #handlerBody}: the rule this guards is a security
     * rule, and a test that models it instead of reading it would keep passing after the rule changed.
     */
    private static String serveMediaBody(String src) {
        String marker = "private void serveMedia(";
        int at = src.indexOf(marker);
        assertTrue("WebServer.java has no serveMedia — the inline/attachment rule is back to being written"
                + " per route, which means the upload route and the cache route can disagree about what a"
                + " browser may render, and each looks correct on its own.", at >= 0);
        int end = src.indexOf("\n    }\n", at);
        assertTrue("serveMedia is not a closable method — re-read this helper before trusting it.",
                end > at);
        return src.substring(at, end).replaceAll("\\s+", " ");
    }

    /**
     * The dispatch block for one route key: from its {@code case} label to the next one. Reading the
     * handler rather than reimplementing it is the point — a gate that only exists in a test's model of
     * the code is the thing this file is here to prevent.
     */
    private static String handlerBody(String src, String routeKey) {
        String marker = "case \"" + routeKey + "\":";
        int at = src.indexOf(marker);
        assertTrue("WebServer.java has no case \"" + routeKey + "\" — the route key or the dispatch was"
                + " renamed, so every gate assertion against this row would pass vacuously.", at >= 0);
        int next = src.indexOf("\n            case \"", at + marker.length());
        int dflt = src.indexOf("\n            default:", at + marker.length());
        if (dflt >= 0 && (next < 0 || dflt < next)) {
            next = dflt;
        }
        return src.substring(at, next < 0 ? src.length() : next);
    }

    /** The route key whose {@code case} block contains {@code index}. */
    private static String enclosingCaseKey(String src, int index) {
        int at = src.lastIndexOf("\n            case \"", index);
        assertTrue("a destructive call outside any case block?", at >= 0);
        int from = at + "\n            case \"".length();
        int to = src.indexOf("\"", from);
        return src.substring(from, to);
    }

    private static Map<String, String> headers(String... kv) {
        Map<String, String> m = new HashMap<String, String>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private static String readWebServer() {
        File start = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        for (File dir = start; dir != null; dir = dir.getParentFile()) {
            File direct = new File(dir, WEBSERVER_JAVA);
            if (direct.isFile()) {
                return slurp(direct);
            }
            // A Gradle unit-test task may run with the module directory as its working directory, so
            // "app/src/..." is also legitimately "src/...".
            File module = new File(dir, WEBSERVER_JAVA.substring("app/".length()));
            if (module.isFile()) {
                return slurp(module);
            }
        }
        throw new AssertionError("Could not find " + WEBSERVER_JAVA + " walking up from " + start
                + " — these tests read the dispatch to check where the gates sit, so they cannot pass"
                + " without it. A moved file must be a deliberate edit, not a green suite.");
    }

    private static String slurp(File f) {
        StringBuilder sb = new StringBuilder((int) Math.min(f.length(), 1 << 20));
        BufferedReader in = null;
        try {
            in = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            char[] buf = new char[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                sb.append(buf, 0, n);
            }
        } catch (IOException e) {
            throw new AssertionError("Cannot read " + f + ": " + e, e);
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // nothing useful to do
                }
            }
        }
        return sb.toString();
    }
}
