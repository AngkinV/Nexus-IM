package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.NativeProcessMetadata;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.security.MessageDigest;
import java.security.GeneralSecurityException;

/** Only the fixed, same-OS-user Nexus metadata directory. Never opens Claude settings/history. */
@Component
@Profile("!public & !funnel")
public class LocalDiscoveryFiles {
    private static final Set<PosixFilePermission> FILE_MODE = PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> DIR_MODE = PosixFilePermissions.fromString("rwx------");
    private final Path home;
    private final Path root;
    private final String osUser;
    private final ObjectMapper mapper;

    @Autowired
    public LocalDiscoveryFiles(ObjectMapper mapper) {
        this(Path.of(System.getProperty("user.home")), ProcessHandle.current().info().user().orElse(""), mapper);
    }

    LocalDiscoveryFiles(Path home, String osUser) {
        this(home, osUser, new ObjectMapper());
    }

    private LocalDiscoveryFiles(Path home, String osUser, ObjectMapper mapper) {
        this.home = home.toAbsolutePath().normalize();
        this.root = this.home.resolve(".nexus/local-agent-discovery");
        this.osUser = osUser;
        this.mapper = mapper;
    }

    public synchronized void prepare() throws IOException {
        checkParents(home);
        checkDirectory(home, false);
        directory(home.resolve(".nexus"));
        directory(root);
        directory(root.resolve("claude"));
        directory(root.resolve("claude/sessions"));
        directory(root.resolve("pi"));
        directory(root.resolve("pi/sessions"));
        directory(root.resolve("codex"));
        directory(root.resolve("codex/sessions"));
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

    /** Invoked only for PIDs in an authorized product registry, never for a global process inventory. */
    public Optional<NativeProcessMetadata> inspectProcess(long pid) {
        try {
            byte[] manifestBytes = read("native/local-terminal-metadata.json", 16384);
            byte[] binary = read("native/local-terminal-metadata", 1048576);
            if (manifestBytes == null || binary == null) return Optional.empty();
            JsonNode manifest = mapper.readTree(manifestBytes);
            if (!manifest.isObject() || manifest.size() != 3 || !manifest.path("version").isIntegralNumber() ||
                    manifest.path("version").intValue() != 1 || !manifest.path("sourceHash").asText().matches("[a-f0-9]{64}") ||
                    !manifest.path("binaryHash").asText().equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(binary)))) {
                return Optional.empty();
            }
            Path executable = path("native/local-terminal-metadata");
            if (!Files.isExecutable(executable)) return Optional.empty();
            ProcessBuilder builder = new ProcessBuilder(executable.toString(), "metadata", Long.toString(pid))
                    .redirectError(ProcessBuilder.Redirect.DISCARD).directory(root.toFile());
            builder.environment().clear();
            builder.environment().put("PATH", "/usr/bin:/bin");
            Process helper = builder.start();
            try {
                helper.getOutputStream().close();
                if (!helper.waitFor(2, TimeUnit.SECONDS) || helper.exitValue() != 0) return Optional.empty();
                byte[] output = helper.getInputStream().readNBytes(4097);
                if (output.length > 4096) return Optional.empty();
                JsonNode row = mapper.readTree(output);
                Set<String> fields = new HashSet<>();
                if (row == null || !row.isObject()) return Optional.empty();
                row.fieldNames().forEachRemaining(fields::add);
                if (!fields.equals(Set.of("pid", "parentPid", "uid", "startEpochSeconds", "startNanos", "executable", "executablePath")) ||
                        !Set.of("pid", "parentPid", "uid", "startEpochSeconds", "startNanos").stream()
                                .allMatch(field -> row.path(field).isIntegralNumber() && row.path(field).canConvertToLong()) ||
                        row.path("pid").longValue() != pid || row.path("parentPid").longValue() <= 0 ||
                        row.path("uid").longValue() < 0 || row.path("startEpochSeconds").longValue() <= 0 || row.path("startNanos").longValue() < 0 ||
                        row.path("startNanos").longValue() >= 1_000_000_000L || row.path("startNanos").longValue() % 1000 != 0 ||
                        !row.path("executable").isTextual() || row.path("executable").asText().isBlank() || row.path("executable").asText().length() > 255 ||
                        !row.path("executablePath").isTextual() || !row.path("executablePath").asText().startsWith("/") ||
                        row.path("executablePath").asText().length() > 4096 ||
                        row.path("executablePath").asText().chars().anyMatch(character -> character < 0x20 || character == 0x7f)) return Optional.empty();
                return Optional.of(new NativeProcessMetadata(pid, row.path("uid").longValue(), row.path("startEpochSeconds").longValue(),
                        row.path("startNanos").longValue(), row.path("executable").asText(), row.path("executablePath").asText()));
            } finally {
                helper.destroyForcibly();
                helper.getInputStream().close();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (IOException | GeneralSecurityException unavailable) {
            return Optional.empty();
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
