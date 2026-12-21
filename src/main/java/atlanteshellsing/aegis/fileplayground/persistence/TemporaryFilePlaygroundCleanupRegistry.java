package atlanteshellsing.aegis.fileplayground.persistence;

import atlanteshellsing.aegis.fileplayground.model.TemporaryFilePlaygroundSession;
import atlanteshellsing.aegis.fileplayground.model.TemporaryFilePlaygroundState;
import atlanteshellsing.aegis.logging.AEGISLogger;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Stores only PENDING_CLEANUP metadata. Loading never deletes a workspace.
 * One ASCII, tab-separated record per line: UUID, createdAt, state, file URI.
 * Registry writers coordinate through a sibling lock file.
 */
public class TemporaryFilePlaygroundCleanupRegistry {

    // --- Fields ---
    public static final String DEFAULT_FILE_NAME = "pending-cleanup.registry";
    private static final String HEADER = "# AEGIS pending-cleanup v1: UUID<TAB>createdAt<TAB>state<TAB>workspaceURI";

    private final Path playgroundRoot;
    private final Path registryPath;
    private static final Object JVM_WRITE_LOCK = new Object();
    private enum ReadMode {RESTORE, UPDATE}
    private final Path lockPath;

    // --- Constructors ---
    public TemporaryFilePlaygroundCleanupRegistry(Path playgroundRoot) {
        this(playgroundRoot, Objects.requireNonNull(playgroundRoot, "PlaygroundRoot cannot be null.").resolve(DEFAULT_FILE_NAME));
    }

    public TemporaryFilePlaygroundCleanupRegistry(Path playgroundRoot, Path registryPath) {
        this.playgroundRoot = Objects.requireNonNull(playgroundRoot, "PlaygroundRoot cannot be null.").toAbsolutePath().normalize();
        this.registryPath = Objects.requireNonNull(registryPath, "RegistryPath cannot be null.").toAbsolutePath().normalize();
        this.lockPath = this.registryPath.resolveSibling(this.registryPath.getFileName() + ".lock");
    }

    // --- Methods ---
    /** Restore only workspaces that can be validated now. */
    public synchronized List<TemporaryFilePlaygroundSession> load() throws IOException {
        try {
            return List.copyOf(readEntries(ReadMode.RESTORE).values());
        } catch (IOException e) {
            log(AEGISLogger.AEGISLogLevel.SEVERE, "Failed to load cleanup registry at " + registryPath, e);
            throw e;
        }
    }

    private Map<UUID, TemporaryFilePlaygroundSession> readEntries(ReadMode mode) throws IOException {
        Map<UUID, TemporaryFilePlaygroundSession> entries = new LinkedHashMap<>();
        final List<String> lines;
        try {
            // The writer emits ASCII. Latin-1 isolates invalid bytes to their own row.
            lines = Files.readAllLines(registryPath, StandardCharsets.ISO_8859_1);
        } catch (NoSuchFileException e) {
            return entries;
        }

        for(int x = 0; x < lines.size(); x++) {
            String line = lines.get(x);
            if(line.isBlank() || line.startsWith("#")) continue;

            String location = registryPath + ":" + (x + 1);
            try {
                var session = parseEntry(line);
                try {
                    validateWorkspacePath(session.workspacePath());
                    entries.put(session.id(), session);
                } catch (IOException e) {
                    // An inaccessible workspace may become readable again later.
                    // Preserve its metadata on unrelated writes, never restore it unchecked.
                    if(mode == ReadMode.UPDATE) entries.putIfAbsent(session.id(), session);
                    log(AEGISLogger.AEGISLogLevel.WARNING,
                            "Could not verify workspace for " + session.id() + " at " + location
                                    + " (" + e.getMessage() + ")", null);
                }
            } catch (IllegalArgumentException | DateTimeParseException e) {
                log(AEGISLogger.AEGISLogLevel.WARNING,
                        "Skipped cleanup registry entry at " + location + " (" + e.getMessage() + ")", null);
            }
        }
        return entries;
    }

    /** Saves or replaces one pending session. */
    public synchronized void save(TemporaryFilePlaygroundSession session) throws IOException {
        Objects.requireNonNull(session, "session cannot be null");
        if(session.state() != TemporaryFilePlaygroundState.PENDING_CLEANUP) {
            throw new IllegalArgumentException("Only PENDING_CLEANUP sessions can be persisted.");
        }

        Path workspace = validateWorkspacePath(session.workspacePath());
        updateRegistry(session.id(), new TemporaryFilePlaygroundSession(
                session.id(), workspace, session.createdAt(), session.state()));
    }

    /** Call after successful cleanup. Removing an unknown ID is a no-op. */
    public synchronized void remove(UUID sessionID) throws IOException {
        Objects.requireNonNull(sessionID, "sessionID cannot be null");
        if(Files.notExists(lockPath) && Files.notExists(registryPath)) return;
        updateRegistry(sessionID, null);
    }

