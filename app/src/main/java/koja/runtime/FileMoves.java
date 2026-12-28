package koja.runtime;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;

/**
 * 같은 폴더 안의 원자적 이름 바꾸기. 윈도우에서 백신·색인·동기화 프로그램이 방금 쓴 파일을 잠깐 잡고 있으면
 * 실패하므로 짧게 몇 번 다시 시도한다(D-104).
 */
public final class FileMoves {
    /** 저장은 화면 스레드에서도 하므로 1초 안에 포기한다. */
    private static final Duration PATIENCE = Duration.ofSeconds(1);

    @FunctionalInterface
    public interface Move {
        void run() throws IOException;
    }

    private FileMoves() {}

    /** 원자적 이동이 안 되는 파일시스템이면 AtomicMoveNotSupportedException으로 실패시킨다. 비원자적 덮어쓰기는 기존 파일을 잃을 수 있다. */
    public static void replace(Path from, Path to) throws IOException {
        replace(from, to, PATIENCE);
    }

    static void replace(Path from, Path to, Duration patience) throws IOException {
        retry(() -> Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE), patience);
    }

    /** 잠긴 것으로 보이는 실패만 patience 동안 다시 시도한다. 이름 바꾸기와 삭제에 쓴다. */
    public static void retry(Move move, Duration patience) throws IOException {
        long start = System.nanoTime();
        for (long wait = 50; ; wait = Math.min(wait * 2, 1_000)) {
            try {
                move.run();
                return;
            } catch (FileSystemException e) {
                // 윈도우 공유 위반은 하위 타입 없이 FileSystemException으로, 접근 거부는 AccessDeniedException으로 온다.
                boolean maybeLocked = e.getClass() == FileSystemException.class || e instanceof AccessDeniedException;
                if (!maybeLocked || System.nanoTime() - start + wait * 1_000_000 > patience.toNanos()) {
                    throw e;
                }
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }
}
