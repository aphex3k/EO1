package com.aphex3k.eo1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.FileWriter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The readability of a stall snapshot <em>is</em> the product rule: a report section with fifteen
 * stacks and no statement of which one is the main thread's is another unreadable artefact, and the
 * reader hunting it is the same operator at 3 a.m. who cannot attach a debugger to this board.
 *
 * <p>The {@code /proc} half is driven through a temp directory rather than the real filesystem for the
 * usual reason in this repository — a test that depends on the machine it runs on is a test that
 * passes on one. It also lets the cases name the states: {@code D} is the one that cannot be seen in
 * any Java stack, and no running JVM can be made to sit in it on demand.
 */
public class ThreadDumpTest {

    private static Thread thread(String name, boolean daemon) {
        Thread t = new Thread();
        t.setName(name);
        // setDaemon must run before start; an unstarted thread is what these cases hand over.
        try {
            t.setDaemon(daemon);
        } catch (IllegalThreadStateException ignored) {
            // Cannot happen without a start(), and irrelevant to the rendering if it ever does.
        }
        return t;
    }

    private static StackTraceElement[] frames(String... methodNames) {
        StackTraceElement[] out = new StackTraceElement[methodNames.length];
        for (int i = 0; i < methodNames.length; i++) {
            out[i] = new StackTraceElement("com.example.C", methodNames[i], "C.java", 100 + i);
        }
        return out;
    }

