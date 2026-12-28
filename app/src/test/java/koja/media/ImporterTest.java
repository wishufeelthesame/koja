package koja.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import koja.core.ProjectFiles;
import koja.runtime.Ffmpeg;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ffmpeg가 있을 때만 돈다. 없으면 건너뛴다. */
class ImporterTest {
    @TempDir
    static Path tmp;
    static Path video;

    @BeforeAll
    static void makeVideo() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("원본 폴더"));
        video = dir.resolve("테스트 영상.mkv");
        assumeTrue(ffmpeg("-f", "lavfi", "-i", "testsrc=size=320x240:rate=25:duration=3",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=3",
                "-c:v", "mpeg4", "-c:a", "pcm_s16le", video.toString()), "ffmpeg 없음");
    }

    private static boolean ffmpeg(String... args) throws InterruptedException {
        List<String> command = new ArrayList<>(List.of(Ffmpeg.executable(), "-hide_banner", "-loglevel", "error", "-y"));
        command.addAll(List.of(args));
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            return p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static List<String> warnings(Path source, String project) throws IOException {
        Path dir = Files.createDirectories(tmp.resolve(project));
        return new Importer(Ffmpeg.executable(), List.of("mpeg4"), List.of()).run(source, dir, (s, f) -> {}).warnings();
    }

    @Test
    void warnsWhenSourceIsCutOff() throws IOException {
        byte[] whole = Files.readAllBytes(video);
        Path cut = Files.write(tmp.resolve("잘린 영상.mkv"), Arrays.copyOf(whole, whole.length * 6 / 10));
        List<String> warnings = warnings(cut, "프로젝트 6");
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("발언이 빠졌을 수 있습니다"), warnings.toString());
    }

    /** MKV의 Duration은 시작 시각까지 더한 값이라 실제 길이보다 길다. */
    @Test
    void noWarningWhenSourceStartsLate() throws Exception {
        Path late = tmp.resolve("100초에 시작.mkv");
        assertTrue(ffmpeg("-i", video.toString(), "-c", "copy", "-output_ts_offset", "100", late.toString()));
        assertEquals(List.of(), warnings(late, "프로젝트 7"));
        assertEquals(List.of(), warnings(video, "프로젝트 8"));
    }

    @Test
    void warnsAboutUnusedAudioTracks() throws Exception {
        Path two = tmp.resolve("트랙 둘.mkv");
        assertTrue(ffmpeg("-i", video.toString(), "-map", "0:v", "-map", "0:a", "-map", "0:a", "-c", "copy", two.toString()));
        List<String> warnings = warnings(two, "프로젝트 9");
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("오디오 트랙이 2개"), warnings.toString());
    }

    @Test
    void makesAudioAndProxy() throws IOException {
        // 인자·파일 처리 확인용. 어느 ffmpeg에나 있는 소프트웨어 인코더를 쓴다.
        Path dir = Files.createDirectories(tmp.resolve("프로젝트 1"));
        Importer.Result r = new Importer(Ffmpeg.executable(), List.of("mpeg4"), List.of()).run(video, dir, (s, f) -> {});
        assertEquals(3_000, r.durationMs(), 100);
        assertEquals("mpeg4", r.proxyEncoder(), r.proxyError());
        assertTrue(Files.size(dir.resolve(ProjectFiles.AUDIO)) > 90_000); // 16kHz·16비트·3초 ≈ 96KB
        assertTrue(Files.size(dir.resolve(ProjectFiles.PROXY)) > 0);
        try (var files = Files.list(dir)) {
            assertFalse(files.anyMatch(f -> f.toString().endsWith(".part")));
        }
        // 다시 돌려도 기존 결과를 덮지 않는다.
        assertThrows(IOException.class, () -> new Importer(Ffmpeg.executable(), List.of("mpeg4"), List.of()).run(video, dir, (s, f) -> {}));
    }

    @Test
    void osEncoderWhenAvailable() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("프로젝트 5"));
        Importer.Result r = new Importer(Ffmpeg.executable(), Ffmpeg.h264Encoders(), List.of()).run(video, dir, (s, f) -> {});
        assumeTrue(r.proxyEncoder() != null, "이 환경에서 쓸 수 있는 OS H.264 인코더 없음: " + r.proxyError());
        assertTrue(Files.size(dir.resolve(ProjectFiles.PROXY)) > 0);
    }

    @Test
    void noEncoderKeepsAudio() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("프로젝트 2"));
        Importer.Result r = new Importer(Ffmpeg.executable(), List.of("no_such_encoder"), List.of()).run(video, dir, (s, f) -> {});
        assertEquals(null, r.proxyEncoder());
        assertTrue(Files.exists(dir.resolve(ProjectFiles.AUDIO)));
        assertFalse(Files.exists(dir.resolve(ProjectFiles.PROXY)));
        assertFalse(Files.exists(dir.resolve(ProjectFiles.PROXY + ".part")));
    }

    @Test
    void cancelLeavesNoPartialFiles() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("프로젝트 4"));
        Importer importer = new Importer(Ffmpeg.executable(), List.of("mpeg4"), List.of());
        assertThrows(CancellationException.class, () -> importer.run(video, dir, (s, f) -> {
            if (f >= 0) {
                importer.cancel();
            }
        }));
        try (var files = Files.list(dir)) {
            assertEquals(List.of(), files.toList());
        }
    }

    @Test
    void missingFileFails() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("프로젝트 3"));
        assertThrows(IOException.class, () -> new Importer(Ffmpeg.executable(), List.of(), List.of())
                .run(tmp.resolve("없는 파일.mp4"), dir, (s, f) -> {}));
        assertFalse(Files.exists(dir.resolve(ProjectFiles.AUDIO)));
    }
}
