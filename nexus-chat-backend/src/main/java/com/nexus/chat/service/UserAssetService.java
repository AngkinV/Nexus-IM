package com.nexus.chat.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/**
 * The authenticated user's model, motion and portrait library. Files and metadata live on
 * the server, outside the frontend's public/build directories. Built-in models
 * and motions are read-only; portraits are private uploads. Legacy shared uploads
 * with no trustworthy owner are not claimed.
 * File ids are stable across display-name edits, so renaming cannot break roles.
 */
@Service
@RequiredArgsConstructor
public class UserAssetService {
    private final ObjectMapper mapper;
    @org.springframework.beans.factory.annotation.Autowired
    private UserAssetLifecycle lifecycle;
    @org.springframework.beans.factory.annotation.Autowired
    private PublicStorageBaseline storageBaseline;
    @Value("${nexus.quota.enabled:false}") private boolean quotaEnabled;
    @Value("${nexus.quota.storage-roots:uploads,storage}") private List<String> quotaRoots;
    @Value("${companion.assets.user-dir:storage/companion-user-assets}")
    private String rootDir;
    @Value("${companion.assets.models-dir:../nexus-chat-frontend/public/models}")
    private String builtInModelsDir;
    @Value("${companion.assets.builtin-models:SpringSnow.vrm,YuukaPajamas6th103.vrm,default.vrm}")
    private String builtInModelNames;
    @Value("${companion.assets.motions-config:../nexus-chat-frontend/public/motions/motions.json}")
    private String builtInMotionsConfig;

    /** How a model of an account's own library is referenced, e.g. by a role that wears it. */
    public static final String MODEL_URL_PREFIX = "/api/companion/user-assets/file/model/";
    /** The same, for a 2D portrait of this account's own library. */
    public static final String PORTRAIT_URL_PREFIX = "/api/companion/user-assets/file/portrait/";
    /** 400: the requested portrait is not a private image this account currently holds. */
    public static final String PORTRAIT_NOT_FOUND = "portrait_not_found";

    /** The id inside a reference to a model of this library, or null when the reference is not one. */
    public static String ownModelId(String url) {
        if (url == null) return null;
        String trimmed = url.trim();
        return trimmed.startsWith(MODEL_URL_PREFIX) ? trimmed.substring(MODEL_URL_PREFIX.length()) : null;
    }

    /** The id inside a reference to a portrait of this library, or null when the reference is not one. */
    public static String ownPortraitId(String url) {
        if (url == null) return null;
        String trimmed = url.trim();
        return trimmed.startsWith(PORTRAIT_URL_PREFIX) ? trimmed.substring(PORTRAIT_URL_PREFIX.length()) : null;
    }

    private static final long MAX_BYTES = 64L * 1024 * 1024;
    /** A portrait is a picture: far smaller than a model, so a runaway upload is refused early. */
    private static final long MAX_PORTRAIT_BYTES = 8L * 1024 * 1024;
    /**
     * The portrait formats this library accepts. SVG is deliberately absent: an
     * SVG is a scriptable document, and these files are served from the app's own
     * origin to whoever is signed in.
     */
    private static final Map<String, String> PORTRAIT_TYPES = Map.of(
            ".png", "image/png", ".jpg", "image/jpeg", ".jpeg", "image/jpeg", ".webp", "image/webp");
    // A fixed stripe array avoids retaining one lock forever for every user id.
    private static final Object[] locks = java.util.stream.IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();
    private Object lock(Long owner) { return locks[Math.floorMod(owner.hashCode(), locks.length)]; }

