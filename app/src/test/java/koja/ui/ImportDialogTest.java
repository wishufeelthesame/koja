package koja.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.event.Event;
import javafx.scene.control.Label;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.stage.WindowEvent;
import koja.media.Importer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 창을 띄우지 않는다. */
class ImportDialogTest {
    @BeforeAll
    static void startJavaFx() {
        ReviewCellsTest.startJavaFx();
    }

    /** 맥의 Cmd+Q는 메인 창에도 닫기를 요청한다. 가져오는 동안에는 취소만 하고, 끝나면 결과를 처리하기 전에 풀린다. */
    @Test
    void ownerStaysOpenWhileImporting() throws Exception {
        AtomicInteger cancelled = new AtomicInteger();
        AtomicInteger ownerClosed = new AtomicInteger();
        CompletableFuture<Integer> closedWhenDone = new CompletableFuture<>();
        Task<String> task = new Task<>() {
            @Override
            protected String call() {
                return "끝";
            }
        };
        FutureTask<Void> onFx = new FutureTask<>(() -> {
            Stage owner = new Stage();
            owner.setOnCloseRequest(e -> ownerClosed.incrementAndGet());
            Stage dialog = ImportDialog.create(owner, Path.of("영상.mp4"), task, () -> cancelled.incrementAndGet() > 0, value -> {
                requestClose(owner);
                closedWhenDone.complete(ownerClosed.get());
            }, closedWhenDone::completeExceptionally);
            requestClose(owner);
            requestClose(dialog);
            return null;
        });
        Platform.runLater(onFx);
        onFx.get(20, TimeUnit.SECONDS);
        assertEquals(0, ownerClosed.get());
        assertEquals(2, cancelled.get());

        new Thread(task).start();
        assertEquals(1, closedWhenDone.get(20, TimeUnit.SECONDS));
        assertEquals(2, cancelled.get());
    }

    /** 결과가 이미 확정됐으면 곧 프로젝트가 열린다. 취소하는 것처럼 보이면 안 된다. */
    @Test
    void refusedCancelIsNotShownAsCancelling() throws Exception {
        for (boolean accepted : List.of(true, false)) {
            FutureTask<String> onFx = new FutureTask<>(() -> {
                Task<String> task = new Task<>() {
                    @Override
                    protected String call() {
                        return "";
                    }
                };
                Stage dialog = ImportDialog.create(new Stage(), Path.of("영상.mp4"), task, () -> accepted, v -> {}, t -> {});
                requestClose(dialog);
                return dialog.getScene().getRoot().getChildrenUnmodifiable().stream()
                        .filter(Label.class::isInstance).map(n -> ((Label) n).getText()).collect(Collectors.joining("|"));
            });
            Platform.runLater(onFx);
            String shown = onFx.get(20, TimeUnit.SECONDS);
            assertEquals(accepted, shown.contains("취소하는 중"), shown);
        }
    }

    private static void requestClose(Window window) {
        Event.fireEvent(window, new WindowEvent(window, WindowEvent.WINDOW_CLOSE_REQUEST));
    }

    @Test
    void warningCollectsEverythingWorthKnowing() {
        assertEquals("", ImportDialog.warning(new Importer.Result(1_000, "h264_mf", null, List.of())));
        String all = ImportDialog.warning(new Importer.Result(1_000, null, "인코더 오류", List.of("트랙 안내", "끊김 안내")));
        for (String part : List.of("트랙 안내", "끊김 안내", "프록시 영상을 만들지 못했습니다", "인코더 오류")) {
            assertTrue(all.contains(part), all);
        }
    }
}
