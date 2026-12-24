package koja.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javafx.application.Platform;
import javafx.event.Event;
import javafx.stage.Stage;
import javafx.stage.WindowEvent;
import koja.core.Project;
import koja.core.Project.Meta;
import koja.ui.ExportDialog.MetaFields;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ExportDialogTest {
    private static final Meta META = new Meta("앞\n뒤", "주제 첫 줄\n둘째 줄\n", List.of("선수\nA", " 선수B"));
    private static final Project PROJECT = new Project(Project.CURRENT_VERSION, new Project.Source("sample.mp4", 1_000),
            META, null, List.of(), List.of(), List.of(), List.of(), null, Map.of());

    @BeforeAll
    static void startJavaFx() {
        ReviewCellsTest.startJavaFx();
    }

    /** 맥의 Cmd+Q는 모든 창에 닫기를 요청한다. 내보내는 동안에는 어느 창도 닫지 않고 취소만 한다. */
    @Test
    void windowsStayOpenWhileExporting() throws Exception {
        FutureTask<Void> onFx = new FutureTask<>(() -> {
            List<Stage> windows = List.of(new Stage(), new Stage());
            AtomicInteger closeHandled = new AtomicInteger();
            windows.forEach(w -> w.setOnCloseRequest(e -> closeHandled.incrementAndGet()));
            AtomicInteger stopped = new AtomicInteger();
            Runnable allowClose = ExportDialog.holdOpen(stopped::incrementAndGet, windows.toArray(Stage[]::new));

            windows.forEach(w -> Event.fireEvent(w, new WindowEvent(w, WindowEvent.WINDOW_CLOSE_REQUEST)));
            assertEquals(2, stopped.get());
            // 메인 창의 저장 확인도 뜨지 않는다.
            assertEquals(0, closeHandled.get());

            allowClose.run();
            windows.forEach(w -> Event.fireEvent(w, new WindowEvent(w, WindowEvent.WINDOW_CLOSE_REQUEST)));
            assertEquals(2, stopped.get());
            assertEquals(2, closeHandled.get());
            return null;
        });
        Platform.runLater(onFx);
        onFx.get(20, TimeUnit.SECONDS);
    }

    @Test
    void untouchedFieldsKeepProjectMeta() {
        assertSame(PROJECT, ReviewEdits.setMeta(PROJECT, new MetaFields(META).submit()));
    }

    @Test
    void editingOneFieldKeepsTheOthers() {
        MetaFields title = new MetaFields(META);
        title.title.setText(" 새 제목 ");
        assertEquals(new Meta("새 제목", META.topic(), META.participants()),
                ReviewEdits.setMeta(PROJECT, title.submit()).meta());

        MetaFields topic = new MetaFields(META);
        topic.topic.setText("");
        assertEquals(new Meta(META.title(), "", META.participants()),
                ReviewEdits.setMeta(PROJECT, topic.submit()).meta());

        MetaFields participants = new MetaFields(META);
        participants.participants.setText("선수A\n\n인터뷰어B");
        assertEquals(new Meta(META.title(), META.topic(), List.of("선수A", "인터뷰어B")),
                ReviewEdits.setMeta(PROJECT, participants.submit()).meta());
    }

    /** 내보내기가 실패하면 창이 남아 같은 입력칸으로 다시 제출한다. */
    @Test
    void resubmittingComparesWithTheLastSubmission() {
        MetaFields fields = new MetaFields(META);
        fields.title.setText("임시 제목");
        fields.topic.setText("");
        fields.participants.setText("");
        Project first = ReviewEdits.setMeta(PROJECT, fields.submit());
        assertEquals(new Meta("임시 제목", "", List.of()), first.meta());
        // 손대지 않고 다시 제출하면 그대로다.
        assertSame(first, ReviewEdits.setMeta(first, fields.submit()));

        // 처음 보였던 글자를 다시 입력해도 옛 줄바꿈이 돌아오지 않고 입력한 대로 들어간다.
        fields.title.setText("앞뒤");
        fields.topic.setText("주제 첫 줄둘째 줄");
        fields.participants.setText("선수\nA\n선수B");
        assertEquals(new Meta("앞뒤", "주제 첫 줄둘째 줄", List.of("선수", "A", "선수B")),
                ReviewEdits.setMeta(first, fields.submit()).meta());
    }

    @Test
    void untouchedFieldsKeepProjectMetaOnEverySubmission() {
        MetaFields fields = new MetaFields(META);
        fields.title.setText("새 제목");
        Project first = ReviewEdits.setMeta(PROJECT, fields.submit());
        fields.title.setText("다른 제목");
        assertEquals(new Meta("다른 제목", META.topic(), META.participants()),
                ReviewEdits.setMeta(first, fields.submit()).meta());
    }

    @Test
    void missingMetaCanBeFilled() {
        MetaFields fields = new MetaFields(null);
        assertEquals(new Meta("", "", List.of()), ReviewEdits.normalized(fields.submit()));
        fields.title.setText("제목");
        assertEquals(new Meta("제목", "", List.of()), ReviewEdits.normalized(fields.submit()));
    }
}
