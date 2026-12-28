package koja.ui;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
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
    /** JavaFX는 서버 이름이 든 file: 주소를 열지 못한다. 경로에 서버 이름을 넣은 주소는 연다. */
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
    // Media가 파일을 잡고 있어 테스트가 끝날 때 폴더를 지울 수 없다. 64바이트짜리 파일이라 남겨 둔다.
    void opensNetworkPath(@TempDir(cleanup = CleanupMode.NEVER) Path tmp) throws Exception {
        // Media는 만들 때 파일 앞부분의 형식 표시까지만 읽는다.
        byte[] header = new byte[64];
        System.arraycopy("ftypisom".getBytes(StandardCharsets.US_ASCII), 0, header, 4, 8);
        Path local = Files.write(tmp.resolve("한글 영상.mp4"), header).toRealPath();
        String drive = local.getRoot().toString().substring(0, 1);
        Path network = Path.of("\\\\127.0.0.1\\" + drive + "$\\" + local.getRoot().relativize(local));
        assumeTrue(Files.isRegularFile(network), "관리 공유를 열 수 없음: " + network);
        assertEquals(network.toFile(), new File(URI.create(VideoPlayerPane.mediaUrl(network.toUri()))));
        assertThrows(RuntimeException.class, () -> new Media(network.toUri().toString()));
        assertDoesNotThrow(() -> new Media(VideoPlayerPane.mediaUrl(network.toUri())));
    }
}
