package koja.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javafx.application.Platform;
import javafx.scene.control.DialogPane;
import javafx.scene.control.TextArea;
import koja.engine.LlmClient.OutOfMemoryException;
import koja.runtime.FakeLocalServer;
import koja.runtime.LocalServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 처리 실패 알림. 창은 띄우지 않고 내용과 크기만 본다. */
class PipelineDialogAlertTest {
    @BeforeAll
    static void startJavaFx() {
        ReviewCellsTest.startJavaFx();
    }

    @Test
    void keepsAlertSmallAndPutsServerLogInDetails() throws Exception {
        IOException failure = assertThrows(IOException.class, () ->
                LocalServer.builder("llama-server", port -> FakeLocalServer.command("noisy-crash", port))
                        .healthCheck(LocalServer.HealthCheck.httpOk("/"))
                        .start());
        // LlamaServerClient는 메모리 부족이면 다른 예외로 감싼다. 감싸도 로그가 남아야 한다.
        for (IOException e : new IOException[] { failure, new OutOfMemoryException("메모리 부족", failure) }) {
            onFx(() -> {
                DialogPane pane = PipelineDialog.stoppedAlert(false, e, false).getDialogPane();
                double height = height(pane);

                // 1080p 화면을 150% 배율로 쓰면 높이가 720이다.
                assertTrue(height < 600, "알림 높이 " + height);
                assertFalse(pane.getContentText().contains("load_backend"), pane.getContentText());
                assertTrue(pane.getContentText().contains("다시 실행하면"), pane.getContentText());
                String log = assertInstanceOf(TextArea.class, pane.getExpandableContent()).getText();
                assertTrue(log.contains("로그 1 ") && log.contains("로그 100 "), log);

                pane.setExpanded(true);
                double expanded = height(pane);
                assertTrue(expanded > height && expanded < 720, "펼친 알림 높이 " + expanded);
                return null;
            });
        }
    }

    @Test
    void showsNoDetailsWithoutServerLog() throws Exception {
        onFx(() -> {
            assertNull(PipelineDialog.stoppedAlert(false, new IOException("디스크 오류"), false).getDialogPane()
                    .getExpandableContent());
            assertEquals("취소했습니다", PipelineDialog.stoppedAlert(true, new InterruptedException(), false).getHeaderText());
            return null;
        });
    }

    /** 창을 띄우지 않고 재려면 스타일을 직접 적용해야 한다. */
    private static double height(DialogPane pane) {
        pane.applyCss();
        pane.layout();
        return pane.prefHeight(pane.prefWidth(-1));
    }

    private static void onFx(java.util.concurrent.Callable<Void> body) throws Exception {
        FutureTask<Void> task = new FutureTask<>(body);
        Platform.runLater(task);
        task.get(20, TimeUnit.SECONDS);
    }
}
