package com.aphex3k.immichApi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.aphex3k.eo1.ApiServiceGenerator;
import com.aphex3k.eo1.TestConfiguration;
import com.aphex3k.media.immich.ImmichAuthInterceptor;
import com.aphex3k.media.immich.ImmichSessionStore;

import org.junit.AssumptionViolatedException;
import org.junit.Before;

import java.util.Collections;
import java.util.List;

import okhttp3.ResponseBody;
import retrofit2.Response;


/**
 * The only test in this tree that asks a <b>real</b> Immich server whether the routes
 * {@link ImmichApiService} declares still answer the way they did. That is deliberate and is the
 * reason it is not rewritten against a fake server: an offline fixture can only agree with this
 * repository's own belief about the paths, so it can never catch the thing this class exists to
 * catch — a server release moving a route or changing a response under us. Part of that job is
 * witnessed offline ({@code ImmichApiServerVersionResponseTest} parses the version DTO,
 * {@code ImmichMediaBackendMappingTest} the asset DTO, {@code ImmichSessionStoreTest} and
 * {@code ImmichClientV3Test} the token protocol), and part of it is not: nothing else in the tree
 * parses a populated {@code ImmichApiGetAlbumResponse}, and the {@code /api/album} and
 * {@code /api/.../thumbnail} routes are asserted by no fixture. While this class is skipped, those
 * have no coverage at all. That is the price of a live check with no local stand-in, and it is the
 * reason every skip path below is narrow: this class may skip when the <em>service</em> is the
 * reason, and must fail when this app is.
 *
 * <p><b>Why this class can skip, and what makes it run again.</b> It depends on a server this
 * repository does not run, and that server's login policy is not a constant. Both states were
 * measured on the same day, 2026-12-05: {@code POST https://demo.immich.app/api/auth/login} answering
 * {@code 401 {"message":"Password login has been disabled"}} for these public demo credentials and
 * for everyone else's, and — hours later — {@code 201} with a usable token, no change in this
 * repository either time. That is the whole reason this class classifies its answers instead of
 * being written for either one. A login the upstream declines is an assumption this class cannot
 * meet, not a defect in the code under test, so it <em>skips</em>, quoting the server's own words in
 * this class's standard output (Gradle's report prints a bare {@code <skipped/>} and drops the
 * assumption message — see {@code unusable}) rather than reporting failures nobody caused. When the
 * answer is a 201 — as it is at the time of writing — every assertion here runs, unchanged. The skip is meant to be read, not enjoyed: a suite that is green
 * because a third party went dark is the worse outcome, so a wall of skipped
 * {@code ImmichApiServiceTest} entries means "the service declined or did not answer" — never "the
 * Immich client is fine", because the live routes this class would have checked went unchecked.
 * What keeps that sentence honest is the split in {@code authorize()}: a 401/403/429/5xx or an I/O
 * failure that names the network (DNS, refused, reset, timed out, truncated) skips; a 404/405/410
 * fails, because that is the route moving, which is the finding this class exists to produce, and
 * so does any TLS fault, because {@code SSLException} is an {@code IOException} that is not a
 * {@code SocketException} — see {@code unreachable}. A failing cause is remembered and repeated to
 * all eight tests ({@code loginFailure}), so that the one test which asked the question is not the
 * only one that knows the answer.
 * {@link TestConfiguration#RunImmichTests} stays the separate, manual off switch.
 */
public class ImmichApiServiceTest {

    /**
     * Why the live server cannot be used for this JVM, or null when it has not been asked yet /
     * answered well enough to run. Process-local by design: nothing here depends on the store's
     * state when a test method starts, so {@code ImmichSessionStore.clearForTests()} — which points
     * the store at a fresh empty session map, and runs from another class's {@code @Before} — has no
     * bearing on this record, and the guard above answers before {@code attach()} is ever reached.
     *
     * <p>Recorded once per process because {@link ImmichSessionStore} is process-wide and one login
     * serves the whole class. A refused attempt arms that session's 60-second
     * {@code FAILURE_COOLDOWN_MS}, so the next {@code @Before} trips {@code loginLocked}'s cooldown
     * guard — and that guard is raised <em>before any request is sent</em>, inside
     * {@code session.token()}, not by {@code ImmichApiService.login} and not by a refresh the auth
     * interceptor drives. What it raises is a plain {@code IOException}, which JUnit treats as a
     * failure rather than a skip. That is how one closed upstream arrived as 7 failures plus 1 skip,
     * seven of them naming the cooldown instead of the cause, the eighth asking whether somebody had
     * changed the demo password — a fair question, and not the answer. The first verdict is the only
     * one this class needs; the rest inherit it.
     */
    private static String liveServiceUnusableReason;

