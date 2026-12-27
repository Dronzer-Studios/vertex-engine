package dev.vertex.engine.api;

/**
 * Lets a module put its own stages into the engine's profiler report.
 *
 * <pre>{@code
 * long begun = Profiling.begin();
 * fillNoise();
 * Profiling.end(begun, "oxide", "noise fill");
 * }</pre>
 *
 * <p>Safe from any thread. While the profiler is off, {@link #begin()} returns 0 and
 * {@link #end} returns at once, so calls can stay in shipped code.
 */
public final class Profiling {

    /** Implemented by the engine. */
    public interface Sink {
        void record(String module, String stage, long nanos);
    }

    private static volatile Sink sink;

    private Profiling() {
    }

    public static long begin() {
        return sink == null ? 0L : System.nanoTime();
    }

    public static void end(final long begun, final String module, final String stage) {
        if (begun != 0L) {
            record(module, stage, System.nanoTime() - begun);
        }
    }

    /** For time measured elsewhere, such as inside native code. */
    public static void record(final String module, final String stage, final long nanos) {
        final Sink to = sink;
        if (to != null) {
            to.record(module, stage, nanos);
        }
    }

    /** Called by the engine. Not for modules to call. */
    public static void install(final Sink to) {
        sink = to;
    }
}
