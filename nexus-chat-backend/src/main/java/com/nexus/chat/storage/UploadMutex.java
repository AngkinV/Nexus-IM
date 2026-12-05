package com.nexus.chat.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Cross-process exclusion. Lock inodes are deliberately never unlinked. A crash
 * releases the OS lock; persisted ownership remains in FileUpload, not directory mtime. */
public final class UploadMutex implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;
    private UploadMutex(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }
    public static UploadMutex acquire(UploadStorage storage, String id) throws IOException {
        return acquire(storage.resolve("upload-locks"), id);
    }
    /** Stable coordination directory; callers must never unlink its lock inodes. */
    public static UploadMutex acquire(Path directory, String id) throws IOException {
        if (id == null || !id.matches("[A-Za-z0-9-]{1,64}")) throw new IOException("Invalid upload lock id");
        Files.createDirectories(directory);
        FileChannel channel = FileChannel.open(directory.resolve(id + ".lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) throw new IOException("Upload is active");
            return new UploadMutex(channel, lock);
        } catch (IOException | OverlappingFileLockException e) {
            channel.close();
            throw new IOException("Upload is active or lock unavailable", e);
        }
    }
    @Override public void close() throws IOException {
        try { lock.release(); } finally { channel.close(); }
    }
}
