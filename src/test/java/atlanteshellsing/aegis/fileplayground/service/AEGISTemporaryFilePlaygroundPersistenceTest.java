package atlanteshellsing.aegis.fileplayground.service;

import atlanteshellsing.aegis.fileplayground.model.TemporaryFilePlaygroundSession;
import atlanteshellsing.aegis.fileplayground.model.TemporaryFilePlaygroundState;
import atlanteshellsing.aegis.fileplayground.persistence.TemporaryFilePlaygroundCleanupRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AEGISTemporaryFilePlaygroundPersistenceTest {
    @TempDir Path tempDir;
    private Path root() { return tempDir.resolve("file-playground"); }
    private TemporaryFilePlaygroundCleanupRegistry registry() {
        return new TemporaryFilePlaygroundCleanupRegistry(root());
    }
    private AEGISTemporaryFilePlaygroundManager manager(
            TemporaryFilePlaygroundCleanupRegistry registry,
            AEGISTemporaryFilePlaygroundManager.PlaygroundDeletion deletion) {
        return new AEGISTemporaryFilePlaygroundManager(root(), path -> {}, deletion, registry);
    }
    private AEGISTemporaryFilePlaygroundManager failingManager(TemporaryFilePlaygroundCleanupRegistry registry) {
        return manager(registry, path -> { throw new IOException("simulated locked workspace"); });
    }

    @Test
    void restartRestoresPendingMetadataWithoutDeletingOrRestoringOpenSessions() throws Exception {
        var first = failingManager(registry());
        var session = first.createSession();
        var stillOpen = first.createSession();
        Path marker = Files.writeString(session.workspacePath().resolve("keep.txt"), "keep this file");
        assertThrows(IllegalStateException.class, () -> first.closeSession(session.id()));
        assertEquals(session.asPendingCleanup(), registry().load().getFirst());

        AtomicInteger deletions = new AtomicInteger();
        var restarted = manager(registry(), path -> { deletions.incrementAndGet(); });
        assertEquals(0, deletions.get());
        assertEquals(session.asPendingCleanup(), restarted.getSession(session.id()));
        assertFalse(restarted.getSession(session.id()).isOpen());
        assertTrue(restarted.getOpenSessions().isEmpty());
        assertEquals(1, restarted.getPendingCleanupSessions().size());
        assertEquals(TemporaryFilePlaygroundState.PENDING_CLEANUP,
                restarted.getPendingCleanupSessions().get(session.id()).state());
        assertFalse(restarted.getAllSessions().containsKey(stillOpen.id()));
        assertEquals("keep this file", Files.readString(marker));
    }

    @Test
    void defaultConstructorRestoresTheSameRegistryWithoutDeleting() {
        var first = failingManager(registry());
        var session = first.createSession();
        assertThrows(IllegalStateException.class, () -> first.closeSession(session.id()));
        var restarted = new AEGISTemporaryFilePlaygroundManager(root());
        assertEquals(session.asPendingCleanup(), restarted.getSession(session.id()));
        assertTrue(Files.isDirectory(session.workspacePath()));
    }

    @Test
    void completionRemovesPersistentEntryAndMemoryAfterCallerDeletesWorkspace() throws Exception {
        var first = failingManager(registry());
        var session = first.createSession();
        assertThrows(IllegalStateException.class, () -> first.closeSession(session.id()));
        Files.delete(session.workspacePath());
        first.markCleanupComplete(session.id());
        assertFalse(first.getAllSessions().containsKey(session.id()));
        assertTrue(registry().load().isEmpty());
        assertTrue(new AEGISTemporaryFilePlaygroundManager(root()).getPendingCleanupSessions().isEmpty());
    }

    @Test
    void normalOpenAndSuccessfulCloseNeverCreateRegistry() {
        var first = manager(registry(), Files::delete);
        var session = first.createSession();
        assertFalse(Files.exists(registry().getRegistryPath()));
        first.closeSession(session.id());
        assertTrue(first.getAllSessions().isEmpty());
        assertFalse(Files.exists(registry().getRegistryPath()));
    }

    @Test
    void failedPersistenceKeepsPendingInMemoryAndBothFailuresVisible() {
        var broken = new TemporaryFilePlaygroundCleanupRegistry(root()) {
            @Override public synchronized void save(TemporaryFilePlaygroundSession session) throws IOException {
                throw new IOException("simulated disk write failure");
            }
        };
        var first = failingManager(broken);
        var session = first.createSession();
        var failure = assertThrows(IllegalStateException.class, () -> first.closeSession(session.id()));
        assertEquals("simulated locked workspace", failure.getCause().getMessage());
        assertEquals(1, failure.getSuppressed().length);
        assertEquals("simulated disk write failure", failure.getSuppressed()[0].getMessage());
        assertEquals(session.asPendingCleanup(), first.getPendingCleanupSessions().get(session.id()));
        assertTrue(first.getOpenSessions().isEmpty());
    }

    @Test
    void failedRemovalKeepsPendingInMemoryAndOnDisk() throws Exception {
        var broken = new TemporaryFilePlaygroundCleanupRegistry(root()) {
            @Override public synchronized void remove(UUID id) throws IOException {
                throw new IOException("simulated removal failure");
            }
        };
        var first = failingManager(broken);
        var session = first.createSession();
        assertThrows(IllegalStateException.class, () -> first.closeSession(session.id()));
        Files.delete(session.workspacePath());
        assertThrows(IllegalStateException.class, () -> first.markCleanupComplete(session.id()));
        assertEquals(session.asPendingCleanup(), first.getPendingCleanupSessions().get(session.id()));
        assertEquals(session.asPendingCleanup(), registry().load().getFirst());
    }

    @Test
    void constructorSurfacesRegistryReadFailure() throws Exception {
        Files.createDirectories(registry().getRegistryPath());
        var failure = assertThrows(IllegalStateException.class,
                () -> new AEGISTemporaryFilePlaygroundManager(root(), registry()));
        assertInstanceOf(IOException.class, failure.getCause());
    }

    @Test
    void registryForDifferentRootIsRejected() {
        var other = new TemporaryFilePlaygroundCleanupRegistry(tempDir.resolve("other-root"));
        assertThrows(IllegalArgumentException.class, () -> new AEGISTemporaryFilePlaygroundManager(root(), other));
    }

    @Test
    void completionRejectsOpenAndUnknownSessions() {
        var first = new AEGISTemporaryFilePlaygroundManager(root());
        var session = first.createSession();
        assertThrows(IllegalStateException.class, () -> first.markCleanupComplete(session.id()));
        assertThrows(IllegalArgumentException.class, () -> first.markCleanupComplete(UUID.randomUUID()));
        assertTrue(first.getSession(session.id()).isOpen());
    }
}