    private Path directory(Long owner) throws IOException {
        if (owner == null || owner <= 0) throw new IOException("Invalid asset owner");
        Path root = Paths.get(rootDir).toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root)) throw new IOException("Invalid asset root");
        Files.createDirectories(root);
        Path dir = root.resolve(owner.toString());
        if (Files.isSymbolicLink(dir)) throw new IOException("Invalid asset directory");
        Files.createDirectories(dir);
        return dir;
    }
    private List<Map<String, Object>> read(Long owner) throws IOException {
        Path manifest = directory(owner).resolve("library.json");
        if (Files.isSymbolicLink(manifest)) throw new IOException("Invalid asset manifest");
        if (Files.notExists(manifest, LinkOption.NOFOLLOW_LINKS)) return new ArrayList<>();
        return new ArrayList<>(mapper.readValue(manifest.toFile(), new TypeReference<List<Map<String, Object>>>() {}));
    }
    private java.nio.channels.FileChannel ownerChannel(Long owner) throws IOException {
        Path path = directory(owner).resolve(".owner.lock");
        return java.nio.channels.FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }
    private long measured(Path dir) throws IOException {
        long bytes = 0;
        try (var paths = Files.walk(dir)) {
            for (Path path : paths.toList()) {
                if (Files.isSymbolicLink(path)) throw new IOException("Unsafe asset accounting path");
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) bytes = Math.addExact(bytes, Files.size(path));
                else if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unknown asset accounting path");
            }
        }
        return bytes;
    }
    private long baseline() throws IOException {
        return quotaEnabled ? storageBaseline.measure() : 0;
    }
    private Path mapped(Path dir, Object relative) throws IOException {
        if (!(relative instanceof String name) || !name.matches("[a-zA-Z0-9._-]{1,100}") || name.equals(".") || name.equals(".."))
            throw new IOException("Unsafe pending asset mapping");
        Path path = dir.resolve(name).normalize();
        if (!dir.equals(path.getParent()) || Files.isSymbolicLink(path)) throw new IOException("Unsafe pending asset mapping");
        return path;
    }
    /** Only durable pending mappings may nominate cleanup targets; never scan-delete the library. */
    private void recoverPending(Long owner, Path dir) throws IOException {
        List<Map<String, Object>> entries = read(owner); // unreadable/unknown manifest => do nothing destructive
        Set<Object> referenced = new HashSet<>();
        for (var entry : entries) {
            if (!(entry.get("storedName") instanceof String)) throw new IOException("Unknown manifest ownership");
            referenced.add(entry.get("storedName"));
        }
        for (var row : lifecycle.pending(owner)) {
            Path target = mapped(dir, row.get("target_relative"));
            Path temporary = mapped(dir, row.get("temp_relative"));
            if (!temporary.getFileName().toString().matches("\\.library-[a-zA-Z0-9-]+\\.json")
                    || !("library.json".equals(target.getFileName().toString())
                    || target.getFileName().toString().matches("[a-f0-9-]{36}\\.(vrm|fbx|png|jpg|jpeg|webp)")))
                throw new IOException("Invalid pending artifact role");
            if (!referenced.contains(temporary.getFileName().toString())) {
                Files.deleteIfExists(temporary);
                if (!Files.notExists(temporary, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Pending temporary deletion unknown");
            }
            // library.json and every manifest-referenced old/new asset are protected.
            if ("library.json".equals(target.getFileName().toString()) || referenced.contains(target.getFileName().toString())) continue;
            deleteAsset(target);
            if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS) && Files.notExists(temporary, LinkOption.NOFOLLOW_LINKS))
                lifecycle.complete(owner, (String) row.get("operation_id"), measured(dir));
            else throw new IOException("Pending asset deletion unknown");
        }
    }
    private void save(Long owner, byte[] manifest, Path temporary) throws IOException {
        Path dir = directory(owner);
        try {
            Files.write(temporary, manifest, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            // No non-atomic fallback: a crash must not erase the old ownership manifest.
            Files.move(temporary, dir.resolve("library.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temporary); }
        if (!Files.notExists(temporary, LinkOption.NOFOLLOW_LINKS)
                || !Arrays.equals(Files.readAllBytes(dir.resolve("library.json")), manifest))
            throw new IOException("Manifest receipt unknown");
    }
    private Map<String, Object> find(List<Map<String, Object>> entries, String id, String kind) {
        if (id == null || !id.matches("[a-f0-9\\-]{36}")) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Asset not found");
        return entries.stream().filter(e -> id.equals(e.get("id")) && kind.equals(e.get("kind"))).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Asset not found"));
    }
    private String cleanName(String name) {
        if (name == null || name.isBlank() || name.length() > 120 || name.chars().anyMatch(c -> c < 32)
                || name.contains("/") || name.contains("\\") || name.contains("..")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid asset name");
        }
        return name.trim();
    }
    private Map<String, Object> view(Map<String, Object> entry) {
        Map<String, Object> out = new LinkedHashMap<>(entry);
        out.remove("storedName");
        String id = (String) entry.get("id"), kind = (String) entry.get("kind");
        String url = "/api/companion/user-assets/file/" + kind + "/" + id;
        out.put("fileUrl", url);
        out.put("owned", true);
        if ("motion".equals(kind)) {
            out.put("key", id); out.put("file", url); out.put("uploaded", true);
            out.put("label", entry.get("fileName"));
        }
        return out;
    }

    /**
     * Only the portraits this account imported itself, and only those whose file
     * is really there.
     */
    public List<Map<String, Object>> listOwnPortraits(Long owner) throws IOException {
        synchronized (lock(owner)) {
            Path dir = directory(owner);
            List<Map<String, Object>> result = new ArrayList<>();
            for (var entry : read(owner)) {
                if (!"portrait".equals(entry.get("kind")) || !(entry.get("storedName") instanceof String stored)) continue;
                Path path = dir.resolve(stored).normalize();
                if (!dir.equals(path.getParent()) || Files.isSymbolicLink(path) || !Files.isRegularFile(path)) continue;
                result.add(view(entry));
            }
            return result;
        }
    }

    /** One of this account's own portraits as the library shows it; 404 when this account does not hold it. */
    public Map<String, Object> ownPortrait(Long owner, String id) throws IOException {
        synchronized (lock(owner)) {
            file(owner, "portrait", id);
            return view(find(read(owner), id, "portrait"));
        }
    }

    /** Only this account's uploaded portraits whose files are still present. */
    public List<Map<String, Object>> listPortraits(Long owner) throws IOException {
        return listOwnPortraits(owner);
    }

    /**
     * The one form a portrait reference is stored in, or null when the reference
     * clears the choice.
     *
     * A portrait is bindable only when this account holds its uploaded file in
     * its own library. Anything else is a 400, and a library that cannot be read is a 500:
     * "not there" and "could not look" are different answers.
     */
    public String resolvePortraitUrl(Long owner, String requested) throws IOException {
        if (requested == null) return null;
        String trimmed = requested.trim();
        if (trimmed.isEmpty()) return null;
        if (!trimmed.startsWith(PORTRAIT_URL_PREFIX)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, PORTRAIT_NOT_FOUND);
        }
        try {
            file(owner, "portrait", trimmed.substring(PORTRAIT_URL_PREFIX.length()));
        } catch (ResponseStatusException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, PORTRAIT_NOT_FOUND);
        }
        return trimmed;
    }

    public List<Map<String, Object>> listModels(Long owner) throws IOException {
        synchronized (lock(owner)) {
            List<Map<String, Object>> result = new ArrayList<>();
            Set<String> knownModels = new HashSet<>(Arrays.asList((builtInModelNames == null ? "" : builtInModelNames).split(",")));
            Path shared = Paths.get(builtInModelsDir).toAbsolutePath().normalize();
            if (Files.isDirectory(shared)) try (var files = Files.list(shared)) {
                files.filter(p -> knownModels.contains(p.getFileName().toString()) && Files.isRegularFile(p) && !Files.isSymbolicLink(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".vrm"))
                        .sorted().forEach(p -> result.add(new LinkedHashMap<>(Map.of(
                                "fileName", p.getFileName().toString(), "fileUrl", "/models/" + p.getFileName(), "owned", false))));
            }
            for (var entry : read(owner)) if ("model".equals(entry.get("kind"))) result.add(view(entry));
            return result;
        }
    }
    /**
     * Only the models this account imported itself, and only those whose file is
     * really there. For callers that already list the shared models themselves.
     */
    public List<Map<String, Object>> listOwnModels(Long owner) throws IOException {
        synchronized (lock(owner)) {
            Path dir = directory(owner);
            List<Map<String, Object>> result = new ArrayList<>();
            for (var entry : read(owner)) {
                if (!"model".equals(entry.get("kind")) || !(entry.get("storedName") instanceof String stored)) continue;
                Path path = dir.resolve(stored).normalize();
                if (!dir.equals(path.getParent()) || Files.isSymbolicLink(path) || !Files.isRegularFile(path)) continue;
                result.add(view(entry));
            }
            return result;
        }
    }
    /** One of this account's own models as the library shows it; 404 when this account does not hold it. */
    public Map<String, Object> ownModel(Long owner, String id) throws IOException {
        synchronized (lock(owner)) {
            file(owner, "model", id);
            return view(find(read(owner), id, "model"));
        }
    }
    public Map<String, Object> listMotions(Long owner) throws IOException {
        synchronized (lock(owner)) {
            List<Map<String, Object>> result = new ArrayList<>();
            Path shared = Paths.get(builtInMotionsConfig).toAbsolutePath().normalize();
            if (Files.isRegularFile(shared)) {
                Map<String, Object> config = mapper.readValue(shared.toFile(), new TypeReference<>() {});
                Object motions = config.get("motions");
                if (motions instanceof List<?> list) for (Object motion : list) {
                    if (!(motion instanceof Map<?, ?> raw) || Boolean.TRUE.equals(raw.get("uploaded"))) continue;
                    Map<String, Object> builtIn = new LinkedHashMap<>();
                    raw.forEach((k, v) -> builtIn.put(String.valueOf(k), v));
                    builtIn.put("owned", false); result.add(builtIn);
                }
            }
            for (var entry : read(owner)) if ("motion".equals(entry.get("kind"))) result.add(view(entry));
            return Map.of("default", "walk", "motions", result);
        }
    }
    private void validateContent(String kind, MultipartFile file) throws IOException {
        try (var input = file.getInputStream()) {
            if ("model".equals(kind)) {
                byte[] header = input.readNBytes(20);
                if (header.length != 20) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid VRM container");
                var ints = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                int magic = ints.getInt(), version = ints.getInt(), size = ints.getInt();
                int jsonBytes = ints.getInt(), chunkType = ints.getInt();
                if (magic != 0x46546c67 || version != 2 || size != file.getSize() || chunkType != 0x4e4f534a
                        || jsonBytes < 2 || jsonBytes > 8 * 1024 * 1024 || jsonBytes > file.getSize() - 20) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid VRM container");
                }
                var json = mapper.readTree(input.readNBytes(jsonBytes));
                if (json == null || (!json.path("extensions").has("VRM") && !json.path("extensions").has("VRMC_vrm"))) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "File is not a VRM model");
                }
                // Private uploaded VRMs must be self-contained: no authenticated
                // loader request can escape to an external embedded-resource URL.
                for (String list : List.of("buffers", "images")) for (var resource : json.path(list)) {
                    String uri = resource.path("uri").asText("");
                    if (!uri.isEmpty() && !uri.startsWith("data:")) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "VRM resources must be embedded");
                    }
                }
            } else if ("portrait".equals(kind)) {
                if (!looksLikePortrait(input.readNBytes(16))) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "File is not a supported portrait image");
                }
            } else {
                String prefix = new String(input.readNBytes(256), java.nio.charset.StandardCharsets.US_ASCII);
                if (!prefix.startsWith("Kaydara FBX Binary") && !prefix.contains("FBXHeaderExtension") && !prefix.startsWith("; FBX")) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "File is not an FBX motion");
                }
            }
        }
    }

    /**
     * Whether the bytes start like one of the accepted picture formats. The
     * extension is only a label; this is what the file really is, so a renamed
     * script or markup file is refused instead of being served as an image.
     */
    private static boolean looksLikePortrait(byte[] head) {
        if (head.length >= 8 && (head[0] & 0xFF) == 0x89 && head[1] == 0x50 && head[2] == 0x4E && head[3] == 0x47) return true;
        if (head.length >= 3 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8 && (head[2] & 0xFF) == 0xFF) return true;
        return head.length >= 12 && head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F'
                && head[8] == 'W' && head[9] == 'E' && head[10] == 'B' && head[11] == 'P';
    }

    public Map<String, Object> upload(Long owner, String kind, MultipartFile file) throws IOException {
        if (!Set.of("model", "motion", "portrait").contains(kind) || file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid asset file");
        }
        long limit = "portrait".equals(kind) ? MAX_PORTRAIT_BYTES : MAX_BYTES;
        if (file.getSize() > limit) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid asset file");
        String name = cleanName(file.getOriginalFilename());
        String lower = name.toLowerCase(Locale.ROOT);
        String ext = "model".equals(kind) ? ".vrm" : "motion".equals(kind) ? ".fbx" : portraitExtension(lower);
        if (ext == null || !lower.endsWith(ext)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid asset extension");
        validateContent(kind, file);
        synchronized (lock(owner)) {
            try (var channel = ownerChannel(owner); var ownerLock = channel.lock()) {
                Path dir = directory(owner);
                recoverPending(owner, dir);
                List<Map<String, Object>> entries = read(owner);
                String id = UUID.randomUUID().toString(), operation = UUID.randomUUID().toString();
                String storedName = id + ext;
                Path target = dir.resolve(storedName), temporary = dir.resolve(".library-" + operation + ".json");
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", id); entry.put("kind", kind); entry.put("fileName", name);
                entry.put("storedName", storedName); entry.put("size", file.getSize());
                entry.put("createdAt", java.time.Instant.now().toString());
                entries.add(entry);
                byte[] manifest = mapper.writeValueAsBytes(entries);
                lifecycle.begin(owner, operation, storedName, temporary.getFileName().toString(), measured(dir),
                        Math.addExact(file.getSize(), manifest.length), file.getSize(), baseline());
                // No failure cleanup of target: rename may have committed the manifest
                // before throwing. The pending mapping retains the bytes for recovery.
                long written = 0;
                try (var input = file.getInputStream(); var output = Files.newOutputStream(target,
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (count > file.getSize() - written) throw new IOException("Asset incoming size mismatch");
                        output.write(buffer, 0, count); written += count;
                    }
                }
                if (written != file.getSize() || Files.size(target) != written) throw new IOException("Asset receipt mismatch");
                save(owner, manifest, temporary);
                lifecycle.complete(owner, operation, measured(dir));
                return view(entry);
            }
        }
    }

    /** The accepted extension of a portrait file name, or null when the name names no accepted format. */
    private static String portraitExtension(String lowerName) {
        for (String ext : PORTRAIT_TYPES.keySet()) if (lowerName.endsWith(ext)) return ext;
        return null;
    }

    /** The content type a portrait of this account is served with; null when the entry is not a portrait. */
    public String portraitContentType(Path path) {
        String name = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
        return PORTRAIT_TYPES.get(portraitExtension(name));
    }
    public Map<String, Object> rename(Long owner, String kind, String id, String name) throws IOException {
        synchronized (lock(owner)) {
            try (var channel = ownerChannel(owner); var ownerLock = channel.lock()) {
                Path dir = directory(owner);
                recoverPending(owner, dir);
                List<Map<String, Object>> entries = read(owner);
                Map<String, Object> entry = find(entries, id, kind);
                entry.put("fileName", cleanName(name));
                byte[] manifest = mapper.writeValueAsBytes(entries);
                String operation = UUID.randomUUID().toString();
                Path temporary = dir.resolve(".library-" + operation + ".json");
                lifecycle.begin(owner, operation, "library.json", temporary.getFileName().toString(), measured(dir), manifest.length, 0, baseline());
                save(owner, manifest, temporary);
                lifecycle.complete(owner, operation, measured(dir));
                return view(entry);
            }
        }
    }
    public void deleteMotion(Long owner, String id) throws IOException {
        deleteOwnedAsset(owner, "motion", id);
    }

    public void deletePortrait(Long owner, String id) throws IOException {
        deleteOwnedAsset(owner, "portrait", id);
    }

    private void deleteOwnedAsset(Long owner, String kind, String id) throws IOException {
        synchronized (lock(owner)) {
            try (var channel = ownerChannel(owner); var ownerLock = channel.lock()) {
                Path dir = directory(owner);
                recoverPending(owner, dir);
                List<Map<String, Object>> entries = read(owner);
                Map<String, Object> entry = "portrait".equals(kind) ? find(entries, id, kind)
                        : entries.stream().filter(e -> Objects.equals(id, e.get("id")) && kind.equals(e.get("kind"))).findFirst().orElse(null);
                String stored = entry == null ? lifecycle.motionTarget(owner, id) : (String) entry.get("storedName");
                if (entries.stream().anyMatch(e -> e != entry && Objects.equals(stored, e.get("storedName"))))
                    throw new IOException("Asset still referenced by another manifest entry");
                Path target = dir.resolve(stored).normalize();
                if (!dir.equals(target.getParent()) || Files.isSymbolicLink(target)) throw new IOException("Unsafe asset target");
                List<Map<String, Object>> remaining = new ArrayList<>(entries);
                remaining.remove(entry);
                byte[] manifest = mapper.writeValueAsBytes(remaining);
                String operation = UUID.randomUUID().toString();
                Path temporary = dir.resolve(".library-" + operation + ".json");
                lifecycle.begin(owner, operation, stored, temporary.getFileName().toString(), measured(dir), manifest.length, 0, baseline());
                // The manifest itself is the retry tombstone until deletion is proven.
                // The journal keeps the mapping after manifest removal or save failure.
                deleteAsset(target);
                if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Asset deletion unknown");
                save(owner, manifest, temporary);
                if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS) || !Files.notExists(temporary, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Asset deletion receipt unknown");
                lifecycle.complete(owner, operation, measured(dir));
            }
        }
    }
    protected void deleteAsset(Path target) throws IOException { Files.deleteIfExists(target); }
    public Path file(Long owner, String kind, String id) throws IOException {
        synchronized (lock(owner)) {
            Map<String, Object> entry = find(read(owner), id, kind);
            Path dir = directory(owner);
            Path path = dir.resolve((String) entry.get("storedName")).normalize();
            if (!path.getParent().equals(dir) || Files.isSymbolicLink(path) || !Files.isRegularFile(path)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Asset not found");
            }
            return path;
        }
    }
}