    /** A null replacement removes the ID. Both operations share one locked transaction. */
    private void updateRegistry(UUID id, TemporaryFilePlaygroundSession replacement) throws IOException {
        synchronized (JVM_WRITE_LOCK) {
            try {
                Files.createDirectories(registryPath.getParent());
                // Lock a stable sibling because write() replaces the registry file itself.
                try(FileChannel channel = FileChannel.open(lockPath,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    FileLock ignored = channel.lock()) {
                    var entries = readEntries(ReadMode.UPDATE);
                    if(replacement != null) {
                        entries.put(id, replacement);
                    } else if(entries.remove(id) == null) {
                        return;
                    }
                    write(entries.values());
                }
            } catch (IOException e) {
                log(AEGISLogger.AEGISLogLevel.SEVERE,
                        "Failed to update cleanup registry at " + registryPath + " for " + id, e);
                throw e;
            }
        }
    }

    private TemporaryFilePlaygroundSession parseEntry(String line) {
        if(line.chars().anyMatch(character -> character > 127)) {
            throw new IllegalArgumentException("non-ASCII data in record");
        }

        String[] fields = line.split("\t", -1);
        if(fields.length != 4) throw new IllegalArgumentException("Expected 4 tab-separated fields.");

        UUID id = UUID.fromString(fields[0]);
        if(!id.toString().equalsIgnoreCase(fields[0])) throw new IllegalArgumentException("UUID must use its full canonical form.");

        Instant createdAt = Instant.parse(fields[1]);
        TemporaryFilePlaygroundState state = TemporaryFilePlaygroundState.valueOf(fields[2]);

        if(state != TemporaryFilePlaygroundState.PENDING_CLEANUP) throw new IllegalArgumentException("State is not PENDING_CLEANUP.");

        URI uri = URI.create(fields[3]);
        if(!"file".equalsIgnoreCase(uri.getScheme())) throw new IllegalArgumentException("Workspace must be a file URI.");

        Path workspacePath = Path.of(uri).toAbsolutePath().normalize();
        return new TemporaryFilePlaygroundSession(id, workspacePath, createdAt, state);
    }

    private Path validateWorkspacePath(Path workspacePath) throws IOException {
        Path normalized = workspacePath.toAbsolutePath().normalize();
        if(!normalized.startsWith(playgroundRoot) || normalized.equals(playgroundRoot)) {
            throw new IllegalArgumentException("Unsafe workspace outside or equal to playground root: " + normalized);
        }

        if(normalized.startsWith(registryPath) || registryPath.startsWith(normalized)
                || normalized.startsWith(lockPath) || lockPath.startsWith(normalized)) {
            throw new IllegalArgumentException("Workspace overlaps cleanup metadata: " + normalized);
        }

        final Path realRoot;
        try {
            realRoot = playgroundRoot.toRealPath();
        } catch (NoSuchFileException e) {
            return normalized;
        }

        // Check parents first, so a file or link is rejected before checking its children.
        Path current = playgroundRoot;
        for(Path part : playgroundRoot.relativize(normalized)) {
            current = current.resolve(part);
            final BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException e) {
                // A missing workspace is allowed. Its existing parents have been checked.
                break;
            }

            if(attributes.isSymbolicLink() || !attributes.isDirectory()) {
                throw new IllegalArgumentException("Workspace path contains a link or non-directory: " + current);
            }
            Path realPath = current.toRealPath();
            if(!realPath.startsWith(realRoot) || realPath.equals(realRoot)) {
                throw new IllegalArgumentException("Unsafe workspace resolves outside or to playground root: " + normalized);
            }
        }
        return normalized;
    }

    private void write(Collection<TemporaryFilePlaygroundSession> sessions) throws IOException {
        Path temporaryFile = null;
        try {
            List<String> lines = new ArrayList<>();
            lines.add(HEADER);
            for(TemporaryFilePlaygroundSession session : sessions) {
                lines.add(String.join("\t", session.id().toString(), session.createdAt().toString(), session.state().name(), session.workspacePath().toUri().toASCIIString()));
            }

            temporaryFile = Files.createTempFile(registryPath.getParent(), "pending-cleanup-", ".tmp");
            Files.write(temporaryFile, lines, StandardCharsets.US_ASCII);
            try {
                Files.move(temporaryFile, registryPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporaryFile, registryPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            if(temporaryFile != null) {
                try {
                    Files.deleteIfExists(temporaryFile);
                } catch (IOException e) {
                    log(AEGISLogger.AEGISLogLevel.WARNING, "Failed to delete temporary cleanup registry file: " + temporaryFile, e);
                }
            }
        }
    }

    private static void log(AEGISLogger.AEGISLogLevel level, String message, Throwable failure) {
        AEGISLogger.log(AEGISLogger.AEGISLogKey.AEGIS_TOOL, level, message, failure);
    }

    // --- Getters ---
    public Path getPlaygroundRoot() { return playgroundRoot;}
    public Path getRegistryPath() { return registryPath; }
}
