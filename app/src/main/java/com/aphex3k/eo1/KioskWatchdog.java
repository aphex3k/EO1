package com.aphex3k.eo1;

import java.util.Timer;
import java.util.TimerTask;

/**
 * Liveness watchdog for an unattended frame.
 *
 * <p>Guards one invariant: <b>while the screen should be on, the frame must keep putting new
 * content on it.</b> Every display path in the app ends at a proof point — a Glide resource ready, a
 * page finished, a video surface revealed — and if none has been reached for
 * {@link #staleLimitMs(long)}, something is wedged: a lost timer tick, a download that never
 * finishes, a main thread blocked in a dead framework's binder call, or a network stack that never
 * came back after a framework restart. None of those are covered by the existing video watchdog,
 * which only watches MediaPlayer position while the rotation loop is already running.
 *
 * <p>The age is therefore measured in <b>proofs, not attempts</b>, and that distinction is the whole
 * of a 19.8-hour outage. Until 2026-11-08 the ladder read a clock that {@code MainActivity}'s
 * rotation timer stamped one statement <em>before</em> it asked for the next asset, so on a frame
 * whose loop was alive and whose displays all failed, every tick reset the age the ladder was
 * measuring: {@code stale} never rose above one rotation interval against a 20-minute limit, no rung
 * above {@code LEVEL_NONE} ever fired, and the reboot rung stayed unreachable on a frame whose
 * operator had granted it. Only a clock that a schedule cannot advance is evidence of a wedge — see
 * {@link Host#lastDisplayProvenAtMs()} and {@link #escalationClockMs}.
 *
 * <p>Runs on its own {@link Timer} thread rather than the activity's {@code Handler} on purpose:
 * the 2026-10-13 incident blocked the main thread for 15 minutes in a binder call into a deadlocked
 * WindowManager, so a handler-based watchdog would have been blind at exactly the moment it was
 * needed. The timer thread keeps ticking while the UI thread is stuck, which is what makes
 * {@link #LEVEL_SELF_RESTART} possible at all.
 *
 * <p>Recovery is a ladder. Each rung is taken at most once per wedge, only after the previous rung
 * has had time to work; it escalates from cheap and local (re-drive the rotation) to global
 * (reboot the frame), and the reboot rung is opt-in. The ladder climbs <b>one rung per
 * evaluation</b> and never skips to the highest rung the current age has earned: a wedge that looks
 * old the moment it is first seen must still get the cheap rungs, because on a frame without the
 * reboot permission the top rung is a dead end that would otherwise be reached without self-restart
 * — the rung that actually works unattended — ever having been tried. The clock that drives the
 * ladder restarts whenever the screen goes from legitimately off (quiet hours, power button, manual
 * toggle) to on:
 * time spent dark is not a wedge, and must never count toward one once the frame wakes back up.
 *
 * <p>Every tick is guarded against {@code Throwable}: an exception escaping a {@code TimerTask}
 * reaches the process's {@code UncaughtExceptionHandler}, which calls {@code System.exit(2)} — the
 * watchdog must never itself be the thing that kills the app.
 */
public final class KioskWatchdog {

    /** How often the watchdog evaluates. */
    public static final long TICK_MS = 60_000L;
    /** How often a routine heartbeat line is logged while nothing is wrong. */
    public static final long HEARTBEAT_MS = 10 * 60_000L;

    /** A wedge must survive at least this many rotation intervals before the ladder starts. */
    public static final int STALE_INTERVAL_MULTIPLE = 3;
    /** Lower bound on the staleness limit, so a short interval does not make the ladder twitchy. */
    public static final long STALE_FLOOR_MS = 20 * 60_000L;
    /**
     * Consecutive ticks in which the main thread advanced nothing before it is declared wedged.
     * Deliberately not a wall-clock age window: the EO2 legitimately spends one to two minutes of
     * main-thread work on a cold start (multidex extraction plus the retained-MQTT burst), and
     * killing it mid-startup produced a loop in which no process ever lived long enough to draw a
     * frame. One tick of silence is still not enough either — after a long suspend the tick and its
     * probe both resume un-acked, which would trade a wedge for a nightly self-inflicted restart.
     */
    public static final int MAIN_LOOP_DEAD_TICKS = 2;
    /** A download in flight longer than this is treated as a stalled display. */
    public static final long DOWNLOAD_STALL_MS = 5 * 60_000L;
    /** Offline this long before the ladder may touch the network stack. */
    public static final long OFFLINE_REPAIR_MS = 10 * 60_000L;
    /** Minimum spacing between network-repair attempts. */
    public static final long REPAIR_SPACING_MS = 10 * 60_000L;
    /** Repair attempts before the ladder escalates past the network rung. */
    public static final int MAX_REPAIR_ATTEMPTS = 3;
    /** Minimum spacing between self-restarts of our own process. */
    public static final long SELF_RESTART_COOLDOWN_MS = 10 * 60_000L;
    /**
     * Minimum spacing between re-assertions of a display hold the frame should already have held.
     * Deliberately far shorter than the ladder's pacing: an unheld panel is a frame showing a photo
     * nobody can read, and the fix is one flag, not an escalation.
     */
    public static final long CLAIM_REPAIR_COOLDOWN_MS = 5 * 60_000L;

