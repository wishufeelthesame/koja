package koja.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileMovesTest {
    // 윈도우: 공유 위반(다른 프로세스가 사용 중)과 접근 거부
    private static final List<FileSystemException> LOCKED =
            List.of(new FileSystemException("a", "b", "사용 중"), new AccessDeniedException("a"));

    @Test
    void replacesFileAndRenamesFolder(@TempDir Path temp) throws IOException {
        Path dir = Files.createDirectories(temp.resolve("한글 폴더"));
        Path to = Files.writeString(dir.resolve("a.json"), "old");
        FileMoves.replace(Files.writeString(dir.resolve("a.tmp"), "new"), to);
        assertEquals("new", Files.readString(to));
        assertFalse(Files.exists(dir.resolve("a.tmp")));

        Files.writeString(Files.createDirectories(dir.resolve(".staging")).resolve("x.dll"), "x");
        FileMoves.replace(dir.resolve(".staging"), dir.resolve("engine"));
        assertEquals("x", Files.readString(dir.resolve("engine").resolve("x.dll")));
    }

    @Test
    void retriesWhileFileIsLocked() throws IOException {
        for (FileSystemException locked : LOCKED) {
            AtomicInteger tries = new AtomicInteger();
            FileMoves.retry(() -> {
                if (tries.incrementAndGet() < 3) {
                    throw locked;
                }
            }, Duration.ofSeconds(5));
            assertEquals(3, tries.get());
        }
    }

    @Test
    void givesUpWithTheOriginalErrorWhenLockStays() {
        AtomicInteger tries = new AtomicInteger();
        assertSame(LOCKED.getFirst(), assertThrows(IOException.class, () -> FileMoves.retry(() -> {
            tries.incrementAndGet();
            throw LOCKED.getFirst();
        }, Duration.ofMillis(200))));
        assertTrue(tries.get() > 1);
    }

    @Test
    void otherErrorsFailAtOnce() {
        for (IOException error : List.of(new NoSuchFileException("a"), new DirectoryNotEmptyException("a"),
                new AtomicMoveNotSupportedException("a", "b", "x"), new IOException("x"))) {
            AtomicInteger tries = new AtomicInteger();
            assertSame(error, assertThrows(IOException.class, () -> FileMoves.retry(() -> {
                tries.incrementAndGet();
                throw error;
            }, Duration.ofSeconds(5))));
            assertEquals(1, tries.get());
        }
    }

    @Test
    void interruptStopsWaiting() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(AccessDeniedException.class, () -> FileMoves.retry(() -> {
                throw new AccessDeniedException("a");
            }, Duration.ofSeconds(30)));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