    /**
     * A login failure this class refuses to write off as the service being down, or null — the
     * failure counterpart to {@link #liveServiceUnusableReason}, and the reason every later
     * {@code @Before} repeats the one real cause instead of re-asking.
     *
     * <p>It has to cover {@link Error} as well as {@link Exception} because the two most important
     * causes are an Error and a non-outage IOException: a login route that moved (a 404, which is
     * what this class exists to notice) and a TLS fault in this app's own wiring. Both must reach all
     * eight tests. Without the latch, only the first test reported either one, and the remaining
     * seven re-issued the login so that whatever <em>they</em> happened to hit — the session store's
     * cooldown, a timeout, a stub with nothing left to serve — became the headline. Measured that way
     * before this field existed: one deliberate 404 produced 1 failure and 7 skips.
     */
    private static Throwable loginFailure;

    private String userId;
    private String exampleImageId;
    private String exampleVideoId;
    private String exampleAlbumId;
    private final String email = "demo@immich.app";
    private final String password = "demo";
    private ImmichApiService apiService;

    @Before
    public void authorize() throws Exception {

        if (!TestConfiguration.RunImmichTests) {
            throw new AssumptionViolatedException("Skipping ImmichTest...");
        }

        // Already asked, already refused: inherit that verdict. Asking again would trip the store's
        // cooldown guard, which throws an IOException from inside session.token() before any request
        // goes out — a failure, and one naming the mask instead of the cause.
        if (liveServiceUnusableReason != null) {
            throw new AssumptionViolatedException(liveServiceUnusableReason);
        }
        if (loginFailure != null) {
            // A cause this class will not write off as an outage. Re-thrown rather than recorded as a
            // verdict, so every test carries the real one: eight copies of the truth beat one copy
            // and seven cooldown messages.
            rethrow(loginFailure);
        }

        if (userId == null) {

            final String host = "https://demo.immich.app/";
            final ImmichSessionStore.Session session =
                    ImmichSessionStore.get().attach(host, email, password);
            this.apiService = ApiServiceGenerator.createService(ImmichApiService.class, host,
                    null, null, new ImmichAuthInterceptor(session));

            try {
                // The same route the app takes: the credentials buy a token once, and every request
                // after that carries the token rather than the password.
                session.token(new ImmichSessionStore.LoginRunner() {
                    @Override
                    public String run() throws java.io.IOException {
                        Response<ImmichApiLoginResponse> response = apiService.login(
                                new ImmichApiLogin(email, password)
                        ).execute();

                        if (response.code() != 201) {
                            // The status decides who is at fault, because the two answers call for
                            // opposite actions. loginUnavailable means the service declined or is
                            // down: skip, and say what it said. Anything else is a 4xx this app
                            // provoked — most importantly 404, the login route having moved, which
                            // is the event the class javadoc names as the whole reason to be live.
                            // Calling that a closed demo account would send an operator to wait for
                            // someone else instead of to ImmichApiService.
                            final String answer = describe(response);
                            if (loginUnavailable(response.code())) {
                                throw new AssumptionViolatedException(
                                        "The Immich server at " + host + " would not accept a password"
                                                + " login for " + email + " (" + answer + "), so there"
                                                + " is no live route left for this class to assert"
                                                + " against. A 401 is the instance's own setting about"
                                                + " password logins — demo.immich.app has been"
                                                + " measured answering 401 and 201 on the same day"
                                                + " with no change here either time — so it is not a"
                                                + " password anyone changed, and nothing in this"
                                                + " repository can undo it. See the class comment.");
                            }
                            // An Error, not an Exception, on purpose: loginLocked catches Exception
                            // and would arm the cooldown, and this must reach every test unchanged.
                            // Latched first, because an Error is invisible to the catch clauses below
                            // — without this, the next test re-asks the store and its own verdict
                            // (a timeout, or the cooldown) becomes the headline of a moved route.
                            // Measured exactly that way before the latch was added: 1 failure and 7
                            // skips from one 404.
                            AssertionError moved = new AssertionError(
                                    "The Immich login route at " + host + " answered " + answer
                                            + " for " + email + " — neither a refusal nor a server"
                                            + " fault, so the path or verb declared in"
                                            + " ImmichApiService has moved. That is a finding about"
                                            + " this app, not about the demo instance.");
                            loginFailure = moved;
                            throw moved;
                        }

                        assert response.body() != null;
                        userId = response.body().getUserId();
                        return response.body().getAccessToken();
                    }
                });
            }
            catch (AssumptionViolatedException refused) {
                throw unusable(refused.getMessage());
            }
            catch (java.io.IOException failure) {
                if (unreachable(failure)) {
                    throw unusable("Cannot reach the live Immich server at " + host + ": " + failure);
                }
                // Everything else an IOException can mean is NOT written off as the service being
                // down. The case that matters is javax.net.ssl.SSLException and its subclasses:
                // SSLException extends IOException directly, not SocketException, so an
                // instanceof set of the network types leaves a handshake failure here — and a
                // handshake failure is this app's own trust and cipher wiring, which is what
                // ApiServiceGenerator.enableTls12OnPreLollipop, MergedTrust and RootBundle exist
                // for. This is the only test in the tree that handshakes through that path against a
                // real server (every other network test is a MockWebServer or a loopback stub), so
                // catching SSLException here would turn a narrowed cipher list — AGENTS.md's "a
                // narrowed set breaks hosts that work today and reports itself as a certificate
                // problem" — into eight skips and exit 0, where before this file's change it was
                // eight failures. Failing is the whole point of the branch.
                //
                // Anything else this catch cannot name is latched below and fails, rather than being
                // written off as the service being down.
                loginFailure = failure;
                throw failure;
            }
            catch (Exception authVerdict) {
                // The three auth exceptions token() declares (AuthenticationFailed,
                // AuthenticationUnavailable, InvalidCredentials) extend Exception rather than
                // IOException, so they land here. Latching them is the point of this clause:
                // loginLocked has already armed the session's 60-second cooldown on the way out, so an
                // un-latched second test re-asks and is refused by the cooldown guard — which would
                // publish "Immich login is cooling down after a failed attempt" as the headline of a
                // verdict about these credentials, the same mask this class exists to prevent,
                // arriving through a different door. A verdict about the answer stays in front of all
                // eight tests instead.
                loginFailure = authVerdict;
                throw authVerdict;
            }

            Response<ImmichApiMetadataSearchResponse> response = apiService.getAllAssets(
                    new ImmichApiMetadataSearchBody(1, 3)
            ).execute();

            assert response.body() != null;

            for (ImmichApiAssetResponse asset: response.body().getAssets().getItems()) {
                if (asset.getType() == ImmichType.IMAGE) {
                    exampleImageId = asset.getId();
                    break;
                }
            }

            Response<List<ImmichApiGetAlbumResponse>> shared = apiService.getAllAlbums(
                    true, null
            ).execute();

            for (ImmichApiGetAlbumResponse r: shared.body()) {
                Response<ImmichApiMetadataSearchResponse> albumAssets = apiService.getAllAssets(
                        new ImmichApiMetadataSearchBody(1, 50)
                                .withAlbumIds(Collections.singletonList(r.getId()))
                ).execute();

                List<ImmichApiAssetResponse> assets =
                        albumAssets.body() != null && albumAssets.body().getAssets() != null
                                ? albumAssets.body().getAssets().getItems()
                                : Collections.<ImmichApiAssetResponse>emptyList();

                for (ImmichApiAssetResponse asset : assets) {
                    if (asset.getType() == ImmichType.VIDEO) {
                        exampleVideoId = asset.getId();
                    }
                    if (asset.getType() == ImmichType.IMAGE) {
                        exampleImageId = asset.getId();
                        exampleAlbumId = r.getId();
                        break;
                    }
                }
            }

        }
    }

