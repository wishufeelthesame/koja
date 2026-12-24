package koja.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WhisperServerTest {
    @Test
    void cudaDirGoesFirstOnWindowsPath(@TempDir Path dir) throws IOException {
        Path root = dir.resolve("앱 폴더/koja");
        Path exe = root.resolve("whisper").resolve("whisper-server.exe");
        Path cuda = Files.createDirectories(root.resolve("cuda"));
        Map<String, String> env = WhisperServer.environment(exe, "Windows 11", Map.of("Path", "C:\\Windows", "TEMP", "t"));
        assertEquals(1, env.size());
        String path = env.get("Path");
        assertTrue(path.startsWith(cuda.toString()), path);
        assertTrue(path.endsWith("C:\\Windows"), path);
        assertEquals(Map.of("PATH", cuda.toString()), WhisperServer.environment(exe, "Windows 11", Map.of()));
    }

    @Test
    void noPathChangeWithoutCudaOrOnMac(@TempDir Path dir) throws IOException {
        Path exe = dir.resolve("koja/whisper/whisper-server.exe");
        assertEquals(Map.of(), WhisperServer.environment(exe, "Windows 11", Map.of("PATH", "x")));
        Files.createDirectories(dir.resolve("koja/cuda"));
        assertEquals(Map.of(), WhisperServer.environment(exe, "Mac OS X", Map.of("PATH", "x")));
    }

    @Test
    void downloadedEngineOnlyWithoutBundleOrEnv() {
        Optional<Path> bundled = Optional.of(Path.of("bundled", "whisper-server"));
        Optional<Path> downloaded = Optional.of(Path.of("engines", "whisper", "whisper-server.exe"));
        assertEquals(bundled, WhisperServer.local(bundled, null, () -> downloaded));
        assertEquals(Optional.empty(), WhisperServer.local(Optional.empty(), "/env/whisper-server", () -> downloaded));
        assertEquals(downloaded, WhisperServer.local(Optional.empty(), " ", () -> downloaded));
    }

    @Test
    void missingExecutableIsReportedBeforeDownload(@TempDir Path dir) throws IOException {
        Path bin = Files.createDirectories(dir.resolve("도구 폴더"));
        String path = dir.resolve("없는 폴더") + File.pathSeparator + bin;
        String exe = bin.resolve("whisper-server").toString();
        for (String missing : List.of("whisper-server", exe)) {
            IOException e = assertThrows(IOException.class, () -> WhisperServer.requireExecutable(missing, "Mac OS X", path));
            assertTrue(e.getMessage().contains(missing) && e.getMessage().contains("KOJA_WHISPER_SERVER"), e.getMessage());
        }
        assertThrows(IOException.class, () -> WhisperServer.requireExecutable(null, "Mac OS X", path));
        assertThrows(IOException.class, () -> WhisperServer.requireExecutable(exe, "Windows 11", path));
        // 경로로 쓸 수 없는 값(윈도우에서 따옴표로 감싼 경로 등)도 같은 안내로 끝난다.
        assertThrows(IOException.class, () -> WhisperServer.requireExecutable("a\0b", "Windows 11", path));
        // 윈도우는 이름만 주면 PATH 밖도 찾으므로 막지 않는다.
        WhisperServer.requireExecutable("whisper-server", "Windows 11", path);

        Files.createFile(bin.resolve("whisper-server.exe"));
        WhisperServer.requireExecutable(exe, "Windows 11", path);
        Files.createFile(Path.of(exe));
        if (!AppPaths.isWindows()) { // 윈도우에는 실행 권한 비트가 없다.
            for (String notExecutable : List.of("whisper-server", exe)) {
                assertThrows(IOException.class, () -> WhisperServer.requireExecutable(notExecutable, "Mac OS X", path));
            }
        }
        assertTrue(Path.of(exe).toFile().setExecutable(true));
        WhisperServer.requireExecutable("whisper-server", "Mac OS X", path);
        WhisperServer.requireExecutable(exe, "Mac OS X", path);
    }

    @Test
    void fallsBackToEnvThenPath() {
        assertEquals(Path.of("/env/whisper-server").toAbsolutePath().toString(), WhisperServer.fallback("/env/whisper-server"));
        assertEquals("whisper-server", WhisperServer.fallback(" "));
        assertEquals("whisper-server", WhisperServer.fallback(null));
        assertEquals("my-whisper", WhisperServer.fallback("my-whisper"));
        assertEquals(Path.of("build", "whisper-server").toAbsolutePath().toString(),
                WhisperServer.fallback(Path.of("build", "whisper-server").toString()));
    }
}
