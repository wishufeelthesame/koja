package koja.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.List;
import java.util.Map;
import koja.core.Project;
import koja.core.Project.Flag;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import org.junit.jupiter.api.Test;

class ReviewCellsTest {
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
}