    @org.junit.Test
    public void login() throws Exception {

        if (userId == null) {
            Response<ImmichApiLoginResponse> response = apiService.login(
                    new ImmichApiLogin(email, password)
            ).execute();

            assertNotNull(response);
            assertEquals(response.code(), 201);

            ImmichApiLoginResponse body = response.body();

            assertNotNull(body);
            assertNotNull(body.getAccessToken());
            assertEquals(email, body.getUserEmail());
        }
    }

    @org.junit.Test
    public void getAllAlbums() throws Exception {
        Response<List<ImmichApiGetAlbumResponse>> response = apiService.getAllAlbums(
                null, null
        ).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);

        for (ImmichApiGetAlbumResponse r: response.body()) {
            assertTrue(r.getAssetCount() >= 0);
            assertNotNull(r.getAssets());
        }
    }

    @org.junit.Test
    public void getAllSharedAlbums() throws Exception {
        Response<List<ImmichApiGetAlbumResponse>> response = apiService.getAllAlbums(
                true, null
        ).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);

        for (ImmichApiGetAlbumResponse r: response.body()) {
            assertTrue(r.getAssetCount() >= 0);
            assertNotNull(r.getAssets());
        }
    }

    @org.junit.Test
    public void getAlbumInfo() throws Exception {

        if (exampleAlbumId == null) {
            throw new AssumptionViolatedException("The @Before function failed to find a valid album containing at least one image.");
        }

        Response<ImmichApiGetAlbumResponse> response = apiService.getAlbumInfo(exampleAlbumId, true, null).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);
        assertNotNull(response.body());
        assertTrue(response.body().getAssetCount() > 0);
    }

    @org.junit.Test
    public void getAllAssets() throws Exception {
        Response<ImmichApiMetadataSearchResponse> response = apiService.getAllAssets(
            new ImmichApiMetadataSearchBody(1, 3)
        ).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);

        ImmichApiMetadataSearchResponse body = response.body();

        assertNotNull(body);

        if (body.getAssets().getItems().isEmpty()) {
            throw new AssumptionViolatedException("The demo album should contain images unless someone removed them...");
        }
    }

    @org.junit.Test
    public void downloadFile() throws Exception {

        if (exampleImageId == null) {
            throw new AssumptionViolatedException("The @Before function failed to find a valid example image id.");
        }

        Response<ResponseBody> response = apiService.downloadFile(
            exampleImageId, null
        ).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);

    }

    @org.junit.Test
    public void downloadVideo() throws Exception {

        if (exampleVideoId == null) {
            throw new AssumptionViolatedException("The @Before function failed to find a valid example video id.");
        }

        Response<ResponseBody> response = apiService.downloadFile(
                exampleVideoId, null
        ).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);

    }

    @org.junit.Test
    public void downloadThumbnail() throws Exception {

        if (exampleImageId == null) {
            throw new AssumptionViolatedException("The @Before function failed to find a valid example image id.");
        }

        Response<ResponseBody> response = apiService.getAssetThumbnail(
                exampleImageId,
                ImmichSizeFormat.thumbnail,
                null
        ).execute();

        assertNotNull(response);
        if (String.valueOf(response.code()).startsWith("5")) throw new AssumptionViolatedException("Server Error");
        assertTrue(response.isSuccessful());
    }

    /**
     * Says why no test in this JVM can run, remembers it so the rest of the class inherits one
     * verdict rather than re-asking the server, and answers with the assumption that skips them.
     *
     * <p>The {@code println} is not decoration. Gradle's test reports write a bare {@code <skipped/>}
     * element per test and drop the assumption message entirely — neither the XML nor the HTML names
     * the cause, and the class's standard-output block is empty unless something writes to it. So
     * without this line the reason built above would exist only in an IDE, and a reader of the
     * report would see eight ignored tests and no explanation, which is the silence this whole
     * mechanism is meant to avoid. Printed once per JVM, because the class shares one output block.
     */
    private static AssumptionViolatedException unusable(String reason) {
        liveServiceUnusableReason = reason;
        System.out.println("ImmichApiServiceTest: skipping every test in the class -- " + reason);
        return new AssumptionViolatedException(reason);
    }

    /**
     * Re-throws the recorded failure without laundering it. The two causes worth reporting are an
     * {@link Error} (a login route that moved) and an {@link Exception} (a TLS fault), and they must
     * arrive at JUnit as themselves: an Error is unchecked and needs no declaration, an Exception is
     * covered by {@code authorize()}'s own {@code throws}, and a {@code throw} of a
     * {@code Throwable}-typed local would compile as neither. So the split exists for the compiler and
     * doubles as the statement that this class forwards a cause rather than judging one.
     */
    private static void rethrow(Throwable failure) throws Exception {
        if (failure instanceof Error) {
            throw (Error) failure;
        }
        throw (Exception) failure;
    }

    /**
     * Whether a non-201 login answer is about the service rather than about this app.
     *
     * <p>{@code 401} declined password login (the measured demo-instance answer) or these
     * credentials, {@code 403} the same with a policy instead of a setting, {@code 429} a shared demo
     * that will not talk right now, {@code 5xx} a server that is down. Everything else is a 4xx this
     * app provoked — {@code 404} above all, which is the route having moved, and the reason the class
     * is live at all. Keeping 4xx-with-a-cause out of this set is what stops a broken declaration
     * being reported as someone else's outage.
     */
    static boolean loginUnavailable(int code) {
        return code == 401 || code == 403 || code == 429 || code >= 500;
    }

    /**
     * Whether an I/O failure from the login POST means the service could not be reached.
     *
     * <p>The list is of <em>addresses and streams</em>, never of crypto:
     * {@code UnknownHostException} (DNS), {@code SocketTimeoutException} (connect or read),
     * {@code SocketException} (refused, no route, reset — the parent of {@code ConnectException} and
     * {@code NoRouteToHostException}), and the two ways an exchange ends early, {@code EOFException}
     * and {@code ProtocolException}. A measured example of the last: a response whose body stops
     * mid-stream arrives as {@code ProtocolException} out of {@code execute()}, not as a status code,
     * so it is an outage and is never read as a refusal.
     *
     * <p>{@code javax.net.ssl.SSLException} is deliberately absent. It extends {@code IOException}
     * directly — <em>not</em> {@code SocketException} — so no branch here claims it, and a trust or
     * cipher regression stays a failure. Verified with {@code javap} against this build's JDK, because
     * the whole distinction hangs on that one superclass edge.
     *
     * <p>This classifier and {@code loginUnavailable} are package-visible rather than private for one
     * reason: their truth tables cannot be test methods in this class, because the {@code @Before}
     * that consults them is what decides whether every method here runs at all — they would skip along
     * with everything else the moment the upstream declined. {@link ImmichLoginClassificationTest}
     * holds them instead, including the superclass edge this whole boundary hangs on.
     */
    static boolean unreachable(java.io.IOException failure) {
        return failure instanceof java.net.UnknownHostException
                || failure instanceof java.net.SocketTimeoutException
                || failure instanceof java.net.SocketException
                || failure instanceof java.io.EOFException
                || failure instanceof java.net.ProtocolException;
    }

    /**
     * A short, quotable account of an HTTP answer that was not what was wanted: the status the
     * server chose, plus the words the server sent. Used only in skip reasons, so the reason states
     * the finding instead of making whoever reads it reproduce it by hand.
     */
    private static String describe(Response<?> response) {
        String body = "";
        final ResponseBody error = response.errorBody();
        if (error != null) {
            try {
                body = error.string().trim();
            } catch (Throwable unreadable) {
                // A body that will not decode must not displace the status line, which is the
                // finding. A truncated stream is the ordinary way here: a 500 answer whose body
                // ends early arrives as a 200-then-EOF, and that throws mid-read.
            } finally {
                // Closed regardless of how the read ended, because this runs while the response is
                // still open: a ResponseBody nobody closes is a connection nobody hands back, and
                // okhttp reports it as a leaked body on a path whose whole job is to explain
                // something to a human. string() closes on the paths it completes; this is the one
                // it cannot.
                try {
                    error.close();
                } catch (Throwable ignored) {
                    // Nothing to report: the status line below is the finding either way.
                }
            }
        }
        if (body.length() > 200) {
            body = body.substring(0, 200) + "...";
        }
        return "HTTP " + response.code() + (body.isEmpty() ? "" : ": " + body);
    }
}
