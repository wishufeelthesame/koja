package koja.media;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import koja.core.ProjectFiles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/** ffmpeg 대신 셸 스크립트를 돌려 실제 영상으로 만들기 어려운 실패를 흉내 낸다. */
@DisabledOnOs(OS.WINDOWS)
class ImporterProcessTest {
    private static final List<String> HARDWARE = List.of("-hwaccel", "videotoolbox");
    private static final String AV1 = "echo '  Stream #0:0: Video: av1 (Main), yuv420p, 1280x720' >&2; exit 1";
    private static final String H264 = "echo '  Stream #0:0: Video: h264 (High), yuv420p, 1280x720' >&2; exit 1";
    private static final String OK = "exit 0";
    private static final String FAIL = "exit 69";
    /** 이름 바꾸기와 삭제를 막는다. 윈도우에서 백신이 파일을 잡은 상황과 같다. */
    private static final String LOCK = "chflags uchg \"$out\"; ";

    @TempDir
    Path tmp;
    private Path project;

    @BeforeEach
    void createProject() throws IOException {
        project = Files.createDirectory(tmp.resolve("프로젝트"));
    }

    /** 단계마다 정한 셸 명령을 돌린다. 받은 인자는 calls에 적는다. */
    private String fake(String probe, String audio, String proxy) throws IOException {
        Path script = Files.writeString(tmp.resolve("ffmpeg"), """
                #!/bin/sh
                echo "$*" >> "%s"
                for out; do :; done
                case "$*" in
                *pcm_s16le*) %s ;;
                *"-f mp4"*) %s ;;
                *) %s ;;
                esac
                """.formatted(tmp.resolve("calls"), audio, proxy, probe));
        assertTrue(script.toFile().setExecutable(true));
        return script.toString();
    }

    private Importer.Result run(String ffmpeg) throws IOException {
        return new Importer(ffmpeg, List.of("enc"), HARDWARE).run(tmp.resolve("원본.webm"), project, (s, f) -> {});
    }

    private List<String> proxyCalls() throws IOException {
        return Files.readAllLines(tmp.resolve("calls")).stream().filter(c -> c.contains("-f mp4")).toList();
    }

