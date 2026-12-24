package koja.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Platform;
import javafx.event.Event;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import koja.core.Project;
import koja.core.Project.Speaker;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SpeakerDialogTest {
    @BeforeAll
    static void startJavaFx() {
        ReviewCellsTest.startJavaFx();
    }

    @Test
    void typedNewSpeakerIsNotLost() throws Exception {
        Project project = new Project(Project.CURRENT_VERSION, new Project.Source("없는 영상.mp4", 1_000), null, null,
                List.of(new Speaker("S1", "선수A", true)), List.of(), List.of(), List.of(), null, Map.of());
        AtomicReference<Project> applied = new AtomicReference<>();
        FutureTask<Void> task = new FutureTask<>(() -> {
            Parent content = SpeakerDialog.content(project, applied::set, () -> {});
            new Scene(content, 490, 420);
            content.applyCss();
            content.layout();
            TextField newName = content.lookupAll(".text-field").stream().map(n -> (TextField) n)
                    .filter(f -> f.getPromptText() != null && f.getPromptText().startsWith("새 화자")).findFirst().orElseThrow();
            // Enter는 창을 적용하고 닫는 대신 화자를 추가한다.
            newName.setText("선수B");
            Event.fireEvent(newName, new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER, false, false, false, false));
            assertNull(applied.get());
            assertEquals("", newName.getText());
            // 추가를 누르지 않고 적용해도 치던 이름이 들어간다.
            newName.setText("선수C");
            content.lookupAll(".button").stream().map(n -> (Button) n).filter(Button::isDefaultButton).findFirst().orElseThrow().fire();
            return null;
        });
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
        assertEquals(List.of(new Speaker("S1", "선수A", true), new Speaker("M1", "선수B", true), new Speaker("M2", "선수C", true)),
                applied.get().speakers());
    }
}
