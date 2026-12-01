package me.cortex.nvidium.util;

import me.cortex.nvidium.Nvidium;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import me.cortex.nvidium.gl.GlFence;
import me.cortex.nvidium.gl.RenderDevice;
import me.cortex.nvidium.gl.buffers.Buffer;
import me.cortex.nvidium.gl.buffers.PersistentClientMappedBuffer;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedList;
import java.util.List;

import static me.cortex.nvidium.util.SegmentedManager.SIZE_LIMIT;
import static org.lwjgl.opengl.ARBDirectStateAccess.glCopyNamedBufferSubData;
import static org.lwjgl.opengl.ARBDirectStateAccess.glFlushMappedNamedBufferRange;
import static org.lwjgl.opengl.ARBMapBufferRange.*;
import static org.lwjgl.opengl.GL11.glFinish;
import static org.lwjgl.opengl.GL11.glGetError;
import static org.lwjgl.opengl.GL42.glMemoryBarrier;
import static org.lwjgl.opengl.GL42C.GL_BUFFER_UPDATE_BARRIER_BIT;
import static org.lwjgl.opengl.GL44.GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT;

public class UploadingBufferStream {
    private final SegmentedManager allocationArena = new SegmentedManager();
    private final PersistentClientMappedBuffer uploadBuffer;

    private final Deque<UploadFrame> frames = new ArrayDeque<>();
    private final LongArrayList thisFrameAllocations = new LongArrayList();
    private final Deque<UploadData> uploadList = new ArrayDeque<>();
    private final LongArrayList flushList = new LongArrayList();

    public UploadingBufferStream(RenderDevice device, long size) {
        this.allocationArena.setLimit(size);
        this.uploadBuffer = device.createClientMappedBuffer(size);
        TickableManager.register(this);
    }

    private long caddr = -1;
    private long offset = 0;
    public long upload(Buffer buffer, long destOffset, long size) {
        //Upstream a4df472 bounds checks, but log once and hand back a scratch area instead of throwing on the render
        // thread: the caller's write lands nowhere and no copy is queued.
        long targetSize = buffer.getSize();
        if (size <= 0 || size > Integer.MAX_VALUE || destOffset < 0 || (targetSize >= 0 && destOffset + size > targetSize)) {
            if (size != 0 && !loggedBadUpload) {
                loggedBadUpload = true;
                Nvidium.LOGGER.error("LeatherJacket: skipped an out-of-bounds GPU upload (offset " + destOffset + ", size " + size
                        + ", buffer " + targetSize + " B)", new Throwable());
            }
            return scratch(size);
        }

        long addr;
        if (this.caddr == -1 || !this.allocationArena.expand(this.caddr, (int) size)) {
            this.caddr = this.allocationArena.alloc((int) size);//TODO: replace with allocFromLargest
            //If the upload stream is full, flush it and empty it
            if (this.caddr == SIZE_LIMIT) {
                this.commit();
                int attempts = 10;
                while (--attempts != 0 && this.caddr == SIZE_LIMIT) {
                    glFinish();
                    this.tick();
                    this.caddr = this.allocationArena.alloc((int) size);
                }
                if (this.caddr == SIZE_LIMIT) {
                    this.caddr = -1;
                    this.offset = 0;
                    if (!loggedBadUpload) {
                        loggedBadUpload = true;
                        Nvidium.LOGGER.error("LeatherJacket: could not fit a " + size + " B GPU upload in the upload stream even after a forced flush, skipped it");
                    }
                    return scratch(size);
                }
            }
            this.flushList.add(this.caddr);
            this.offset = size;
            addr = this.caddr;
        } else {//Could expand the allocation so just update it
            addr = this.caddr + this.offset;
            this.offset += size;
        }

        if (addr + size > this.uploadBuffer.size) {
            throw new IllegalStateException("upload stream overrun");
        }

        this.uploadList.add(new UploadData(buffer, addr, destOffset, size));

        return this.uploadBuffer.addr + addr;
    }


    public void commit() {
        //Nothing staged: skip the flushes, copies and both barriers (perf plan 3.2). Every upload() adds to
        // uploadList (and a fresh allocation to flushList), so with both empty there is nothing for the barriers
        // to order. Downloads still get a CLIENT_MAPPED barrier from the main frame's commit, which always carries
        // the scene uniform upload.
        if (this.uploadList.isEmpty() && this.flushList.isEmpty()) {
            this.caddr = -1;
            this.offset = 0;
            return;
        }
        //First flush all the allocations and enqueue them to be freed
        {
            for (long alloc : flushList) {
                glFlushMappedNamedBufferRange(this.uploadBuffer.getId(), alloc, this.allocationArena.getSize(alloc));
                this.thisFrameAllocations.add(alloc);
            }
            this.flushList.clear();
        }
        glMemoryBarrier(GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT);
        //Execute all the copies
        for (var entry : this.uploadList) {
            glCopyNamedBufferSubData(this.uploadBuffer.getId(), entry.target.getId(), entry.uploadOffset, entry.targetOffset, entry.size);
        }
        this.uploadList.clear();

        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);

        this.caddr = -1;
        this.offset = 0;
    }

    public void tick() {
        this.commit();
        if (!this.thisFrameAllocations.isEmpty()) {
            this.frames.add(new UploadFrame(new GlFence(), new LongArrayList(this.thisFrameAllocations)));
            this.thisFrameAllocations.clear();
        }

        while (!this.frames.isEmpty()) {
            //Since the ordering of frames is the ordering of the gl commands if we encounter an unsignaled fence
            // all the other fences should also be unsignaled
            if (!this.frames.peek().fence.signaled()) {
                break;
            }
            //Release all the allocations from the frame
            var frame = this.frames.pop();
            frame.allocations.forEach(allocationArena::free);
            frame.fence.free();
        }
    }

    private boolean loggedBadUpload;
    private long scratchAddr;
    private long scratchSize;

    private long scratch(long size) {
        long need = Math.max(16, Math.min(size, Integer.MAX_VALUE));
        if (need > scratchSize) {
            if (scratchAddr != 0) org.lwjgl.system.MemoryUtil.nmemFree(scratchAddr);
            scratchAddr = org.lwjgl.system.MemoryUtil.nmemAlloc(need);
            scratchSize = need;
        }
        return scratchAddr;
    }

    public void delete() {
        if (scratchAddr != 0) {
            org.lwjgl.system.MemoryUtil.nmemFree(scratchAddr);
            scratchAddr = 0;
            scratchSize = 0;
        }
        TickableManager.remove(this);
        this.uploadBuffer.delete();
        this.frames.forEach(frame->frame.fence.free());
    }

    private record UploadFrame(GlFence fence, LongArrayList allocations) {}
    private record UploadData(Buffer target, long uploadOffset, long targetOffset, long size) {}

}