    public static final int LEVEL_NONE = 0;
    public static final int LEVEL_FORCE_ROTATION = 1;
    public static final int LEVEL_RECOVER_PLAYBACK = 2;
    public static final int LEVEL_REPAIR_NETWORK = 3;
    public static final int LEVEL_SELF_RESTART = 4;
    public static final int LEVEL_REBOOT = 5;

    /** Age past {@link #staleLimitMs(long)} at which each rung becomes eligible. */
    private static final long[] LEVEL_OFFSETS = {
            0L,
            0L,
            5 * 60_000L,
            10 * 60_000L,
            0L,             // self-restart is driven by main-loop liveness, not by age
            30 * 60_000L,
    };

    /** Everything the watchdog needs to know, supplied by the activity. */
    public interface Host {

        /** Wall-clock ms; consistent within a boot, which is all the ladder needs. */
        long nowMs();

        /** True while another activity (the settings dialog) is in front of us. */
        boolean isPaused();

        boolean screenShouldBeOn();

        /**
         * Whether the window is actually holding the panel up right now — the {@code KEEP_SCREEN_ON}
         * flag read back from the live attributes, not {@link #screenShouldBeOn()}, which is only the
         * app's belief. A frame can believe and display differently, and when it does the panel falls
         * to the ROM's standby dim: below the user's floor, unmoved by {@code screenBrightness}.
         */
        boolean screenHoldClaimed();

        /**
         * Re-assert the display hold on the UI thread. Asynchronous and idempotent: the caller is a
         * watchdog timer, and the activity that owns the window is the only thing allowed to touch it.
         */
        void reassertScreenHold();

        /** Configured rotation interval in ms. */
        long intervalMs();

        /**
         * When something was last <em>proven</em> on the panel, and the only clock the ladder may
         * escalate on. A timer tick, a rotation attempt and a recovery attempt must all leave it
         * alone: it is the age the ladder measures, so anything that fires on a schedule and advances
         * it pins {@link #staleMs} to that schedule's period, however completely the frame has stopped
         * drawing. Report the instant this process started wanting a display while nothing has been
         * proven yet — see {@link #escalationClockMs} — because a frame that has never drawn anything
         * must age out and escalate rather than read as healthy.
         */
        long lastDisplayProvenAtMs();

        /** How long a download has been in flight; 0 when nothing is downloading. */
        long downloadInFlightMs();

        boolean networkAvailable();

        /** How long we have wanted a network and not had one; 0 while connected. */
        long offlineMs();

        /**
         * True when the frame has nothing it could put on the panel — an empty rotation pool, with a
         * network that is not being waited for. This is not a wedge: there is no asset for the next
         * rotation to show, so every rung above the cheap retries restarts an app that will come back
         * with the same empty pool, and because a restart re-seeds the wedge clock, an empty library
         * would climb the ladder forever. See the cap in {@link #evaluate}.
         */
        boolean nothingToDisplay();

        /**
         * A counter that increases whenever the main thread runs anything the activity tracks —
         * in practice each {@link #postProbe()} acknowledgement. Only a value that is unchanged
         * between two ticks means the loop did nothing at all in that whole minute.
         */
        long mainLoopProgressToken();

        /** Ask the main thread to ack; the acknowledgement advances the progress token. */
        void postProbe();

        /**
         * Write the record of a main loop that has stopped advancing, <em>before</em> anything restarts
         * the process.
         *
         * <p>The watchdog can prove this condition and, on its own, cannot explain it: {@code probeMisses}
         * says the main thread ran nothing for N whole minutes, and the rung that follows is
         * {@link #selfRestart()}, which destroys the stack it was stuck on. Measured on an EO1 on
         * 2026-11-29 (release 2.1.3.20, {@code files/eo1-app.log}): two
         * {@code main thread ran nothing for 2 ticks in a row — restarting app process} lines, with
         * {@code crash.sources} answering {@code logcat=empty, anr=empty, dropbox=unavailable} and
         * {@code diagnostics.store.count} still 0. A frame that kills itself to recover from a wedge it
         * cannot name leaves the next operator the same mystery, and on this board there is no adb to
         * settle it — so the answer has to come out of the app.
         *
         * <p>The host must run the capture to completion, or to its deadline, whichever comes first:
         * the difference between a stall report and nothing is whether the write finished before the
         * exit. It is never allowed to block the ladder beyond that deadline.
         */
        void captureMainThreadStall(long idleTicks);

        /** Whether the user has allowed the last-resort device reboot. */
        boolean autoRebootEnabled();

        void forceRotation();

        void recoverPlayback();

        /** Nudge the Wi-Fi stack back to life; logs what it did. */
        void repairNetwork();

