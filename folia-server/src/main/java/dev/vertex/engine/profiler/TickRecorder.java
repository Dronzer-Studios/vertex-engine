package dev.vertex.engine.profiler;

import ca.spottedleaf.leafprofiler.LProfilerRegistry;

/**
 * The timer tree of the tick one thread is running right now.
 *
 * <p>One per tick thread and touched only by it, so nothing here is synchronised, and its storage
 * is reused: once a thread has seen its usual set of timers, recording allocates nothing.
 */
public final class TickRecorder {

    private static final int MAX_DEPTH = 64;

    final TimerTree tree = new TimerTree();

    private final int[] stack = new int[MAX_DEPTH];
    private final long[] startedAt = new long[MAX_DEPTH];
    private int depth;
    /** Timers nested past {@link #MAX_DEPTH}: counted so their stops are not taken for others'. */
    private int overflow;

    private long wallStart;
    private long cpuStart;
    private long allocatedStart;
    private long gcStart;
    private boolean ticking;

    public boolean isTicking() {
        return this.ticking;
    }

    void beginTick() {
        this.tree.clear();
        this.depth = 0;
        this.overflow = 0;
        this.ticking = true;
        this.gcStart = GcClock.pausedMillis();
        this.cpuStart = ThreadCost.cpuNanos();
        this.allocatedStart = ThreadCost.allocatedBytes();
        this.wallStart = System.nanoTime();
        this.push(LProfilerRegistry.TICK, this.wallStart);
    }

    /** Ends the tick; returns its wall time, or -1 when no tick was open. */
    long endTick() {
        if (!this.ticking) {
            return -1L;
        }
        final long now = System.nanoTime();
        while (this.depth > 0) {
            this.pop(now);
        }
        this.ticking = false;
        return now - this.wallStart;
    }

    long cpuNanos() {
        return ThreadCost.cpuNanos() - this.cpuStart;
    }

    long gcMillis() {
        return GcClock.pausedMillis() - this.gcStart;
    }

    long allocatedBytes() {
        return ThreadCost.allocatedBytes() - this.allocatedStart;
    }

    public void start(final int timerId) {
        if (!this.ticking || timerId < 0) {
            return;
        }
        if (this.depth == MAX_DEPTH) {
            ++this.overflow;
            return;
        }
        this.push(timerId, System.nanoTime());
    }

    public void stop(final int timerId) {
        if (!this.ticking || timerId < 0) {
            return;
        }
        if (this.overflow > 0) {
            --this.overflow;
            return;
        }
        // An exception can unwind past a timer that has no finally. Close down to the one being
        // stopped instead of charging the rest of the tick to whichever was left open.
        int at = this.depth - 1;
        while (at > 0 && this.tree.timer[this.stack[at]] != timerId) {
            --at;
        }
        if (at <= 0) {
            return;
        }
        final long now = System.nanoTime();
        while (this.depth > at) {
            this.pop(now);
        }
    }

    private void push(final int timerId, final long now) {
        final int under = this.depth == 0 ? -1 : this.stack[this.depth - 1];
        this.stack[this.depth] = this.tree.child(under, timerId);
        this.startedAt[this.depth++] = now;
    }

    private void pop(final long now) {
        final int node = this.stack[--this.depth];
        final long elapsed = now - this.startedAt[this.depth];
        this.tree.add(node, elapsed, 1L, elapsed);
    }
}
