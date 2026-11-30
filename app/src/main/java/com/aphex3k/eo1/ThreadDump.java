package com.aphex3k.eo1;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Renders this process's own stacks, with the main thread named and first.
 *
 * <p>This exists because {@code KioskWatchdog} can prove a fact it cannot explain: after
 * {@code MAIN_LOOP_DEAD_TICKS} idle probes it knows the main thread has run nothing for a couple of
 * minutes, and the rung it reaches is {@code selfRestart()} — which destroys the only evidence of what
 * it was stuck on. An EO1 measured on 2026-11-29 (release 2.1.3.20, {@code files/eo1-app.log}) restarted
 * itself twice in one log half, with {@code crash.sources} answering {@code logcat=empty, anr=empty,
 * dropbox=unavailable} both times and {@code diagnostics.store.count} still 0: the frame had produced a
 * symptom and no record. The stack that would have named the block was in a process that had already
 * exited, and no route the app serves could have shown it afterwards.
 *
 * <p>Two properties make a dump like this readable rather than merely long, and both are the reason the
 * rendering lives here instead of inline in {@code MainActivity}, which no JVM test can reach:
 *
 * <ol>
 *   <li><b>The main thread is stated, and stated first.</b> Sorting purely by name buries it after every
 *       capitalised Dalvik thread ({@code AudioTrack}, {@code Binder_1}, {@code FinalizerDaemon} …), so
 *       the one line an operator is hunting for sits mid-list in a section whose budget can truncate
 *       from the end. A reader should not have to know that {@code "main"} sorts after {@code "GC"}.</li>
 *   <li><b>Each thread carries its state.</b> A stack alone cannot tell a thread parked politely from
 *       one that cannot be moved: {@code state=WAITING} at {@code Object.wait} is an idle looper, while
 *       {@code state=BLOCKED} or {@code RUNNABLE} inside a {@code BinderInternal.proxy} frame is the
 *       wedge. {@link Thread#getState()} is a field read on the target's own bookkeeping — it neither
 *       suspends nor interrupts, which is the whole requirement for a dump taken while the subject is
 *       the thing that is stuck.</li>
 * </ol>
 *
 * <p>One limit a reader has to be told about, because it makes a clean dump look like an innocent one:
 * a thread parked <em>inside native code</em> reports the last Java frame it entered, or no stack at
 * all. A main thread blocked in a {@code relayout} binder transaction therefore reads as
 * {@code RUNNABLE} at the frame that called it, not as blocked in the kernel — so the state and the
 * top frame must be read together, and a dump that names no suspect is evidence about the Java half of
 * the stack only, never a clearance.
 *
 * <p>Free of {@code android.*} for the standing reason in this repository: the rule is the product, and
 * its caller would otherwise be a class that needs a live window to instantiate.
 */
public final class ThreadDump {

    /**
     * What {@link Thread#getName()} answers for the thread the looper draws on. Not
     * {@code Looper.getMainLooper().getThread()}, which would make this class need a framework.
     */
    public static final String MAIN_THREAD_NAME = "main";

    private ThreadDump() {
    }

    /**
     * One section: the main thread, then every other live thread alphabetically.
     *
     * @param traces    normally {@link Thread#getAllStackTraces()}; a parameter so a test can name the
     *                  thread it is describing instead of inheriting whatever the JVM happens to have
     * @param maxFrames frames kept per thread, from the top — {@link DiagnosticsReport#THREAD_DUMP_MAX_FRAMES}
     *                  in production, and visible here because a section whose budget is a constant in
     *                  another class cannot be tested at its boundary
     */
    public static String render(Map<Thread, StackTraceElement[]> traces, int maxFrames) {
        StringBuilder sb = new StringBuilder();
        if (traces == null || traces.isEmpty()) {
            // Worth its own line: an empty map is what a failed enumeration looks like, and a report
            // section that says nothing must not be readable as "nothing was stuck".
            return "no thread could be enumerated; this dump proves nothing about the main loop\n";
        }

        List<Thread> ordered = new ArrayList<Thread>(traces.keySet());
        Thread main = null;
        for (Thread t : ordered) {
            if (t != null && MAIN_THREAD_NAME.equals(t.getName())) {
                main = t;
                break;
            }
        }

        if (main != null) {
            sb.append("=== main thread: the one the watchdog says is running nothing ===\n");
            appendThread(sb, main, traces.get(main), maxFrames, true);
            sb.append("everything below is context, in case the main thread is waiting on one of them\n");
            ordered.remove(main);
        } else {
            // A dump without a main thread is not a dump of this app's problem: either the enumeration
            // raced the thread's own death or the name changed under us. Say so rather than let the
            // reader scan fifteen blocks for a stack that is not there.
            sb.append("no thread named \"main\" was in the enumeration: the main thread cannot be located"
                    + " from this dump\n");
        }

        Collections.sort(ordered, new Comparator<Thread>() {
            @Override
            public int compare(Thread a, Thread b) {
                return name(a).compareTo(name(b));
            }
        });
        sb.append("=== ").append(ordered.size()).append(" other thread(s) ===\n");
        for (Thread t : ordered) {
            appendThread(sb, t, traces.get(t), maxFrames, false);
        }
        return sb.toString();
    }

    private static void appendThread(StringBuilder sb, Thread t, StackTraceElement[] frames,
                                     int maxFrames, boolean explainState) {
        sb.append('"').append(name(t)).append('"')
                .append(" prio=").append(t.getPriority())
                .append(" state=").append(stateOf(t))
                .append(t.isDaemon() ? " daemon" : " non-daemon")
                .append(t.isAlive() ? "" : " (dead)")
                .append('\n');
        if (explainState) {
            // The two readings that decide whether this dump found anything, next to the answer rather
            // than in a manual nobody reads: parked, or stuck in a call that will not return.
            sb.append("\tstate=WAITING/TIMED_WAITING at a wait means the looper is idle, not wedged;"
                    + " a native block (a binder transaction into WindowManager, for instance) still"
                    + " reads RUNNABLE at the Java frame that made it\n");
        }
        if (frames == null) {
            sb.append("\t(no stack: the thread was not in one)\n");
            return;
        }
        int shown = Math.min(frames.length, Math.max(0, maxFrames));
        for (int i = 0; i < shown; i++) {
            sb.append("\tat ").append(frames[i]).append('\n');
        }
        if (frames.length > shown) {
            sb.append("\t... ").append(frames.length - shown).append(" more\n");
        }
    }

    /**
     * What the kernel says the main thread is doing, read from {@code /proc}.
     *
     * <p>This is the half of the answer that does not need the main thread's cooperation, and it is
     * here because the Java stacks above can be exactly the thing a wedge withholds:
     * {@link Thread#getAllStackTraces()} has to walk a suspend handshake with its targets, so a thread
     * stuck in a kernel call is the one least likely to hand over a stack. The task's own
     * {@code stat} line costs one file read from a thread that is already running, and its state
     * character separates the two diagnoses the Java frames cannot:
     *
     * <ul>
     *   <li><b>{@code S}</b> — interruptible sleep. A looper with nothing posted looks like this, and
     *       so does a lock wait. Nothing is stuck in the kernel; whatever the loop is not doing, it is
     *       not doing in Java.</li>
     *   <li><b>{@code D}</b> — <em>uninterruptible</em> sleep. A call into a driver, a binder
     *       transaction, or storage that has not answered. This is the state a wedged
     *       {@code setAttributes()} reaches, and no {@code Thread.getState()} on any platform calls it
     *       anything but {@code RUNNABLE} — which is why the Java half of this section can be
     *       misleading and this half cannot.</li>
     * </ul>
     *
     * <p>The thread is located through {@code <procSelf>/stat}'s own pid field rather than by name: a
     * thread-group leader is the process, so the task directory numbered with that pid <em>is</em> the
     * main thread, whatever anyone has called it. Matching on {@code comm} instead would need the
     * package name and would break the first time a ROM truncates it differently.
     *
     * <p>Never throws and never returns empty — an {@code unavailable} that says which file failed is
     * five diagnoses, where a blank line is none.
     *
     * @param procSelfDir normally {@code /proc/self}; a parameter so a test can lay out a fake
     *                    {@code /proc} tree in a temp directory and drive every branch of it
     */
    public static String mainTaskLine(File procSelfDir) {
        if (procSelfDir == null) {
            return "main task (kernel view): unavailable — no /proc path was given\n";
        }
        String stat = readFlat(new File(procSelfDir, "stat"));
        if (stat == null) {
            return "main task (kernel view): unavailable — could not read "
                    + new File(procSelfDir, "stat").getPath() + "\n";
        }
        // "(comm)" can contain both spaces and parentheses, so the pid is everything before the FIRST
        // open paren and the positional fields start after the LAST close paren. Splitting on
        // whitespace — the obvious thing — makes a comm containing a space shift every field, which
        // would report the main thread's state as its parent's.
        int open = stat.indexOf('(');
        int close = stat.lastIndexOf(')');
        String pid = open < 0 ? stat.split(" ")[0].trim() : stat.substring(0, open).trim();
        if (pid.isEmpty()) {
            return "main task (kernel view): unavailable — "
                    + new File(procSelfDir, "stat").getPath() + " named no pid\n";
        }
        String state = "unknown";
        if (close >= 0 && stat.length() > close + 2) {
            state = String.valueOf(stat.charAt(close + 2));
        }
        StringBuilder sb = new StringBuilder("main task (kernel view): pid=")
                .append(pid).append(" state=").append(state)
                .append(" (").append(glossOf(state)).append(")");
        File task = new File(new File(procSelfDir, "task"), pid);
        String wchan = readFlat(new File(task, "wchan"));
        if (wchan == null) {
            // A kernel built without CONFIG_MAGIC_SYSRQ-style wchan export, SELinux, or a proc mount
            // that has stopped answering: the state above still means something, so say what is
            // missing rather than what is wrong.
            return sb.append(" wchan=unavailable (")
                    .append(new File(task, "wchan").getPath()).append(")\n").toString();
        }
        sb.append(" wchan=").append(wchan.isEmpty() ? "0" : wchan);
        return "D".equals(state)
                ? sb.append(" — a kernel call that has not returned; expect the Java stacks below to"
                        + " name only the frame that made it\n").toString()
                : sb.append('\n').toString();
    }

    /** Kernel task-state character in words. Unknown characters are reported as themselves. */
    private static String glossOf(String state) {
        if (state.length() != 1) {
            return "unreadable";
        }
        switch (state.charAt(0)) {
            case 'R': return "running or runnable";
            case 'S': return "interruptible sleep — an idle looper looks like this";
            case 'D': return "UNINTERRUPTIBLE sleep — a kernel call that has not returned";
            case 'T': return "stopped or traced";
            case 't': return "traced";
            case 'Z': return "zombie";
            case 'X': return "dead";
            default: return "not a state this gloss knows";
        }
    }

    /** Whole file, trimmed, or {@code null}. Never throws: this runs on the thread that must not stop. */
    private static String readFlat(File f) {
        java.io.InputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int n;
            int total = 0;
            while (total < 4096 && (n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            return new String(out.toByteArray(), "UTF-8").trim();
        } catch (Throwable ignored) {
            return null;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * {@link Thread#getState()} defensively: the enum's names are the platform's, and a value this
     * switch does not enumerate is a worse outcome than a dump that says {@code unknown}.
     */
    private static String stateOf(Thread t) {
        try {
            Thread.State state = t.getState();
            return state == null ? "unknown" : state.name();
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static String name(Thread t) {
        if (t == null) {
            return "";
        }
        String n = t.getName();
        return n == null ? "" : n;
    }
}
