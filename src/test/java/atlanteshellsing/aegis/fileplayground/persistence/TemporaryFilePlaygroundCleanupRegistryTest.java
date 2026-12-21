package atlanteshellsing.aegis.fileplayground.persistence;

import atlanteshellsing.aegis.fileplayground.model.TemporaryFilePlaygroundSession;
import atlanteshellsing.aegis.fileplayground.model.TemporaryFilePlaygroundState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class TemporaryFilePlaygroundCleanupRegistryTest {
    @TempDir Path tempDir;

    private Path root() { return tempDir.resolve("file-playground"); }
    private TemporaryFilePlaygroundCleanupRegistry registry() {
        return new TemporaryFilePlaygroundCleanupRegistry(root());
    }
    private TemporaryFilePlaygroundSession pending(Path workspace) {
        return new TemporaryFilePlaygroundSession(UUID.randomUUID(), workspace.toAbsolutePath().normalize(),
                Instant.parse("2026-01-02T03:04:05.123456789Z"), TemporaryFilePlaygroundState.PENDING_CLEANUP);
    }
    private String line(TemporaryFilePlaygroundSession session) {
        return String.join("\t", session.id().toString(), session.createdAt().toString(),
                session.state().name(), session.workspacePath().toUri().toASCIIString());
    }
    private void writeLines(List<String> lines) throws IOException {
        Files.createDirectories(root());
        Files.write(registry().getRegistryPath(), lines, StandardCharsets.US_ASCII);
    }

    @Test
    void saveRestoresAllMetadataThroughFreshRegistry() throws Exception {
        var session = pending(root().resolve("workspace with spaces and \u00e9"));
        registry().save(session);
        assertTrue(Files.isRegularFile(registry().getRegistryPath()));
        var restored = registry().load();
        assertEquals(1, restored.size());
        assertEquals(session.id(), restored.getFirst().id());
        assertEquals(session.workspacePath(), restored.getFirst().workspacePath());
        assertEquals(session.createdAt(), restored.getFirst().createdAt());
        assertEquals(TemporaryFilePlaygroundState.PENDING_CLEANUP, restored.getFirst().state());
    }

    @Test
    void updateReplacesOnlyMatchingId() throws Exception {
        var first = pending(root().resolve("first"));
        var other = pending(root().resolve("other"));
        registry().save(first);
        registry().save(other);
        var updated = new TemporaryFilePlaygroundSession(first.id(), root().resolve("updated"),
                first.createdAt().plusSeconds(1), first.state());
        registry().save(updated);
        assertEquals(List.of(updated, other), registry().load());
    }

    @Test
    void removePersistsAndPreservesOtherEntries() throws Exception {
        var first = pending(root().resolve("first"));
        var other = pending(root().resolve("other"));
        registry().save(first);
        registry().save(other);
        registry().remove(first.id());
        assertEquals(List.of(other), registry().load());
        registry().remove(other.id());
        assertTrue(registry().load().isEmpty());
    }

    @Test
    void missingRegistryAndUnknownRemovalDoNotCreateFiles() throws Exception {
        assertTrue(registry().load().isEmpty());
        registry().remove(UUID.randomUUID());
        assertFalse(Files.exists(root()));
    }

    @Test
    void emptyFileAndCommentsLoadAsEmpty() throws Exception {
        writeLines(List.of());
        assertTrue(registry().load().isEmpty());
        writeLines(List.of("# empty registry", "", "   "));
        assertTrue(registry().load().isEmpty());
    }

    @Test
    void malformedRowsDoNotBlockValidRowsBeforeOrAfterThem() throws Exception {
        var first = pending(root().resolve("first"));
        var last = pending(root().resolve("last"));
        String valid = line(first);
        writeLines(List.of(
                valid,
                "not-a-record",
                valid.replace(first.id().toString(), "not-a-uuid"),
                valid.replace(first.id().toString(), "1-1-1-1-1"),
                valid.replace(first.createdAt().toString(), "invalid-instant"),
                valid.replace("PENDING_CLEANUP", "INVALID_STATE"),
                valid.replace("PENDING_CLEANUP", "OPEN"),
                valid.replace("PENDING_CLEANUP", "CLOSED"),
                valid.replace(first.workspacePath().toUri().toASCIIString(), "file:///%ZZ"),
                valid.replace(first.workspacePath().toUri().toASCIIString(), "https://example.com/workspace"),
                line(last)));
        assertEquals(List.of(first, last), registry().load());
    }

    @Test
    void corruptByteInOneRowDoesNotPreventOtherRowsLoading() throws Exception {
        var session = pending(root().resolve("valid"));
        writeLines(List.of(line(session)));
        Files.write(registry().getRegistryPath(), new byte[]{(byte) 0xff, '\n'}, StandardOpenOption.APPEND);
        assertEquals(List.of(session), registry().load());
    }

    @Test
    void outsideRootSamePrefixRootItselfAndTraversalAreSkipped() throws Exception {
        var valid = pending(root().resolve("valid"));
        writeLines(List.of(
                line(pending(tempDir.resolve("outside"))),
                line(pending(tempDir.resolve("file-playground-other/workspace"))),
                line(pending(root())),
                line(pending(root().resolve("../outside"))),
                line(pending(registry().getRegistryPath())),
                line(valid)));
        assertEquals(List.of(valid), registry().load());
    }

    @Test
    void saveRejectsOpenClosedAndUnsafeSessions() {
        var pending = pending(root().resolve("workspace"));
        for(var state : List.of(TemporaryFilePlaygroundState.OPEN, TemporaryFilePlaygroundState.CLOSED)) {
            var session = new TemporaryFilePlaygroundSession(pending.id(), pending.workspacePath(), pending.createdAt(), state);
            assertThrows(IllegalArgumentException.class, () -> registry().save(session));
        }
        assertThrows(IllegalArgumentException.class, () -> registry().save(pending(tempDir.resolve("outside"))));
        assertThrows(IllegalArgumentException.class, () -> registry().save(pending(root())));
        assertFalse(Files.exists(registry().getRegistryPath()));
    }

    @Test
    void saveNormalizesPaths() throws Exception {
        var session = new TemporaryFilePlaygroundSession(UUID.randomUUID(), root().resolve("nested/../workspace"),
                Instant.now(), TemporaryFilePlaygroundState.PENDING_CLEANUP);
        registry().save(session);
        assertEquals(root().resolve("workspace").toAbsolutePath().normalize(), registry().load().getFirst().workspacePath());
    }

    @Test
    void symlinkAncestorCannotRestoreOutsideWorkspaceEvenWhenChildIsMissing() throws Exception {
        Files.createDirectories(root());
        Path outside = Files.createDirectory(tempDir.resolve("outside"));
        Path link = root().resolve("link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            assumeTrue(false, "This host cannot create symbolic links: " + e.getMessage());
        }
        try {
            writeLines(List.of(line(pending(link.resolve("missing-workspace")))));
            assertTrue(registry().load().isEmpty());
        } finally {
            Files.deleteIfExists(link);
        }
    }

    @Test
    void readFailureIsSurfaced() throws Exception {
        Files.createDirectories(registry().getRegistryPath());
        assertThrows(IOException.class, () -> registry().load());
    }

    @Test
    void writeFailureIsSurfaced() throws Exception {
        Path blockedParent = Files.writeString(tempDir.resolve("blocked"), "a file, not a directory");
        var registry = new TemporaryFilePlaygroundCleanupRegistry(root(), blockedParent.resolve("cleanup.registry"));
        assertThrows(IOException.class, () -> registry.save(pending(root().resolve("workspace"))));
    }

    @Test
    void invalidWorkspaceBetweenGoodRowsDoesNotAbortStartup() throws Exception {
        var first = pending(root().resolve("first"));
        var last = pending(root().resolve("last"));
        Path registryFile = registry().getRegistryPath();
        writeLines(List.of(
                line(first),
                line(pending(registryFile.resolve("child"))),
                line(last)));

        assertEquals(List.of(first, last), registry().load());
    }

    @Test
    void workspaceBelowAnOrdinaryFileCannotBlockOtherRows() throws Exception {
        Files.createDirectories(root());
        Path file = Files.writeString(root().resolve("ordinary-file"), "data");
        var valid = pending(root().resolve("valid"));
        writeLines(List.of(line(pending(file.resolve("child"))), line(valid)));

        assertEquals(List.of(valid), registry().load());
    }

    @Test
    void workspaceIoFailureIsSkippedWithoutErasingItsRecordOnOtherWrites() throws Exception {
        // An oversized component forces a metadata lookup error without changing permissions.
        int length = FileSystems.getDefault().getSeparator().equals("\\") ? 33_000 : 1_024;
        var inaccessible = pending(root().resolve("x".repeat(length)));
        var first = pending(root().resolve("first"));
        var last = pending(root().resolve("last"));
        var added = pending(root().resolve("added"));
        writeLines(List.of(line(first), line(inaccessible), line(last)));

        assertEquals(List.of(first, last), registry().load());
        registry().save(added);
        registry().remove(first.id());
        assertEquals(List.of(last, added), registry().load());
        assertTrue(Files.readString(registry().getRegistryPath()).contains(inaccessible.id().toString()));

        registry().remove(inaccessible.id());
        assertFalse(Files.readString(registry().getRegistryPath()).contains(inaccessible.id().toString()));
    }

    @Test
    void lockFileAndItsChildrenAreNeverWorkspaces() throws Exception {
        Path lock = root().resolve("pending-cleanup.registry.lock");
        var valid = pending(root().resolve("valid"));
        writeLines(List.of(line(pending(lock)), line(pending(lock.resolve("child"))), line(valid)));

        assertEquals(List.of(valid), registry().load());
        assertThrows(IllegalArgumentException.class, () -> registry().save(pending(lock)));
    }

    @Test
    void lockFailureLeavesExistingEntriesIntact() throws Exception {
        var first = pending(root().resolve("first"));
        var second = pending(root().resolve("second"));
        writeLines(List.of(line(first)));
        Files.createDirectory(root().resolve("pending-cleanup.registry.lock"));

        assertThrows(IOException.class, () -> registry().save(second));
        assertThrows(IOException.class, () -> registry().remove(first.id()));
        assertEquals(List.of(first), registry().load());
    }

    @Test
    void independentRegistriesPreserveConcurrentSavesAndRemovals() throws Exception {
        var first = pending(root().resolve("first"));
        var second = pending(root().resolve("second"));
        var third = pending(root().resolve("third"));
        var a = registry();
        var b = registry();

        runTogether(() -> a.save(first), () -> b.save(second));
        assertEquals(Set.of(first, second), Set.copyOf(registry().load()));

        runTogether(() -> a.remove(first.id()), () -> b.save(third));
        assertEquals(Set.of(second, third), Set.copyOf(registry().load()));
    }

    private void runTogether(org.junit.jupiter.api.function.Executable left,
                             org.junit.jupiter.api.function.Executable right) throws Exception {
        var ready = new CountDownLatch(2);
        try(var executor = Executors.newFixedThreadPool(2)) {
            var tasks = List.of(left, right).stream().map(action -> executor.submit(() -> {
                ready.countDown();
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                assertDoesNotThrow(action);
                return null;
            })).toList();
            for(var task : tasks) task.get(10, TimeUnit.SECONDS);
        }
    }
}