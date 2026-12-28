package koja.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Platform;
import javafx.event.Event;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.TableView;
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

    private static void escape(Node target) {
        Event.fireEvent(target, new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ESCAPE, false, false, false, false));
    }

    /** 표에 포커스가 있어도 Esc는 취소 단추와 같다. 이름을 고치던 중이면 그 고침만 되돌린다. */
    @Test
    void escapeCancelsDialogButOnlyRevertsNameBeingTyped() throws Exception {
        Project project = new Project(Project.CURRENT_VERSION, new Project.Source("없는 영상.mp4", 1_000), null, null,
                List.of(new Speaker("S1", "선수A", true), new Speaker("S2", "선수B", false)), List.of(), List.of(), List.of(), null, Map.of());
        AtomicReference<Project> applied = new AtomicReference<>();
        AtomicInteger cancelled = new AtomicInteger();
        FutureTask<Void> task = new FutureTask<>(() -> {
            Parent content = SpeakerDialog.content(project, applied::set, cancelled::incrementAndGet);
            Scene scene = new Scene(content, 490, 420);
            // 창이 없으면 포커스를 받은 노드도 focused가 되지 않는다.
            Method windowFocused = Scene.class.getDeclaredMethod("setWindowFocused", boolean.class);
            windowFocused.setAccessible(true);
            windowFocused.invoke(scene, true);
            content.applyCss();
            content.layout();

            TableView<?> table = (TableView<?>) content.lookup(".table-view");
            table.requestFocus();
            table.getSelectionModel().select(0);
            escape(table);
            assertEquals(1, cancelled.get());
            escape(table.lookup(".check-box"));
            assertEquals(2, cancelled.get());

            TextField name = table.lookupAll(".text-field").stream().map(n -> (TextField) n)
                    .filter(f -> f.getText().equals("선수A")).findFirst().orElseThrow();
            name.requestFocus();
            assertTrue(name.isFocused());
            name.setText("고침");
            escape(name);
            assertEquals(2, cancelled.get());
            assertEquals("선수A", name.getText());
            escape(name);
            assertEquals(3, cancelled.get());

            assertNull(applied.get());
            content.lookupAll(".button").stream().map(n -> (Button) n).filter(Button::isDefaultButton).findFirst().orElseThrow().fire();
            assertEquals(project.speakers(), applied.get().speakers());
            return null;
        });
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }
}
