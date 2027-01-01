package net.minecraft.world.level.redstone;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;

/**
 * The block states of a chunk as numbers, in memory a module can read. Each section is filled when it is first asked
 * for, and {@link LevelChunk#setBlockState} keeps it up to date.
 */
public final class VertexMirror {

    private static final ValueLayout.OfShort SHORT = ValueLayout.JAVA_SHORT;

    final LevelChunk chunk;
    /** The region that may have addresses of these sections. */
    @Nullable VertexCircuits owner;
    /** Goes with this. */
    private final Arena arena = Arena.ofAuto();
    private final @Nullable MemorySegment[] sections;

    VertexMirror(final LevelChunk chunk) {
        this.chunk = chunk;
        this.sections = new MemorySegment[chunk.getSectionsCount()];
    }

    long section(final int index) {
        MemorySegment section = this.sections[index];
        if (section == null) {
            section = this.arena.allocate(4096 * 2, 64);
            final LevelChunkSection from = this.chunk.getSection(index);
            for (int i = 0; i < 4096; i++) {
                section.setAtIndex(SHORT, i, (short) from.getBlockState(i & 15, i >> 8, i >> 4 & 15).vertex$id);
            }
            this.sections[index] = section;
        }
        return section.address();
    }

    public void changed(final BlockPos pos, final BlockState before, final BlockState after) {
        final int y = pos.getY();
        final MemorySegment section = this.sections[this.chunk.getSectionIndex(y)];
        if (section == null) {
            return;
        }
        section.setAtIndex(SHORT, (y & 15) << 8 | (pos.getZ() & 15) << 4 | pos.getX() & 15, (short) after.vertex$id);
        if (this.owner != null) {
            this.owner.changed(pos, before, after);
        }
    }

    /** What a comparator gives has changed. */
    public void output(final BlockPos pos, final BlockState state, final int output) {
        if (this.owner != null) {
            this.owner.output(pos, state, output);
        }
    }

    /** The chunk goes. */
    public void drop() {
        if (this.owner != null) {
            this.owner.drop(this);
        }
    }
}
