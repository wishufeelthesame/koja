package koja.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javafx.application.Platform;
import javafx.event.Event;
import javafx.event.EventType;
import javafx.geometry.Bounds;
import javafx.geometry.Orientation;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBase;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Labeled;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollBar;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.control.TitledPane;
import javafx.scene.control.Tooltip;
import javafx.scene.control.skin.ComboBoxListViewSkin;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.PickResult;
import javafx.scene.text.Text;
import javafx.stage.Stage;
import koja.core.Project;
import koja.core.Project.Flag;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import koja.core.Project.Speaker;
import koja.core.Project.SttSegment;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 검수 화면을 띄우지 않은 창에 올리고 표에 마우스·키 이벤트를 보내 편집을 끝낸다. */
class ReviewViewTest {
    private static final int KIND = 1;
    private static final int SPEAKER = 2;
    private static final int KO = 3;
    private static final int JA = 4;

    @TempDir
    Path dir;
    private ReviewView view;
    private TableView<Row> table;

    @BeforeAll
    static void startJavaFx() {
        ReviewCellsTest.startJavaFx();
    }

    @BeforeEach
    void open() throws Exception {
        fx(() -> {
            view = new ReviewView();
            Scene scene = new Scene(view, 1280, 690);
            // 띄우지 않은 창에 올린다. 드롭다운의 목록 창은 뜨지 않지만 목록은 실제 이벤트를 처리한다.
            new Stage().setScene(scene);
            // 띄우지 않은 창에서는 포커스를 받은 노드도 focused가 되지 않는다. 앱처럼 포커스 이동까지 재현하려고 창이 활성인 상태로 둔다.
            Method windowFocused = Scene.class.getDeclaredMethod("setWindowFocused", boolean.class);
            windowFocused.setAccessible(true);
            windowFocused.invoke(scene, true);
            view.show(project(60, "원문"), dir.resolve("project.json"));
            layout();
            @SuppressWarnings("unchecked")
            TableView<Row> found = (TableView<Row>) view.lookup(".table-view");
            table = found;
            return null;
        });
    }

