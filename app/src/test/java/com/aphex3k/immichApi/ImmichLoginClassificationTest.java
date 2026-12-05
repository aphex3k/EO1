package com.aphex3k.immichApi;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.ProtocolException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

/**
 * The truth tables behind {@code ImmichApiServiceTest}'s skip/fail decision, held here because they
 * cannot be held there: the two predicates decide whether every method in that class runs at all, so
 * a test method living in it would be subject to the very {@code @Before} whose behaviour is being
 * pinned — and would skip along with everything else the moment the live server declined. That is the
 * shape this repository keeps hitting, and it is why the decision is a pair of pure statics rather
 * than inline clauses: {@code VideoRoutingRule}, {@code VideoLoopSeamRule} and
 * {@code BrightnessReportRule} all exist for the same reason, an untestable caller.
 *
 * <p>These tables are the difference between a broken client that fails and a broken client that
 * turns the suite green. A one-line change to either predicate — adding {@code SSLException} to the
 * outage set, or letting {@code 404} count as an upstream refusal — silently converts the whole live
 * check into a skip, with nothing else in the tree noticing: {@code ImmichApiServiceTest} is the only
 * test that handshakes against a real server, and the routes whose answers these predicates judge are
 * asserted nowhere else.
 */
public class ImmichLoginClassificationTest {

    /** The service declined or is down: the class may skip, and say what it was told. */
    @Test
    public void anUpstreamRefusalIsAnAssumption() {
        assertTrue("password login disabled instance-wide", ImmichApiServiceTest.loginUnavailable(401));
        assertTrue("credentials refused by policy", ImmichApiServiceTest.loginUnavailable(403));
        assertTrue("a shared demo that will not talk right now", ImmichApiServiceTest.loginUnavailable(429));
        assertTrue(ImmichApiServiceTest.loginUnavailable(500));
        assertTrue(ImmichApiServiceTest.loginUnavailable(503));
    }

    /**
     * A 4xx the app provoked. Foremost 404: the login route having moved is the event
     * {@code ImmichApiServiceTest} exists to catch, and calling it an upstream policy would send an
     * operator to wait for someone else instead of to {@code ImmichApiService}.
     */
    @Test
    public void aMovedOrRejectedRouteIsAFinding() {
        assertFalse("the route moved", ImmichApiServiceTest.loginUnavailable(404));
        assertFalse("the verb moved", ImmichApiServiceTest.loginUnavailable(405));
        assertFalse(ImmichApiServiceTest.loginUnavailable(410));
        assertFalse(ImmichApiServiceTest.loginUnavailable(422));
        assertFalse("a 3xx redirect chain is not an outage", ImmichApiServiceTest.loginUnavailable(302));
    }

    /** Addresses and streams: nothing to reach, or a conversation cut short. Not this app's doing. */
    @Test
    public void anUnreachableServiceIsAnAssumption() {
        assertTrue(ImmichApiServiceTest.unreachable(new UnknownHostException("demo.immich.app")));
        assertTrue(ImmichApiServiceTest.unreachable(new SocketTimeoutException("connect timed out")));
        assertTrue(ImmichApiServiceTest.unreachable(new ConnectException("Connection refused")));
        assertTrue(ImmichApiServiceTest.unreachable(new SocketException("Connection reset")));
        assertTrue(ImmichApiServiceTest.unreachable(new NoRouteToHostException("no route")));
        assertTrue("a body that ends mid-stream arrives as this, not as a status",
                ImmichApiServiceTest.unreachable(new ProtocolException("unexpected end of stream")));
        assertTrue(ImmichApiServiceTest.unreachable(new EOFException("end of file")));
    }

    /**
     * Crypto is never an outage. Every {@code SSLException} here is what a wrong cipher list, a
     * narrowed trust merge, or a lapsed shipped root looks like from the client's side — this repo's
     * own standing rule being that merging may only add, and that a narrowed set "breaks hosts that
     * work today and reports itself as a certificate problem".
     */
    @Test
    public void aTlsFaultIsNeverAnOutage() {
        assertFalse(ImmichApiServiceTest.unreachable(new SSLException("handshake_failure")));
        assertFalse(ImmichApiServiceTest.unreachable(
                new SSLHandshakeException("Received fatal alert: handshake_failure")));
        assertFalse("an untrusted chain is this app's problem to solve",
                ImmichApiServiceTest.unreachable(new SSLPeerUnverifiedException("no anchors")));
        assertFalse("an unnamed IOException is not evidence about the network",
                ImmichApiServiceTest.unreachable(new IOException("something else")));
    }

    /**
     * The whole boundary hangs on one superclass edge, and a JDK that re-parented {@code SSLException}
     * under {@code SocketException} would move it into the outage set with the predicates unchanged
     * and these tables still green. Pinned as a fact about the runtime, not about this file.
     */
    @Test
    public void theBoundaryHangsOnSslExceptionNotBeingASocketException() {
        assertTrue(IOException.class.isAssignableFrom(SSLException.class));
        assertFalse("if this ever fails, unreachable() is silently skipping TLS regressions",
                SocketException.class.isAssignableFrom(SSLException.class));
        assertTrue(UnknownHostException.class.getSuperclass() == IOException.class);
        assertTrue(ProtocolException.class.getSuperclass() == IOException.class);
        assertTrue(ConnectException.class.getSuperclass() == SocketException.class);
    }
}
