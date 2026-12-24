package koja.export;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import koja.core.Project;
import koja.core.Project.Flag;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import koja.core.Timecode;
import koja.core.TranslationValidator;

/**
 * Project를 Google 시트 {@code spreadsheets.batchUpdate} 본문으로 바꾼다(D-090). 네트워크를 쓰지 않는다.
 * module-info가 koja.export를 Jackson에 열지 않으므로 본문은 Map·List로만 만든다.
 */
public final class SheetLayout {
    static final String SPEAKER_NOTE = "화자 확인 필요";
    static final String TEXT_NOTE = "내용 확인 필요";
    static final String TRANSLATION_NOTE = "번역 확인 필요";

    private static final List<String> HEADERS = List.of("タイムライン", "話者", "韓国語", "日本語");
    private static final int[] COLUMN_WIDTHS = {124, 162, 478, 747};
    private static final int COLUMNS = COLUMN_WIDTHS.length;

    private static final int HEADER = 0x356854;
    private static final int TOPIC = 0xA4C2F4;
    private static final int PARTICIPANTS = 0xCFE2F3;
    private static final int ODD_ROW = 0xFFFFFF;
    private static final int EVEN_ROW = 0xF6F8F9;
    private static final int QUESTION = 0xFFE599;
    private static final int SPEAKER_UNSURE = 0xF9CB9C;
    private static final int TEXT_UNSURE = 0xEA9999;
    private static final int UNSURE_TEXT_COLOR = 0xCC0000;

    private static final int LINE_HEIGHT = 21;
    private static final int MERGED_CHARS_PER_LINE = 100;

    /** note·textColor는 없으면 null. */
    private record Cell(String text, int background, String note, Integer textColor) {
        Cell(String text, int background) {
            this(text, background, null, null);
        }
    }

    /** 병합 행은 첫 칸에만 값이 있다. */
    private record Line(List<Cell> cells, boolean merged) {}

    /** 시트에 확인 표시가 붙는 칸 수. */
    public record Checks(long speaker, long text, long translation) {}

    private SheetLayout() {}

    public static Checks checks(Project project) {
        Map<String, Long> notes = lines(project).stream()
                .flatMap(l -> l.cells().stream())
                .filter(c -> c.note() != null)
                .collect(Collectors.groupingBy(Cell::note, Collectors.counting()));
        return new Checks(notes.getOrDefault(SPEAKER_NOTE, 0L), notes.getOrDefault(TEXT_NOTE, 0L),
                notes.getOrDefault(TRANSLATION_NOTE, 0L));
    }

    /** rowCount는 시트의 지금 행 수. 모자라면 먼저 늘린다. */
    static Map<String, Object> batchUpdate(Project project, int sheetId, int rowCount) {
        List<Line> lines = lines(project);
        int rows = lines.size();
        List<Map<String, Object>> requests = new ArrayList<>();
        if (rows > rowCount) {
            // 격자 밖에 쓰면 batchUpdate 전체가 거절된다.
            requests.add(Map.of("updateSheetProperties", Map.of(
                    "properties", Map.of("sheetId", sheetId, "gridProperties", Map.of("rowCount", rows)),
                    "fields", "gridProperties.rowCount")));
        }
        for (int c = 0; c < COLUMNS; c++) {
            requests.add(pixelSize(sheetId, "COLUMNS", c, COLUMN_WIDTHS[c]));
        }
        requests.add(Map.of("repeatCell", Map.of(
                "range", range(sheetId, 0, rows, 0, COLUMNS),
                "cell", Map.of("userEnteredFormat", Map.of(
                        "textFormat", Map.of("fontFamily", "Arial", "fontSize", 10),
                        "horizontalAlignment", "CENTER",
                        "wrapStrategy", "WRAP")),
                "fields", "userEnteredFormat.textFormat.fontFamily,userEnteredFormat.textFormat.fontSize,"
                        + "userEnteredFormat.horizontalAlignment,userEnteredFormat.wrapStrategy")));
        // 6:38이 6시간 38분으로 해석되지 않게 타임라인 열은 글자로 둔다.
        requests.add(Map.of("repeatCell", Map.of(
                "range", range(sheetId, 0, rows, 0, 1),
                "cell", Map.of("userEnteredFormat", Map.of("numberFormat", Map.of("type", "TEXT"))),
                "fields", "userEnteredFormat.numberFormat")));
        // fields에 userEnteredFormat 전체를 적으면 위 공통 서식이 지워진다.
        requests.add(Map.of("updateCells", Map.of(
                "start", Map.of("sheetId", sheetId, "rowIndex", 0, "columnIndex", 0),
                "rows", lines.stream().map(l -> Map.of("values", l.cells().stream().map(SheetLayout::cell).toList())).toList(),
                "fields", "userEnteredValue,note,userEnteredFormat.backgroundColorStyle,"
                        + "userEnteredFormat.textFormat.foregroundColorStyle")));
        for (int r = 0; r < rows; r++) {
            if (lines.get(r).merged()) {
                requests.add(Map.of("mergeCells", Map.of(
                        "range", range(sheetId, r, r + 1, 0, COLUMNS), "mergeType", "MERGE_ALL")));
            }
        }
        requests.add(Map.of("autoResizeDimensions", Map.of("dimensions", dimension(sheetId, "ROWS", 0, rows))));
        // 병합 셀은 자동 높이가 안 맞을 수 있어(추정) 여러 줄이면 직접 정한다.
        for (int r = 0; r < rows; r++) {
            int textLines = lines.get(r).merged() ? textLines(lines.get(r).cells().getFirst().text()) : 1;
            if (textLines >= 2) {
                requests.add(pixelSize(sheetId, "ROWS", r, textLines * LINE_HEIGHT));
            }
        }
        return Map.of("requests", requests);
    }

