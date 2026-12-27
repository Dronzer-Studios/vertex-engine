package dev.vertex.engine.profiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TickRecorderTest {

    private static final int A = 1001;
    private static final int B = 1002;
    private static final int C = 1003;

    private static int find(final TimerTree tree, final int timer) {
        for (int node = 0; node < tree.size; ++node) {
            if (tree.timer[node] == timer) {
                return node;
            }
        }
        return -1;
    }

    @Test
    void countsCallsUnderTheTimerThatWasOpen() {
        final TickRecorder recorder = new TickRecorder();
        recorder.beginTick();
        for (int i = 0; i < 3; ++i) {
            recorder.start(A);
            recorder.start(B);
            recorder.stop(B);
            recorder.stop(A);
        }
        assertTrue(recorder.endTick() >= 0L);
        final TimerTree tree = recorder.tree;
        assertEquals(3, tree.size);
        assertEquals(3L, tree.calls[find(tree, B)]);
        assertEquals(find(tree, A), tree.parent[find(tree, B)]);
        assertTrue(tree.nanos[find(tree, A)] >= tree.nanos[find(tree, B)]);
    }

    @Test
    void closesTimersAnExceptionLeftOpen() {
        final TickRecorder recorder = new TickRecorder();
        recorder.beginTick();
        recorder.start(A);
        recorder.start(B);
        recorder.stop(A); // B never stopped
        recorder.start(C);
        recorder.stop(C);
        recorder.stop(B); // too late, and must not close anything else
        recorder.endTick();
        assertEquals(0, recorder.tree.parent[find(recorder.tree, C)]);
        assertEquals(1L, recorder.tree.calls[0]);
    }

    @Test
    void survivesDeepRecursionAndManyTimers() {
        final TickRecorder recorder = new TickRecorder();
        recorder.beginTick();
        for (int i = 0; i < 200; ++i) {
            recorder.start(A);
        }
        for (int i = 0; i < 200; ++i) {
            recorder.stop(A);
        }
        for (int i = 0; i < 1000; ++i) {
            recorder.start(2000 + i);
            recorder.stop(2000 + i);
        }
        recorder.endTick();
        assertEquals(0, recorder.tree.parent[find(recorder.tree, 2999)]);
    }

    @Test
    void ignoresTimersOutsideATick() {
        final TickRecorder recorder = new TickRecorder();
        recorder.start(A);
        recorder.stop(A);
        assertEquals(-1L, recorder.endTick());
        assertEquals(0, recorder.tree.size);
    }

    @Test
    void mergeAddsMatchingPathsAndKeepsTheLongestCall() {
        final TimerTree first = new TimerTree();
        first.add(first.child(-1, A), 10L, 1L, 10L);
        first.add(first.child(0, B), 4L, 2L, 3L);
        final TimerTree second = new TimerTree();
        second.add(second.child(-1, A), 20L, 1L, 20L);
        second.add(second.child(0, C), 5L, 1L, 5L);
        second.add(second.child(0, B), 6L, 1L, 6L);
        first.merge(second);
        assertEquals(3, first.size);
        assertEquals(30L, first.nanos[0]);
        assertEquals(10L, first.nanos[find(first, B)]);
        assertEquals(3L, first.calls[find(first, B)]);
        assertEquals(6L, first.longest[find(first, B)]);
        assertEquals(15L, first.self()[0]);
    }
}