    private static Map<Thread, StackTraceElement[]> map(Object... pairs) {
        Map<Thread, StackTraceElement[]> m = new LinkedHashMap<Thread, StackTraceElement[]>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put((Thread) pairs[i], (StackTraceElement[]) pairs[1 + i]);
        }
        return m;
    }

    @Test
    public void theMainThreadIsStatedAndStatedFirst() {
        Thread binder = thread("Binder_1", true);
        Thread main = thread("main", false);
        String out = ThreadDump.render(map(binder, frames("b"), main, frames("m")), 15);

        int mainAt = out.indexOf("\"main\"");
        int binderAt = out.indexOf("\"Binder_1\"");
        assertTrue("the main thread must appear", mainAt >= 0);
        assertTrue("and before anything that sorts ahead of it by name — \"Binder_1\" < \"main\","
                + " so an operator hunting the wedge should not have to know Unicode ordering",
                mainAt < binderAt);
        assertTrue(out.contains("=== main thread: the one the watchdog says is running nothing ==="));
    }

    @Test
    public void everyThreadCarriesItsState() {
        String out = ThreadDump.render(map(thread("main", false), frames("m")), 15);
        // NEW here because the fixture thread was never started; the point is that the word is on the
        // line at all, since `state=` is what separates a parked looper from one that cannot be moved.
        assertTrue(out.contains("state="));
        assertTrue(out.contains("prio="));
        assertTrue(out.contains("non-daemon"));
    }

    @Test
    public void aDumpWithoutAMainThreadSaysSoRatherThanLookingClean() {
        String out = ThreadDump.render(map(thread("JitThread", true), frames("j")), 15);
        assertTrue(out.contains("no thread named \"main\" was in the enumeration"));
        assertFalse("must not silently read as fifteen healthy threads",
                out.contains("=== main thread"));
    }

    @Test
    public void anEmptyEnumerationIsNotAnEmptyProcess() {
        String out = ThreadDump.render(new HashMap<Thread, StackTraceElement[]>(), 15);
        assertTrue(out.contains("no thread could be enumerated"));
        assertTrue(out.contains("proves nothing"));
        // A failed enumeration and an empty one are the same statement, and must render the same way
        // rather than one of them looking like a thread list that came out short.
        assertEquals(out, ThreadDump.render(null, 15));
    }

    @Test
    public void aThreadWithNoStackIsReportedAsHavingNone() {
        String out = ThreadDump.render(map(thread("main", false), (StackTraceElement[]) null), 15);
        assertTrue("a native block can hand back nothing, and a blank line would read as a healthy"
                + " thread doing nothing", out.contains("(no stack"));
    }

    @Test
    public void framesBeyondTheBudgetAreCountedNotDropped() {
        String out = ThreadDump.render(map(thread("main", false), frames("a", "b", "c")), 2);
        assertTrue(out.contains("... 1 more"));
    }

    // ------------------------------------------------------ the /proc half

    /** Writes a fake {@code /proc/self} tree and returns its root. */
    private static File proc(String selfStat, String taskPid, String wchan) throws Exception {
        File root = new File(System.getProperty("java.io.tmpdir"),
                "eo1-proc-" + System.nanoTime());
        File self = new File(root, "self");
        assertTrue(new File(self, "task").mkdirs());
        root.deleteOnExit();
        self.deleteOnExit();
        write(new File(self, "stat"), selfStat);
        if (taskPid != null) {
            File task = new File(new File(self, "task"), taskPid);
            assertTrue(task.mkdirs());
            task.deleteOnExit();
            if (wchan != null) {
                write(new File(task, "wchan"), wchan);
            }
        }
        // The argument is the <em>self</em> directory (what the product passes as /proc/self), not the
        // temp root that stands in for /proc.
        return self;
    }

    private static void write(File f, String content) throws Exception {
        f.deleteOnExit();
        FileWriter w = new FileWriter(f);
        try {
            w.write(content);
        } finally {
            w.close();
        }
    }

    @Test
    public void anUninterruptibleWaitIsNamedAsTheThingNoJavaStackCanShow() throws Exception {
        String line = ThreadDump.mainTaskLine(proc("900 (com.aphex3k.eo1) D 1 900", "900",
                "binder_transaction\n"));
        assertTrue(line, line.contains("state=D"));
        assertTrue(line, line.contains("UNINTERRUPTIBLE"));
        assertTrue(line, line.contains("wchan=binder_transaction"));
    }

    @Test
    public void anIdleLooperReadsAsASleepAndNotAsAWedge() throws Exception {
        String line = ThreadDump.mainTaskLine(proc("900 (com.aphex3k.eo1) S 1 900", "900", "0\n"));
        assertTrue(line, line.contains("state=S"));
        assertTrue(line, line.contains("idle looper"));
        assertFalse("the D clause belongs to a D state only — quoting it on every report is how a"
                + " line stops being evidence", line.contains("kernel call that has not returned"));
    }

    @Test
    public void aCommContainingASpaceDoesNotShiftTheStateField() throws Exception {
        // The reason the parse is positional-from-the-last-paren rather than split(" "): a process
        // named with a space would make field 3 the parent pid and report a healthy thread as an
        // unknown state, in the one place the report cannot afford to be wrong.
        String line = ThreadDump.mainTaskLine(proc("900 (eo1 name with spaces) D 1 900", "900", "0"));
        assertTrue(line, line.contains("pid=900"));
        assertTrue(line, line.contains("state=D"));
    }

    @Test
    public void aMissingTaskDirectoryStillReportsTheState() throws Exception {
        String line = ThreadDump.mainTaskLine(proc("900 (com.aphex3k.eo1) R 1 900", "900", null));
        assertTrue(line, line.contains("state=R"));
        assertTrue("the gap has to be named, not defaulted", line.contains("wchan=unavailable"));
    }

    @Test
    public void anUnreadableProcReportsWhichFileFailed() throws Exception {
        String line = ThreadDump.mainTaskLine(new File("/proc/definitely-not-here-404"));
        assertTrue(line, line.contains("unavailable"));
        assertTrue("availability without a reason is five diagnoses wearing one word",
                line.contains("definitely-not-here-404"));
    }

    @Test
    public void aNullProcDirIsRefusedPlainly() {
        String line = ThreadDump.mainTaskLine(null);
        assertTrue(line, line.contains("no /proc path was given"));
    }
}