        /** Restart our own process: relaunch scheduled first, then kill. */
        void selfRestart();

        /**
         * Reboot the whole device through the ROM's adbd, carrying the reason the ladder escalated so
         * the report written microseconds before the command can quote it.
         */
        void rebootDevice(String reason);

        /**
         * Write a diagnostics report describing the frame as it is right now, without blocking the
         * caller. The ladder reaches this on the reboot rung's two exits that issue no reboot
         * command; the third exit calls it from inside {@link #rebootDevice()}'s worker, so that a
         * file is named {@code reboot} only when a reboot really is about to be dispatched.
         */
        void captureDiagnostics(String reason);

        /** Record a watchdog event in logcat and the file log. */
        void logWatchdogEvent(String message, boolean severe);
    }

    private final Host host;
    private Timer timer = new Timer(true);

    /** Highest rung already acted on for the current wedge; reset once the frame recovers. */
    private int actedLevel = LEVEL_NONE;
    private long lastActionAtMs = 0L;
    private long lastHeartbeatAtMs = 0L;
    private long lastSelfRestartAtMs = 0L;
    private long lastRepairAtMs = 0L;
    /** When an unasserted display hold was last re-asserted; see {@link #CLAIM_REPAIR_COOLDOWN_MS}. */
    private long lastClaimRepairAtMs = 0L;
    private int repairAttempts = 0;
    /** True when the ladder ended at a reboot rung the user has not permitted. */
    private boolean rebootBlocked = false;
    /** Consecutive ticks in which the main thread advanced nothing. */
    private int probeMisses = 0;
    /**
     * Whether this stall episode has already had a snapshot taken.
     *
     * <p>One per episode, not one per tick: a wedge that lasts an hour would otherwise write sixty
     * reports, and the store's retention would evict the earlier evidence to keep copies of the same
     * stack. Cleared the moment the loop is seen to advance again, in {@link #evaluate} where that
     * signal is computed and <em>not</em> beside the capture — the capture sits behind the {@code paused}
     * return and this cannot, or a wedge that recovered while a dialog was in front would leave the
     * episode open and the next one would take the restart rung unrecorded. So the next wedge is
     * recorded on its own merits, including one that comes back after a {@link #selfRestart()}, which
     * is exactly the case that makes a second capture worth having.
     */
    private boolean stallRecorded = false;
    /**
     * Stall snapshots taken by this process, for {@code /state}.
     *
     * <p>{@code mainLoopStallMs} large and {@code stallSnapshots: 0} is the one pairing that says "the
     * ladder found a wedge and could not write it up" — as against "there was never a wedge to write".
     * Without it the question can only be answered by listing {@code /reports}, from a frame that is
     * currently unable to answer quickly, which is when an operator is reading this field.
     */
    private volatile int stallSnapshots = 0;
    /** Progress token seen at the last check; baselined by {@link #KioskWatchdog(Host)}. */
    private long lastProgressToken = -1L;
    /**
     * {@link Host#screenShouldBeOn()} as of the previous {@link #evaluate(long)}, used to catch the
     * false-to-true edge. Starts {@code true} so a process that boots into dark quiet hours does
     * not mistake "first tick, screen is off" for "the screen just woke up" — boot-time staleness
     * is anchored by {@code MainActivity} at {@code onCreate} instead.
     */
    private boolean lastTickScreenShouldBeOn = true;
    /**
     * When the screen last went from should-be-off to should-be-on; clamps how old a wedge can look.
     *
     * <p>Still exactly what it was for with a proven-display clock, and more so: the clock the ladder
     * now reads deliberately does <em>not</em> advance while the panel is dark (nothing is displayed
     * during quiet hours, and that is the schedule working), so without this clamp the first tick
     * after a long night would age the frame by the whole dark window and jump straight to the reboot
     * rung. Both {@link #evaluate} and {@link #staleMsNow} apply it as a {@code max}, so the ladder and
     * a diagnostics report can never disagree about a frame that has just woken.
     */
    private long screenWokeAtMs = 0L;
    private int ticks = 0;
    private String lastAction = "none";

    /** Entries in {@link #rungLevels}: long enough for the whole ladder several times over. */
    static final int RUNG_HISTORY = 12;
    /** Rung numbers taken, oldest first, for the current wedge. Cleared when the frame recovers. */
    private final int[] rungLevels = new int[RUNG_HISTORY];
    private final long[] rungAtMs = new long[RUNG_HISTORY];
    private int rungCount = 0;
    /** When this wedge's first rung was taken; the clock the history is rendered against. */
    private long rungStartMs = 0L;

    /**
     * What the ladder last observed of network, pause and screen state, kept rather than re-read.
     *
     * <p>A diagnostics report runs on a thread of its own while the frame is wedged, and the honest
     * way to ask "were you online" from there is not to make a binder call that may be the thing
     * that hangs. These are the values {@link #evaluate} already obtained to make its own decision,
     * so the report costs nothing extra and says plainly how stale each one is.
     */
    private volatile Boolean lastNetworkUp;
    private volatile long lastNetworkObservedAtMs;
    private volatile boolean lastPausedObserved;
    private volatile long lastPausedObservedAtMs;
    private volatile boolean lastScreenOnObserved = true;
    private volatile long lastScreenOnObservedAtMs;

