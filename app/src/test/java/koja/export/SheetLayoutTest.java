package koja.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import koja.core.Project;
import koja.core.Project.Flag;
import koja.core.Project.Meta;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import koja.core.Project.Speaker;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class SheetLayoutTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Meta TITLE_ONLY = new Meta("제목", "", List.of());

    static Project project(Meta meta, Row... rows) {
        return new Project(Project.CURRENT_VERSION, new Project.Source("sample.mp4", 1_000), meta, null,
                List.of(new Speaker("S1", "선수A", true), new Speaker("S2", "화자 미확인 1", false), new Speaker("S3", null, false)),
                List.of(), List.of(rows), List.of(9), null, Map.of());
    }

    static Row line(String id, long startMs, String speaker, String ko, String ja, Flag... flags) {
        return new Row(id, RowKind.LINE, startMs, speaker, ko, ja, List.of(1), List.of(flags));
    }

    private static Row question(String ja, Flag... flags) {
        return new Row("q", RowKind.QUESTION_JA, null, null, "내보내지 않는 원문", ja, List.of(1), List.of(flags));
    }

    private static List<JsonNode> requests(Project project, int rowCount) {
        List<JsonNode> out = new ArrayList<>();
        MAPPER.readTree(MAPPER.writeValueAsString(SheetLayout.batchUpdate(project, 7, rowCount))).path("requests").forEach(out::add);
        return out;
    }

    private static List<JsonNode> requests(Project project, String type) {
        return requests(project, 1000).stream().filter(r -> r.has(type)).map(r -> r.path(type)).toList();
    }

    /** 시트 행 번호(1부터)의 네 칸. */
    private static JsonNode cells(Project project, int row) {
        return requests(project, "updateCells").getFirst().path("rows").path(row - 1).path("values");
    }

    private static String text(JsonNode cell) {
        return cell.path("userEnteredValue").path("stringValue").asString("");
    }

    private static List<String> texts(JsonNode cells) {
        List<String> out = new ArrayList<>();
        cells.forEach(c -> out.add(text(c)));
        return out;
    }

    private static String rgb(JsonNode style) {
        JsonNode c = style.path("rgbColor");
        return String.format("%02X%02X%02X", Math.round(c.path("red").asDouble() * 255),
                Math.round(c.path("green").asDouble() * 255), Math.round(c.path("blue").asDouble() * 255));
    }

    private static List<String> backgrounds(JsonNode cells) {
        List<String> out = new ArrayList<>();
        cells.forEach(c -> out.add(rgb(c.path("userEnteredFormat").path("backgroundColorStyle"))));
        return out;
    }

    private static List<String> notes(JsonNode cells) {
        List<String> out = new ArrayList<>();
        cells.forEach(c -> out.add(c.path("note").asString("")));
        return out;
    }

    /** 병합된 시트 행 번호(1부터). */
    private static List<Integer> mergedRows(Project project) {
        return requests(project, "mergeCells").stream().map(m -> {
            JsonNode r = m.path("range");
            assertEquals(7, r.path("sheetId").asInt());
            assertEquals(0, r.path("startColumnIndex").asInt());
            assertEquals(4, r.path("endColumnIndex").asInt());
            assertEquals(r.path("startRowIndex").asInt() + 1, r.path("endRowIndex").asInt());
            assertEquals("MERGE_ALL", m.path("mergeType").asString());
            return r.path("endRowIndex").asInt();
        }).toList();
    }

    @Test
    void writesTopInfoAndEachRowKind() {
        Project p = project(new Meta("제목", "주제", List.of("선수A", " ", "선수B")),
                question("質問"),
                new Row("k", RowKind.QUESTION_KO, 5_000L, "S1", "한국어 질문", "韓国語の質問", List.of(2), List.of()),
                line("l", 6_000, "S1", "답변", "答え"));

        assertEquals(List.of("제목", "", "", ""), texts(cells(p, 1)));
        assertEquals(List.of("タイムライン", "話者", "韓国語", "日本語"), texts(cells(p, 2)));
        assertEquals("주제", text(cells(p, 3).path(0)));
        assertEquals("선수A\n선수B", text(cells(p, 4).path(0)));
        assertEquals(List.of("質問", "", "", ""), texts(cells(p, 5)));
        assertEquals(List.of("0:05", "선수A", "한국어 질문", "韓国語の質問"), texts(cells(p, 6)));
        assertEquals(List.of("0:06", "선수A", "답변", "答え"), texts(cells(p, 7)));

        List<String> expected = List.of("356854", "356854", "A4C2F4", "CFE2F3", "FFE599", "FFE599", "FFFFFF");
        for (int i = 0; i < expected.size(); i++) {
            String color = expected.get(i);
            assertEquals(List.of(color, color, color, color), backgrounds(cells(p, i + 1)));
        }
        assertEquals(List.of(1, 3, 4, 5), mergedRows(p));
        assertFalse(MAPPER.writeValueAsString(SheetLayout.batchUpdate(p, 7, 1000)).contains("내보내지 않는 원문"));
    }

    @Test
    void stripesFollowSheetRowNumber() {
        for (Meta meta : List.of(TITLE_ONLY, new Meta("제목", "주제", List.of()), new Meta("제목", "", List.of("선수A")),
                new Meta("제목", "주제", List.of("선수A")))) {
            int first = 3 + (meta.topic().isEmpty() ? 0 : 1) + meta.participants().size();
            // 사이의 병합 질문 행도 번호를 차지한다.
            Project p = project(meta, line("a", 0, "S1", "가", "あ"), question("質問"), line("b", 0, "S1", "나", "い"),
                    line("c", 0, "S1", "다", "う"));
            for (int row : List.of(first, first + 2, first + 3)) {
                assertEquals(row % 2 == 1 ? "FFFFFF" : "F6F8F9", backgrounds(cells(p, row)).getFirst(), meta + " " + row);
            }
        }
    }

    @Test
    void marksOnlyCellsToCheck() {
        Project p = project(TITLE_ONLY,
                line("a", 0, "S2", "가", "あ", Flag.SPEAKER_UNSURE),
                line("b", 0, "S1", "나", "い", Flag.TEXT_UNSURE),
                line("c", 0, "S1", "다", " "),
                new Row("k", RowKind.QUESTION_KO, 0L, "S2", "질문", "質問", List.of(1),
                        List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE)),
                question("質問", Flag.TEXT_UNSURE),
                question(null),
                line("d", 0, "S1", "", ""));

        assertEquals(List.of("FFFFFF", "F9CB9C", "FFFFFF", "FFFFFF"), backgrounds(cells(p, 3)));
        assertEquals(List.of("", "화자 확인 필요", "", ""), notes(cells(p, 3)));
        assertEquals("화자 미확인 1", text(cells(p, 3).path(1)));
        assertEquals(List.of("F6F8F9", "F6F8F9", "EA9999", "F6F8F9"), backgrounds(cells(p, 4)));
        assertEquals(List.of("", "", "내용 확인 필요", ""), notes(cells(p, 4)));
        assertEquals(List.of("FFFFFF", "FFFFFF", "FFFFFF", "EA9999"), backgrounds(cells(p, 5)));
        assertEquals(List.of("", "", "", "번역 확인 필요"), notes(cells(p, 5)));
        assertEquals(List.of("FFE599", "F9CB9C", "EA9999", "FFE599"), backgrounds(cells(p, 6)));
        for (int row : List.of(7, 8)) {
            JsonNode q = cells(p, row).path(0);
            assertEquals("FFE599", backgrounds(cells(p, row)).getFirst());
            assertEquals("내용 확인 필요", q.path("note").asString(""));
            assertEquals("CC0000", rgb(q.path("userEnteredFormat").path("textFormat").path("foregroundColorStyle")));
        }
        // 원문도 번역도 없는 행은 번역 확인 대상이 아니다.
        assertEquals(List.of("", "", "", ""), notes(cells(p, 9)));
        assertEquals(new SheetLayout.Checks(2, 4, 1), SheetLayout.checks(p));
    }

    @Test
    void toleratesMissingSpeakerFlagsAndMeta() {
        Project p = project(null,
                line("a", 0, null, "가", "あ"),
                line("b", 0, "S9", "나", "い"),
                line("c", 0, "S3", "다", "う"),
                new Row("d", RowKind.LINE, null, "S1", null, null, List.of(), null));
        for (int row : List.of(3, 4, 5)) {
            assertEquals("", text(cells(p, row).path(1)));
            assertEquals(List.of("", "화자 확인 필요", "", ""), notes(cells(p, row)));
        }
        assertEquals(List.of("", "선수A", "", ""), texts(cells(p, 6)));
        assertEquals(List.of(1), mergedRows(p));
        assertEquals(List.of(1), mergedRows(project(new Meta(null, null, null))));
    }

    @Test
    void timelineAndFormulaLikeTextStayText() {
        Project p = project(TITLE_ONLY, line("a", 398_000, "S1", "=1+1", "+1"), line("b", 3_723_000, "S1", "가", "あ"));
        assertEquals("6:38", text(cells(p, 3).path(0)));
        assertEquals("=1+1", text(cells(p, 3).path(2)));
        assertEquals("1:02:03", text(cells(p, 4).path(0)));

        JsonNode timeline = requests(p, "repeatCell").get(1);
        assertEquals("TEXT", timeline.path("cell").path("userEnteredFormat").path("numberFormat").path("type").asString());
        assertEquals(1, timeline.path("range").path("endColumnIndex").asInt());
        // userEnteredFormat 전체를 쓰면 앞의 공통 서식이 지워진다.
        assertEquals("userEnteredValue,note,userEnteredFormat.backgroundColorStyle,"
                + "userEnteredFormat.textFormat.foregroundColorStyle",
                requests(p, "updateCells").getFirst().path("fields").asString());
    }

    @Test
    void growsGridBeforeWriting() {
        Row[] rows = new Row[1200];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = line("r" + i, i * 1000L, "S1", "가", "あ");
        }
        JsonNode first = requests(project(TITLE_ONLY, rows), 1000).getFirst().path("updateSheetProperties");
        assertEquals(1202, first.path("properties").path("gridProperties").path("rowCount").asInt());
        assertEquals(7, first.path("properties").path("sheetId").asInt());
        assertEquals("gridProperties.rowCount", first.path("fields").asString());

        assertTrue(requests(project(TITLE_ONLY, line("a", 0, "S1", "가", "あ")), "updateSheetProperties").isEmpty());
    }

    @Test
    void setsHeightOnlyForLongMergedRows() {
        Project p = project(TITLE_ONLY, question("あ".repeat(100)), question("あ".repeat(101)), question("あ\n\nい"),
                line("a", 0, "S1", "가".repeat(500), "あ"));
        List<JsonNode> sizes = requests(p, "updateDimensionProperties");
        assertEquals(List.of(124, 162, 478, 747), sizes.subList(0, 4).stream()
                .map(s -> s.path("properties").path("pixelSize").asInt()).toList());
        List<JsonNode> heights = sizes.subList(4, sizes.size());
        assertEquals(List.of(3, 4), heights.stream().map(h -> h.path("range").path("startIndex").asInt()).toList());
        assertEquals(List.of(42, 63), heights.stream().map(h -> h.path("properties").path("pixelSize").asInt()).toList());
        assertTrue(heights.stream().allMatch(h -> h.path("range").path("dimension").asString().equals("ROWS")));
    }
}
