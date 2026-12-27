package dev.vertex.engine.profiler;

import java.util.Arrays;

/** Timers by call path, in parallel arrays. A parent always has a lower index than its children. */
final class TimerTree {

    int size;
    int[] timer = new int[256];
    int[] parent = new int[256];
    long[] nanos = new long[256];
    long[] calls = new long[256];
    /** Longest single call, which is what separates one 80ms packet from 800 cheap ones. */
    long[] longest = new long[256];
    private int[] firstChild = new int[256];
    private int[] nextSibling = new int[256];

    void clear() {
        this.size = 0;
    }

    void add(final int node, final long elapsed, final long count, final long longestCall) {
        this.nanos[node] += elapsed;
        this.calls[node] += count;
        if (longestCall > this.longest[node]) {
            this.longest[node] = longestCall;
        }
    }

    /** Adds every path of {@code from} to this tree. */
    void merge(final TimerTree from) {
        final int[] here = new int[from.size];
        for (int node = 0; node < from.size; ++node) {
            here[node] = this.child(from.parent[node] < 0 ? -1 : here[from.parent[node]], from.timer[node]);
            this.add(here[node], from.nanos[node], from.calls[node], from.longest[node]);
        }
    }

    TimerTree copy() {
        final TimerTree copy = new TimerTree();
        copy.merge(this);
        return copy;
    }

    /** Time in {@code node} that none of its children account for. */
    long[] self() {
        final long[] self = Arrays.copyOf(this.nanos, this.size);
        for (int node = 0; node < this.size; ++node) {
            if (this.parent[node] >= 0) {
                self[this.parent[node]] -= this.nanos[node];
            }
        }
        return self;
    }

    int child(final int under, final int timerId) {
        if (under < 0 && this.size > 0) {
            return 0; // one root: the tick itself
        }
        int last = -1;
        if (under >= 0) {
            for (int node = this.firstChild[under]; node >= 0; node = this.nextSibling[node]) {
                if (this.timer[node] == timerId) {
                    return node;
                }
                last = node;
            }
        }
        if (this.size == this.timer.length) {
            this.grow();
        }
        final int node = this.size++;
        this.timer[node] = timerId;
        this.parent[node] = under;
        this.nanos[node] = 0L;
        this.calls[node] = 0L;
        this.longest[node] = 0L;
        this.firstChild[node] = -1;
        this.nextSibling[node] = -1;
        if (last >= 0) {
            this.nextSibling[last] = node;
        } else if (under >= 0) {
            this.firstChild[under] = node;
        }
        return node;
    }

    private void grow() {
        final int to = this.timer.length * 2;
        this.timer = Arrays.copyOf(this.timer, to);
        this.parent = Arrays.copyOf(this.parent, to);
        this.nanos = Arrays.copyOf(this.nanos, to);
        this.calls = Arrays.copyOf(this.calls, to);
        this.longest = Arrays.copyOf(this.longest, to);
        this.firstChild = Arrays.copyOf(this.firstChild, to);
        this.nextSibling = Arrays.copyOf(this.nextSibling, to);
    }
}
