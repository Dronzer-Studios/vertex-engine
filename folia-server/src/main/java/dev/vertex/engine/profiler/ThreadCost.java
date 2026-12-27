package dev.vertex.engine.profiler;

import java.lang.management.ManagementFactory;

/** CPU time and allocation of the calling thread. Zero where the JVM does not support it. */
final class ThreadCost {

    private static final com.sun.management.ThreadMXBean BEAN = bean();

    private ThreadCost() {
    }

    private static com.sun.management.ThreadMXBean bean() {
        if (!(ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean bean)) {
            return null;
        }
        if (!bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadAllocatedMemorySupported()) {
            return null;
        }
        bean.setThreadCpuTimeEnabled(true);
        bean.setThreadAllocatedMemoryEnabled(true);
        return bean;
    }

    static long cpuNanos() {
        return BEAN == null ? 0L : BEAN.getCurrentThreadCpuTime();
    }

    static long allocatedBytes() {
        return BEAN == null ? 0L : BEAN.getCurrentThreadAllocatedBytes();
    }
}
