package dev.vertex.engine.profiler;

import io.papermc.paper.util.MCUtil;
import java.io.IOException;
import java.nio.file.Path;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

/** {@code /vprofiler}: the top of the latest report. {@code /vprofiler dump}: a .jfr of the last hour. */
public final class VertexProfilerCommand extends Command {

    private static final int LINES = 40;

    public VertexProfilerCommand() {
        super("vprofiler");
        this.setUsage("/vprofiler [dump]");
        this.setDescription("Shows what the server spends its time on.");
        this.setPermission("bukkit.command.tps");
    }

    @Override
    public boolean execute(final CommandSender sender, final String label, final String[] args) {
        final VertexProfiler profiler = VertexProfiler.get();
        if (profiler == null) {
            sender.sendMessage("The profiler is off. Set enabled=true in vertex/profiler/profiler.properties and restart.");
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("dump")) {
            MCUtil.ASYNC_EXECUTOR.execute(() -> {
                try {
                    final Path file = profiler.dumpRecording();
                    sender.sendMessage(file == null ? "Flight Recorder is off, so there is nothing to dump." : "Wrote " + file);
                } catch (IOException e) {
                    sender.sendMessage("Could not write the recording: " + e.getMessage());
                }
            });
            return true;
        }
        if (args.length != 0) {
            return false;
        }
        profiler.latestReport().lines().limit(LINES).forEach(sender::sendMessage);
        sender.sendMessage("Full report: " + profiler.directory().resolve("latest.txt"));
        return true;
    }
}
