package dev.vertex.engine;

import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.slf4j.Logger;

/**
 * Lets other threads take part in a region's tick. The region's own thread always takes part as well
 * and goes on only once all have left, so nothing of the region changes behind their backs.
 */
final class VertexShare {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MOST_HELPERS = Math.max(0, Runtime.getRuntime().availableProcessors() - 1);
    private static final int CLOSED = 1 << 30;
    private static final LinkedBlockingQueue<Job> JOBS = new LinkedBlockingQueue<>();
    private static int helpers;

    private VertexShare() {
    }

    /** Runs on each thread that takes part, and hands the parts out among them itself. */
    interface Work {
        void work(boolean helper);
    }

    static void run(final RegionizedWorldData data, final int wanted, final Work work) {
        final int count = Math.min(wanted, MOST_HELPERS);
        final Job job = new Job(data, work);
        if (count > 0) {
            startHelpers(count);
            for (int i = 0; i < count; i++) {
                JOBS.add(job);
            }
        }
        try {
            work.work(false);
        } finally {
            job.close();
        }
        if (job.failure != null) {
            throw new IllegalStateException("A helper of this region failed", job.failure);
        }
    }

    private static synchronized void startHelpers(final int wanted) {
        while (helpers < wanted) {
            final Thread thread = TickRegionScheduler.vertex$helper(() -> {
                while (true) {
                    try {
                        JOBS.take().help();
                    } catch (final Throwable e) {
                        LOGGER.error("[VertexEngine] a region helper failed", e);
                    }
                }
            }, "Vertex region helper #" + helpers++);
            thread.setDaemon(true);
            thread.start();
        }
    }

    private static final class Job {

        private final RegionizedWorldData data;
        private final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region;
        private final Work work;
        private final AtomicInteger inside = new AtomicInteger();
        private volatile Thread waiting;
        private volatile Throwable failure;

        private Job(final RegionizedWorldData data, final Work work) {
            this.data = data;
            this.region = TickRegionScheduler.getCurrentRegion();
            this.work = work;
        }

        private void help() {
            for (int now; ; ) {
                now = this.inside.get();
                if ((now & CLOSED) != 0) {
                    return;
                }
                if (this.inside.compareAndSet(now, now + 1)) {
                    break;
                }
            }
            try {
                TickRegionScheduler.vertex$lend(this.region, this.data);
                this.work.work(true);
            } catch (final Throwable e) {
                this.failure = e;
            } finally {
                TickRegionScheduler.vertex$lend(null, null);
                if (this.inside.decrementAndGet() == CLOSED) {
                    LockSupport.unpark(this.waiting);
                }
            }
        }

        /** Lets no more helpers in and returns once the others have left. */
        private void close() {
            this.waiting = Thread.currentThread();
            if (this.inside.getAndAdd(CLOSED) != 0) {
                for (int spins = 0; this.inside.get() != CLOSED; spins++) {
                    if (spins < 2000) {
                        Thread.onSpinWait();
                    } else {
                        LockSupport.parkNanos(this, 100_000L);
                    }
                }
            }
        }
    }
}