    private static Project project(int count, String ko) {
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(new Row("r" + i, RowKind.LINE, i * 1_000L, null, ko + i, "訳" + i, List.of(i), List.of()));
        }
        return project(rows);
    }

    private static Project project(List<Row> rows) {
        return new Project(Project.CURRENT_VERSION, new Project.Source("없는 영상.mp4", 60_000),
                new Project.Meta("테스트", "", List.of()), null, List.of(), List.of(), rows, List.of(), null, Map.of());
    }

    private static <T> T fx(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        Platform.runLater(task);
        return task.get(30, TimeUnit.SECONDS);
    }

    /** 이벤트 처리가 끝난 뒤로 미룬 표 갱신까지 마친다. */
    private void settle() throws Exception {
        fx(() -> {
            layout();
            return null;
        });
    }

    private void layout() {
        view.applyCss();
        view.layout();
    }

    private TableCell<?, ?> cell(int row, int column) {
        return view.lookupAll(".table-cell").stream()
                .filter(n -> n instanceof TableCell<?, ?> c && c.isVisible() && c.getTableRow() != null
                        && c.getTableRow().isVisible() && c.getIndex() == row
                        && c.getTableColumn() == table.getColumns().get(column))
                .map(n -> (TableCell<?, ?>) n).findFirst().orElseThrow();
    }

    private void click(int row, int column) {
        TableCell<?, ?> cell = cell(row, column);
        mouse(cell, MouseEvent.MOUSE_PRESSED);
        mouse(cell, MouseEvent.MOUSE_RELEASED);
    }

    /** 실제 마우스처럼 누르기와 떼기 사이에 미뤄 둔 표 갱신이 끼어든다. */
    private void clickSlowly(int row, int column) throws Exception {
        TableCell<?, ?> cell = fx(() -> {
            TableCell<?, ?> found = cell(row, column);
            mouse(found, MouseEvent.MOUSE_PRESSED);
            return found;
        });
        settle();
        fx(() -> {
            mouse(cell, MouseEvent.MOUSE_RELEASED);
            return null;
        });
        settle();
    }

    private static void mouse(TableCell<?, ?> cell, EventType<MouseEvent> type) {
        mouse(cell, type, false);
    }

    private static void mouse(Node cell, EventType<MouseEvent> type, boolean touch) {
        mouse(cell, type, touch, MouseButton.PRIMARY);
    }

    private static void mouse(Node cell, EventType<MouseEvent> type, boolean touch, MouseButton button) {
        Bounds b = cell.localToScene(cell.getBoundsInLocal());
        mouse(cell, type, touch, button, b.getCenterX(), b.getCenterY());
    }

    /** 누른 채 끌면 마우스가 어디에 있든 이벤트는 누른 노드로 온다. x·y는 그때의 마우스 자리다. */
    private static void mouse(
            Node cell, EventType<MouseEvent> type, boolean touch, MouseButton button, double x, double y) {
        boolean down = type != MouseEvent.MOUSE_RELEASED;
        Event.fireEvent(cell, new MouseEvent(type, x, y, 0, 0, button, 1,
                false, false, false, false, down && button == MouseButton.PRIMARY, false,
                down && button == MouseButton.SECONDARY, touch, false, true, null));
    }

    private static ListCell<?> item(ListView<?> list, int index) {
        list.applyCss();
        list.layout();
        return list.lookupAll(".list-cell").stream().map(n -> (ListCell<?>) n)
                .filter(c -> c.getIndex() == index).findFirst().orElseThrow();
    }

    /** 칸을 두 번 눌러 편집을 시작하고 글을 바꾼다(typed가 null이면 그대로 둔다). */
    private TextField type(int row, int column, String typed) {
        click(row, column);
        click(row, column);
        layout();
        TableCell<?, ?> cell = cell(row, column);
        assertTrue(cell.isEditing());
        TextField field = (TextField) cell.getGraphic();
        assertTrue(field.isFocused());
        if (typed != null) {
            field.setText(typed);
        }
        return field;
    }

    private String ko(int row) {
        return view.edited().rows().get(row).ko();
    }

    private String ja(int row) {
        return view.edited().rows().get(row).ja();
    }

    @Test
    void clickingAnotherRowKeepsTyping() throws Exception {
        fx(() -> {
            type(1, KO, "고침");
            click(4, KO);
            return null;
        });
        settle();
        fx(() -> {
            assertEquals("고침", ko(1));
            assertEquals("고침", cell(1, KO).getText());
            assertTrue(view.dirty());
            // 누른 행이 선택된 채로 남는다.
            assertEquals(4, table.getSelectionModel().getSelectedIndex());

            type(4, JA, "直し");
            click(2, 0);
            return null;
        });
        settle();
        fx(() -> {
            assertEquals("直し", ja(4));
            assertEquals(2, table.getSelectionModel().getSelectedIndex());
            assertEquals(project(60, "원문").rows().get(2), view.edited().rows().get(2));
            return null;
        });
    }

    @Test
    void clickingAnotherTextCellOfSameRowKeepsTyping() throws Exception {
        fx(() -> {
            type(1, KO, "고침");
            click(1, JA);
            return null;
        });
        settle();
        fx(() -> {
            assertEquals("고침", ko(1));
            type(1, JA, "直し");
            click(1, KO);
            return null;
        });
        settle();
        fx(() -> {
            assertEquals("고침", ko(1));
            assertEquals("直し", ja(1));
            return null;
        });
    }

    @Test
    void tableRefreshBetweenPressAndReleaseKeepsClickTarget() throws Exception {
        fx(() -> type(1, KO, "고침"));
        clickSlowly(1, JA);
        fx(() -> {
            assertEquals("고침", ko(1));
            assertEquals("고침", cell(1, KO).getText());
            // 같은 행의 다른 칸은 한 번만 눌러도 편집이 시작된다.
            assertTrue(cell(1, JA).isEditing());
            assertEquals(1, table.getSelectionModel().getSelectedIndex());
            ((TextField) cell(1, JA).getGraphic()).setText("直し");
            return null;
        });
        clickSlowly(4, KO);
        fx(() -> {
            assertEquals("直し", ja(1));
            assertEquals("直し", cell(1, JA).getText());
            assertEquals(4, table.getSelectionModel().getSelectedIndex());
            return null;
        });
        clickSlowly(4, KO);
        fx(() -> {
            assertTrue(cell(4, KO).isEditing());
            return null;
        });
    }

    @Test
    void enterKeepsTypingAndSelection() throws Exception {
        fx(() -> {
            TextField field = type(1, KO, "고침");
            Event.fireEvent(field, new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER, false, false, false, false));
            return null;
        });
        settle();
        fx(() -> {
            assertNull(table.getEditingCell());
            assertEquals("고침", ko(1));
            assertEquals("고침", cell(1, KO).getText());
            assertEquals(1, table.getSelectionModel().getSelectedIndex());
            return null;
        });
    }

    @Test
    void changingKindAfterTypingKeepsBoth() throws Exception {
        for (int target : new int[] { 1, 4 }) {
            fx(() -> type(1, KO, "고침" + target));
            if (target != 1) {
                clickSlowly(target, KIND);
            }
            fx(() -> {
                click(target, KIND);
                ListView<?> list = openedList(target, KIND);
                press(list, KeyCode.DOWN);
                press(list, KeyCode.ENTER);
                return null;
            });
            settle();
            fx(() -> {
                assertEquals("고침" + target, ko(1));
                assertEquals(RowKind.QUESTION_KO, view.edited().rows().get(target).kind());
                return null;
            });
        }
    }

    /** 편집 중인 드롭다운이 연 목록. */
    private ListView<?> openedList(int row, int column) {
        layout();
        ComboBox<?> box = (ComboBox<?>) cell(row, column).getGraphic();
        assertTrue(box.isShowing());
        return (ListView<?>) ((ComboBoxListViewSkin<?>) box.getSkin()).getPopupContent();
    }

    private ListView<?> openList(int row, int column) throws Exception {
        clickSlowly(row, column);
        // 이미 고른 행이면 첫 클릭에 열린다.
        if (!fx(() -> cell(row, column).isEditing())) {
            clickSlowly(row, column);
        }
        return fx(() -> openedList(row, column));
    }

    private static void press(Node node, KeyCode code) {
        Event.fireEvent(node, new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, false, false, false, false));
    }

    private void pressAndSettle(Node node, KeyCode code) throws Exception {
        fx(() -> {
            press(node, code);
            return null;
        });
        settle();
    }

    private Row row(int row) throws Exception {
        return fx(() -> view.edited().rows().get(row));
    }

    private void assertClosedUnchanged(Row before, int row, int column) throws Exception {
        assertEquals(before, row(row));
        fx(() -> {
            // 닫힌 드롭다운이 칸에 남으면 방향키가 다시 값을 바로 바꾼다.
            assertFalse(cell(row, column).isEditing());
            assertNull(cell(row, column).getGraphic());
            return null;
        });
    }

    private void showWithSpeakers() throws Exception {
        fx(() -> {
            Project p = project(3, "원문");
            List<Row> rows = p.rows().stream().map(r -> new Row(r.id(), r.kind(), r.startMs(), "S1", r.ko(), r.ja(),
                    r.segIds(), List.of(Flag.SPEAKER_UNSURE))).toList();
            view.show(ReviewEdits.copy(p, null, List.of(new Speaker("S1", "선수A", true), new Speaker("S2", "선수B", true)),
                    rows, List.of()), dir.resolve("project.json"));
            layout();
            return null;
        });
    }

    @Test
    void arrowKeysInListDoNotCommitUntilEnter() throws Exception {
        showWithSpeakers();
        for (int column : new int[] { KIND, SPEAKER }) {
            Row before = row(1);
            ListView<?> list = openList(1, column);
            pressAndSettle(list, KeyCode.DOWN);
            assertEquals(before, row(1));
            assertTrue(fx(() -> cell(1, column).isEditing()));
            pressAndSettle(list, KeyCode.ENTER);
            Row after = row(1);
            assertEquals(RowKind.QUESTION_KO, after.kind());
            assertEquals(column == KIND ? "S1" : "S2", after.speakerId());
            assertFalse(fx(() -> cell(1, column).isEditing()));
        }
    }

    @Test
    void closingListWithoutChoosingKeepsValue() throws Exception {
        showWithSpeakers();
        for (int column : new int[] { KIND, SPEAKER }) {
            Row before = row(1);
            ListView<?> list = openList(1, column);
            pressAndSettle(list, KeyCode.DOWN);
            pressAndSettle(list, KeyCode.ESCAPE);
            assertClosedUnchanged(before, 1, column);

            // 목록 바깥을 누르면 JavaFX가 목록을 닫는다.
            ListView<?> again = openList(1, column);
            pressAndSettle(again, KeyCode.DOWN);
            fx(() -> {
                ((ComboBox<?>) cell(1, column).getGraphic()).hide();
                return null;
            });
            settle();
            assertClosedUnchanged(before, 1, column);

            // 스크롤 막대를 누른 것은 고른 것이 아니다. 목록이 열린 채이고, 바깥을 누르면 취소된다.
            ListView<?> scrolled = openList(1, column);
            pressAndSettle(scrolled, KeyCode.DOWN);
            fx(() -> {
                scrolled.applyCss();
                scrolled.layout();
                Node track = scrolled.lookup(".track");
                mouse(track, MouseEvent.MOUSE_PRESSED, false);
                mouse(track, MouseEvent.MOUSE_RELEASED, false);
                ComboBox<?> box = (ComboBox<?>) cell(1, column).getGraphic();
                assertTrue(box.isShowing());
                box.hide();
                return null;
            });
            settle();
            assertClosedUnchanged(before, 1, column);

            // 같은 값을 다시 골라도 플래그까지 그대로다.
            ListView<?> same = openList(1, column);
            pressAndSettle(same, KeyCode.ENTER);
            assertClosedUnchanged(before, 1, column);
        }
    }

    /** 목록 바깥을 누르면, 그 누르기의 처리 도중에 목록이 닫힌다. */
    @Test
    void clickingAnotherRowClosesListAndSelectsClickedRow() throws Exception {
        Row before = row(1);
        ListView<?> list = openList(1, KIND);
        TableCell<?, ?> other = fx(() -> {
            press(list, KeyCode.DOWN);
            ((ComboBox<?>) cell(1, KIND).getGraphic()).hide();
            TableCell<?, ?> found = cell(4, KO);
            mouse(found, MouseEvent.MOUSE_PRESSED);
            return found;
        });
        settle();
        fx(() -> {
            mouse(other, MouseEvent.MOUSE_RELEASED);
            return null;
        });
        settle();
        assertClosedUnchanged(before, 1, KIND);
        assertEquals(4, fx(() -> table.getSelectionModel().getSelectedIndex()));
    }

    /** 닫힌 목록의 마무리는 이벤트 뒤로 미뤄진다. 그 사이 같은 칸을 다시 열었으면 새 편집을 닫지 않는다. */
    @Test
    void reopeningListRightAfterClosingKeepsItOpen() throws Exception {
        openList(1, KIND);
        fx(() -> {
            TableCell<?, ?> kind = cell(1, KIND);
            ((ComboBox<?>) kind.getGraphic()).hide();
            kind.cancelEdit();
            kind.startEdit();
            return null;
        });
        settle();
        fx(() -> {
            assertTrue(cell(1, KIND).isEditing());
            return openedList(1, KIND);
        });
    }

    /** 오른쪽 단추, 빈 줄, 손가락으로 민 것은 목록을 닫아도 고른 것이 아니다. */
    @Test
    void onlyChoosingAnItemCommits() throws Exception {
        showWithSpeakers();
        Row before = row(1);
        for (String how : List.of("오른쪽 단추", "빈 줄", "밀기")) {
            ListView<?> list = openList(1, KIND);
            fx(() -> {
                press(list, KeyCode.DOWN);
                boolean touch = how.equals("밀기");
                Node target = how.equals("빈 줄") ? list : item(list, touch ? 1 : 0);
                MouseButton button = how.equals("오른쪽 단추") ? MouseButton.SECONDARY : MouseButton.PRIMARY;
                mouse(target, MouseEvent.MOUSE_PRESSED, touch, button);
                if (touch) {
                    mouse(target, MouseEvent.MOUSE_DRAGGED, true, button);
                }
                mouse(target, MouseEvent.MOUSE_RELEASED, touch, button);
                return null;
            });
            settle();
            assertClosedUnchanged(before, 1, KIND);
        }
    }

    /** 누른 항목 위에서 떼야 고른 것이다. 끌어서 벗어났거나 떼기 전에 목록이 닫히면 취소다. */
    @Test
    void releasingAwayFromPressedItemCancels() throws Exception {
        showWithSpeakers();
        Row before = row(1);
        for (int column : new int[] { KIND, SPEAKER }) {
            for (String how : List.of("목록 밖", "끌기 이벤트 없이 목록 밖", "다른 항목", "떼기 전에 닫힘")) {
                ListView<?> list = openList(1, column);
                fx(() -> {
                    ListCell<?> pressed = item(list, column == KIND ? 1 : 2);
                    Bounds to = how.equals("다른 항목") ? item(list, 0).localToScene(item(list, 0).getBoundsInLocal())
                            : list.localToScene(list.getBoundsInLocal());
                    double x = to.getCenterX();
                    double y = how.equals("다른 항목") ? to.getCenterY() : to.getMaxY() + 40;
                    mouse(pressed, MouseEvent.MOUSE_PRESSED, false);
                    if (how.equals("떼기 전에 닫힘")) {
                        ((ComboBox<?>) cell(1, column).getGraphic()).hide();
                        return null;
                    }
                    if (!how.startsWith("끌기 이벤트 없이")) {
                        mouse(pressed, MouseEvent.MOUSE_DRAGGED, false, MouseButton.PRIMARY, x, y);
                    }
                    mouse(pressed, MouseEvent.MOUSE_RELEASED, false, MouseButton.PRIMARY, x, y);
                    return null;
                });
                settle();
                assertClosedUnchanged(before, 1, column);
            }
        }
    }

    /** 누르는 동안 손이 조금 흔들리거나, 벗어났다가 돌아와서 떼도 고른 것이다. */
    @Test
    void releasingOnPressedItemAfterMovingCommits() throws Exception {
        showWithSpeakers();
        for (double away : new double[] { 0, 500 }) {
            int row = away == 0 ? 1 : 2;
            ListView<?> list = openList(row, KIND);
            fx(() -> {
                ListCell<?> pressed = item(list, 1);
                Bounds b = pressed.localToScene(pressed.getBoundsInLocal());
                mouse(pressed, MouseEvent.MOUSE_PRESSED, false);
                mouse(pressed, MouseEvent.MOUSE_DRAGGED, false, MouseButton.PRIMARY, b.getCenterX(), b.getCenterY() + away);
                mouse(pressed, MouseEvent.MOUSE_RELEASED, false, MouseButton.PRIMARY, b.getCenterX() + 2, b.getCenterY() + 1);
                return null;
            });
            settle();
            assertEquals(RowKind.QUESTION_KO, row(row).kind());
        }
    }

    /** 확정한 직후 저장해도 고른 값이 들어간다. 저장은 commitActiveEdit·edited·markSaved 순서로 부른다. */
    @Test
    void savingRightAfterEnterIncludesChosenValue() throws Exception {
        ListView<?> list = openList(1, KIND);
        fx(() -> {
            press(list, KeyCode.DOWN);
            press(list, KeyCode.ENTER);
            view.commitActiveEdit();
            Project saved = view.edited();
            view.markSaved(saved);
            assertEquals(RowKind.QUESTION_KO, saved.rows().get(1).kind());
            return null;
        });
        settle();
        assertEquals(RowKind.QUESTION_KO, row(1).kind());
        assertFalse(fx(() -> view.dirty()));
    }

    @Test
    void clickingListItemCommits() throws Exception {
        showWithSpeakers();
        // 터치는 목록이 닫힌 뒤에야 값이 바뀐다.
        for (boolean touch : new boolean[] { false, true }) {
            int row = touch ? 2 : 1;
            for (int column : new int[] { KIND, SPEAKER }) {
                ListView<?> list = openList(row, column);
                ListCell<?> last = fx(() -> {
                    ListCell<?> found = item(list, column == KIND ? 1 : 2);
                    mouse(found, MouseEvent.MOUSE_PRESSED, touch);
                    return found;
                });
                // 실제 클릭은 누르기와 떼기 사이에 목록을 다시 그린다.
                settle();
                fx(() -> {
                    list.applyCss();
                    list.layout();
                    return null;
                });
                fx(() -> {
                    mouse(last, MouseEvent.MOUSE_RELEASED, touch);
                    return null;
                });
                settle();
                assertFalse(fx(() -> cell(row, column).isEditing()));
            }
            assertEquals(RowKind.QUESTION_KO, row(row).kind());
            assertEquals("S2", row(row).speakerId());
        }
    }

    @Test
    void scrollingAwayKeepsTypingInItsOwnRow() throws Exception {
        Project before = project(60, "원문");
        fx(() -> {
            type(1, KO, "고침");
            return null;
        });
        for (int target : new int[] { 10, 30, 59, 0 }) {
            fx(() -> {
                table.scrollTo(target);
                layout();
                return null;
            });
            settle();
        }
        fx(() -> {
            view.commitActiveEdit();
            List<Row> expected = new ArrayList<>(before.rows());
            expected.set(1, ReviewEdits.setRowKo(before, 1, "고침").rows().get(1));
            assertEquals(expected, view.edited().rows());
            return null;
        });
        settle();
        fx(() -> {
            assertEquals("고침", cell(1, KO).getText());
            assertEquals("원문2", cell(2, KO).getText());
            return null;
        });
    }

    /** 행이 없는 빈 줄을 눌러도 남고, 저장·창 닫기가 부르는 commitActiveEdit 뒤에는 프로젝트에 들어 있다. */
    @Test
    void clickingEmptyAreaKeepsTyping() throws Exception {
        fx(() -> {
            view.show(project(2, "원문"), dir.resolve("project.json"));
            layout();
            type(1, KO, "고침");
            click(5, KO);
            layout();
            view.commitActiveEdit();
            assertEquals("고침", ko(1));
            assertEquals("원문0", ko(0));
            assertTrue(view.dirty());
            return null;
        });
        settle();
        fx(() -> {
            assertEquals("고침", cell(1, KO).getText());
            return null;
        });
    }

    @Test
    void escapeDiscardsTyping() throws Exception {
        fx(() -> {
            TextField field = type(1, KO, "버림");
            Event.fireEvent(field, new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ESCAPE, false, false, false, false));
            return null;
        });
        settle();
        fx(() -> {
            assertNull(table.getEditingCell());
            assertEquals("원문1", ko(1));
            assertEquals("원문1", cell(1, KO).getText());
            assertFalse(view.dirty());
            // 다음 편집은 다시 남는다.
            type(1, KO, "고침");
            click(3, KO);
            assertEquals("고침", ko(1));
            return null;
        });
    }

    @Test
    void leavingUntouchedCellChangesNothing() throws Exception {
        Row stored = new Row("r0", RowKind.LINE, 0L, null, "첫 줄\n둘째 줄", null, List.of(0), List.of());
        Row other = new Row("r1", RowKind.LINE, 1_000L, null, "원문", "訳", List.of(1), List.of());
        fx(() -> {
            view.show(project(List.of(stored, other)), dir.resolve("project.json"));
            layout();
            for (int column : new int[] { KO, JA }) {
                type(0, column, null);
                click(1, column);
                layout();
            }
            return null;
        });
        settle();
        fx(() -> {
            assertEquals(List.of(stored, other), view.edited().rows());
            assertFalse(view.dirty());
            return null;
        });
    }

    @Test
    void mergingWhileTypingUsesTypedText() throws Exception {
        fx(() -> {
            type(1, KO, "고침");
            Button merge = view.lookupAll(".button").stream().map(n -> (Button) n)
                    .filter(b -> b.getText().equals("아래와 병합")).findFirst().orElseThrow();
            assertFalse(merge.isDisabled());
            merge.fire();
            return null;
        });
        settle();
        fx(() -> {
            assertEquals(59, view.edited().rows().size());
            assertEquals("고침 원문2", ko(1));
            assertEquals("원문3", ko(2));
            assertEquals(view.edited().rows(), List.copyOf(table.getItems()));
            return null;
        });
    }

    @Test
    void openingAnotherProjectDoesNotReceiveOldTyping() throws Exception {
        Project next = project(60, "다른 영상");
        fx(() -> {
            type(1, KO, "앞 프로젝트에서 입력");
            view.show(next, dir.resolve("project.json"));
            layout();
            return null;
        });
        settle();
        fx(() -> {
            assertEquals(next, view.edited());
            assertFalse(view.dirty());
            assertEquals("다른 영상1", cell(1, KO).getText());
            return null;
        });
    }

    /** 저장 파일은 행 id가 겹쳐도 열린다. */
    @Test
    void duplicateRowIdsKeepTypingInItsOwnRow() throws Exception {
        List<Row> stored = List.of(
                new Row("같은 id", RowKind.LINE, 0L, null, "첫째", "一", List.of(0), List.of()),
                new Row("같은 id", RowKind.LINE, 1_000L, null, "둘째", "二", List.of(1), List.of()));
        fx(() -> {
            view.show(project(stored), dir.resolve("project.json"));
            layout();
            type(1, KO, "고침");
            // 표를 다시 그리기 전에 같은 행의 다른 칸을 이어서 고친다.
            click(1, JA);
            assertTrue(cell(1, JA).isEditing());
            ((TextField) cell(1, JA).getGraphic()).setText("直し");
            view.commitActiveEdit();
            return null;
        });
        settle();
        fx(() -> {
            assertEquals(stored.get(0), view.edited().rows().get(0));
            assertEquals("고침", ko(1));
            assertEquals("直し", ja(1));
            assertEquals(view.edited().rows(), List.copyOf(table.getItems()));
            assertEquals("첫째", cell(0, KO).getText());
            assertEquals("고침", cell(1, KO).getText());
            assertEquals("直し", cell(1, JA).getText());
            return null;
        });
    }

    private Button button(String text) {
        return view.lookupAll(".button").stream().filter(n -> n instanceof Button b && text.equals(b.getText()))
                .map(n -> (Button) n).findFirst().orElseThrow();
    }

    /** 마우스를 올렸을 때 뜨는 안내문. 비활성 단추는 마우스를 받지 않으므로 그 자리에서 실제로 잡히는 노드에서 찾는다. */
    private String tooltipOver(Button button) throws Exception {
        Bounds b = button.localToScene(button.getBoundsInLocal());
        Method pick = Scene.class.getDeclaredMethod("pick", double.class, double.class);
        pick.setAccessible(true);
        Node node = ((PickResult) pick.invoke(view.getScene(), b.getCenterX(), b.getCenterY())).getIntersectedNode();
        return node.getProperties().get("javafx.scene.control.Tooltip") instanceof Tooltip t ? t.getText() : null;
    }

    @Test
    void disabledButtonsShowReason() throws Exception {
        fx(() -> {
            view.show(project(List.of(
                    new Row("r1", RowKind.QUESTION_JA, null, null, null, "質問", List.of(), List.of()),
                    new Row("r2", RowKind.LINE, 0L, null, "말", null, List.of(1), List.of()),
                    new Row("r3", RowKind.LINE, 500L, null, "말", null, List.of(2), List.of()))), dir.resolve("project.json"));
            table.getSelectionModel().select(0);
            layout();
            assertTrue(button("숨기기").isDisabled());
            assertEquals(ReviewEdits.HIDE_NEEDS_SEGMENT, tooltipOver(button("숨기기")));
            assertTrue(button("아래와 병합").isDisabled());
            assertEquals(RowSplitMerge.QUESTION_JA_MERGE, tooltipOver(button("아래와 병합")));

            table.getSelectionModel().select(1);
            layout();
            for (String text : List.of("숨기기", "아래와 병합")) {
                assertFalse(button(text).isDisabled());
                assertNull(tooltipOver(button(text)));
            }
            return null;
        });
    }

    @Test
    void restoringSelectsRestoredRow() throws Exception {
        List<SttSegment> segments = List.of(new SttSegment(2, 2_000, 2_900, "숨긴 말", "ko", null));
        Project shown = project(60, "원문");
        List<Row> rows = new ArrayList<>(shown.rows());
        rows.remove(2);
        Project hidden = new Project(shown.version(), shown.source(), shown.meta(), null, List.of(), segments, rows,
                List.of(2), null, Map.of());
        fx(() -> {
            view.show(hidden, dir.resolve("project.json"));
            table.getSelectionModel().select(30);
            TitledPane pane = (TitledPane) view.lookup(".titled-pane");
            pane.setExpanded(true);
            layout();
            ((TableView<?>) pane.getContent().lookup(".table-view")).getSelectionModel().select(0);
            button("선택 구간 행으로 되살리기").fire();
            layout();
            assertEquals("rs2", table.getSelectionModel().getSelectedItem().id());
            assertEquals(2, table.getSelectionModel().getSelectedIndex());
            assertTrue(cell(2, KO).isVisible());
            // 되살리기를 바로 되돌릴 수 있다. 고친 것이 없어 확인창도 뜨지 않는다.
            assertFalse(ReviewEdits.willLoseEditsOnHide(view.edited(), 2, null));
            button("숨기기").fire();
            assertEquals(hidden, view.edited());
            return null;
        });
    }

    @Test
    void emptyLinesHaveNoRowMenu() throws Exception {
        fx(() -> {
            view.show(project(2, "원문"), dir.resolve("project.json"));
            layout();
            List<TableRow<?>> lines = new ArrayList<>();
            table.lookupAll(".table-row-cell").forEach(n -> lines.add((TableRow<?>) n));
            assertTrue(lines.stream().anyMatch(TableRow::isEmpty));
            for (TableRow<?> line : lines) {
                assertEquals(line.isEmpty(), line.getContextMenu() == null);
            }
            return null;
        });
    }

    private ScrollBar scrollBar(Orientation orientation) {
        return table.lookupAll(".scroll-bar").stream().map(n -> (ScrollBar) n)
                .filter(b -> b.getOrientation() == orientation).findFirst().orElseThrow();
    }

    private void resize(double width) throws Exception {
        fx(() -> {
            view.resize(width, 690);
            layout();
            return null;
        });
        settle();
    }

    /** 세로 스크롤 막대가 있는 60행에서 플래그 열 끝까지 막대 왼쪽에 보이는지. */
    private boolean flagVisible() {
        TableCell<?, ?> flag = cell(0, table.getColumns().size() - 1);
        ScrollBar bar = scrollBar(Orientation.VERTICAL);
        assertTrue(bar.isVisible());
        return flag.localToScene(flag.getBoundsInLocal()).getMaxX()
                <= bar.localToScene(bar.getBoundsInLocal()).getMinX() + 1;
    }

    @Test
    void flagColumnFitsDefaultWindowAndScrollsWhenNarrow() throws Exception {
        fx(() -> {
            assertTrue(flagVisible());
            assertFalse(scrollBar(Orientation.HORIZONTAL).isVisible());
            return null;
        });
        resize(600);
        fx(() -> {
            ScrollBar bar = scrollBar(Orientation.HORIZONTAL);
            assertTrue(table.localToScene(table.getBoundsInLocal()).getMaxX() <= 600);
            assertTrue(bar.isVisible());
            bar.setValue(bar.getMax());
            return null;
        });
        settle();
        fx(() -> {
            assertTrue(flagVisible());
            return null;
        });
        // 다시 넓히면 스크롤 없이 모두 보인다.
        resize(1280);
        fx(() -> {
            assertTrue(flagVisible());
            assertFalse(scrollBar(Orientation.HORIZONTAL).isVisible());
            return null;
        });
    }

    /** 도구 막대 단추 글자가 줄임표 없이 그려졌는지. getText()는 잘려도 원래 글이라 실제로 그린 글을 본다. */
    private void assertToolbarTextShown() {
        assertEquals("재생", ((Text) button("재생").lookup(".text")).getText());
        for (String text : List.of("화자 편집… (미확인 1)", "분리…", "아래와 병합", "숨기기", "플래그")) {
            Labeled button = view.lookupAll("*").stream()
                    .filter(n -> n instanceof ButtonBase b && text.equals(b.getText())).map(n -> (Labeled) n)
                    .findFirst().orElseThrow(() -> new AssertionError(text));
            assertEquals(text, ((Text) button.lookup(".text")).getText());
            Bounds b = button.localToScene(button.getBoundsInLocal());
            assertTrue(b.getMaxX() <= view.getWidth() && b.getMaxY() <= table.localToScene(0, 0).getY(), text);
        }
    }

    private double buttonY(String text) {
        Button button = button(text);
        return button.localToScene(button.getBoundsInLocal()).getMinY();
    }

    @Test
    void toolbarTextStaysReadableWhenNarrow() throws Exception {
        fx(() -> {
            Project shown = project(60, "원문");
            view.show(new Project(shown.version(), shown.source(), shown.meta(), null,
                    List.of(new Speaker("S1", "화자 미확인 1", false)), List.of(), shown.rows(), List.of(), null, Map.of()),
                    dir.resolve("project.json"));
            return null;
        });
        settle();
        fx(() -> {
            assertToolbarTextShown();
            assertEquals(buttonY("화자 편집… (미확인 1)"), buttonY("숨기기"));
            return null;
        });
        resize(620);
        fx(() -> {
            assertToolbarTextShown();
            return null;
        });
    }

    private double videoShare() throws Exception {
        return fx(() -> view.getDividerPositions()[0]);
    }

    @Test
    void videoShareReturnsAfterNarrowing() throws Exception {
        assertEquals(0.3, videoShare(), 0.005);
        resize(620);
        // 좁은 채로 화면이 다시 배치돼도 좁아진 비율을 기억하지 않는다.
        fx(() -> {
            click(1, KO);
            view.requestLayout();
            return null;
        });
        settle();
        resize(1280);
        assertEquals(0.3, videoShare(), 0.005);
        // 창 가장자리를 끌면 너비가 조금씩 바뀐다.
        for (int w = 1280; w >= 620; w -= 33) {
            resize(w);
        }
        for (int w = 620; w <= 1280; w += 33) {
            resize(w);
        }
        resize(1280);
        assertEquals(0.3, videoShare(), 0.005);
        resize(1920);
        assertEquals(0.3, videoShare(), 0.005);
        // 조금 좁힐 때는 영상이 양보해 플래그 열이 스크롤 없이 보인다.
        resize(900);
        fx(() -> {
            assertTrue(flagVisible());
            assertFalse(scrollBar(Orientation.HORIZONTAL).isVisible());
            return null;
        });
    }

    private void dragDivider(double by) throws Exception {
        fx(() -> {
            Node divider = view.lookup(".split-pane-divider");
            Bounds b = divider.localToScene(divider.getBoundsInLocal());
            for (EventType<MouseEvent> type : List.of(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_DRAGGED, MouseEvent.MOUSE_RELEASED)) {
                double x = b.getCenterX() + (type == MouseEvent.MOUSE_PRESSED ? 0 : by);
                Event.fireEvent(divider, new MouseEvent(type, x, b.getCenterY(), x, b.getCenterY(), MouseButton.PRIMARY, 1,
                        false, false, false, false, type != MouseEvent.MOUSE_RELEASED, false, false, false, false, false, null));
            }
            return null;
        });
        settle();
    }

    @Test
    void draggedVideoShareIsKept() throws Exception {
        dragDivider(128);
        assertEquals(0.4, videoShare(), 0.005);
        for (int w = 1280; w >= 620; w -= 33) {
            resize(w);
        }
        resize(1280);
        assertEquals(0.4, videoShare(), 0.005);
        dragDivider(256);
        resize(1920);
        assertEquals(0.6, videoShare(), 0.005);
    }

    /** 표의 첫 행이 머리글과 가로 스크롤 막대 사이에 온전히 보이는지. */
    private void assertFirstRowShown(TableView<?> shown) {
        Bounds row = shown.lookupAll(".table-row-cell").stream().map(n -> (TableRow<?>) n)
                .filter(r -> r.getIndex() == 0).map(r -> r.localToScene(r.getBoundsInLocal())).findFirst().orElseThrow();
        double bottom = shown.lookupAll(".scroll-bar").stream().map(n -> (ScrollBar) n)
                .filter(b -> b.isVisible() && b.getOrientation() == Orientation.HORIZONTAL)
                .map(b -> b.localToScene(0, 0).getY()).findFirst()
                .orElse(shown.localToScene(shown.getBoundsInLocal()).getMaxY());
        assertTrue(row.getMaxY() <= Math.min(bottom, view.getHeight()) + 1,
                "행 끝 " + row.getMaxY() + ", 보이는 끝 " + bottom + ", 표 높이 " + shown.getHeight());
    }

    @Test
    void shortNarrowWindowKeepsReviewRowWhileHiddenPaneIsOpen() throws Exception {
        Project shown = project(60, "원문");
        TitledPane pane = fx(() -> {
            view.show(new Project(shown.version(), shown.source(), shown.meta(), null,
                    List.of(new Speaker("S1", "화자 미확인 1", false)),
                    List.of(new SttSegment(2, 2_000, 2_900, "숨긴 말", "ko", null)),
                    shown.rows().stream().filter(r -> !r.id().equals("r2")).toList(), List.of(2), null, Map.of()),
                    dir.resolve("project.json"));
            TitledPane found = (TitledPane) view.lookup(".titled-pane");
            found.setExpanded(true);
            view.resize(620, 280);
            layout();
            return found;
        });
        settle();
        fx(() -> {
            assertFirstRowShown(table);
            assertFirstRowShown((TableView<?>) pane.getContent().lookup(".table-view"));
            return null;
        });
        // 더 낮아져도 숨긴 구간 쪽이 잘리고 검수 행은 남는다.
        fx(() -> {
            view.resize(620, 230);
            layout();
            return null;
        });
        settle();
        fx(() -> {
            assertFirstRowShown(table);
            return null;
        });
    }
}
