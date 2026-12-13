package atlanteshellsing.aegis.fileplayground.persistence;

import atlanteshellsing.aegis.fileplayground.model.TemporaryFilePlaygroundSession;
import atlanteshellsing.aegis.fileplayground.model.TemporaryFilePlaygroundState;
import atlanteshellsing.aegis.logging.AEGISLogger;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Stores only PENDING_CLEANUP metadata. Loading never deletes a workspace.
 * One ASCII, tab-separated record per line: UUID, createdAt, state, file URI.
 * Use one registry instance per playground root within the running application.
 */
public class TemporaryFilePlaygroundCleanupRegistry {

    // --- Fields ---
    public static final String DEFAULT_FILE_NAME = "pending-cleanup.registry";
    private static final String HEADER = "# AEGIS pending-cleanup v1: UUID<TAB>createdAt<TAB>state<TAB>workspaceURI";

    private final Path playgroundRoot;
    private final Path registryPath;

    // --- Constructors ---
    public TemporaryFilePlaygroundCleanupRegistry(Path playgroundRoot) {
        this(playgroundRoot, Objects.requireNonNull(playgroundRoot, "PlaygroundRoot cannot be null.").resolve(DEFAULT_FILE_NAME));
    }

    public TemporaryFilePlaygroundCleanupRegistry(Path playgroundRoot, Path registryPath) {
        this.playgroundRoot = Objects.requireNonNull(playgroundRoot, "PlaygroundRoot cannot be null.").toAbsolutePath().normalize();
        this.registryPath = Objects.requireNonNull(registryPath, "RegistryPath cannot be null.").toAbsolutePath().normalize();
    }

    // --- Methods ---
    /** Missing files are empty; malformed individual rows are logged and skipped. */
    public synchronized List<TemporaryFilePlaygroundSession> load() throws IOException {
        try {
            final List<String> lines;

            try {
                // The writer emits ASCII. Latin-1 preserves bad bytes per row so a
                // damaged row cannot cause decoding to discard the whole registry.
                lines = Files.readAllLines(registryPath, StandardCharsets.ISO_8859_1);
            } catch (NoSuchFileException e) {
                return List.of();
            }

            Map<UUID, TemporaryFilePlaygroundSession> entries = new LinkedHashMap<>();

            for(int x = 0; x < lines.size(); x++) {
                String line = lines.get(x);
                if(line.isBlank() || line.startsWith("#")) continue;

                try {
                    TemporaryFilePlaygroundSession session = parseEntry(line);
                    entries.put(session.id(), session);
                } catch (IllegalArgumentException | DateTimeParseException e) {
                    log(AEGISLogger.AEGISLogLevel.WARNING,
                            "Skipped cleanup registry entry at " + registryPath + ":" + (x + 1)
                                    + " (" + e.getMessage() + ")", null);
                }
            }

            return List.copyOf(entries.values());
        } catch (IOException e) {
            log(AEGISLogger.AEGISLogLevel.SEVERE, "Failed to load cleanup registry at " + registryPath, e);
            throw e;
        }
    }

    /** Saves or replaces one entry; normal OPEN sessions are rejected. */
    public synchronized void save(TemporaryFilePlaygroundSession session) throws IOException {
        Objects.requireNonNull(session, "session cannot be null");

        if(session.state() != TemporaryFilePlaygroundState.PENDING_CLEANUP) {
            throw new IllegalArgumentException("Cannot save an OPEN session to the cleanup registry.");
        }

        Path workspace = validateWorkspacePath(session.workspacePath());
        Map<UUID, TemporaryFilePlaygroundSession> entries = entriesByID();
        entries.put(session.id(), new TemporaryFilePlaygroundSession(session.id(), workspace, session.createdAt(), session.state()));
        write(entries.values());
    }

    /** Call after successful cleanup; removing an unknown ID is a no-op. */
    public synchronized void remove(UUID sessionID) throws IOException {
        Objects.requireNonNull(sessionID, "sessionID cannot be null");
        Map<UUID, TemporaryFilePlaygroundSession> entries = entriesByID();
        if(entries.remove(sessionID) != null) write(entries.values());
    }

    private Map<UUID, TemporaryFilePlaygroundSession> entriesByID() throws IOException {
        Map<UUID, TemporaryFilePlaygroundSession> entries = new LinkedHashMap<>();
        for (TemporaryFilePlaygroundSession session : load()) entries.put(session.id(), session);
        return entries;
    }

    private TemporaryFilePlaygroundSession parseEntry(String line) throws IOException {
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

        Path workspacePath = validateWorkspacePath(Path.of(uri));
        return new TemporaryFilePlaygroundSession(id, workspacePath, createdAt, state);
    }

    private Path validateWorkspacePath(Path workspacePath) throws IOException {
        Path normalized = workspacePath.toAbsolutePath().normalize();
        if(!normalized.startsWith(playgroundRoot) || normalized.equals(playgroundRoot)) {
            throw new IllegalArgumentException("Unsafe workspace outside or equal to playground root: " + normalized);
        }

        if (registryPath.startsWith(normalized)) {
            throw new IllegalArgumentException("unsafe workspace contains the cleanup registry: " + normalized);
        }

        final Path realRoot;
        try {
            realRoot = playgroundRoot.toRealPath();
        } catch (NoSuchFileException  e) {
            // Missing workspaces/root may legitimately remain in persisted metadata.
            return normalized;
        }

        // A lexical prefix alone cannot detect a junction/symlink escaping the root.
        // Check existing ancestors too, including when the workspace itself is missing.
        for(Path current = normalized; !current.equals(playgroundRoot); current = current.getParent()) {
            final BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException e) {
                continue;
            }

            if(attributes.isSymbolicLink()) {
                throw new IllegalArgumentException("Unsafe workspace contains a symbolic link: " + normalized);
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
            Files.createDirectories(registryPath.getParent());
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
        } catch (IOException e) {
            log(AEGISLogger.AEGISLogLevel.SEVERE, "Failed to write cleanup registry: " + registryPath, e);
            throw e;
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
