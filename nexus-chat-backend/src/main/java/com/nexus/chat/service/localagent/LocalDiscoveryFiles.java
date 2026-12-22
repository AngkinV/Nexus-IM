package com.nexus.chat.service.localagent;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;

/** Only the fixed, same-OS-user Nexus metadata directory. Never opens Claude settings/history. */
@Component
@Profile("!public & !funnel")
public class LocalDiscoveryFiles {
    private static final Set<PosixFilePermission> FILE_MODE = PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> DIR_MODE = PosixFilePermissions.fromString("rwx------");
    private final Path home;
    private final Path root;
    private final String osUser;

    public LocalDiscoveryFiles() {
        this(Path.of(System.getProperty("user.home")), ProcessHandle.current().info().user().orElse(""));
    }

    LocalDiscoveryFiles(Path home, String osUser) {
        this.home = home.toAbsolutePath().normalize();
        this.root = this.home.resolve(".nexus/local-agent-discovery");
        this.osUser = osUser;
    }

    public synchronized void prepare() throws IOException {
        checkParents(home);
        checkDirectory(home, false);
        directory(home.resolve(".nexus"));
        directory(root);
        directory(root.resolve("claude"));
        directory(root.resolve("claude/sessions"));
    }

    public Path path(String relative) throws IOException {
        if (relative == null || !relative.matches("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*")
                || java.util.Arrays.stream(relative.split("/")).anyMatch(p -> p.equals(".") || p.equals(".."))) {
            throw new IOException("Unsafe metadata path");
        }
        Path file = root.resolve(relative).normalize();
        if (!file.startsWith(root)) throw new IOException("Unsafe metadata path");
        checkParents(file.getParent());
        checkDirectory(root, true);
        if (Files.isSymbolicLink(file)) throw new IOException("Unsafe metadata path");
        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) checkDirectory(file, true);
        return file;
    }

    public byte[] read(String relative, int maxBytes) throws IOException {
        Path file = path(relative);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        BasicFileAttributes before = checkFile(file, maxBytes);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            BasicFileAttributes after = checkFile(file, maxBytes);
            if (!java.util.Objects.equals(before.fileKey(), after.fileKey()) || before.size() != after.size()) {
                throw new IOException("Metadata changed");
            }
            ByteBuffer buffer = ByteBuffer.allocate(maxBytes + 1);
            while (buffer.hasRemaining() && channel.read(buffer) != -1) { }
            if (buffer.position() > maxBytes) throw new IOException("Metadata limit");
            return java.util.Arrays.copyOf(buffer.array(), buffer.position());
        }
    }

    public synchronized void write(String relative, byte[] bytes) throws IOException {
        if (bytes.length > 16384) throw new IOException("Metadata limit");
        Path file = path(relative);
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) checkFile(file, 16384);
        Path temp = file.getParent().resolve(".nexus-" + UUID.randomUUID() + ".tmp");
        try {
            Files.createFile(temp, PosixFilePermissions.asFileAttribute(FILE_MODE));
            try (FileChannel out = FileChannel.open(temp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) out.write(buffer);
                out.force(true);
            }
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) checkFile(file, 16384);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void directory(Path dir) throws IOException {
        try { Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(DIR_MODE)); }
        catch (FileAlreadyExistsException ignored) { }
        checkDirectory(dir, true);
    }

    private void checkParents(Path dir) throws IOException {
        for (Path p = dir; p != null; p = p.getParent()) {
            BasicFileAttributes s = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!s.isDirectory() || s.isSymbolicLink()) throw new IOException("Unsafe metadata directory");
        }
    }

    private void checkDirectory(Path dir, boolean privateDir) throws IOException {
        BasicFileAttributes s = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Set<PosixFilePermission> mode = Files.getPosixFilePermissions(dir, LinkOption.NOFOLLOW_LINKS);
        if (!s.isDirectory() || s.isSymbolicLink() || osUser.isBlank()
                || !Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS).getName().equals(osUser)
                || mode.contains(PosixFilePermission.GROUP_WRITE) || mode.contains(PosixFilePermission.OTHERS_WRITE)
                || (privateDir && mode.stream().anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_")))) {
            throw new IOException("Unsafe metadata directory");
        }
    }

    private BasicFileAttributes checkFile(Path file, int maxBytes) throws IOException {
        BasicFileAttributes s = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Set<PosixFilePermission> mode = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
        Object links = Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
        if (!s.isRegularFile() || s.isSymbolicLink() || s.size() > maxBytes
                || !Files.getOwner(file, LinkOption.NOFOLLOW_LINKS).getName().equals(osUser)
                || !(links instanceof Number n) || n.intValue() != 1
                || mode.stream().anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"))) {
            throw new IOException("Unsafe metadata file");
        }
        return s;
    }
}
