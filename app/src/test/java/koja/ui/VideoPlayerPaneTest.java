package koja.ui;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javafx.scene.media.Media;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

class VideoPlayerPaneTest {
    /** JavaFX 재생기는 서버 이름이 든 file: 주소를 열지 못한다. 경로에 서버 이름을 넣은 주소는 연다. */
    @Test
    void networkPathHasNoHostPart() {
        String url = VideoPlayerPane.mediaUrl(URI.create("file://server/share/%ED%95%9C%20a.mp4"));
        assertEquals("file:////server/share/%ED%95%9C%20a.mp4", url);
        assertEquals("//server/share/한 a.mp4", URI.create(url).getPath());
        assertDoesNotThrow(() -> new File(URI.create(url)));
        assertEquals("file:///C:/video/a%20b.mp4", VideoPlayerPane.mediaUrl(URI.create("file:///C:/video/a%20b.mp4")));
    }

    /** 이 컴퓨터의 관리 공유(C$)를 네트워크 경로로 연다. 공유에 들어갈 권한이 없으면 건너뛴다. */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    // JavaFX가 파일을 잡고 있어 테스트가 끝날 때 폴더를 지울 수 없다. 64바이트짜리 파일이라 남겨 둔다.
    void opensNetworkPath(@TempDir(cleanup = CleanupMode.NEVER) Path tmp) throws Exception {
        Path local = mp4Header(tmp).toRealPath();
        String drive = local.getRoot().toString().substring(0, 1);
        Path network = Path.of("\\\\127.0.0.1\\" + drive + "$\\" + local.getRoot().relativize(local));
        assumeTrue(Files.isRegularFile(network), "관리 공유를 열 수 없음: " + network);
        assertEquals(network.toFile(), new File(URI.create(VideoPlayerPane.mediaUrl(network.toUri()))));
        // 바꾸지 않은 주소는 Media까지 만들어지고 재생기가 파일을 열 때 실패한다.
        InvocationTargetException e = assertThrows(InvocationTargetException.class, () -> openLikePlayer(network.toUri().toString()));
        assertEquals(IllegalArgumentException.class, e.getCause().getClass());
        assertDoesNotThrow(() -> openLikePlayer(VideoPlayerPane.mediaUrl(network.toUri())));
    }

    /** MediaPlayer가 파일을 여는 단계만 한다. 소리와 코덱이 필요 없다. */
    private static void openLikePlayer(String url) throws Exception {
        new Media(url);
        Class<?> type = Class.forName("com.sun.media.jfxmedia.locator.Locator");
        Object locator = type.getConstructor(URI.class).newInstance(URI.create(url));
        type.getMethod("init").invoke(locator);
        Object connection = type.getMethod("createConnectionHolder").invoke(locator);
        Class.forName("com.sun.media.jfxmedia.locator.ConnectionHolder").getMethod("closeConnection").invoke(connection);
    }

    @Test
    void playerOpensLocalPath(@TempDir(cleanup = CleanupMode.NEVER) Path tmp) throws Exception {
        Path video = mp4Header(tmp);
        assertDoesNotThrow(() -> openLikePlayer(VideoPlayerPane.mediaUrl(video.toUri())));
    }

    /** JavaFX는 재생 전에 파일 앞부분의 형식 표시만 읽는다. */
    private static Path mp4Header(Path dir) throws IOException {
        byte[] header = new byte[64];
        System.arraycopy("ftypisom".getBytes(StandardCharsets.US_ASCII), 0, header, 4, 8);
        return Files.write(dir.resolve("한글 영상.mp4"), header);
    }
}
