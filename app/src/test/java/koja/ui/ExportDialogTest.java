package koja.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;
import java.util.Map;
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

    @Test
    void untouchedFieldsKeepProjectMeta() {
        assertSame(PROJECT, ReviewEdits.setMeta(PROJECT, new MetaFields(META).value()));
    }

    @Test
    void editingOneFieldKeepsTheOthers() {
        MetaFields title = new MetaFields(META);
        title.title.setText(" 새 제목 ");
        assertEquals(new Meta("새 제목", META.topic(), META.participants()),
                ReviewEdits.setMeta(PROJECT, title.value()).meta());

        MetaFields topic = new MetaFields(META);
        topic.topic.setText("");
        assertEquals(new Meta(META.title(), "", META.participants()),
                ReviewEdits.setMeta(PROJECT, topic.value()).meta());

        MetaFields participants = new MetaFields(META);
        participants.participants.setText("선수A\n\n인터뷰어B");
        assertEquals(new Meta(META.title(), META.topic(), List.of("선수A", "인터뷰어B")),
                ReviewEdits.setMeta(PROJECT, participants.value()).meta());
    }

    @Test
    void missingMetaCanBeFilled() {
        MetaFields fields = new MetaFields(null);
        assertEquals(new Meta("", "", List.of()), ReviewEdits.normalized(fields.value()));
        fields.title.setText("제목");
        assertEquals(new Meta("제목", "", List.of()), ReviewEdits.normalized(fields.value()));
    }
}