    public KioskWatchdog(Host host) {
        this.host = host;
        // Baseline the progress counter at construction so the first evaluation compares two real
        // samples instead of always seeing "change" against an impossible value.
        this.lastProgressToken = host.mainLoopProgressToken();
    }

    /** Start (or restart after a {@link #stop()}) the minute-by-minute evaluation. */
    public synchronized void start() {
        stop();
        probeMisses = 0;
        stallRecorded = false;
        // Baseline the progress counter and put a probe in flight now, so the first tick has a
        // real interval of main-thread work to compare against instead of an empty queue.
        lastProgressToken = host.mainLoopProgressToken();
        host.postProbe();
        timer = new Timer(true);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                tick();
            }
        }, TICK_MS, TICK_MS);
    }

    public synchronized void stop() {
        if (timer != null) {
            timer.cancel();
            timer.purge();
            timer = null;
        }
    }

    /** Staleness limit for a given rotation interval. */
    public static long staleLimitMs(long intervalMs) {
        return Math.max(STALE_FLOOR_MS, STALE_INTERVAL_MULTIPLE * Math.max(0L, intervalMs));
    }

    /**
     * The instant the wedge clock is measured from: the last proven display, or — while this process
     * has never proven one — the instant it started trying.
     *
     * <p>The second half is why a frame that never reached first draw escalates at all:
     * {@link #staleMs} answers 0 for a clock that has never been set, which would otherwise make
     * "nothing has ever been displayed" indistinguishable from "healthy". Anchoring at the process
     * start is the same choice {@code MainActivity.onCreate} made when it seeded the old rotation
     * clock, for the same reason (the 2026-10-13 relaunch into a dead network), and it stays bounded:
     * a process that dies before drawing anything starts its own clock over, so a crash loop is aged
     * per process rather than accumulating toward a reboot across a hundred of them.
     *
     * <p>Pure, and deliberately separated from the field it reads: the clock's <em>source</em> sat
     * inside an {@code Activity} and no JVM test could reach it, which is how a self-feeding tick
     * clock drove the ladder for a whole release. See {@code KioskWatchdogTest}.
     */
    public static long escalationClockMs(long lastDisplayProvenAtMs, long processStartMs) {
        return lastDisplayProvenAtMs != 0L ? lastDisplayProvenAtMs : processStartMs;
    }

    /**
     * Whether "nothing to display" is the honest reading of an empty rotation pool, in which case the
     * ladder holds at its cheap retries rather than climbing (see the cap in {@link #evaluate}).
     *
     * <p>All three terms are needed, and the third is the one that is easy to lose. A pool with zero
     * keys is also what a catalog pass <em>in flight</em> looks like — {@code rebuildPool()} clears the
     * keys before it fetches — so without "has a pass finished" a hung fetch on a live link parks the
     * frame below self-restart, the one rung that clears a stuck worker, for as long as the question
     * goes unanswered. And an empty pool while a network is being waited for is the 2026-10-13 state,
     * which rungs 3 and 5 exist to recover. An unknown is not a measurement.
     *
     * <p>Pure, for the same reason as {@link #escalationClockMs}: it is the rule, and the rule is what
     * has to be testable outside an {@code Activity}.
     */
    public static boolean outOfMaterial(boolean poolEmpty, boolean catalogPassCompleted,
                                        long offlineMs) {
        return poolEmpty && catalogPassCompleted && offlineMs == 0L;
    }

    /**
     * Age of the last thing <em>proven</em> on the panel. Zero (healthy) while the screen should be
     * off, or before the first display. This is the pure arithmetic only — callers must not feed a
     * {@code lastDisplayProvenAtMs} older than the last time the screen legitimately turned back on
     * (see {@link #evaluate}'s {@code screenWokeAtMs} clamp), or a frame that was simply meant to
     * be dark for a while would count its whole quiet period as a wedge the moment it wakes.
     */
    public static long staleMs(boolean screenShouldBeOn, long nowMs, long lastDisplayProvenAtMs,
                               long downloadInFlightMs) {
        if (!screenShouldBeOn || lastDisplayProvenAtMs <= 0L) {
            return 0L;
        }
        long displayAge = Math.max(0L, nowMs - lastDisplayProvenAtMs);
        // A download that never completes freezes the rotation no matter how recent the last
        // display was — and a stuck progress bar is exactly what a user notices.
        return Math.max(displayAge, downloadInFlightMs);
    }

    /**
     * The highest age-driven rung this state has earned. {@link #LEVEL_SELF_RESTART} is decided
     * separately, because a dead main thread is independent of how long the screen has been stale.
     */
    public static int requiredLevel(long staleMs, long intervalMs) {
        long limit = staleLimitMs(intervalMs);
        int level = LEVEL_NONE;
        for (int i = LEVEL_FORCE_ROTATION; i <= LEVEL_REBOOT; i++) {
            if (i == LEVEL_SELF_RESTART) {
                continue;
            }
            if (staleMs >= limit + LEVEL_OFFSETS[i]) {
                level = i;
            }
        }
        return level;
    }

    /**
     * One evaluation. Package-visible so unit tests can drive the ladder without a timer.
     */
    void tick() {
        try {
            ticks++;
            host.postProbe();
            evaluate(host.nowMs());
        } catch (Throwable t) {
            // Never let a watchdog bug reach the global handler (which calls System.exit(2)).
            try {
                host.logWatchdogEvent("tick failed: " + t, true);
            } catch (Throwable ignored) {
            }
        }
    }

    private void evaluate(long now) {
        // The age clock must restart the moment the screen legitimately wakes up (end of quiet
        // hours, the physical power button, a manual toggle, a brightness adjust) — otherwise the
        // first tick to see "screen should be on" measures staleness from the last thing shown
        // before the dark period, hours old, and requiredLevel() jumps straight past every lower
        // rung to the reboot rung in a single evaluation. Clamping here rather than in the wake
        // call sites is what makes it catch all of them, including ones that never touch
        // MainActivity's quiet-hours path at all.
        boolean screenOn = host.screenShouldBeOn();
        if (screenOn && !lastTickScreenShouldBeOn) {
            screenWokeAtMs = now;
        }
        lastTickScreenShouldBeOn = screenOn;
        lastScreenOnObserved = screenOn;
        lastScreenOnObservedAtMs = now;
        // Read once per tick, before anything may return early: the heartbeat line and the rung
        // suppression below both want it, and a report wants the answer rather than a call.
        boolean paused = host.isPaused();
        lastPausedObserved = paused;
        lastPausedObservedAtMs = now;
        // Same reason as paused: the cap below and the heartbeat line both want one answer per tick,
        // and the host implements it from state it already holds rather than a call that could block
        // this thread — which is the only thread guaranteed to survive a wedged framework.
        boolean emptyPool = host.nothingToDisplay();
        long stale = staleMs(screenOn, now, Math.max(host.lastDisplayProvenAtMs(), screenWokeAtMs),
                host.downloadInFlightMs());
        // Progress, not promptness: a main thread that acks two minutes late has still emptied its
        // queue and is working. Only an unchanged counter means it never got to anything.
        long token = host.mainLoopProgressToken();
        if (token != lastProgressToken) {
            probeMisses = 0;
        } else {
            probeMisses++;
        }
        lastProgressToken = token;
        boolean mainLoopDead = probeMisses >= MAIN_LOOP_DEAD_TICKS;
        // Which episode we are in is settled here, at the signal, and NOT beside the capture below —
        // because the capture sits behind the `paused` return and this may not. A clear that lives after
        // that return cannot run while a dialog is in front, so a loop that recovered during a paused
        // stretch would leave the previous episode open, and the next wedge — which may arrive the
        // moment the dialog closes — would take the restart rung with no snapshot of its own. That is
        // the one-per-episode rule defeated in the case it exists for, and it is the difference between
        // a wedge that was never seen and one that was seen while the app could not say so. (#131)
        if (!mainLoopDead) {
            stallRecorded = false;
        }
        int wanted = requiredLevel(stale, host.intervalMs());
        if (emptyPool && wanted > LEVEL_RECOVER_PLAYBACK) {
            // Nothing in the pool, and no network being waited for. The panel cannot change, and no
            // rung can make it: rung 1 and 2 are still worth one attempt each (a pool that came up
            // empty in the middle of a config reload is real, and the rotation retries the fetch every
            // tick anyway), but past them every remaining rung restarts the app into the same empty
            // pool. That is not merely useless — a restart re-seeds the wedge clock the ladder reads,
            // so an empty library would climb, restart, and climb again for as long as it stayed
            // empty, and each pass replaces the photo still on the panel with a blank one. A hard
            // reboot on top of that is the loop AGENTS.md forbids. Being offline is excluded from this
            // by the host: a frame relaunched into a dead network has an empty pool too, and climbing
            // to the repair and reboot rungs is the documented cure for exactly that (2026-10-13).
            wanted = LEVEL_RECOVER_PLAYBACK;
        }

        if (wanted == LEVEL_NONE && !mainLoopDead && actedLevel != LEVEL_NONE) {
            actedLevel = LEVEL_NONE;
            repairAttempts = 0;
            rebootBlocked = false;
            rungCount = 0;
        }

        if (now - lastHeartbeatAtMs >= HEARTBEAT_MS) {
            lastHeartbeatAtMs = now;
            host.logWatchdogEvent(heartbeatLine(stale, now, screenOn, paused, emptyPool), false);
        }

        // Another activity is in front (settings dialog): the loop is legitimately idle, so no
        // rung may fire. The heartbeat above still reports it, so this state cannot be mistaken
        // for a healthy frame from the log alone.
        if (paused) {
            return;
        }

        // The evidence goes down before the rung does. This is the only place in the ladder that knows
        // a wedge is happening and still has a process in which to describe it — every report path
        // below this point either posts to the thread that is stuck (so it queues, and is destroyed at
        // the exit) or runs after {@link #selfRestart()} has already decided to leave.
        //
        // Only the capture is below the `paused` return, never the episode bookkeeping above: a
        // legitimately idle loop must not produce a wedge report, and a report the frame can support
        // still has to be taken when the loop is proven stuck again after the dialog goes away.
        //
        // Set the flag before the call, and swallow anything it throws: a capture that fails must not
        // become a restart that never happens, and a capture that throws mid-write leaves a truncated
        // report, which is still more than this branch produced before. Both are the same rule AGENTS.md
        // states for the update manager — a log line must never be able to decide an outcome — applied to
        // the one line in this class that is expensive enough to be worth worrying about.
        if (mainLoopDead && !stallRecorded) {
            stallRecorded = true;
            stallSnapshots++;
            try {
                host.captureMainThreadStall(probeMisses);
            } catch (Throwable t) {
                try {
                    host.logWatchdogEvent("stall snapshot failed: " + t, true);
                } catch (Throwable ignored) {
                }
            }
        }

        // A wedged main thread outranks the age ladder: every lower rung posts work to the UI
        // thread, and that work would just queue up behind the block.
        if (mainLoopDead && now - lastSelfRestartAtMs >= SELF_RESTART_COOLDOWN_MS) {
            lastSelfRestartAtMs = now;
            act(LEVEL_SELF_RESTART, stale, now);
            return;
        }

        // The claim, not the clock. A panel nobody is holding up is invisible to every age-driven
        // signal in this method — the frame is rotating, the main loop is turning over, the network is
        // up — and only the backlight is wrong, sitting at the ROM's standby dim while {@code /state}
        // reports a correct level. So it is asserted here rather than climbed toward as a rung: there
        // is nothing above it that would do a better job, and a reboot would certainly not. It cannot
        // escalate on its own, and a frame whose rotation is genuinely wedged still takes the ladder.
        if (screenOn && !host.screenHoldClaimed()
                && now - lastClaimRepairAtMs >= CLAIM_REPAIR_COOLDOWN_MS) {
            lastClaimRepairAtMs = now;
            host.reassertScreenHold();
            host.logWatchdogEvent("display hold not asserted while the screen should be on"
                    + " — re-asserted (stale " + (stale / 60_000L) + "m, rotation healthy)", true);
        }

        if (wanted == LEVEL_REBOOT && !networkUp(now)
                && repairAttempts < MAX_REPAIR_ATTEMPTS) {
            // A reboot cannot fix an outage we have not finished trying to repair, and a frame that
            // comes back nightly during a long ISP outage is worse than one that waits it out.
            // Stay on the repair rung and let its spacing pace the attempts.
            wanted = LEVEL_REPAIR_NETWORK;
        }

        if (wanted <= actedLevel) {
            if ((actedLevel == LEVEL_REPAIR_NETWORK || wanted == LEVEL_REPAIR_NETWORK)
                    && !networkUp(now)) {
                // Either the ladder sits on the repair rung, or the outage downgrade above just
                // parked it there while the remembered rung is higher. Both need this call: without
                // the second term a frame that had already reached the reboot rung and then lost its
                // network did neither thing — no repair, because actedLevel was not REPAIR_NETWORK,
                // and no reboot, because wanted had been lowered below REBOOT — so it sat out the rest
                // of the outage taking no action at all, which is the one outcome the downgrade was
                // written to avoid. Once the attempts are spent the downgrade stops applying and the
                // reboot branch below becomes reachable again.
                retryRepairIfDue(now, stale);
            }
            if (wanted >= LEVEL_REBOOT && actedLevel == LEVEL_REBOOT && rebootBlocked
                    && host.autoRebootEnabled()) {
                // The ladder ran out against a disabled permission; finish it once it is granted.
                // Gated on wanted as well as on the remembered rung: a frame that went quiet after
                // the ladder ran out — its library emptied, so the cap above pulled the age verdict
                // back down — must not be rebooted on the strength of a decision it no longer makes.
                act(LEVEL_REBOOT, stale, now);
            }
            return;
        }

        // Climb one rung per evaluation rather than jumping to the highest rung this age has
        // earned. The offsets pace the rungs anyway, so normally wanted == actedLevel + 1 and this
        // changes nothing. The difference shows when a wedge is first seen already past several
        // thresholds — a long quiet period, a wall-clock jump, or a frame whose displays keep
        // failing fast enough to stay stale — and the jump lands on REBOOT, the one rung a frame
        // without the permission cannot pull. It then sits on that rung for days, returning at the
        // "already acted" guard above, without ever trying the rungs below that would have worked,
        // self-restart included.
        int next = Math.min(wanted, actedLevel + 1);
        if (next == LEVEL_REPAIR_NETWORK && host.offlineMs() < OFFLINE_REPAIR_MS) {
            // Not enough time without a network to justify poking the Wi-Fi stack. Pass the rung
            // over instead of stalling the climb on it: holding here would strand the ladder one
            // rung short of self-restart on a frame whose network is fine.
            actedLevel = LEVEL_REPAIR_NETWORK;
            lastAction = "repair-skipped";
            host.logWatchdogEvent("(" + (stale / 60_000L) + "m stale): skipping network repair —"
                    + " offline only " + (host.offlineMs() / 60_000L) + "m", false);
            return;
        }

        act(next, stale, now);
    }

    private void retryRepairIfDue(long now, long stale) {
        if (repairAttempts >= MAX_REPAIR_ATTEMPTS) {
            return;
        }
        if (now - lastRepairAtMs < REPAIR_SPACING_MS) {
            return;
        }
        act(LEVEL_REPAIR_NETWORK, stale, now);
    }

    private void act(int level, long stale, long now) {
        actedLevel = Math.max(actedLevel, level);
        lastActionAtMs = now;
        rememberRung(level, now);
        String reason = "stale " + (stale / 60_000L) + "m";
        switch (level) {
            case LEVEL_FORCE_ROTATION:
                lastAction = "force-rotation";
                host.logWatchdogEvent("(" + reason + "): forcing a rotation", true);
                host.forceRotation();
                break;
            case LEVEL_RECOVER_PLAYBACK:
                lastAction = "recover-playback";
                host.logWatchdogEvent("(" + reason + "): forcing a player teardown and rotating", true);
                host.recoverPlayback();
                break;
            case LEVEL_SELF_RESTART:
                lastAction = "self-restart";
                // Two different roads lead here and an operator reading the log needs to know
                // which: a confirmed dead loop, or the age ladder climbing past a slow loop that
                // is still making progress.
                host.logWatchdogEvent((probeMisses >= MAIN_LOOP_DEAD_TICKS
                        ? "main thread ran nothing for " + probeMisses + " ticks in a row"
                        : "ladder reached self-restart (main thread alive)")
                        + " (stale " + (stale / 60_000L) + "m) — restarting app process", true);
                host.selfRestart();
                break;
            case LEVEL_REPAIR_NETWORK:
                lastAction = "repair-network";
                repairAttempts++;
                lastRepairAtMs = now;
                host.logWatchdogEvent("(" + reason + ", offline " + (host.offlineMs() / 60_000L)
                        + "m): network repair attempt " + repairAttempts + "/" + MAX_REPAIR_ATTEMPTS, true);
                host.repairNetwork();
                break;
            case LEVEL_REBOOT:
                if (host.autoRebootEnabled()) {
                    lastAction = "reboot";
                    rebootBlocked = false;
                    host.logWatchdogEvent("(" + reason + "): rebooting device", true);
                    // The report is written by rebootDevice()'s worker, immediately before it
                    // dispatches the command: a file named -reboot- must not be able to assert a
                    // reboot that was never asked for, and adbd gives no reply to confirm one.
                    host.rebootDevice("(" + reason + "): rebooting device");
                } else {
                    lastAction = "reboot-disabled";
                    rebootBlocked = true;
                    host.logWatchdogEvent("(" + reason + "): ladder exhausted; automatic reboot is "
                            + "disabled — allow it (options dialog, or config.autoReboot over the LAN "
                            + "config editor) for the frame to self-heal from this", true);
                    // The ladder ran out and nothing reboots, which on a frame that cannot
                    // autoReboot is the ordinary end of a wedge — and therefore the case most in
                    // need of a record. Asynchronous: this thread is the one Timer that paces the
                    // whole ladder.
                    host.captureDiagnostics("(" + reason + "): reboot rung reached, automatic "
                            + "reboot disabled");
                }
                break;
            default:
                break;
        }
    }

    private String heartbeatLine(long stale, long now, boolean screenOn, boolean paused,
                                 boolean emptyPool) {
        StringBuilder sb = new StringBuilder();
        sb.append("heartbeat tick=").append(ticks)
                .append(" stale=").append(stale / 1000L).append("s")
                .append(" limit=").append(staleLimitMs(host.intervalMs()) / 1000L).append("s")
                .append(" level=").append(actedLevel)
                .append(" action=").append(lastAction)
                .append(" network=").append(networkUp(now) ? "up" : "down");
        long offline = host.offlineMs();
        if (offline > 0L) {
            sb.append(" offlineFor=").append(offline / 60_000L).append("m");
        }
        if (probeMisses > 0) {
            sb.append(" UNACKED_PROBES=").append(probeMisses);
        }
        sb.append(" screen=").append(screenOn ? "on" : "off");
        if (paused) {
            // Rungs are suppressed while another activity is in front; say so, so a long pause
            // cannot be mistaken for a healthy frame.
            sb.append(" PAUSED");
        }
        if (emptyPool) {
            // And say so when the ladder is holding on purpose: an empty pool keeps the age growing,
            // so a line reading level=2 and stale=6h looks like a watchdog that stopped working
            // unless the reason is on the same line.
            sb.append(" NO-MEDIA");
        }
        if (lastActionAtMs > 0L) {
            sb.append(" lastActionAge=" + ((now - lastActionAtMs) / 60_000L) + "m");
        }
        return sb.toString();
    }

    /** How long the panel has gone unproven right now (0 during quiet hours). */
    public long staleMsNow() {
        return staleMs(host.screenShouldBeOn(), host.nowMs(),
                Math.max(host.lastDisplayProvenAtMs(), screenWokeAtMs), host.downloadInFlightMs());
    }

    /**
     * Run one rung immediately, as if its threshold had been reached. For {@code /control} on debug
     * builds only — the way to prove a rung works on real hardware without waiting for a wedge.
     */
    public void forceAction(int level) {
        act(level, staleMsNow(), host.nowMs());
    }

    /** Rung already reached for the current wedge (0 = healthy). */
    public int actedLevel() {
        return actedLevel;
    }

    public String lastAction() {
        return lastAction;
    }

    public long lastActionAtMs() {
        return lastActionAtMs;
    }

    public int repairAttempts() {
        return repairAttempts;
    }

    /** Consecutive ticks the main thread has failed to ack; the restart rung needs two. */
    public int probeMisses() {
        return probeMisses;
    }

    /**
     * Stall snapshots this process has taken. Read it beside {@link #probeMisses()}: a live wedge with
     * a zero count is a wedge whose evidence did not get written.
     */
    public int stallSnapshots() {
        return stallSnapshots;
    }

    public int ticks() {
        return ticks;
    }

    /**
     * Asks {@link Host#networkAvailable()} and remembers the answer. The call is already made on
     * every path that needs it, so caching costs nothing and gives a report an answer it did not
     * have to go and get from a framework that may be the thing that is stuck.
     */
    private boolean networkUp(long now) {
        boolean up = host.networkAvailable();
        lastNetworkUp = Boolean.valueOf(up);
        lastNetworkObservedAtMs = now;
        return up;
    }

    /** Last network answer the ladder acted on, or {@code null} if it never needed one. */
    public Boolean cachedNetworkUp() {
        return lastNetworkUp;
    }

    public long cachedNetworkAtMs() {
        return lastNetworkObservedAtMs;
    }

    public boolean cachedPaused() {
        return lastPausedObserved;
    }

    public long cachedPausedAtMs() {
        return lastPausedObservedAtMs;
    }

    public boolean cachedScreenOn() {
        return lastScreenOnObserved;
    }

    public long cachedScreenOnAtMs() {
        return lastScreenOnObservedAtMs;
    }

    private synchronized void rememberRung(int level, long nowMs) {
        if (rungCount == 0) {
            // First rung of a new wedge: the ring's own clock starts here, so the rendered history
            // reads as time-since-the-ladder-began rather than since boot.
            rungStartMs = nowMs;
        }
        if (rungCount == RUNG_HISTORY) {
            // Oldest-first shift: the climb's beginning is the part worth giving up.
            for (int i = 1; i < RUNG_HISTORY; i++) {
                rungLevels[i - 1] = rungLevels[i];
                rungAtMs[i - 1] = rungAtMs[i];
            }
            rungCount = RUNG_HISTORY - 1;
        }
        rungLevels[rungCount] = level;
        rungAtMs[rungCount] = nowMs;
        rungCount++;
    }

    /**
     * The rungs taken for the current wedge, oldest first, as {@code +7m level=2 recover-playback}.
     *
     * <p>The only account that survives the ladder's own bookkeeping: {@link #act} overwrites
     * {@code lastAction} on every rung, so without this the record of a four-rung climb is one word
     * long — and the reboot that ends it erases even that. It is pure memory, so neither a hung main
     * thread nor a hung framework takes it away.
     */
    public synchronized String rungHistory() {
        if (rungCount == 0) {
            return "none (the ladder has not acted in the current wedge)";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rungCount; i++) {
            if (i > 0) {
                sb.append(" / ");
            }
            long ageMs = rungAtMs[i] - rungStartMs;
            sb.append('+').append(ageMs / 60_000L).append('m')
                    .append(" level=").append(rungLevels[i])
                    .append(' ').append(actionNameFor(rungLevels[i]));
        }
        return sb.toString();
    }

    /** The name {@link #act} would have set for {@code level}. */
    static String actionNameFor(int level) {
        switch (level) {
            case LEVEL_FORCE_ROTATION:
                return "force-rotation";
            case LEVEL_RECOVER_PLAYBACK:
                return "recover-playback";
            case LEVEL_REPAIR_NETWORK:
                return "repair-network";
            case LEVEL_SELF_RESTART:
                return "self-restart";
            case LEVEL_REBOOT:
                return "reboot";
            default:
                return "none";
        }
    }
}