    private List<String> projectFiles() throws IOException {
        try (var files = Files.list(project)) {
            return files.map(f -> f.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void av1UsesHardwareDecode() throws IOException {
        Importer.Result r = run(fake(AV1, OK, "case \"$*\" in *'-hwaccel videotoolbox -i '*) exit 0;; esac; exit 69"));
        assertEquals("enc", r.proxyEncoder(), r.proxyError());
        assertEquals(1, proxyCalls().size());
    }

    /** AV1 하드웨어가 없는 맥에서도 소프트웨어 디코더가 있는 ffmpeg면 된다. */
    @Test
    void av1FallsBackToSoftwareDecode() throws IOException {
        Importer.Result r = run(fake(AV1, OK, "case \"$*\" in *-hwaccel*) exit 69;; esac"));
        assertEquals("enc", r.proxyEncoder(), r.proxyError());
        assertEquals(2, proxyCalls().size());
    }

    @Test
    void otherCodecsNeverUseHardwareDecode() throws IOException {
        Importer.Result r = run(fake(H264, OK, FAIL));
        assertNull(r.proxyEncoder());
        assertEquals(1, proxyCalls().size());
        assertFalse(proxyCalls().getFirst().contains("-hwaccel"));
    }

    /** 오류가 이어져 마지막 몇 줄만 남아도, 프록시 단계에서만 알 수 있어도 놓치지 않는다. */
    @Test
    void remembersTruncationAcrossLongLogs() throws IOException {
        String cut = "echo '[in#0/mov,mp4 @ 0x1] stream 0, offset 0x45: partial file' >&2; "
                + "for i in 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3; do echo \"decode error $i\" >&2; done; ";
        assertEquals(1, run(fake(H264, OK, cut + FAIL)).warnings().size());
        for (String file : projectFiles()) {
            Files.delete(project.resolve(file));
        }
        assertEquals(1, run(fake(H264, cut + OK, OK)).warnings().size());
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void waitsForBrieflyLockedFile() throws IOException {
        Importer.Result r = run(fake(H264, OK,
                LOCK + "(sleep 0.4; chflags nouchg \"$out\") </dev/null >/dev/null 2>&1 & exit 0"));
        assertEquals("enc", r.proxyEncoder());
        assertEquals(List.of(ProjectFiles.AUDIO, ProjectFiles.PROXY), projectFiles());
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void undeletableTempFileDoesNotFailTheImport() throws Exception {
        try {
            assertNull(run(fake(H264, OK, LOCK + FAIL)).proxyEncoder());
            assertTrue(projectFiles().contains(ProjectFiles.AUDIO));
        } finally {
            unlock();
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void cancelWhileWaitingForLockRemovesAudio() throws Exception {
        CancelledRun run = cancelOnceAudioIsMoved(LOCK + OK, () -> {});
        assertTrue(run.accepted());
        assertTrue(run.thrown() instanceof CancellationException, String.valueOf(run.thrown()));
        assertFalse(Files.exists(project.resolve(ProjectFiles.AUDIO)));
    }

    /** 프록시 없이 끝난 가져오기는 잠긴 임시 파일을 지우는 동안에도 취소 단추가 눌린다. 취소를 받았다고 하고 성공하면 안 된다. */
    @Test
    @EnabledOnOs(OS.MAC)
    void cancelDuringCleanupMatchesTheResult() throws Exception {
        CancelledRun run = cancelOnceAudioIsMoved(LOCK + FAIL, () -> {});
        assertEquals(run.accepted(), run.thrown() instanceof CancellationException, String.valueOf(run.thrown()));
        assertEquals(run.accepted(), !Files.exists(project.resolve(ProjectFiles.AUDIO)));
    }

    /** 남은 audio.wav는 같은 폴더로 다시 가져오는 것을 막는다. 취소로 끝내면 화면에 아무것도 뜨지 않는다. */
    @Test
    @EnabledOnOs(OS.MAC)
    void cancelReportsAudioItCouldNotDelete() throws Exception {
        CancelledRun run = cancelOnceAudioIsMoved(LOCK + OK, () -> chflags("uchg", project.resolve(ProjectFiles.AUDIO)));
        assertTrue(run.thrown() instanceof IOException, String.valueOf(run.thrown()));
        assertTrue(run.thrown().getMessage().contains(ProjectFiles.AUDIO), run.thrown().getMessage());
        assertTrue(run.thrown().getMessage().contains(project.toString()), run.thrown().getMessage());
    }

    private record CancelledRun(boolean accepted, Throwable thrown) {}

    /** audio.wav가 생긴 직후 beforeCancel을 하고 취소한다. 끝나면 잠금을 푼다. */
    private CancelledRun cancelOnceAudioIsMoved(String proxy, Executable beforeCancel) throws Exception {
        Importer importer = new Importer(fake(H264, OK, proxy), List.of("enc"), HARDWARE);
        CompletableFuture<Throwable> thrown = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                importer.run(tmp.resolve("원본.webm"), project, (s, f) -> {});
                thrown.complete(null);
            } catch (Throwable t) {
                thrown.complete(t);
            }
        });
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                while (!Files.exists(project.resolve(ProjectFiles.AUDIO))) {
                    Thread.sleep(20);
                }
            });
            assertDoesNotThrow(beforeCancel);
            boolean accepted = importer.cancel();
            return new CancelledRun(accepted, thrown.get(8, TimeUnit.SECONDS));
        } finally {
            unlock();
        }
    }

    private void unlock() throws Exception {
        chflags("nouchg", project);
    }

    private static void chflags(String flag, Path path) throws Exception {
        assertEquals(0, new ProcessBuilder("chflags", "-R", flag, path.toString()).start().waitFor());
    }

    /** 창을 거치지 않고 앱이 끝나도 ffmpeg와 임시 파일을 남기지 않는다. */
    @Test
    void appExitStopsFfmpegAndRemovesTempFiles() throws Exception {
        Path pid = tmp.resolve("pid");
        String ffmpeg = fake(H264, "echo $$ > '" + pid + ".tmp'; mv '" + pid + ".tmp' '" + pid + "'; exec sleep 60", OK);
        Process app = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), QuitWhileImporting.class.getName(),
                ffmpeg, project.toString(), pid.toString()).inheritIO().start();
        try {
            assertTrue(app.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, app.exitValue());
            assertFalse(ProcessHandle.of(Long.parseLong(Files.readString(pid).strip())).map(ProcessHandle::isAlive).orElse(false));
            assertEquals(List.of(), projectFiles());
        } finally {
            app.destroyForcibly();
            if (Files.exists(pid)) {
                ProcessHandle.of(Long.parseLong(Files.readString(pid).strip())).ifPresent(ProcessHandle::destroyForcibly);
            }
        }
    }

    static final class QuitWhileImporting {
        public static void main(String[] args) throws Exception {
            Path project = Path.of(args[1]);
            Thread worker = new Thread(() -> {
                try {
                    new Importer(args[0], List.of("enc"), List.of()).run(project.resolve("원본.webm"), project, (s, f) -> {});
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                } catch (CancellationException e) {
                    // 종료 훅이 취소했다.
                }
            });
            worker.setDaemon(true);
            worker.start();
            while (!Files.exists(Path.of(args[2]))) {
                Thread.sleep(20);
            }
            System.exit(0);
        }
    }
}
