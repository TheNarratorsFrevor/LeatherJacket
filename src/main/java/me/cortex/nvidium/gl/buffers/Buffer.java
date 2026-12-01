package me.cortex.nvidium.gl.buffers;

import me.cortex.nvidium.gl.IResource;

public interface Buffer extends IResource {
    int getId();

    /** Size in bytes, or -1 if unknown (bounds checks in UploadingBufferStream are skipped then). */
    default long getSize() {
        return -1;
    }
}
