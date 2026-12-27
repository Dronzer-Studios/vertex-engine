package dev.vertex.engine.profiler;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

/** An hourly gzip file of JSON lines. Used by the writer thread only. */
final class ProfilerLog implements AutoCloseable {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final Path directory;
    private final long maxBytes;
    private BufferedWriter out;
    private int hour = -1;

    ProfilerLog(final Path directory, final long maxBytes) throws IOException {
        this.directory = Files.createDirectories(directory);
        this.maxBytes = maxBytes;
    }

    void line(final String json) throws IOException {
        final LocalDateTime now = LocalDateTime.now();
        if (this.out == null || now.getHour() != this.hour) {
            this.close();
            this.prune();
            this.hour = now.getHour();
            // syncFlush, so what flush() pushes out is readable even if the server is then killed.
            this.out = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(
                    Files.newOutputStream(this.directory.resolve("ticks-" + STAMP.format(now) + ".jsonl.gz")),
                    1 << 16, true), StandardCharsets.UTF_8), 1 << 16);
        }
        this.out.write(json);
        this.out.write('\n');
    }

    void flush() throws IOException {
        if (this.out != null) {
            this.out.flush();
        }
    }

    private void prune() throws IOException {
        final List<Path> oldestFirst;
        try (Stream<Path> files = Files.list(this.directory)) {
            oldestFirst = files.filter(file -> file.getFileName().toString().startsWith("ticks-")).sorted().toList();
        }
        long total = 0L;
        for (final Path file : oldestFirst) {
            total += Files.size(file);
        }
        for (final Path file : oldestFirst) {
            if (total <= this.maxBytes) {
                return;
            }
            total -= Files.size(file);
            Files.delete(file);
        }
    }

    @Override
    public void close() throws IOException {
        if (this.out != null) {
            this.out.close();
            this.out = null;
        }
    }
}
