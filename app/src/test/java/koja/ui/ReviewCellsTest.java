package koja.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.FXCollections;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import koja.core.Project;
import koja.core.Project.Flag;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ReviewCellsTest {
    /** 셀과 입력칸을 만들려면 JavaFX가 떠 있어야 한다. 창은 만들지 않고, 맥에서 Dock 아이콘과 포커스도 건드리지 않는다. */
    @BeforeAll
    static void startJavaFx() {
        System.setProperty("glass.taskbarApplication", "false");
        try {
            Platform.startup(() -> {});
        } catch (IllegalStateException e) {
            // JVM마다 한 번만 켤 수 있다. 같은 JVM의 다른 테스트 클래스가 이미 켰다.
        }
    }

    private static Row row(RowKind kind, String ko, String ja, Flag... flags) {
        return new Row("r1", kind, 0L, "S1", ko, ja, List.of(1), List.of(flags));
    }

    private static void assertMarked(Row row) {
        assertEquals("번역 확인", ReviewCells.formatFlags(row));
        assertNotEquals("", ReviewCells.jaCellStyle(row));
    }

    private static void assertNotMarked(Row row) {
        assertEquals("", ReviewCells.formatFlags(row));
        assertEquals("", ReviewCells.jaCellStyle(row));
    }

    @Test
    void marksOnlyKoreanRowsWithoutTranslation() {
        assertMarked(row(RowKind.LINE, "가", null));
        assertMarked(row(RowKind.LINE, "가", " "));
        assertMarked(row(RowKind.QUESTION_KO, "가", ""));

        assertNotMarked(row(RowKind.LINE, "가", "あ"));
        assertNotMarked(row(RowKind.LINE, "", null));
        assertNotMarked(row(RowKind.QUESTION_JA, null, null));
        assertEquals("", ReviewCells.jaCellStyle(null));
    }

    @Test
    void listsEmptyTranslationAfterStoredFlags() {
        assertEquals("화자 확인, 내용 확인, 번역 확인", ReviewCells.formatFlags(
                row(RowKind.LINE, "가", null, Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE)));
        assertEquals("화자 확인", ReviewCells.formatFlags(row(RowKind.LINE, "가", "あ", Flag.SPEAKER_UNSURE)));
    }

    @Test
    void markFollowsJaEditsWithoutStoredFlag() {
        Project empty = new Project(
                Project.CURRENT_VERSION,
                new Project.Source("sample.mp4", 1_000),
                new Project.Meta("테스트", "", List.of()),
                null,
                List.of(),
                List.of(),
                List.of(row(RowKind.LINE, "가", null)),
                List.of(),
                "valorant",
                Map.of());
        assertMarked(empty.rows().getFirst());

        Project filled = ReviewEdits.setRowJa(empty, 0, "あ");
        assertNotMarked(filled.rows().getFirst());

        Project cleared = ReviewEdits.setRowJa(filled, 0, "");
        assertMarked(cleared.rows().getFirst());
        assertEquals(List.of(), cleared.rows().getFirst().flags());
    }

    /** ja 칸의 편집을 시작해 typed를 입력하고(null이면 그대로) 확정했을 때 넘겨받은 입력들. 창은 띄우지 않는다. */
    private static List<String> commits(String ja, String typed) {
        List<String> commits = new ArrayList<>();
        TableView<Row> table = new TableView<>(FXCollections.observableArrayList(row(RowKind.LINE, "가", ja)));
        table.setEditable(true);
        TableColumn<Row, String> column = new TableColumn<>();
        column.setCellValueFactory(c -> new ReadOnlyStringWrapper(c.getValue().ja() == null ? "" : c.getValue().ja()));
        table.getColumns().add(column);
        ReviewCells.EditCell cell = new ReviewCells.EditCell(false, c -> {}, c -> {}, (row, text) -> commits.add(text));
        cell.updateTableView(table);
        cell.updateTableColumn(column);
        TableRow<Row> tableRow = new TableRow<>();
        tableRow.updateTableView(table);
        tableRow.updateIndex(0);
        cell.updateTableRow(tableRow);
        cell.updateIndex(0);

        cell.startEdit();
        assertTrue(cell.isEditing());
        if (typed != null) {
            ((TextField) cell.getGraphic()).setText(typed);
        }
        cell.commitCurrentText();
        assertFalse(cell.isEditing());
        return commits;
    }

    @Test
    void committingUntouchedCellKeepsStoredValue() {
        // TextField는 줄바꿈을 지운다. 이미 저장된 프로젝트의 줄바꿈이 열었다 닫기만 해도 사라지면 안 된다.
        assertEquals(List.of(), commits("一つ目です。\n二つ目です。", null));
        // 번역이 없는(null) 칸은 표에 ""로 보인다. 그대로 닫을 때 ""로 확정하면 저장 안 한 변경이 생긴다.
        assertEquals(List.of(), commits(null, null));

        assertEquals(List.of("直しました"), commits("一つ目です。\n二つ目です。", "直しました"));
        assertEquals(List.of(""), commits("あ", ""));
    }
}