    private static List<Line> lines(Project project) {
        Project.Meta meta = project.meta();
        List<Line> lines = new ArrayList<>();
        lines.add(merged(new Cell(meta == null ? "" : text(meta.title()), HEADER)));
        lines.add(new Line(HEADERS.stream().map(h -> new Cell(h, HEADER)).toList(), false));
        String topic = meta == null ? "" : text(meta.topic());
        if (!topic.isBlank()) {
            lines.add(merged(new Cell(topic, TOPIC)));
        }
        String participants = meta == null || meta.participants() == null ? ""
                : meta.participants().stream().filter(p -> p != null && !p.isBlank()).collect(Collectors.joining("\n"));
        if (!participants.isEmpty()) {
            lines.add(merged(new Cell(participants, PARTICIPANTS)));
        }
        Map<String, String> names = new HashMap<>();
        for (Project.Speaker s : project.speakers()) {
            names.putIfAbsent(s.id(), text(s.name()));
        }
        for (Row row : project.rows()) {
            // 짝·홀 배경은 데이터 순번이 아니라 시트의 행 번호(1부터)를 따른다.
            lines.add(row(row, names, (lines.size() + 1) % 2 == 1 ? ODD_ROW : EVEN_ROW));
        }
        return lines;
    }

    private static Line row(Row row, Map<String, String> names, int background) {
        boolean textUnsure = row.flags() != null && row.flags().contains(Flag.TEXT_UNSURE);
        String ja = text(row.ja());
        if (row.kind() == RowKind.QUESTION_JA) {
            return merged(textUnsure || ja.isBlank()
                    ? new Cell(ja, QUESTION, TEXT_NOTE, UNSURE_TEXT_COLOR) : new Cell(ja, QUESTION));
        }
        int base = row.kind() == RowKind.QUESTION_KO ? QUESTION : background;
        String speaker = row.speakerId() == null ? "" : names.getOrDefault(row.speakerId(), "");
        boolean speakerUnsure = speaker.isBlank() || row.flags() != null && row.flags().contains(Flag.SPEAKER_UNSURE);
        return new Line(List.of(
                new Cell(Timecode.format(row.startMs()), base),
                speakerUnsure ? new Cell(speaker, SPEAKER_UNSURE, SPEAKER_NOTE, null) : new Cell(speaker, base),
                textUnsure ? new Cell(text(row.ko()), TEXT_UNSURE, TEXT_NOTE, null) : new Cell(text(row.ko()), base),
                TranslationValidator.needsTranslation(row)
                        ? new Cell(ja, TEXT_UNSURE, TRANSLATION_NOTE, null) : new Cell(ja, base)), false);
    }

    private static Line merged(Cell first) {
        List<Cell> cells = new ArrayList<>(Collections.nCopies(COLUMNS, new Cell("", first.background())));
        cells.set(0, first);
        return new Line(cells, true);
    }

    private static Map<String, Object> cell(Cell c) {
        Map<String, Object> format = new LinkedHashMap<>();
        format.put("backgroundColorStyle", color(c.background()));
        if (c.textColor() != null) {
            format.put("textFormat", Map.of("foregroundColorStyle", color(c.textColor())));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (!c.text().isEmpty()) {
            // stringValue라 =로 시작하는 전사도 수식이 되지 않는다.
            out.put("userEnteredValue", Map.of("stringValue", c.text()));
        }
        out.put("userEnteredFormat", format);
        if (c.note() != null) {
            out.put("note", c.note());
        }
        return out;
    }

    private static Map<String, Object> color(int rgb) {
        return Map.of("rgbColor", Map.of(
                "red", (rgb >> 16 & 0xFF) / 255.0, "green", (rgb >> 8 & 0xFF) / 255.0, "blue", (rgb & 0xFF) / 255.0));
    }

    private static Map<String, Object> range(int sheetId, int startRow, int endRow, int startColumn, int endColumn) {
        return Map.of("sheetId", sheetId, "startRowIndex", startRow, "endRowIndex", endRow,
                "startColumnIndex", startColumn, "endColumnIndex", endColumn);
    }

    private static Map<String, Object> dimension(int sheetId, String dimension, int start, int end) {
        return Map.of("sheetId", sheetId, "dimension", dimension, "startIndex", start, "endIndex", end);
    }

    private static Map<String, Object> pixelSize(int sheetId, String dimension, int index, int pixels) {
        return Map.of("updateDimensionProperties", Map.of(
                "range", dimension(sheetId, dimension, index, index + 1),
                "properties", Map.of("pixelSize", pixels),
                "fields", "pixelSize"));
    }

    private static int textLines(String text) {
        int lines = 0;
        for (String part : text.split("\n", -1)) {
            lines += Math.max(1, Math.ceilDiv(part.codePointCount(0, part.length()), MERGED_CHARS_PER_LINE));
        }
        return lines;
    }

    private static String text(String s) {
        return s == null ? "" : s;
    }
}
