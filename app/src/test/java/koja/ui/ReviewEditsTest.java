package koja.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import koja.core.Project;
import koja.core.Project.Flag;
import koja.core.Project.KoCandidate;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import koja.core.Project.Speaker;
import koja.core.Project.SttSegment;
import koja.core.Project.VideoType;
import koja.core.Project.Word;
import koja.core.ProjectFiles;
import koja.core.ProjectStore;
import koja.core.StageStore;
import koja.core.StageStore.RowsResult;
import koja.core.StageStore.SpeakerRole;
import koja.core.StageStore.Unit;
import koja.core.StageStore.UnitRow;
import koja.core.StructuredRows;
import koja.engine.Pipeline;
import koja.ui.ReviewEdits.HiddenItem;
import koja.ui.ReviewEdits.RowsLoadResult;
import koja.ui.RowSplitMerge.SplitPlan;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReviewEditsTest {
    @TempDir
    Path tmp;

    private static Project sampleProject() {
        List<Speaker> speakers = List.of(
                new Speaker("S1", "선수A", true),
                new Speaker("S2", "화자 미확인 1", false));
        List<SttSegment> segments = List.of(
                new SttSegment(1, 1_000, 3_000, "질문입니다", "ja", "S2",
                        List.of(new Word(1_100, 2_800, "질문입니다")),
                        new KoCandidate("첫 답변입니다", List.of(new Word(1_200, 2_900, "첫 답변입니다")))),
                new SttSegment(2, 4_000, 7_000, "안녕하세요. 반갑습니다.", "ko", "S1",
                        List.of(new Word(4_150, 5_100, "안녕하세요."), new Word(5_400, 6_800, "반갑습니다.")),
                        null),
                new SttSegment(3, 8_000, 10_000, "잠깐 쉬었다 갈게요", "ko", "S2",
                        List.of(new Word(8_200, 9_800, "잠깐 쉬었다 갈게요")),
                        null),
                new SttSegment(4, 11_000, 13_000, "다음 질문입니다", "ko", "S1",
                        List.of(new Word(11_100, 12_900, "다음 질문입니다")),
                        null));
        List<Row> rows = List.of(
                new Row("r1", RowKind.QUESTION_JA, null, null, null, "질문입니다", List.of(1), List.of()),
                new Row("r2", RowKind.LINE, 4_150L, "S1", "안녕하세요. 반갑습니다.", "こんにちは。", List.of(2), List.of()),
                new Row("r4", RowKind.LINE, 11_100L, "S2", "다음 질문입니다", null, List.of(4),
                        List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE)));
        return new Project(
                Project.CURRENT_VERSION,
                new Project.Source("sample.mp4", 20_000),
                new Project.Meta("테스트", "", List.of()),
                VideoType.INTERVIEW_JA,
                speakers,
                segments,
                rows,
                List.of(3),
                "valorant",
                Map.of("stt", new Project.Stage("whisper", true)));
    }

    @Test
    void restoresIgnoredSegmentInTimelineOrderAndRemovesFromIgnoredList() {
        Project base = sampleProject();

        List<HiddenItem> hidden = ReviewEdits.hiddenItems(base, null);
        assertEquals(1, hidden.size());
        assertEquals(3, hidden.get(0).segId());
        assertFalse(hidden.get(0).isUnit());

        Project restored = ReviewEdits.restoreIgnoredSegment(base, 3);

        assertEquals(List.of(), restored.ignoredSegIds());
        assertEquals(4, restored.rows().size());
        Row added = restored.rows().get(2);
        assertEquals(RowKind.LINE, added.kind());
        assertEquals(8_200L, added.startMs());
        assertEquals("S2", added.speakerId());
        assertEquals("잠깐 쉬었다 갈게요", added.ko());
        assertEquals(List.of(3), added.segIds());
        assertEquals(List.of(Flag.SPEAKER_UNSURE), added.flags());
    }

    @Test
    void restoresNonKoreanIgnoredSegmentWithKoCandidateAndTextUnsure() {
        Project base = sampleProject();
        Project withIgnoredJa = new Project(
                base.version(), base.source(), base.meta(), base.videoType(), base.speakers(), base.sttSegments(),
                List.of(base.rows().get(1)), List.of(1, 3), base.glossary(), base.stages());

        Project restored = ReviewEdits.restoreIgnoredSegment(withIgnoredJa, 1);

        assertEquals(List.of(3), restored.ignoredSegIds());
        Row added = restored.rows().get(0);
        assertEquals(1_200L, added.startMs());
        assertEquals("첫 답변입니다", added.ko());
        assertEquals("질문입니다", added.ja());
        assertEquals(List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE), added.flags());
    }

    @Test
    void surfacesAndRestoresPartiallyIgnoredUnitsFromRowsJson() {
        Project base = sampleProject();
        Unit kept = new Unit(1, 2, 4_000, 5_200, "ko", "S1", "안녕하세요.",
                List.of(new Word(4_150, 5_100, "안녕하세요.")), null);
        Unit ignoredClause = new Unit(2, 2, 5_300, 7_000, "ko", "S2", "반갑습니다.",
                List.of(new Word(5_400, 6_800, "반갑습니다.")), null);
        RowsResult rowsResult = new RowsResult(
                StageStore.CURRENT_VERSION,
                "llama-server/gemma-4-e4b",
                VideoType.INTERVIEW_JA,
                Map.of("S1", SpeakerRole.INTERVIEWEE, "S2", SpeakerRole.INTERPRETER),
                List.of(kept, ignoredClause),
                List.of(new UnitRow("r2", RowKind.LINE, List.of(1), List.of())),
                List.of(2));

        List<HiddenItem> hidden = ReviewEdits.hiddenItems(base, rowsResult);
        assertEquals(2, hidden.size());
        assertTrue(hidden.get(0).isUnit());
        assertEquals(2, hidden.get(0).unitId());
        assertEquals(5_400L, hidden.get(0).displayStartMs());
        assertEquals("반갑습니다.", hidden.get(0).text());

        // 일부 절만 무시된 구간의 행(r2)을 숨기면 구간째로 들어가고, 되살린 행이 무시 절까지 담으므로 그 절이 따로 다시 뜨지 않는다.
        assertTrue(ReviewEdits.canHideRow(base, 1, rowsResult));
        Project hiddenWhole = ReviewEdits.hideRow(base, 1, rowsResult, true);
        assertEquals(List.of(2, 3), hiddenWhole.ignoredSegIds());
        Project restoredWhole = ReviewEdits.restoreIgnoredSegment(hiddenWhole, 2, rowsResult);
        assertEquals("안녕하세요. 반갑습니다.", restoredWhole.rows().get(1).ko());
        assertEquals(List.of(3), ReviewEdits.hiddenItems(restoredWhole, rowsResult).stream().map(HiddenItem::segId).toList());

        Project restored = ReviewEdits.restoreHiddenItem(base, hidden.get(0), rowsResult);
        assertEquals(4, restored.rows().size());
        Row added = restored.rows().get(2);
        assertEquals("ru2", added.id());
        assertEquals(5_400L, added.startMs());
        assertEquals("반갑습니다.", added.ko());
        assertEquals(List.of(2), added.segIds());
        assertEquals(List.of(Flag.SPEAKER_UNSURE), added.flags());

        // 복구한 단위는 숨긴 목록에서 사라지고, 다시 숨기면 되돌아온다.
        assertEquals(1, ReviewEdits.hiddenItems(restored, rowsResult).size());
        assertTrue(ReviewEdits.canHideRow(restored, 2, rowsResult));
        Project hiddenAgain = ReviewEdits.hideRow(restored, 2, rowsResult);
        assertEquals(3, hiddenAgain.rows().size());
        assertEquals(2, ReviewEdits.hiddenItems(hiddenAgain, rowsResult).size());

        // 복원한 ru2 행을 위 행(r2)과 병합해도 병합 ID(r2+ru2)가 단위를 추적해 숨긴 목록에 중복 노출되지 않는다.
        Project mergedWithRestored = RowSplitMerge.mergeRows(restored, 1);
        assertEquals("r2.ru2", mergedWithRestored.rows().get(1).id());
        assertEquals(1, ReviewEdits.hiddenItems(mergedWithRestored, rowsResult).size());

        // 반대로 복원한 ru2가 앞 행이고 뒤 행과 병합돼도 ID가 ru2+r2로 바뀌어 단일 복구 행으로 오인되지 않는다.
        Project ruFirst = new Project(
                base.version(), base.source(), base.meta(), base.videoType(), base.speakers(), base.sttSegments(),
                List.of(restored.rows().get(2), base.rows().get(1), base.rows().get(2)),
                base.ignoredSegIds(), base.glossary(), base.stages());
        Project mergedRuFirst = RowSplitMerge.mergeRows(ruFirst, 0);
        assertEquals("ru2.r2", mergedRuFirst.rows().get(0).id());
        assertEquals(1, ReviewEdits.hiddenItems(mergedRuFirst, rowsResult).size());
        assertTrue(ReviewEdits.willLoseEditsOnHide(mergedRuFirst, 0, rowsResult));

        // 복원한 ru2 행을 둘로 분리하면 ru2_1·ru2_2가 되어 단독 복구 행으로 취급되지 않고 숨기기를 막는다.
        Project splitRestored = RowSplitMerge.splitRow(restored, 2, 0, "반갑", "습니다.", null, null, rowsResult);
        assertEquals("ru2_1", splitRestored.rows().get(2).id());
        assertEquals("ru2_2", splitRestored.rows().get(3).id());
        assertFalse(ReviewEdits.canHideRow(splitRestored, 2, rowsResult));
    }

    /** 구간 2 = 문장 + 마침표 절, 구간 3 = 문장 + 마침표 절 + 문장, 구간 4 = 문장 + 말이 있는 무시 절, 구간 5 = 마침표뿐. */
    private Path punctuationProject() throws IOException {
        List<SttSegment> segments = List.of(
                new SttSegment(1, 0, 900, "質問です", "ja", "S1", List.of(new Word(100, 800, "質問です")), null),
                new SttSegment(2, 1_000, 2_900, "첫 답변입니다.", "ko", "S1", List.of(new Word(1_000, 1_300, "첫"),
                        new Word(1_500, 2_500, " 답변입니다"), new Word(2_600, 2_600, ".")), null),
                new SttSegment(3, 3_000, 5_900, "앞 문장입니다. 뒤 문장입니다", "ko", "S1", List.of(
                        new Word(3_000, 4_000, "앞 문장입니다"), new Word(4_100, 4_100, "."),
                        new Word(4_500, 5_500, " 뒤 문장입니다")), null),
                new SttSegment(4, 6_000, 7_900, "본문입니다 잡담", "ko", "S1", List.of(
                        new Word(6_000, 6_900, "본문입니다"), new Word(7_000, 7_500, " 잡담")), null),
                new SttSegment(5, 8_000, 8_900, ".", "ko", "S1", List.of(new Word(8_000, 8_000, ".")), null));
        List<Unit> units = List.of(
                new Unit(1, 1, 0, 900, "ja", "S1", "質問です", segments.get(0).words(), null),
                new Unit(2, 2, 1_000, 2_500, "ko", "S1", "첫 답변입니다", segments.get(1).words().subList(0, 2), null),
                new Unit(3, 2, 2_600, 2_600, "ko", "S1", ".", segments.get(1).words().subList(2, 3), null),
                new Unit(4, 3, 3_000, 4_000, "ko", "S1", "앞 문장입니다", segments.get(2).words().subList(0, 1), null),
                new Unit(5, 3, 4_100, 4_100, "ko", "S1", ".", segments.get(2).words().subList(1, 2), null),
                new Unit(6, 3, 4_500, 5_500, "ko", "S1", "뒤 문장입니다", segments.get(2).words().subList(2, 3), null),
                new Unit(7, 4, 6_000, 6_900, "ko", "S1", "본문입니다", segments.get(3).words().subList(0, 1), null),
                new Unit(8, 4, 7_000, 7_500, "ko", "S1", "잡담", segments.get(3).words().subList(1, 2), null),
                new Unit(9, 5, 8_000, 8_900, "ko", "S1", ".", segments.get(4).words(), null));
        List<Speaker> speakers = List.of(new Speaker("S1", "선수A", true));
        RowsResult rows = new RowsResult(StageStore.CURRENT_VERSION, "llama-server/gemma-4-e4b", VideoType.INTERVIEW_JA,
                Map.of("S1", SpeakerRole.INTERVIEWEE), units,
                List.of(new UnitRow("r1", RowKind.QUESTION_JA, List.of(1), List.of()),
                        new UnitRow("r2", RowKind.LINE, List.of(2), List.of()),
                        new UnitRow("r3", RowKind.LINE, List.of(4), List.of()),
                        new UnitRow("r4", RowKind.LINE, List.of(6), List.of()),
                        new UnitRow("r5", RowKind.LINE, List.of(7), List.of())),
                List.of(3, 5, 8, 9));
        StructuredRows.Projection out = StructuredRows.project(rows.rows(), rows.ignoredUnitIds(), units, speakers);
        Project.Stage done = new Project.Stage(rows.engine(), true);
        Project project = new Project(Project.CURRENT_VERSION, new Project.Source("a.mp4", 9_000),
                new Project.Meta("t", "", List.of()), null, speakers, segments, out.rows(), out.ignoredSegIds(), null,
                Map.of(Pipeline.STT, done, Pipeline.DIAR, done, Pipeline.ROWS, done));
        Path file = tmp.resolve(ProjectFiles.PROJECT);
        StageStore.saveRows(rows, tmp.resolve(ProjectFiles.ROWS));
        Files.writeString(tmp.resolve(ProjectFiles.STT), "{}");
        Files.writeString(tmp.resolve(ProjectFiles.DIAR), "{}");
        ProjectStore.save(project, file);
        return file;
    }

    /** 저장하고 다시 읽어도 rows.json과 이어지고, 다음 처리가 행을 새로 만들지 않으며, 모든 구간이 행이나 무시 목록 한쪽에만 있다. */
    private static Project savedAndConsistent(Project project, Path file) throws IOException {
        ProjectStore.save(project, file);
        Project loaded = ProjectStore.load(file);
        assertEquals(project, loaded);
        RowsLoadResult rows = ReviewEdits.loadRowsResult(file, loaded);
        assertNotNull(rows.rows());
        assertFalse(rows.hasWarning(), rows.warning());
        assertEquals(PipelineDialog.RowsFileState.OK, PipelineDialog.inspectRowsFile(file, loaded).state());
        assertFalse(Pipeline.rebuildsRows(file, loaded));
        Set<Integer> covered = new TreeSet<>(loaded.ignoredSegIds());
        for (Row row : loaded.rows()) {
            for (int seg : row.segIds()) {
                assertFalse(loaded.ignoredSegIds().contains(seg), "행과 무시 목록에 함께 있음: " + seg);
                covered.add(seg);
            }
        }
        assertEquals(Set.of(1, 2, 3, 4, 5), covered);
        return loaded;
    }

    private static int rowIndex(Project project, String id) {
        return project.rows().stream().map(Row::id).toList().indexOf(id);
    }

    @Test
    void ignoredPunctuationClausesAreNotListedAndDoNotBlockHiding() throws IOException {
        Path file = punctuationProject();
        Project base = ProjectStore.load(file);
        RowsResult rows = ReviewEdits.loadRowsResult(file, base).rows();

        // 마침표 절 3·5는 빼고, 말이 있는 무시 절 8과 통째로 무시된 구간 5(되살릴 길이 여기뿐)는 보인다.
        assertEquals(Arrays.asList(8, null), ReviewEdits.hiddenItems(base, rows).stream().map(HiddenItem::unitId).toList());
        assertEquals(List.of(4, 5), ReviewEdits.hiddenItems(base, rows).stream().map(HiddenItem::segId).toList());

        assertTrue(ReviewEdits.canHideRow(base, rowIndex(base, "r2"), rows));
        // 이제 숨길 수 있게 된 행도 번역이 있으면 확인 없이는 숨기지 않는다.
        Project translated = ReviewEdits.setRowJa(base, rowIndex(base, "r2"), "最初の答えです");
        assertTrue(ReviewEdits.willLoseEditsOnHide(translated, rowIndex(base, "r2"), rows));
        assertThrows(IllegalStateException.class,
                () -> ReviewEdits.hideRow(translated, rowIndex(base, "r2"), rows, false));

        Project hidden = savedAndConsistent(ReviewEdits.hideRow(base, rowIndex(base, "r2"), rows, true), file);
        assertEquals(List.of(2, 5), hidden.ignoredSegIds());

        // 되살려도 마침표 절이 따로 다시 뜨지 않고, 다시 숨길 수 있다.
        Project restored = savedAndConsistent(ReviewEdits.restoreIgnoredSegment(hidden, 2, rows), file);
        int rs2 = rowIndex(restored, "rs2");
        assertEquals("첫 답변입니다.", restored.rows().get(rs2).ko());
        assertEquals(List.of(4, 5), ReviewEdits.hiddenItems(restored, rows).stream().map(HiddenItem::segId).toList());
        assertTrue(ReviewEdits.canHideRow(restored, rs2, rows));

        // 마침표 절을 다른 행의 절로 세지 않아, 되살린 행을 나눠도 뒤 행이 실제 단어 시각을 갖는다.
        Project split = savedAndConsistent(
                RowSplitMerge.splitRow(restored, rs2, 0, "첫", "답변입니다.", null, null, rows), file);
        assertEquals(1_500L, split.rows().get(rs2 + 1).startMs());
    }

    @Test
    void rowMergedAcrossPunctuationClauseCanBeHiddenAndRestored() throws IOException {
        Path file = punctuationProject();
        Project base = ProjectStore.load(file);
        RowsResult rows = ReviewEdits.loadRowsResult(file, base).rows();

        Project merged = savedAndConsistent(RowSplitMerge.mergeRows(base, rowIndex(base, "r3"), rows), file);
        int at = rowIndex(merged, "r3.r4");
        assertTrue(ReviewEdits.canHideRow(merged, at, rows));
        assertTrue(ReviewEdits.willLoseEditsOnHide(merged, at, rows));

        Project hidden = savedAndConsistent(ReviewEdits.hideRow(merged, at, rows, true), file);
        assertEquals(List.of(3, 5), hidden.ignoredSegIds());
        Project restored = savedAndConsistent(ReviewEdits.restoreIgnoredSegment(hidden, 3, rows), file);
        assertEquals("앞 문장입니다. 뒤 문장입니다", restored.rows().get(rowIndex(restored, "rs3")).ko());
    }

    private static List<Integer> hiddenUnits(Project project, RowsResult rows) {
        return ReviewEdits.hiddenItems(project, rows).stream().map(HiddenItem::unitId).toList();
    }

    private static Project with(Project p, List<Row> rows) {
        return ReviewEdits.copy(p, p.videoType(), p.speakers(), rows, p.ignoredSegIds());
    }

    @Test
    void hidesRowSharingSegmentByItsOwnClause() throws IOException {
        Path file = punctuationProject();
        Project base = ProjectStore.load(file);
        RowsResult rows = ReviewEdits.loadRowsResult(file, base).rows();
        assertEquals(Arrays.asList(8, null), hiddenUnits(base, rows));

        // r3과 r4는 구간 3을 나눠 쓴다. r3을 숨기면 구간은 r4가 계속 쓰고, 절 4만 숨긴 목록에 나온다.
        int r3 = rowIndex(base, "r3");
        assertFalse(ReviewEdits.willLoseEditsOnHide(base, r3, rows));
        Project hidden = savedAndConsistent(ReviewEdits.hideRow(base, r3, rows), file);
        assertEquals(base.ignoredSegIds(), hidden.ignoredSegIds());
        assertEquals(Arrays.asList(4, 8, null), hiddenUnits(hidden, rows));

        Project restored = savedAndConsistent(ReviewEdits.restoreIgnoredUnit(hidden, 4, rows), file);
        Row original = base.rows().get(r3);
        assertEquals(new Row("ru4", original.kind(), original.startMs(), original.speakerId(), original.ko(), original.ja(),
                original.segIds(), original.flags()), restored.rows().get(r3));
        assertThrows(IllegalArgumentException.class, () -> ReviewEdits.restoreIgnoredUnit(restored, 4, rows));

        // 남은 행까지 숨기면 구간째로 무시 목록에 들어가고 절은 따로 나오지 않는다.
        Project both = savedAndConsistent(ReviewEdits.hideRow(hidden, rowIndex(hidden, "r4"), rows, true), file);
        assertEquals(List.of(3, 5), both.ignoredSegIds());
        assertEquals(Arrays.asList(null, 8, null), hiddenUnits(both, rows));
    }

    @Test
    void restoredWholeSegmentCanBeHiddenAgain() {
        Project base = sampleProject();
        Unit u1 = new Unit(1, 2, 4_000, 7_000, "ko", "S1", "안녕하세요. 반갑습니다.", base.sttSegments().get(1).words(), null);
        Unit u2 = new Unit(2, 3, 8_000, 9_000, "ko", "S2", "잠깐", List.of(new Word(8_200, 8_900, "잠깐")), null);
        Unit u3 = new Unit(3, 3, 9_000, 10_000, "ko", "S2", "쉬었다 갈게요", List.of(new Word(9_100, 9_800, "쉬었다 갈게요")), null);
        RowsResult rows = new RowsResult(StageStore.CURRENT_VERSION, "llm", VideoType.INTERVIEW_JA, Map.of(), List.of(u1, u2, u3),
                List.of(new UnitRow("r2", RowKind.LINE, List.of(1), List.of())), List.of(2, 3));

        Project restored = ReviewEdits.restoreIgnoredSegment(base, 3, rows);
        assertTrue(ReviewEdits.canHideRow(restored, 2, rows));
        assertFalse(ReviewEdits.willLoseEditsOnHide(restored, 2, rows));
        assertEquals(base, ReviewEdits.hideRow(restored, 2, rows));

        // 종류를 바꿨다 되돌려도 시각과 원문이 남는다.
        Project asQuestion = ReviewEdits.setRowKind(restored, 2, RowKind.QUESTION_JA, rows, true);
        Row back = ReviewEdits.setRowKind(asQuestion, 2, RowKind.LINE, rows).rows().get(2);
        assertEquals(8_200L, back.startMs());
        assertEquals("잠깐 쉬었다 갈게요", back.ko());
    }

    @Test
    void explainsWhyRowCannotBeHidden() throws IOException {
        Path file = punctuationProject();
        Project base = ProjectStore.load(file);
        RowsResult rows = ReviewEdits.loadRowsResult(file, base).rows();
        Row question = base.rows().getFirst();
        Project noSegment = with(base, List.of(new Row("x", RowKind.LINE, 0L, "S1", "말", null, List.of(), List.of())));
        assertEquals(ReviewEdits.HIDE_NEEDS_SEGMENT, ReviewEdits.hideBlockedReason(noSegment, 0, rows));

        // 한 구간 안에서 나눈 행은 어느 쪽 말인지 몰라 막고, 다시 병합하면 숨길 수 있다.
        int r3 = rowIndex(base, "r3");
        Project split = RowSplitMerge.splitRow(base, r3, 0, "앞", "문장입니다", null, null, rows);
        assertEquals(List.of("r3_1", "r3_2"), split.rows().subList(r3, r3 + 2).stream().map(Row::id).toList());
        for (int i = r3; i <= r3 + 1; i++) {
            assertEquals(ReviewEdits.HIDE_SHARES_TEXT, ReviewEdits.hideBlockedReason(split, i, rows));
        }
        Project merged = RowSplitMerge.mergeRows(split, r3, rows);
        assertNull(ReviewEdits.hideBlockedReason(merged, r3, rows));
        assertEquals(Arrays.asList(4, 8, null), hiddenUnits(ReviewEdits.hideRow(merged, r3, rows, true), rows));

        // 같은 절이 일본어 질문 행과 한국어 행에 함께 있으면(D-045) 한쪽을 숨겨도 목록에 나올 수 없다.
        RowsResult both = new RowsResult(rows.version(), rows.engine(), rows.videoType(), rows.speakerRoles(), rows.units(),
                List.of(new UnitRow("r1", RowKind.QUESTION_JA, List.of(1), List.of()),
                        new UnitRow("r2", RowKind.LINE, List.of(1), List.of())), List.of());
        Project pair = with(base, List.of(question, new Row("r2", RowKind.LINE, 100L, "S1", "말", null, List.of(1), List.of())));
        assertEquals(ReviewEdits.HIDE_SHARES_TEXT, ReviewEdits.hideBlockedReason(pair, 0, both));
        assertEquals(ReviewEdits.HIDE_SHARES_TEXT, ReviewEdits.hideBlockedReason(pair, 1, both));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ReviewEdits.hideRow(pair, 1, both, true));
        assertEquals(ReviewEdits.HIDE_SHARES_TEXT, e.getMessage());
    }

    /** 예전 버전이 저장한 병합 행 ID에는 뒤 행이 남아 있지 않다. */
    @Test
    void rowsMergedByOlderVersionAreNotListedAsHidden() throws IOException {
        Path file = punctuationProject();
        Project base = ProjectStore.load(file);
        RowsResult rows = ReviewEdits.loadRowsResult(file, base).rows();
        int r3 = rowIndex(base, "r3");
        List<Row> old = new ArrayList<>(base.rows());
        Row tail = old.remove(r3 + 1);
        Row head = old.get(r3);
        old.set(r3, new Row("r3+m", head.kind(), head.startMs(), "S1", head.ko() + " " + tail.ko(), null, List.of(3), List.of()));
        Project project = savedAndConsistent(with(base, old), file);
        assertEquals(Arrays.asList(8, null), hiddenUnits(project, rows));

        // 다시 나누면 뒤 행이 실제 단어 시각을 갖는다.
        Project split = RowSplitMerge.splitRow(project, r3, 0, head.ko(), tail.ko(), null, null, rows);
        assertEquals(tail.startMs(), split.rows().get(r3 + 1).startMs());
        // 숨기면 구간째로 들어간다.
        assertEquals(List.of(3, 5), ReviewEdits.hideRow(project, r3, rows, true).ignoredSegIds());
    }

    @Test
    void insertsRestoredUnitBeforeQuestionJaUsingQuestionUnitTimestamp() {
        SttSegment seg = new SttSegment(1, 1_000, 4_500, "앞 잡담 質問です", "ja", "S1",
                List.of(new Word(1_000, 1_900, "앞 잡담"), new Word(2_500, 4_000, "質問です")), null);
        Unit uBefore = new Unit(1, 1, 1_000, 2_000, "ko", "S2", "앞 잡담",
                List.of(new Word(1_000, 1_900, "앞 잡담")), null);
        Unit uQuestion = new Unit(2, 1, 2_500, 4_000, "ja", "S1", "質問です",
                List.of(new Word(2_500, 4_000, "質問です")), null);
        RowsResult rowsResult = new RowsResult(
                StageStore.CURRENT_VERSION,
                "llama-server/gemma-4-e4b",
                VideoType.INTERVIEW_JA,
                Map.of("S1", SpeakerRole.INTERVIEWER_JA, "S2", SpeakerRole.STAFF),
                List.of(uBefore, uQuestion),
                List.of(new UnitRow("q1", RowKind.QUESTION_JA, List.of(2), List.of())),
                List.of(1));
        Project project = new Project(
                Project.CURRENT_VERSION,
                new Project.Source("a.mp4", 5_000),
                new Project.Meta("t", "", List.of()),
                VideoType.INTERVIEW_JA,
                List.of(new Speaker("S1", "인터뷰어", true), new Speaker("S2", "관계자", true)),
                List.of(seg),
                List.of(new Row("q1", RowKind.QUESTION_JA, null, null, null, "質問です", List.of(1), List.of())),
                List.of(), "valorant",
                Map.of(Pipeline.ROWS, new Project.Stage("llama-server/gemma-4-e4b", true)));

        Project restored = ReviewEdits.restoreIgnoredUnit(project, 1, rowsResult);
        assertEquals(2, restored.rows().size());
        assertEquals("ru1", restored.rows().get(0).id());
        assertEquals("q1", restored.rows().get(1).id());

        // 되살린 뒤쪽 절을 QUESTION_JA로 바꾼 뒤 앞쪽 절을 되살려도 ru<N> 절 시각으로 올바른 위치에 정렬된다.
        RowsResult twoIgnored = new RowsResult(
                StageStore.CURRENT_VERSION,
                "llama-server/gemma-4-e4b",
                VideoType.INTERVIEW_JA,
                Map.of("S1", SpeakerRole.INTERVIEWER_JA, "S2", SpeakerRole.STAFF),
                List.of(uBefore, uQuestion),
                List.of(),
                List.of(1, 2));
        Project emptyRowsProject = new Project(
                project.version(), project.source(), project.meta(), project.videoType(), project.speakers(),
                project.sttSegments(), List.of(), List.of(), project.glossary(), project.stages());
        Project withLaterRestored = ReviewEdits.restoreIgnoredUnit(emptyRowsProject, 2, twoIgnored);
        Project laterAsQja = ReviewEdits.setRowKind(withLaterRestored, 0, RowKind.QUESTION_JA, twoIgnored, true);
        Project withEarlierRestored = ReviewEdits.restoreIgnoredUnit(laterAsQja, 1, twoIgnored);
        assertEquals("ru1", withEarlierRestored.rows().get(0).id());
        assertEquals("ru2", withEarlierRestored.rows().get(1).id());
    }

    @Test
    void doesNotResurfaceIndividualUnitsAfterWholeIgnoredSegmentIsRestored() {
        Project base = sampleProject();
        // 구간 3의 모든 단위(10, 11)가 무시된 경우: project.ignoredSegIds에만 3이 있고 전체 복원 뒤 절이 다시 뜨면 안 된다.
        Unit u1 = new Unit(1, 2, 4_000, 7_000, "ko", "S1", "안녕하세요. 반갑습니다.",
                List.of(new Word(4_150, 5_100, "안녕하세요."), new Word(5_400, 6_800, "반갑습니다.")), null);
        Unit u10 = new Unit(10, 3, 8_000, 9_000, "ko", "S2", "잠깐",
                List.of(new Word(8_200, 8_900, "잠깐")), null);
        Unit u11 = new Unit(11, 3, 9_000, 10_000, "ko", "S2", "쉬었다 갈게요",
                List.of(new Word(9_100, 9_800, "쉬었다 갈게요")), null);
        RowsResult rowsResult = new RowsResult(
                StageStore.CURRENT_VERSION,
                "llama-server/gemma-4-e4b",
                VideoType.INTERVIEW_JA,
                Map.of("S1", SpeakerRole.INTERVIEWEE, "S2", SpeakerRole.STAFF),
                List.of(u1, u10, u11),
                List.of(new UnitRow("r2", RowKind.LINE, List.of(1), List.of())),
                List.of(10, 11));

        assertEquals(1, ReviewEdits.hiddenItems(base, rowsResult).size());
        Project restoredWhole = ReviewEdits.restoreIgnoredSegment(base, 3);
        assertEquals(List.of(), ReviewEdits.hiddenItems(restoredWhole, rowsResult));
    }

    @Test
    void hideRowProtectsEditedRowsAndBlocksSharedOrEmptySegments() {
        Project base = sampleProject();

        // 번역(ja)이 있는 행 r2는 편집 손실 대상이라 기본 hideRow가 거부하고, 명시 확인(allowDiscardEdits=true) 때만 숨긴다.
        assertTrue(ReviewEdits.canHideRow(base, 1));
        assertTrue(ReviewEdits.willLoseEditsOnHide(base, 1, null));
        assertThrows(IllegalStateException.class, () -> ReviewEdits.hideRow(base, 1));
        Project hiddenConfirmed = ReviewEdits.hideRow(base, 1, null, true);
        assertEquals(2, hiddenConfirmed.rows().size());
        assertEquals(List.of(2, 3), hiddenConfirmed.ignoredSegIds());

        // STT 원문 그대로인 미편집 행은 확인 없이 바로 숨길 수 있지만, 플래그만 바꿔도 손실 확인이 필요하다.
        Project uneditedRowProject = ReviewEdits.restoreIgnoredSegment(base, 3);
        assertFalse(ReviewEdits.willLoseEditsOnHide(uneditedRowProject, 2, null));
        Project flagEdited = ReviewEdits.toggleFlag(uneditedRowProject, 2, Flag.TEXT_UNSURE);
        assertTrue(ReviewEdits.willLoseEditsOnHide(flagEdited, 2, null));
        assertThrows(IllegalStateException.class, () -> ReviewEdits.hideRow(flagEdited, 2));
        Project hiddenLossless = ReviewEdits.hideRow(uneditedRowProject, 2);
        assertEquals(List.of(3), hiddenLossless.ignoredSegIds());

        // 두 행이 같은 segId(1)를 공유하면 숨긴 행이 복구 불가하므로 숨기기를 막는다(D-033).
        Project shared = new Project(
                base.version(), base.source(), base.meta(), base.videoType(), base.speakers(), base.sttSegments(),
                List.of(
                        base.rows().get(0),
                        new Row("r1_ko", RowKind.LINE, 1_200L, "S1", "첫 답변입니다", null, List.of(1), List.of())),
                List.of(3), base.glossary(), base.stages());
        assertFalse(ReviewEdits.canHideRow(shared, 0));
        assertFalse(ReviewEdits.canHideRow(shared, 1));
        assertThrows(IllegalArgumentException.class, () -> ReviewEdits.hideRow(shared, 0));

        // 연결된 segIds가 빈 행도 복구 불가하므로 막는다.
        Project emptySegs = new Project(
                base.version(), base.source(), base.meta(), base.videoType(), base.speakers(), base.sttSegments(),
                List.of(new Row("r0", RowKind.QUESTION_JA, null, null, null, "질문", List.of(), List.of())),
                List.of(), base.glossary(), base.stages());
        assertFalse(ReviewEdits.canHideRow(emptySegs, 0));
        assertThrows(IllegalArgumentException.class, () -> ReviewEdits.hideRow(emptySegs, 0));
    }

    @Test
    void updatesSpeakerNameAndConfirmationPropagatesToRows() {
        Project base = sampleProject();

        Project confirmed = ReviewEdits.updateSpeaker(base, "S2", "선수B", true);
        assertEquals("선수B", confirmed.speakers().get(1).name());
        assertTrue(confirmed.speakers().get(1).confirmed());
        assertEquals(List.of(Flag.TEXT_UNSURE), confirmed.rows().get(2).flags());

        Project unconfirmed = ReviewEdits.updateSpeaker(confirmed, "S2", "화자 미확인 1", false);
        assertFalse(unconfirmed.speakers().get(1).confirmed());
        assertEquals(List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE), unconfirmed.rows().get(2).flags());
    }

    @Test
    void addsNewSpeakerWithManualPrefixAvoidingDiarizerCollision() {
        Project base = sampleProject();
        Project added = ReviewEdits.addSpeaker(base, "인터뷰어", true);
        assertEquals(3, added.speakers().size());
        assertEquals("M1", added.speakers().get(2).id());

        Project reassigned = ReviewEdits.setRowSpeaker(added, 2, "M1");
        assertEquals("M1", reassigned.rows().get(2).speakerId());
        assertEquals(List.of(Flag.TEXT_UNSURE), reassigned.rows().get(2).flags());

        Project unassigned = ReviewEdits.setRowSpeaker(reassigned, 2, null);
        assertNull(unassigned.rows().get(2).speakerId());
        assertEquals(List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE), unassigned.rows().get(2).flags());
    }

    @Test
    void changesRowKindRespectingQuestionJaRulesWithoutCopyingKoreanStt() {
        Project base = sampleProject();

        // LINE → QUESTION_KO: 시간·화자·텍스트 유지
        Project qko = ReviewEdits.setRowKind(base, 1, RowKind.QUESTION_KO);
        assertEquals(RowKind.QUESTION_KO, qko.rows().get(1).kind());
        assertEquals(4_150L, qko.rows().get(1).startMs());
        assertEquals("S1", qko.rows().get(1).speakerId());

        // 한국어·화자·시각이 있는 행을 QUESTION_JA로 바꿀 때는 확인(allowDiscardFields=true)이 필요하다.
        assertNotNull(ReviewEdits.kindChangeWarning(base, 2, RowKind.QUESTION_JA, null));
        assertThrows(IllegalStateException.class, () -> ReviewEdits.setRowKind(base, 2, RowKind.QUESTION_JA));

        // ja가 비어 있는 한국어 행(segId=4, lang=ko) → QUESTION_JA: 한국어 STT를 ja에 복사하지 않고 빈 칸 + TEXT_UNSURE
        Project qjaFromKo = ReviewEdits.setRowKind(base, 2, RowKind.QUESTION_JA, null, true);
        Row changed = qjaFromKo.rows().get(2);
        assertEquals(RowKind.QUESTION_JA, changed.kind());
        assertNull(changed.startMs());
        assertNull(changed.speakerId());
        assertNull(changed.ko());
        assertEquals("", changed.ja());
        assertEquals(List.of(Flag.TEXT_UNSURE), changed.flags());

        // 일본어 원문 구간(segId=1, lang=ja)이 연결된 행 → QUESTION_JA: 일본어 원문만 자동 채움
        Project lineWithJaSeg = new Project(
                base.version(), base.source(), base.meta(), base.videoType(), base.speakers(), base.sttSegments(),
                List.of(new Row("r1_ko", RowKind.LINE, 1_200L, "S1", "첫 답변입니다", null, List.of(1), List.of())),
                List.of(), base.glossary(), base.stages());
        Row qjaFromJa = ReviewEdits.setRowKind(lineWithJaSeg, 0, RowKind.QUESTION_JA, null, true).rows().get(0);
        assertEquals("질문입니다", qjaFromJa.ja());
        assertEquals(List.of(), qjaFromJa.flags());

        // QUESTION_JA → LINE: 연결된 STT 구간에서 시간·화자·한국어 후보 복구 + 비한국어 후보라 TEXT_UNSURE 포함
        Project backToLine = ReviewEdits.setRowKind(base, 0, RowKind.LINE);
        Row restored = backToLine.rows().get(0);
        assertEquals(RowKind.LINE, restored.kind());
        assertEquals(1_200L, restored.startMs());
        assertEquals("S2", restored.speakerId());
        assertEquals("첫 답변입니다", restored.ko());
        assertEquals(List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE), restored.flags());
    }

    @Test
    void setRowKindUsesOnlyRowUnitsFromRowsJsonAndFlagsEmptyKo() {
        // 구간 1에 일본어 질문 절(unit 1, ko 후보 없음, 확정 화자 S1)과 한국어 답변 절(unit 2)이 함께 있는 경우
        SttSegment mixedSeg = new SttSegment(1, 1_000, 5_000, "質問です 답변입니다", "ja", "S1",
                List.of(new Word(1_100, 2_500, "質問です"), new Word(3_000, 4_800, "답변입니다")),
                new KoCandidate("전체 후보", List.of(new Word(1_200, 4_800, "전체 후보"))));
        Unit uQuestion = new Unit(1, 1, 1_000, 2_600, "ja", "S1", "質問です",
                List.of(new Word(1_100, 2_500, "質問です")), null);
        Unit uAnswer = new Unit(2, 1, 2_900, 5_000, "ko", "S2", "답변입니다",
                List.of(new Word(3_000, 4_800, "답변입니다")), null);
        RowsResult rowsResult = new RowsResult(
                StageStore.CURRENT_VERSION,
                "llama-server/gemma-4-e4b",
                VideoType.INTERVIEW_JA,
                Map.of("S1", SpeakerRole.INTERVIEWER_JA, "S2", SpeakerRole.INTERVIEWEE),
                List.of(uQuestion, uAnswer),
                List.of(
                        new UnitRow("q1", RowKind.QUESTION_JA, List.of(1), List.of()),
                        new UnitRow("a1", RowKind.LINE, List.of(2), List.of())),
                List.of());
        Project project = new Project(
                Project.CURRENT_VERSION,
                new Project.Source("a.mp4", 6_000),
                new Project.Meta("t", "", List.of()),
                VideoType.INTERVIEW_JA,
                List.of(new Speaker("S1", "인터뷰어", true), new Speaker("S2", "선수A", true)),
                List.of(mixedSeg),
                List.of(
                        new Row("q1", RowKind.QUESTION_JA, null, null, null, "質問です", List.of(1), List.of()),
                        new Row("a1", RowKind.LINE, 3_000L, "S2", "답변입니다", null, List.of(1), List.of())),
                List.of(), "valorant", Map.of());

        // q1(unit 1만 속함, ko 후보 없음)을 LINE으로 바꾸면 부모 구간 전체 후보("전체 후보")를 당기지 않고 빈 칸 + TEXT_UNSURE를 단다.
        Row q1AsLine = ReviewEdits.setRowKind(project, 0, RowKind.LINE, rowsResult).rows().get(0);
        assertEquals(RowKind.LINE, q1AsLine.kind());
        assertEquals(1_100L, q1AsLine.startMs());
        assertEquals("S1", q1AsLine.speakerId());
        assertEquals("", q1AsLine.ko());
        assertEquals(List.of(Flag.TEXT_UNSURE), q1AsLine.flags());

        // a1(unit 2만 속함, lang=ko)을 QUESTION_JA로 바꾸면 unit 1의 일본어 질문("質問です")을 복사하지 않는다.
        Row a1AsQuestionJa = ReviewEdits.setRowKind(project, 1, RowKind.QUESTION_JA, rowsResult, true).rows().get(1);
        assertEquals(RowKind.QUESTION_JA, a1AsQuestionJa.kind());
        assertEquals("", a1AsQuestionJa.ja());
        assertEquals(List.of(Flag.TEXT_UNSURE), a1AsQuestionJa.flags());

        // q1 일본어 오타를 교정한 뒤 LINE으로 바꿔도 원래 UnitRow(q1) 연결이 유지돼 시각·화자를 그대로 복원한다.
        Project editedJaQuestion = ReviewEdits.setRowJa(project, 0, "質問ですよ");
        Row editedQ1AsLine = ReviewEdits.setRowKind(editedJaQuestion, 0, RowKind.LINE, rowsResult).rows().get(0);
        assertEquals(1_100L, editedQ1AsLine.startMs());
        assertEquals("S1", editedQ1AsLine.speakerId());
        assertEquals(List.of(Flag.TEXT_UNSURE), editedQ1AsLine.flags());

        // 분리된 QUESTION_JA 앞 행(q1_1)과 뒤 행(q1_2) 모두 파생 ID라 원래 절 전체를 채우지 않고 startMs=null로 둔다.
        Project splitQuestion = RowSplitMerge.splitRow(project, 0, 0, null, null, "質問", "です", rowsResult);
        assertEquals("q1_1", splitQuestion.rows().get(0).id());
        assertEquals("q1_2", splitQuestion.rows().get(1).id());
        Row splitFirstConverted = ReviewEdits.setRowKind(splitQuestion, 0, RowKind.LINE, rowsResult).rows().get(0);
        assertNull(splitFirstConverted.startMs());
        assertNull(splitFirstConverted.speakerId());
        assertEquals("", splitFirstConverted.ko());
        assertEquals(List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE), splitFirstConverted.flags());

        Row unmatchedConverted = ReviewEdits.setRowKind(splitQuestion, 1, RowKind.LINE, rowsResult).rows().get(1);
        assertNull(unmatchedConverted.startMs());
        assertNull(unmatchedConverted.speakerId());
        assertEquals(List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE), unmatchedConverted.flags());

        // 구조화 프로젝트에서 rows.json이 없어도(백업 열기 등) 부모 STT 구간 전체("전체 후보")로 채우지 않는다.
        Project structuredWithoutRowsJson = new Project(
                project.version(), project.source(), project.meta(), project.videoType(), project.speakers(),
                project.sttSegments(), project.rows(), project.ignoredSegIds(), project.glossary(),
                Map.of(Pipeline.ROWS, new Project.Stage("llama-server/gemma-4-e4b", true)));
        Row noRowsJsonConverted = ReviewEdits.setRowKind(structuredWithoutRowsJson, 0, RowKind.LINE, null).rows().get(0);
        assertNull(noRowsJsonConverted.startMs());
        assertNull(noRowsJsonConverted.speakerId());
        assertEquals("", noRowsJsonConverted.ko());
        assertEquals(List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE), noRowsJsonConverted.flags());
    }

    @Test
    void splitsMergedRowFindingActualFirstWordWhenSecondSegmentStartsMidClause() {
        SttSegment seg1 = new SttSegment(1, 1_000, 3_000, "앞 답변", "ko", "S1",
                List.of(new Word(1_000, 2_000, "앞"), new Word(2_000, 3_000, "답변")), null);
        // 구간 2의 앞 절(5_000ms)은 무시되고 뒤 절(7_200ms)이 같은 단어("네")로 시작하는 경우
        SttSegment seg2 = new SttSegment(2, 5_000, 9_500, "네 네 알겠습니다", "ko", "S1",
                List.of(new Word(5_000, 5_500, "네"), new Word(7_200, 7_600, "네"), new Word(7_700, 9_400, "알겠습니다")),
                null);
        Unit u1 = new Unit(1, 1, 1_000, 3_000, "ko", "S1", "앞 답변", seg1.words(), null);
        Unit u2Ignored = new Unit(2, 2, 5_000, 5_600, "ko", "S2", "네", List.of(new Word(5_000, 5_500, "네")), null);
        Unit u3Kept = new Unit(3, 2, 7_200, 9_500, "ko", "S1", "네 알겠습니다",
                List.of(new Word(7_200, 7_600, "네"), new Word(7_700, 9_400, "알겠습니다")), null);
        RowsResult rowsResult = new RowsResult(
                StageStore.CURRENT_VERSION,
                "llama-server/gemma-4-e4b",
                VideoType.INTERVIEW_JA,
                Map.of("S1", SpeakerRole.INTERVIEWEE, "S2", SpeakerRole.STAFF),
                List.of(u1, u2Ignored, u3Kept),
                List.of(
                        new UnitRow("r1", RowKind.LINE, List.of(1), List.of()),
                        new UnitRow("r2", RowKind.LINE, List.of(3), List.of())),
                List.of(2));
        Row merged = new Row("r1", RowKind.LINE, 1_000L, "S1", "앞 답변 네 알겠습니다", null, List.of(1, 2), List.of());
        Project project = new Project(
                Project.CURRENT_VERSION,
                new Project.Source("a.mp4", 10_000),
                new Project.Meta("t", "", List.of()),
                VideoType.INTERVIEW_JA,
                List.of(new Speaker("S1", "선수A", true), new Speaker("S2", "관계자", true)),
                List.of(seg1, seg2),
                List.of(merged),
                List.of(), "valorant",
                Map.of(Pipeline.ROWS, new Project.Stage("llama-server/gemma-4-e4b", true)));

        Project split = RowSplitMerge.splitRow(project, 0, 1, "앞 답변", "네", null, null, rowsResult);
        assertEquals(1_000L, split.rows().get(0).startMs());
        // 무시된 앞 절(5_000ms "네")이 아니라 포함된 뒤 절(7_200ms "네") 시각을 골라야 한다.
        assertEquals(7_200L, split.rows().get(1).startMs());

        // 구간 경계 분리 초안도 부모 전체 대신 rows.json의 비무시 절을 segId별로 나눠야 한다.
        SplitPlan plan = RowSplitMerge.splitPlanAtSegment(project, 0, 1, rowsResult);
        assertFalse(plan.textPreservedFromRow());
        assertEquals("앞 답변", plan.firstKo());
        assertEquals("네 알겠습니다", plan.secondKo());
        assertEquals(7_200L, plan.secondStart().startMs());
    }

    @Test
    void splitsSingleSegmentSkippingHiddenMiddleClauseWordTimestamp() {
        SttSegment seg = new SttSegment(1, 1_000, 4_000, "앞말 숨김말 뒷말", "ko", "S1",
                List.of(
                        new Word(1_000, 1_800, "앞말"),
                        new Word(2_400, 2_700, "숨김말"),
                        new Word(2_800, 3_900, "뒷말")),
                null);
        Unit u1 = new Unit(1, 1, 1_000, 1_900, "ko", "S1", "앞말", List.of(new Word(1_000, 1_800, "앞말")), null);
        Unit u2Ignored = new Unit(2, 1, 2_400, 2_700, "ko", "S2", "숨김말", List.of(new Word(2_400, 2_700, "숨김말")), null);
        Unit u3 = new Unit(3, 1, 2_800, 4_000, "ko", "S1", "뒷말", List.of(new Word(2_800, 3_900, "뒷말")), null);
        RowsResult rowsResult = new RowsResult(
                StageStore.CURRENT_VERSION,
                "llama-server/gemma-4-e4b",
                VideoType.FREE,
                Map.of("S1", SpeakerRole.INTERVIEWEE, "S2", SpeakerRole.STAFF),
                List.of(u1, u2Ignored, u3),
                List.of(new UnitRow("r1", RowKind.LINE, List.of(1, 3), List.of())),
                List.of(2));
        Project project = new Project(
                Project.CURRENT_VERSION,
                new Project.Source("a.mp4", 5_000),
                new Project.Meta("t", "", List.of()),
                VideoType.FREE,
                List.of(new Speaker("S1", "선수A", true)),
                List.of(seg),
                List.of(new Row("r1", RowKind.LINE, 1_000L, "S1", "앞말 뒷말", null, List.of(1), List.of())),
                List.of(), "valorant",
                Map.of(Pipeline.ROWS, new Project.Stage("llama-server/gemma-4-e4b", true)));

        Project split = RowSplitMerge.splitRow(project, 0, 0, "앞말", "뒷말", null, null, rowsResult);
        assertEquals(1_000L, split.rows().get(0).startMs());
        // 숨긴 중간 절(2_400ms)을 건너뛰고 실제 뒤 발언(2_800ms)을 골라야 한다.
        assertEquals(2_800L, split.rows().get(1).startMs());
    }

    @Test
    void singleWordRowSplitDoesNotBorrowNextRowWordTimestampAndRespectsSurrogatePairs() {
        SttSegment seg = new SttSegment(1, 1_000, 3_000, "안녕 하세요", "ko", "S1",
                List.of(new Word(1_000, 1_500, "안녕"), new Word(2_000, 2_800, "하세요")), null);
        Unit u1 = new Unit(1, 1, 1_000, 1_500, "ko", "S1", "안녕", List.of(new Word(1_000, 1_500, "안녕")), null);
        Unit u2 = new Unit(2, 1, 2_000, 2_800, "ko", "S1", "하세요", List.of(new Word(2_000, 2_800, "하세요")), null);
        RowsResult rowsResult = new RowsResult(
                StageStore.CURRENT_VERSION,
                "llama-server/gemma-4-e4b",
                VideoType.FREE,
                Map.of("S1", SpeakerRole.INTERVIEWEE),
                List.of(u1, u2),
                List.of(
                        new UnitRow("r1", RowKind.LINE, List.of(1), List.of()),
                        new UnitRow("r2", RowKind.LINE, List.of(2), List.of())),
                List.of());
        Project project = new Project(
                Project.CURRENT_VERSION,
                new Project.Source("a.mp4", 4_000),
                new Project.Meta("t", "", List.of()),
                VideoType.FREE,
                List.of(new Speaker("S1", "선수A", true)),
                List.of(seg),
                List.of(
                        new Row("r1", RowKind.LINE, 1_000L, "S1", "안녕", null, List.of(1), List.of()),
                        new Row("r2", RowKind.LINE, 2_000L, "S1", "하세요", null, List.of(1), List.of()),
                        new Row("q_sur", RowKind.QUESTION_JA, null, null, null, "\uD842\uDFB7野家", List.of(), List.of()),
                        new Row("q_one", RowKind.QUESTION_JA, null, null, null, "\uD842\uDFB7", List.of(), List.of())),
                List.of(), "valorant",
                Map.of(Pipeline.ROWS, new Project.Stage("llama-server/gemma-4-e4b", true)));

        // 1단어 행 r1을 나눠도 다른 행 r2의 2_000ms를 빌려 오지 않고 r1의 1_000ms를 유지한다.
        Project splitOneWord = RowSplitMerge.splitRow(project, 0, 0, "안", "녕", null, null, rowsResult);
        assertEquals(1_000L, splitOneWord.rows().get(1).startMs());

        // UTF-16 서로게이트 쌍(𠮷) 중간을 자르지 않는다.
        SplitPlan surPlan = RowSplitMerge.defaultSplitPlan(project, 2, rowsResult);
        assertFalse(Character.isHighSurrogate(surPlan.firstJa().charAt(surPlan.firstJa().length() - 1)));
        assertFalse(Character.isLowSurrogate(surPlan.secondJa().charAt(0)));
        assertEquals("\uD842\uDFB7野家", surPlan.firstJa() + surPlan.secondJa());

        SplitPlan oneCharPlan = RowSplitMerge.defaultSplitPlan(project, 3, rowsResult);
        assertEquals("\uD842\uDFB7", oneCharPlan.firstJa());
        assertEquals("", oneCharPlan.secondJa());
    }

    @Test
    void validatesRowsJsonBindingForBackupMismatchAndCorruption() throws IOException {
        Unit u1 = new Unit(1, 1, 1_000, 3_000, "ko", "S1", "안녕", List.of(new Word(1_000, 2_500, "안녕")), null);
        RowsResult validRows = new RowsResult(
                StageStore.CURRENT_VERSION,
                "llama-server/gemma-4-e4b",
                VideoType.FREE,
                Map.of("S1", SpeakerRole.INTERVIEWEE),
                List.of(u1),
                List.of(new UnitRow("r1", RowKind.LINE, List.of(1), List.of())),
                List.of());
        Project project = new Project(
                Project.CURRENT_VERSION,
                new Project.Source("a.mp4", 5_000),
                new Project.Meta("t", "", List.of()),
                VideoType.FREE,
                List.of(new Speaker("S1", "선수A", true)),
                List.of(new SttSegment(1, 1_000, 3_000, "안녕", "ko", "S1")),
                List.of(new Row("r1", RowKind.LINE, 1_000L, "S1", "안녕", null, List.of(1), List.of())),
                List.of(), "valorant",
                Map.of(Pipeline.ROWS, new Project.Stage("llama-server/gemma-4-e4b", true)));

        Path projectFile = tmp.resolve(ProjectFiles.PROJECT);
        Path backupFile = tmp.resolve("project-backup.json");
        Path rowsFile = tmp.resolve(ProjectFiles.ROWS);
        StageStore.saveRows(validRows, rowsFile);

        // 같은 폴더의 백업 json에는 현재 rows.json을 연결하지 않는다.
        RowsLoadResult backupLoad = ReviewEdits.loadRowsResult(backupFile, project);
        assertNull(backupLoad.rows());
        assertFalse(backupLoad.hasWarning());

        // 일치하는 project.json은 정상 연결된다.
        RowsLoadResult validLoad = ReviewEdits.loadRowsResult(projectFile, project);
        assertNotNull(validLoad.rows());
        assertFalse(validLoad.hasWarning());

        // 다른 엔진의 project.json이면 연결을 비활성화하고 경고한다.
        Project otherEngine = new Project(
                project.version(), project.source(), project.meta(), project.videoType(), project.speakers(),
                project.sttSegments(), project.rows(), project.ignoredSegIds(), project.glossary(),
                Map.of(Pipeline.ROWS, new Project.Stage("llama-server/gemma-4-26b-a4b", true)));
        RowsLoadResult mismatchLoad = ReviewEdits.loadRowsResult(projectFile, otherEngine);
        assertNull(mismatchLoad.rows());
        assertTrue(mismatchLoad.hasWarning());

        // rows.json이 손상되면 오류를 삼키지 않고 경고 문구를 돌려준다.
        Files.writeString(rowsFile, "{corrupt", StandardCharsets.UTF_8);
        RowsLoadResult corruptLoad = ReviewEdits.loadRowsResult(projectFile, project);
        assertNull(corruptLoad.rows());
        assertTrue(corruptLoad.hasWarning());
    }

    @Test
    void restoringIgnoredSegmentAfterMergeOrHideDoesNotCollideWithRowsJsonUnitRowIds() throws IOException {
        List<SttSegment> segs = List.of(
                new SttSegment(1, 1_000, 2_000, "무시된 구간", "ko", "S1",
                        List.of(new Word(1_000, 1_900, "무시된 구간")), null),
                new SttSegment(2, 3_000, 4_000, "둘째 구간", "ko", "S1",
                        List.of(new Word(3_000, 3_900, "둘째 구간")), null),
                new SttSegment(3, 5_000, 6_000, "셋째 구간", "ko", "S1",
                        List.of(new Word(5_000, 5_900, "셋째 구간")), null),
                new SttSegment(4, 7_000, 8_000, "넷째 구간", "ko", "S1",
                        List.of(new Word(7_000, 7_900, "넷째 구간")), null));
        List<Unit> units = List.of(
                new Unit(1, 1, 1_000, 2_000, "ko", "S1", "무시된 구간", segs.get(0).words(), null),
                new Unit(2, 2, 3_000, 4_000, "ko", "S1", "둘째 구간", segs.get(1).words(), null),
                new Unit(3, 3, 5_000, 6_000, "ko", "S1", "셋째 구간", segs.get(2).words(), null),
                new Unit(4, 4, 7_000, 8_000, "ko", "S1", "넷째 구간", segs.get(3).words(), null));
        RowsResult rowsResult = new RowsResult(
                StageStore.CURRENT_VERSION,
                "llama-server/gemma-4-e4b",
                VideoType.FREE,
                Map.of("S1", SpeakerRole.INTERVIEWEE),
                units,
                List.of(
                        new UnitRow("r1", RowKind.LINE, List.of(2), List.of()),
                        new UnitRow("r2", RowKind.LINE, List.of(3), List.of()),
                        new UnitRow("r3", RowKind.LINE, List.of(3, 4), List.of())),
                List.of(1));

        // 시나리오 A: r1([2]) + r2([3]) 병합 → r1+m 상태에서 숨긴 구간 1을 되살려도 r1과 충돌하지 않는다.
        Project scenarioA = new Project(
                Project.CURRENT_VERSION,
                new Project.Source("a.mp4", 9_000),
                new Project.Meta("t", "", List.of()),
                VideoType.FREE,
                List.of(new Speaker("S1", "선수A", true)),
                segs,
                List.of(
                        new Row("r1", RowKind.LINE, 3_000L, "S1", "둘째 구간", null, List.of(2), List.of()),
                        new Row("r2", RowKind.LINE, 5_000L, "S1", "셋째 구간", null, List.of(3), List.of())),
                List.of(1), "valorant",
                Map.of(Pipeline.ROWS, new Project.Stage("llama-server/gemma-4-e4b", true)));
        Project mergedA = RowSplitMerge.mergeRows(scenarioA, 0);
        Project restoredA = ReviewEdits.restoreIgnoredSegment(mergedA, 1, rowsResult);
        assertEquals("rs1", restoredA.rows().get(0).id());
        assertTrue(ReviewEdits.isConsistentWithProject(restoredA, "llama-server/gemma-4-e4b", rowsResult));

        // 시나리오 B: 복수 구간 행 r3([3, 4])을 숨긴 뒤 앞 구간 3만 되살려도 UnitRow r3([3, 4])와 충돌하지 않는다.
        RowsResult rowsResultB = new RowsResult(
                StageStore.CURRENT_VERSION,
                "llama-server/gemma-4-e4b",
                VideoType.FREE,
                Map.of("S1", SpeakerRole.INTERVIEWEE),
                units,
                List.of(
                        new UnitRow("r1", RowKind.LINE, List.of(2), List.of()),
                        new UnitRow("r3", RowKind.LINE, List.of(3, 4), List.of())),
                List.of(1));
        Project scenarioB = new Project(
                Project.CURRENT_VERSION,
                new Project.Source("a.mp4", 9_000),
                new Project.Meta("t", "", List.of()),
                VideoType.FREE,
                List.of(new Speaker("S1", "선수A", true)),
                segs,
                List.of(
                        new Row("r1", RowKind.LINE, 3_000L, "S1", "둘째 구간", null, List.of(2), List.of()),
                        new Row("r3", RowKind.LINE, 5_000L, "S1", "셋째 구간 넷째 구간", null, List.of(3, 4), List.of())),
                List.of(1), "valorant",
                Map.of(Pipeline.ROWS, new Project.Stage("llama-server/gemma-4-e4b", true)));
        Project hiddenB = ReviewEdits.hideRow(scenarioB, 1, rowsResultB, true);
        Project restoredB = ReviewEdits.restoreIgnoredSegment(hiddenB, 3, rowsResultB);
        assertEquals("rs3", restoredB.rows().get(1).id());
        assertTrue(ReviewEdits.isConsistentWithProject(restoredB, "llama-server/gemma-4-e4b", rowsResultB));

        // 저장 후 다시 열기와 처리 창 정합성 검사 모두 OK를 유지한다.
        Path projectFile = tmp.resolve(ProjectFiles.PROJECT);
        Path rowsFile = tmp.resolve(ProjectFiles.ROWS);
        StageStore.saveRows(rowsResultB, rowsFile);
        RowsLoadResult reloaded = ReviewEdits.loadRowsResult(projectFile, restoredB);
        assertNotNull(reloaded.rows());
        assertFalse(reloaded.hasWarning());
        assertEquals(PipelineDialog.RowsFileState.OK, PipelineDialog.inspectRowsFile(projectFile, restoredB).state());
    }

    @Test
    void splitPlanCountsCodePointsConsistentlyWhenFirstSegmentHasSurrogatePairs() {
        // 앞 구간에 보조 평면 문자(𠮷, UTF-16 2단위 / 코드포인트 1개)가 있어도 뒤 행 첫 글자가 앞 행으로 밀리지 않아야 한다.
        SttSegment seg1 = new SttSegment(1, 1_000, 2_000, "\uD842\uDFB7野", "ko", "S1",
                List.of(new Word(1_000, 1_900, "\uD842\uDFB7野")), null);
        SttSegment seg2 = new SttSegment(2, 3_000, 4_000, "家です", "ko", "S1",
                List.of(new Word(3_000, 3_900, "家です")), null);
        Project project = new Project(
                Project.CURRENT_VERSION,
                new Project.Source("a.mp4", 5_000),
                new Project.Meta("t", "", List.of()),
                VideoType.FREE,
                List.of(new Speaker("S1", "선수A", true)),
                List.of(seg1, seg2),
                List.of(new Row("r1+m", RowKind.LINE, 1_000L, "S1", "\uD842\uDFB7野 家 です", null,
                        List.of(1, 2), List.of())),
                List.of(), "valorant", Map.of());

        SplitPlan plan = RowSplitMerge.splitPlanAtSegment(project, 0, 1, null);
        assertFalse(plan.textPreservedFromRow());
        assertEquals("\uD842\uDFB7野", plan.firstKo());
        assertEquals("家 です", plan.secondKo());
    }

    @Test
    void togglesAndClearsFlagsIndividually() {
        Project base = sampleProject();

        Project clearedOne = ReviewEdits.toggleFlag(base, 2, Flag.TEXT_UNSURE);
        assertEquals(List.of(Flag.SPEAKER_UNSURE), clearedOne.rows().get(2).flags());

        Project readded = ReviewEdits.toggleFlag(clearedOne, 2, Flag.TEXT_UNSURE);
        assertEquals(List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE), readded.rows().get(2).flags());

        Project clearedAll = ReviewEdits.clearAllFlags(readded, 2);
        assertEquals(List.of(), clearedAll.rows().get(2).flags());

        Project qjaFlagAttempt = ReviewEdits.setFlag(base, 0, Flag.SPEAKER_UNSURE, true);
        assertEquals(List.of(), qjaFlagAttempt.rows().get(0).flags());
    }

    @Test
    void splitsSingleSegmentRowFromCurrentRowStartMsWord() {
        SttSegment longSeg = new SttSegment(10, 1_000, 10_000, "하나 둘 셋 넷 다섯 여섯", "ko", "S1",
                List.of(
                        new Word(1_000, 2_000, "하나"),
                        new Word(2_000, 3_000, "둘"),
                        new Word(4_000, 5_000, "셋"),
                        new Word(5_000, 6_000, "넷"),
                        new Word(7_000, 8_000, "다섯"),
                        new Word(8_000, 9_500, "여섯")),
                null);
        // 구간 중간(3번째 단어, 4_000ms)부터 시작하는 행을 둘로 나눌 때 5번째 단어(7_000ms)를 찾아야 한다.
        Row midRow = new Row("r10_b", RowKind.LINE, 4_000L, "S1", "셋 넷 다섯 여섯", null, List.of(10), List.of());
        Project project = new Project(
                Project.CURRENT_VERSION,
                new Project.Source("a.mp4", 10_000),
                new Project.Meta("t", "", List.of()),
                VideoType.FREE,
                List.of(new Speaker("S1", "선수A", true)),
                List.of(longSeg),
                List.of(midRow),
                List.of(),
                "valorant",
                Map.of());

        Project split = RowSplitMerge.splitRow(project, 0, 0, "셋 넷", "다섯 여섯", null, null);
        assertEquals(2, split.rows().size());
        assertEquals(4_000L, split.rows().get(0).startMs());
        assertEquals(7_000L, split.rows().get(1).startMs());
    }

    @Test
    void splitsMultiSegmentRowPreservingEditedOrPartialClauseText() {
        Project base = sampleProject();
        // 원본과 일치하면 구간 경계 텍스트를 그대로 사용한다.
        Row unedited = new Row("r_multi", RowKind.LINE, 4_150L, "S1", "안녕하세요. 반갑습니다. 다음 질문입니다", null,
                List.of(2, 4), List.of());
        Project withUnedited = new Project(
                base.version(), base.source(), base.meta(), base.videoType(), base.speakers(), base.sttSegments(),
                List.of(unedited), List.of(1, 3), base.glossary(), base.stages());
        SplitPlan exact = RowSplitMerge.splitPlanAtSegment(withUnedited, 0, 1);
        assertFalse(exact.textPreservedFromRow());
        assertEquals("안녕하세요. 반갑습니다.", exact.firstKo());
        assertEquals("다음 질문입니다", exact.secondKo());
        assertEquals(11_100L, exact.secondStart().startMs());

        // 띄어쓰기만 교정한 복수 구간 행을 나눌 때는 교정한 띄어쓰기를 보존한다.
        Row spacingEdited = new Row("r_space", RowKind.LINE, 4_150L, "S1", "안녕하세요. 반갑습니다. 다음질문입니다", null,
                List.of(2, 4), List.of());
        Project withSpacing = new Project(
                base.version(), base.source(), base.meta(), base.videoType(), base.speakers(), base.sttSegments(),
                List.of(spacingEdited), List.of(1, 3), base.glossary(), base.stages());
        SplitPlan preservedSpacing = RowSplitMerge.splitPlanAtSegment(withSpacing, 0, 1);
        assertFalse(preservedSpacing.textPreservedFromRow());
        assertEquals("안녕하세요. 반갑습니다.", preservedSpacing.firstKo());
        assertEquals("다음질문입니다", preservedSpacing.secondKo());

        // 사용자가 교정했거나 일부 절이 제외된 행은 부모 구간 전체로 덮지 않고 현재 행 텍스트를 보존한다.
        Row edited = new Row("r_edited", RowKind.LINE, 4_150L, "S1", "교정한 앞 문장. 교정한 뒤 문장.", null,
                List.of(2, 4), List.of());
        Project withEdited = new Project(
                base.version(), base.source(), base.meta(), base.videoType(), base.speakers(), base.sttSegments(),
                List.of(edited), List.of(1, 3), base.glossary(), base.stages());
        SplitPlan preserved = RowSplitMerge.splitPlanAtSegment(withEdited, 0, 1);
        assertTrue(preserved.textPreservedFromRow());
        assertEquals("교정한 앞 문장.", preserved.firstKo());
        assertEquals("교정한 뒤 문장.", preserved.secondKo());
        assertEquals(11_100L, preserved.secondStart().startMs());
    }

    @Test
    void mergesAdjacentRowsMaintainingSegIdOrderTimelineTextAndFlags() {
        Project base = sampleProject();

        assertFalse(RowSplitMerge.canMerge(base.rows().get(0), base.rows().get(1)));
        assertThrows(IllegalArgumentException.class, () -> RowSplitMerge.mergeRows(base, 0));

        assertTrue(RowSplitMerge.canMerge(base.rows().get(1), base.rows().get(2)));
        Project merged = RowSplitMerge.mergeRows(base, 1);

        assertEquals(2, merged.rows().size());
        Row combined = merged.rows().get(1);
        assertEquals("r2.r4", combined.id());
        assertEquals(RowKind.LINE, combined.kind());
        assertEquals(4_150L, combined.startMs());
        assertEquals("S1", combined.speakerId());
        assertEquals("안녕하세요. 반갑습니다. 다음 질문입니다", combined.ko());
        assertEquals("こんにちは。", combined.ja());
        assertEquals(List.of(2, 4), combined.segIds());
        assertEquals(List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE), combined.flags());
    }

    @Test
    void blocksMergeThatWouldReorderTextAroundRestoredSegment() {
        Project base = sampleProject();
        Row around = new Row("r1", RowKind.LINE, 4_150L, "S1", "앞 뒤", null, List.of(2, 4), List.of());
        Project hidden = new Project(base.version(), base.source(), base.meta(), base.videoType(), base.speakers(),
                base.sttSegments(), List.of(around), List.of(1, 3), base.glossary(), base.stages());
        Project restored = ReviewEdits.restoreIgnoredSegment(hidden, 3);
        assertEquals(List.of(List.of(2, 4), List.of(3)), restored.rows().stream().map(Row::segIds).toList());

        assertFalse(RowSplitMerge.canMerge(restored.rows().get(0), restored.rows().get(1)));
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> RowSplitMerge.mergeRows(restored, 0));
        assertEquals(RowSplitMerge.OUT_OF_ORDER_MERGE, e.getMessage());

        // 안내한 순서(되살린 행 숨기기 → 분리 → 되살리기)를 따르면 STT 순서로 병합된다.
        Project split = RowSplitMerge.splitRow(ReviewEdits.hideRow(restored, 1), 0, 1, "앞", "뒤", null, null, null);
        Project ordered = ReviewEdits.restoreIgnoredSegment(split, 3);
        assertEquals(List.of(List.of(2), List.of(3), List.of(4)), ordered.rows().stream().map(Row::segIds).toList());
        assertTrue(RowSplitMerge.canMerge(ordered.rows().get(0), ordered.rows().get(1)));
    }

    @Test
    void blocksMergeThatWouldReorderClausesInsideOneSegment() {
        Project base = sampleProject();
        List<Unit> units = List.of(
                new Unit(1, 2, 4_100, 4_600, "ko", "S1", "앞", List.of(new Word(4_150, 4_600, "앞")), null),
                new Unit(2, 2, 4_700, 4_900, "ko", "S1", "…", List.of(new Word(4_700, 4_900, "…")), null),
                new Unit(3, 2, 5_000, 5_500, "ko", "S1", "뒤", List.of(new Word(5_000, 5_500, "뒤")), null));
        RowsResult rowsResult = new RowsResult(StageStore.CURRENT_VERSION, "llm", VideoType.FREE,
                Map.of("S1", SpeakerRole.INTERVIEWEE), units,
                List.of(new UnitRow("r1", RowKind.LINE, List.of(1, 3), List.of())), List.of(2));
        Row around = new Row("r1", RowKind.LINE, 4_150L, "S1", "앞 뒤", null, List.of(2), List.of());
        Project hidden = new Project(base.version(), base.source(), base.meta(), base.videoType(), base.speakers(),
                base.sttSegments(), List.of(around), List.of(), base.glossary(), base.stages());
        Project restored = ReviewEdits.restoreIgnoredUnit(hidden, 2, rowsResult);
        assertEquals(List.of("r1", "ru2"), restored.rows().stream().map(Row::id).toList());

        assertFalse(RowSplitMerge.canMerge(restored.rows().get(0), restored.rows().get(1), rowsResult));
        assertThrows(IllegalArgumentException.class, () -> RowSplitMerge.mergeRows(restored, 0, rowsResult));

        // 절 순서대로인 원래 행·되살린 행은 계속 병합된다.
        RowsResult ordered = new RowsResult(StageStore.CURRENT_VERSION, "llm", VideoType.FREE,
                rowsResult.speakerRoles(), units,
                List.of(new UnitRow("r1", RowKind.LINE, List.of(1), List.of()),
                        new UnitRow("r2", RowKind.LINE, List.of(3), List.of())), List.of(2));
        Row last = new Row("r2", RowKind.LINE, 5_000L, "S1", "뒤", null, List.of(2), List.of());
        Row head = new Row("r1", RowKind.LINE, 4_150L, "S1", "앞", null, List.of(2), List.of());
        assertTrue(RowSplitMerge.canMerge(head, restored.rows().get(1), ordered));
        assertTrue(RowSplitMerge.canMerge(restored.rows().get(1), last, ordered));
        assertTrue(RowSplitMerge.canMerge(head, last, ordered));
        // 같은 구간을 분리한 행은 rows.json에서 절을 찾지 못해도 병합된다.
        Project split = RowSplitMerge.splitRow(hidden, 0, 0, "앞", "뒤", null, null, rowsResult);
        assertTrue(RowSplitMerge.canMerge(split.rows().get(0), split.rows().get(1), rowsResult));
    }

    /** 구간 2 = 절 1·2·3(단어 둘씩), 구간 4 = 절 4. 절 2만 무시됐고 r1 = 절 1, r2 = 절 3, r3 = 절 4. */
    private static RowsResult clauseRows() {
        return clauseRows(List.of(new UnitRow("r1", RowKind.LINE, List.of(1), List.of()),
                new UnitRow("r2", RowKind.LINE, List.of(3), List.of()), new UnitRow("r3", RowKind.LINE, List.of(4), List.of())), List.of(2));
    }

    private static RowsResult clauseRows(List<UnitRow> unitRows, List<Integer> ignoredUnitIds) {
        List<Unit> units = List.of(
                new Unit(1, 2, 4_000, 4_300, "ko", "S1", "가 나", List.of(new Word(4_000, 4_100, "가"), new Word(4_200, 4_300, " 나")), null),
                new Unit(2, 2, 4_400, 4_700, "ko", "S1", "다 라", List.of(new Word(4_400, 4_500, "다"), new Word(4_600, 4_700, " 라")), null),
                new Unit(3, 2, 4_800, 5_100, "ko", "S1", "마 바", List.of(new Word(4_800, 4_900, "마"), new Word(5_000, 5_100, " 바")), null),
                new Unit(4, 4, 11_000, 11_500, "ko", "S1", "사 아", List.of(new Word(11_100, 11_200, "사"), new Word(11_300, 11_500, " 아")), null));
        return new RowsResult(StageStore.CURRENT_VERSION, "llm", VideoType.FREE, Map.of(), units, unitRows, ignoredUnitIds);
    }

    private static Project clauseProject() {
        Project base = sampleProject();
        return ReviewEdits.copy(base, null, base.speakers(),
                StructuredRows.project(clauseRows().rows(), clauseRows().ignoredUnitIds(), clauseRows().units(), base.speakers()).rows(),
                List.of(1, 3));
    }

    @Test
    void mergedRowKeepsClauseOrderAroundRestoredClause() {
        RowsResult rows = clauseRows();
        Project merged = RowSplitMerge.mergeRows(clauseProject(), 0, rows);
        assertEquals("r1.r2", merged.rows().getFirst().id());
        Project restored = ReviewEdits.restoreIgnoredUnit(merged, 2, rows);
        assertEquals(List.of("r1.r2", "ru2", "r3"), restored.rows().stream().map(Row::id).toList());
        // 그대로 병합하면 `가 나 마 바 다 라`가 된다.
        assertEquals(RowSplitMerge.OUT_OF_ORDER_MERGE,
                RowSplitMerge.mergeBlockedReason(restored.rows().get(0), restored.rows().get(1), rows));

        // 안내한 순서대로 하면 이어 붙는다.
        Project split = RowSplitMerge.splitRow(ReviewEdits.hideRow(restored, 1, rows), 0, 0, "가 나", "마 바", null, null, rows);
        assertEquals(4_800L, split.rows().get(1).startMs());
        Project ordered = ReviewEdits.restoreIgnoredUnit(split, 2, rows);
        Project joined = RowSplitMerge.mergeRows(RowSplitMerge.mergeRows(ordered, 0, rows), 0, rows);
        assertEquals("가 나 다 라 마 바", joined.rows().getFirst().ko());
        assertEquals(4_000L, joined.rows().getFirst().startMs());
        assertEquals(List.of(1, 3), ReviewEdits.hiddenItems(joined, rows).stream().map(HiddenItem::segId).toList());
    }

    /** 예전 버전은 병합한 행을 한 구간 안에서 나누면 ID 끝에만 `_1`·`_2`를 붙였다. */
    @Test
    void rowsSplitByOlderVersionCanBeMergedAgain() {
        RowsResult rows = clauseRows(List.of(new UnitRow("r1", RowKind.LINE, List.of(1, 2), List.of()),
                new UnitRow("r2", RowKind.LINE, List.of(4), List.of())), List.of(3));
        Project saved = with(clauseProject(), List.of(
                new Row("r1+ru3_1", RowKind.LINE, 4_000L, "S1", "가 나 다", null, List.of(2), List.of()),
                new Row("r1+ru3_2", RowKind.LINE, 4_600L, "S1", "라 마 바", null, List.of(2), List.of()),
                new Row("r2", RowKind.LINE, 11_100L, "S1", "사 아", null, List.of(4), List.of())));
        assertNull(RowSplitMerge.mergeBlockedReason(saved.rows().get(0), saved.rows().get(1), rows));
        Row merged = RowSplitMerge.mergeRows(saved, 0, rows).rows().getFirst();
        assertEquals("가 나 다 라 마 바", merged.ko());
        assertEquals(4_000L, merged.startMs());

        // 조각이 여럿이면 짝지어 병합해도 ID가 겹치지 않는다. 겹치면 번역 단계가 거부한다.
        Project pieces = with(saved, List.of(
                new Row("r1+ru3_1_1", RowKind.LINE, 4_000L, "S1", "가", null, List.of(2), List.of()),
                new Row("r1+ru3_1_2", RowKind.LINE, 4_200L, "S1", "나 다", null, List.of(2), List.of()),
                new Row("r1+ru3_2_1", RowKind.LINE, 4_600L, "S1", "라", null, List.of(2), List.of()),
                new Row("r1+ru3_2_2", RowKind.LINE, 4_800L, "S1", "마 바", null, List.of(2), List.of())));
        Project pairs = RowSplitMerge.mergeRows(RowSplitMerge.mergeRows(pieces, 0, rows), 1, rows);
        assertEquals(2, pairs.rows().stream().map(Row::id).distinct().count());
        assertEquals(List.of("가 나 다", "라 마 바"), pairs.rows().stream().map(Row::ko).toList());
    }

    /** 예전 버전은 되살린 절이 든 병합 행에 다른 행을 또 병합하면 그 행을 ID에 남기지 않았다. */
    @Test
    void clauseMergedByOlderVersionCannotBeRestoredTwice() {
        RowsResult rows = clauseRows();
        Row all = new Row("r1+ru2", RowKind.LINE, 4_000L, "S1", "가 나 다 라 마 바", null, List.of(2), List.of());
        Project saved = with(clauseProject(), List.of(all, clauseProject().rows().getLast()));
        assertEquals(Arrays.asList(null, null), hiddenUnits(saved, rows));
        assertThrows(IllegalArgumentException.class, () -> ReviewEdits.restoreIgnoredUnit(saved, 3, rows));

        // 다시 나누면 양쪽이 자기 절만 갖고, 한쪽을 숨기면 그 절만 목록에 나온다.
        Project split = RowSplitMerge.splitRow(saved, 0, 0, "가 나 다 라", "마 바", null, null, rows);
        assertEquals(4_800L, split.rows().get(1).startMs());
        assertEquals(Arrays.asList(null, 3, null), hiddenUnits(ReviewEdits.hideRow(split, 1, rows), rows));
    }

    @Test
    void mergingRowFromOlderVersionKeepsOtherHiddenClauses() {
        RowsResult rows = clauseRows(List.of(new UnitRow("r1", RowKind.LINE, List.of(1), List.of()),
                new UnitRow("r2", RowKind.LINE, List.of(2), List.of()), new UnitRow("r3", RowKind.LINE, List.of(3), List.of()),
                new UnitRow("r4", RowKind.LINE, List.of(4), List.of())), List.of());
        Row old = new Row("r4+m", RowKind.LINE, 11_100L, "S1", "사 아", null, List.of(4), List.of());
        Project saved = with(clauseProject(), List.of(
                new Row("r1", RowKind.LINE, 4_000L, "S1", "가 나", null, List.of(2), List.of()),
                new Row("r2", RowKind.LINE, 4_400L, "S1", "다 라", null, List.of(2), List.of()),
                new Row("r3", RowKind.LINE, 4_800L, "S1", "마 바", null, List.of(2), List.of()), old));
        Project hidden = ReviewEdits.hideRow(saved, 0, rows);
        assertEquals(Arrays.asList(null, 1, null), hiddenUnits(hidden, rows));
        assertEquals(Arrays.asList(null, 1, null), hiddenUnits(RowSplitMerge.mergeRows(hidden, 1, rows), rows));
    }

    /** 예전 버전은 구간 경계에서 나눈 행도 `_1`·`_2`만 붙여, ID가 다른 쪽 구간의 절까지 가리킨다. */
    @Test
    void mergingRowSplitByOlderVersionKeepsItsHiddenOtherHalf() {
        RowsResult rows = clauseRows(List.of(new UnitRow("r1", RowKind.LINE, List.of(1), List.of()),
                new UnitRow("r2", RowKind.LINE, List.of(2, 3, 4), List.of())), List.of());
        Unit last = new Unit(5, 4, 11_600, 11_800, "ko", "S1", "자", List.of(new Word(11_600, 11_800, "자")), null);
        List<Unit> units = new ArrayList<>(rows.units());
        units.add(last);
        RowsResult five = new RowsResult(rows.version(), rows.engine(), rows.videoType(), rows.speakerRoles(), units,
                List.of(rows.rows().get(0), rows.rows().get(1), new UnitRow("r3", RowKind.LINE, List.of(5), List.of())), List.of());
        Project saved = with(clauseProject(), List.of(
                new Row("r1", RowKind.LINE, 4_000L, "S1", "가 나", null, List.of(2), List.of()),
                new Row("r2_1", RowKind.LINE, 4_400L, "S1", "다 라 마 바", null, List.of(2), List.of()),
                new Row("r2_2", RowKind.LINE, 11_100L, "S1", "사 아", null, List.of(4), List.of()),
                new Row("r3", RowKind.LINE, 11_600L, "S1", "자", null, List.of(4), List.of())));
        Project hidden = ReviewEdits.hideRow(saved, 2, five);
        assertEquals(Arrays.asList(null, null, 4), hiddenUnits(hidden, five));
        assertEquals(Arrays.asList(null, null, 4), hiddenUnits(RowSplitMerge.mergeRows(hidden, 1, five), five));
    }

    @Test
    void splitRowKeepsClauseOrderAroundRestoredClause() {
        RowsResult base = clauseRows();
        List<Unit> units = new ArrayList<>(base.units());
        units.set(0, new Unit(1, 2, 4_000, 4_100, "ko", "S1", "가", List.of(new Word(4_000, 4_100, "가")), null));
        RowsResult rows = new RowsResult(base.version(), base.engine(), base.videoType(), base.speakerRoles(), units,
                base.rows(), base.ignoredUnitIds());
        List<Row> start = new ArrayList<>(clauseProject().rows());
        start.set(0, new Row("r1", RowKind.LINE, 4_000L, "S1", "가", null, List.of(2), List.of()));
        Project merged = RowSplitMerge.mergeRows(with(clauseProject(), start), 0, rows);

        // 기본 초안 `가 마` / `바`는 절 3을 둘로 가른다. 되살린 절 2는 앞 행의 `마`보다 앞이라 붙일 수 없다.
        SplitPlan plan = RowSplitMerge.defaultSplitPlan(merged, 0, rows);
        assertEquals(List.of("가 마", "바"), List.of(plan.firstKo(), plan.secondKo()));
        Project split = RowSplitMerge.splitRow(merged, 0, 0, plan.firstKo(), plan.secondKo(), null, null, rows);
        assertTrue(RowSplitMerge.canMerge(split.rows().get(0), split.rows().get(1), rows));
        Project restored = ReviewEdits.restoreIgnoredUnit(split, 2, rows);
        assertEquals(List.of("가 마", "다 라", "바"), restored.rows().subList(0, 3).stream().map(Row::ko).toList());
        assertEquals(RowSplitMerge.OUT_OF_ORDER_MERGE,
                RowSplitMerge.mergeBlockedReason(restored.rows().get(0), restored.rows().get(1), rows));

        // 앞 행을 절 경계에서 다시 나누면 순서대로 모두 병합된다.
        Project again = RowSplitMerge.splitRow(split, 0, 0, "가", "마", null, null, rows);
        Project joined = ReviewEdits.restoreIgnoredUnit(again, 2, rows);
        for (int i = 0; i < 3; i++) {
            joined = RowSplitMerge.mergeRows(joined, 0, rows);
        }
        assertEquals("가 다 라 마 바", joined.rows().getFirst().ko());
    }

    @Test
    void splittingAgainUsesOnlyTheRowsOwnWords() {
        RowsResult rows = clauseRows();
        Project merged = RowSplitMerge.mergeRows(clauseProject(), 0, rows);
        Project once = RowSplitMerge.splitRow(merged, 0, 0, "가 나 마", "바", null, null, rows);
        assertEquals(5_000L, once.rows().get(1).startMs());
        // 앞 행을 또 나눈다. 무시된 절 2(4_400)나 뒤 행의 시각을 가져오지 않는다.
        Project twice = RowSplitMerge.splitRow(once, 0, 0, "가 나", "마", null, null, rows);
        assertEquals(List.of(4_000L, 4_800L, 5_000L, 11_100L), twice.rows().stream().map(Row::startMs).toList());
        // 한 단어만 남은 행은 고친 글자가 길어도 뒤 행의 시각을 쓰지 않는다.
        Project oneWord = RowSplitMerge.splitRow(twice, 1, 0, "마", "덧붙인 말", null, null, rows);
        assertEquals(4_800L, oneWord.rows().get(2).startMs());

        // 구조화하지 않은(M2) 프로젝트도 같다.
        Project base = sampleProject();
        Project m2 = RowSplitMerge.splitRow(base, 1, 0, "안녕하세요.", "반갑습니다.", null, null);
        assertEquals(5_400L, m2.rows().get(2).startMs());
        assertEquals(4_150L, RowSplitMerge.splitRow(m2, 1, 0, "안녕", "하세요.", null, null).rows().get(2).startMs());
    }

    /** 교정한 병합 행을 나눴다 병합할 때마다 같은 출처가 겹쳐 쌓여 ID가 두 배가 됐다(D-114). */
    @Test
    void splittingAndMergingEditedRowAgainAndAgainKeepsIdShort() {
        // rows.json이 없는 프로젝트도 같다.
        for (RowsResult rows : Arrays.asList(clauseRows(), null)) {
            Project p = ReviewEdits.setRowKo(RowSplitMerge.mergeRows(clauseProject(), 0, rows), 0, "고친 앞말 고친 뒷말");
            RowOrigins.Origin origin = null;
            for (int i = 0; i < 10; i++) {
                Project split = RowSplitMerge.splitRow(p, 0, 0, "고친 앞말", "고친 뒷말", null, null, rows);
                assertUniqueShortIds(split);
                assertEquals(List.of("고친 앞말", "고친 뒷말", "사 아"), split.rows().stream().map(Row::ko).toList());
                p = RowSplitMerge.mergeRows(split, 0, rows);
                assertUniqueShortIds(p);
                Row merged = p.rows().getFirst();
                assertEquals("고친 앞말 고친 뒷말", merged.ko());
                assertEquals(4_000L, merged.startMs());
                assertEquals(List.of(2), merged.segIds());
                RowOrigins.Origin now = new RowOrigins(rows).of(merged);
                assertEquals(origin == null ? now : origin, now);
                origin = now;
            }
            assertEquals(rows == null ? List.of() : List.of(1, 3), origin.units().stream().map(Unit::id).toList());
        }
    }

    private static void assertUniqueShortIds(Project project) {
        List<String> ids = project.rows().stream().map(Row::id).toList();
        assertEquals(ids.size(), Set.copyOf(ids).size(), ids::toString);
        assertTrue(ids.stream().allMatch(id -> id.length() <= 20), ids::toString);
    }

    /** D-114 전 버전이 이미 길게 저장한 ID도 같은 절로 읽고, 다시 나누거나 병합하면 짧아진다. */
    @Test
    void projectSavedWithLongRowIdOpensAndShrinksWhenEdited() throws IOException {
        RowsResult rows = clauseRows();
        String id = "r1.r2";
        for (int i = 0; i < 10; i++) {
            id = id.replaceAll("(?=\\.|$)", "~1") + "." + id.replaceAll("(?=\\.|$)", "~2");
        }
        assertTrue(id.length() > 40_000);
        Path file = tmp.resolve(ProjectFiles.PROJECT);
        ProjectStore.save(with(clauseProject(), List.of(
                new Row(id, RowKind.LINE, 4_000L, "S1", "고친 앞말 고친 뒷말", null, List.of(2), List.of()),
                clauseProject().rows().getLast())), file);
        Project loaded = ProjectStore.load(file);
        RowOrigins origins = new RowOrigins(rows);
        RowOrigins.Origin origin = origins.of(loaded.rows().getFirst());
        assertEquals(List.of(1, 3), origin.units().stream().map(Unit::id).toList());
        assertEquals(Arrays.asList(null, 2, null), hiddenUnits(loaded, rows));

        Project edited = ReviewEdits.setRowKo(loaded, 0, "또 고친 앞말 또 고친 뒷말");
        assertUniqueShortIds(RowSplitMerge.mergeRows(edited, 0, rows));
        Project split = RowSplitMerge.splitRow(edited, 0, 0, "또 고친 앞말", "또 고친 뒷말", null, null, rows);
        assertUniqueShortIds(split);
        Project merged = RowSplitMerge.mergeRows(split, 0, rows);
        assertUniqueShortIds(merged);
        assertEquals("또 고친 앞말 또 고친 뒷말", merged.rows().getFirst().ko());
        assertEquals(origin, origins.of(merged.rows().getFirst()));
    }

    /** 합친 ID가 병합으로 없어질 행의 ID와 같아도 번호를 붙이지 않는다. 붙이면 온전한 절이 일부만 든 것으로 바뀐다. */
    @Test
    void mergedIdMayReuseIdOfMergedRow() {
        RowsResult rows = clauseRows(List.of(new UnitRow("r1", RowKind.LINE, List.of(1), List.of()),
                new UnitRow("r2", RowKind.LINE, List.of(2, 3), List.of()), new UnitRow("r3", RowKind.LINE, List.of(4), List.of())), List.of());
        Project p = with(clauseProject(), List.of(
                new Row("r1_1_2", RowKind.LINE, 4_000L, "S1", "가", null, List.of(2), List.of()),
                new Row("r1_1.r2", RowKind.LINE, 4_200L, "S1", "나 다 라 마 바", null, List.of(2), List.of()),
                clauseProject().rows().getLast()));
        Row merged = RowSplitMerge.mergeRows(p, 0, rows).rows().getFirst();
        assertEquals("r1_1.r2", merged.id());
        assertEquals(3, new RowOrigins(rows).of(merged).latest());
    }

    /** 나눈 뒤 행의 ID가 나누기 전 행의 ID와 같아도 번호를 붙이지 않는다. 붙이면 온전한 r2가 일부로 바뀌어 순서가 틀린 병합을 막지 못한다. */
    @Test
    void splitIdMayReuseIdOfSplitRow() {
        String[] texts = {"가 나 다 라", "마", "바", "사"};
        List<Unit> units = new ArrayList<>();
        for (int i = 0; i < texts.length; i++) {
            List<Word> words = new ArrayList<>();
            for (String w : texts[i].split(" ")) {
                long at = 4_000 + 500 * i + 100 * words.size();
                words.add(new Word(at, at + 50, w));
            }
            units.add(new Unit(i + 1, 2, words.getFirst().startMs(), words.getLast().endMs(), "ko", "S1", texts[i], words, null));
        }
        RowsResult rows = new RowsResult(StageStore.CURRENT_VERSION, "llm", VideoType.FREE, Map.of(), units,
                List.of(new UnitRow("r1", RowKind.LINE, List.of(1), List.of()),
                        new UnitRow("r2", RowKind.LINE, List.of(2, 4), List.of())), List.of(3));
        Project p = RowSplitMerge.mergeRows(with(clauseProject(), List.of(
                new Row("r1", RowKind.LINE, 4_000L, "S1", "가 나 다 라", null, List.of(2), List.of()),
                new Row("r2", RowKind.LINE, 4_500L, "S1", "마 사", null, List.of(2), List.of()))), 0, rows);
        String[] rest = {"가", "나", "다", "라 마 사"};
        for (int i = 0; i < 3; i++) {
            p = RowSplitMerge.splitRow(p, i, 0, rest[i],
                    String.join(" ", Arrays.copyOfRange(rest, i + 1, rest.length)), null, null, rows);
        }
        assertEquals(List.of(rest), p.rows().stream().map(Row::ko).toList());
        assertUniqueShortIds(p);
        assertEquals(4, new RowOrigins(rows).of(p.rows().getLast()).latest());
        // 그대로 병합하면 `라 마 사 바`가 된다.
        Row restored = new Row("ru3", RowKind.LINE, 5_000L, "S1", "바", null, List.of(2), List.of());
        assertEquals(RowSplitMerge.OUT_OF_ORDER_MERGE, RowSplitMerge.mergeBlockedReason(p.rows().getLast(), restored, rows));
    }

    @Test
    void splittingMergedRowAtSegmentBoundaryRestoresEachOrigin() {
        RowsResult rows = clauseRows();
        Project base = clauseProject();
        Project merged = RowSplitMerge.mergeRows(base, 1, rows);
        SplitPlan plan = RowSplitMerge.defaultSplitPlan(merged, 1, rows);
        Project split = RowSplitMerge.splitRow(
                merged, 1, plan.segSplitIndex(), plan.firstKo(), plan.secondKo(), null, null, rows);
        assertEquals(base, split);

        // 원래 한 행이 두 구간에 걸쳤으면 양쪽에 자기 절만 남는다. 한쪽을 숨기고 다른 쪽을 병합해도 숨긴 절이 목록에 남는다.
        RowsResult wide = new RowsResult(rows.version(), rows.engine(), rows.videoType(), rows.speakerRoles(), rows.units(),
                List.of(new UnitRow("r1", RowKind.LINE, List.of(1), List.of()),
                        new UnitRow("r2", RowKind.LINE, List.of(3, 4), List.of())), List.of(2));
        Project two = with(base, List.of(base.rows().getFirst(),
                new Row("r2", RowKind.LINE, 4_800L, "S1", "마 바 사 아", null, List.of(2, 4), List.of())));
        Project halves = RowSplitMerge.splitRow(two, 1, 1, "마 바", "사 아", null, null, wide);
        assertEquals(List.of("r1", "ru3", "ru4"), halves.rows().stream().map(Row::id).toList());
        Project joined = RowSplitMerge.mergeRows(ReviewEdits.hideRow(halves, 1, wide), 0, wide);
        assertEquals("가 나 사 아", joined.rows().getFirst().ko());
        assertEquals(Arrays.asList(null, 2, 3, null), hiddenUnits(joined, wide));
    }

    @Test
    void mergingTranslatedRowWithUntranslatedOneLeavesMark() {
        RowsResult rows = clauseRows();
        Project half = ReviewEdits.setRowJa(clauseProject(), 0, "訳");
        assertEquals(List.of(Flag.TEXT_UNSURE), RowSplitMerge.mergeRows(half, 0, rows).rows().getFirst().flags());
        assertEquals(List.of(), RowSplitMerge.mergeRows(ReviewEdits.setRowJa(half, 1, "文"), 0, rows).rows().getFirst().flags());
        // 둘 다 비었으면 합친 행에 `번역 확인`이 그대로 보인다.
        Row empty = RowSplitMerge.mergeRows(clauseProject(), 0, rows).rows().getFirst();
        assertEquals(List.of(), empty.flags());
        assertEquals("번역 확인", ReviewCells.formatFlags(empty));
    }

    @Test
    void mergesAdjacentQuestionJaRowsWithoutStartMsOrSpeaker() {
        Project base = sampleProject();
        Project twoQuestions = new Project(
                base.version(), base.source(), base.meta(), base.videoType(), base.speakers(), base.sttSegments(),
                List.of(
                        new Row("q1", RowKind.QUESTION_JA, null, null, null, "最初の質問", List.of(1), List.of()),
                        new Row("q2", RowKind.QUESTION_JA, null, null, null, "続きの質問", List.of(2),
                                List.of(Flag.TEXT_UNSURE))),
                List.of(), base.glossary(), base.stages());

        Project merged = RowSplitMerge.mergeRows(twoQuestions, 0);
        assertEquals(1, merged.rows().size());
        Row q = merged.rows().get(0);
        assertEquals("q1.q2", q.id());
        assertEquals(RowKind.QUESTION_JA, q.kind());
        assertNull(q.startMs());
        assertNull(q.speakerId());
        assertNull(q.ko());
        assertEquals("最初の質問 続きの質問", q.ja());
        assertEquals(List.of(1, 2), q.segIds());
        assertEquals(List.of(Flag.TEXT_UNSURE), q.flags());
    }

    @Test
    void changesVideoTypeIncludingAutoDetectNull() {
        Project base = sampleProject();
        assertEquals(VideoType.FREE, ReviewEdits.setVideoType(base, VideoType.FREE).videoType());
        assertNull(ReviewEdits.setVideoType(base, null).videoType());
    }

    @Test
    void editsMetaOnly() {
        Project base = sampleProject();
        Project.Meta meta = new Project.Meta("새 제목", "주제", List.of("선수A", "선수B"));
        Project edited = ReviewEdits.setMeta(base, new Project.Meta(" 새 제목 ", "주제", List.of("선수A ", " ", "선수B")));
        assertEquals(new Project(base.version(), base.source(), meta, base.videoType(), base.speakers(), base.sttSegments(),
                base.rows(), base.ignoredSegIds(), base.glossary(), base.stages()), edited);

        // 고치지 않고 내보내면 저장 안 한 변경으로 잡히지 않는다.
        assertSame(base, ReviewEdits.setMeta(base, new Project.Meta("테스트", " ", List.of(""))));
        Project noMeta = new Project(base.version(), base.source(), null, base.videoType(), base.speakers(),
                base.sttSegments(), base.rows(), base.ignoredSegIds(), base.glossary(), base.stages());
        assertSame(noMeta, ReviewEdits.setMeta(noMeta, new Project.Meta("", null, null)));
    }

    /** 단어와 시작 시각을 번갈아 적어 만든 구간. */
    private static SttSegment segment(int id, String lang, Object... wordsAndStarts) {
        List<Word> words = new ArrayList<>();
        for (int i = 0; i < wordsAndStarts.length; i += 2) {
            long start = (Integer) wordsAndStarts[i + 1];
            words.add(new Word(start, start + 300, (String) wordsAndStarts[i]));
        }
        String text = words.stream().map(Word::text).collect(Collectors.joining(" "));
        return new SttSegment(id, words.getFirst().startMs(), words.getLast().endMs(), text, lang, "S1", words, null);
    }

    /** 구간 전체를 한 행으로 묶은 프로젝트. */
    private static Project oneRowProject(RowKind kind, String text, SttSegment... segs) {
        boolean ja = kind == RowKind.QUESTION_JA;
        Row row = new Row("r1", kind, ja ? null : segs[0].startMs(), ja ? null : "S1", ja ? null : text, ja ? text : null,
                Arrays.stream(segs).map(SttSegment::id).toList(), List.of());
        return new Project(Project.CURRENT_VERSION, new Project.Source("a.mp4", 60_000),
                new Project.Meta("t", "", List.of()), VideoType.FREE, List.of(new Speaker("S1", "선수A", true)),
                List.of(segs), List.of(row), List.of(), "valorant", Map.of());
    }

    private static Row secondOfSplit(Project project, int segSplitIndex, String first, String second) {
        return RowSplitMerge.splitRow(project, 0, segSplitIndex, first, second, null, null).rows().get(1);
    }

    @Test
    void splitTimeFollowsSecondTextWhenTextIsCorrected() {
        String rest = "저는 이번 대회 우승했습니다";
        Project project = oneRowProject(RowKind.LINE, "안녕하세요 " + rest,
                segment(1, "ko", "안녕하세요", 1_000, "저는", 3_000, "이번", 3_400, "대회", 4_000, "우승했습니다", 6_000));
        for (String[] parts : new String[][] {
                {"안녕하세요", rest},
                {"안녕하세요.", "저는, 이번 대회 우승했습니다!"},
                {"안녕하세요 여러분 모두", rest},
                {"안녕", rest},
                {"안녕하세요", "저눈 이번 대회 우승했습니다"},
                {"안녕하세요 여러분", "저는 이번 대회에서 우승햇습니다"},
                {"안녕하세요", "그러니까 저는 이번 대회 우승했습니다"}}) {
            Row second = secondOfSplit(project, 0, parts[0], parts[1]);
            assertEquals(3_000L, second.startMs(), String.join(" / ", parts));
            assertEquals(List.of(), second.flags(), String.join(" / ", parts));
        }
        // 말을 지우면 남은 첫 단어의 시각을 쓰지만, 어느 쪽에서 지웠는지 몰라 표시한다.
        Row shortened = secondOfSplit(project, 0, "안녕하세요", "대회 우승했습니다");
        assertEquals(4_000L, shortened.startMs());
        assertEquals(List.of(Flag.TEXT_UNSURE), shortened.flags());
    }

    @Test
    void splitTimeThatCannotBeFoundIsMarked() {
        Project project = oneRowProject(RowKind.LINE, "안녕하세요 저는 선수입니다 반갑습니다",
                segment(1, "ko", "안녕하세요", 1_000, "저는", 2_000, "선수입니다", 3_000, "반갑습니다", 6_000));
        for (String[] parts : new String[][] {
                {"전혀 다르게 고쳐 쓴 긴 글을 여기에 모두 넣음", "새로 쓴 글"},
                {"안녕하세요 저는 선수", "입니다 반갑습니다"},
                {"안녕하세요", "선슈입니다 반갑습니다"},
                {"안녕하세요 저는 선수입니다 반갑습니다", ""}}) {
            Project split = RowSplitMerge.splitRow(project, 0, 0, parts[0], parts[1], null, null);
            Row second = split.rows().get(1);
            assertTrue(List.of(2_000L, 3_000L, 6_000L).contains(second.startMs()), parts[1] + " " + second.startMs());
            assertEquals(List.of(Flag.TEXT_UNSURE), second.flags(), parts[1]);
            assertEquals(List.of(), split.rows().get(0).flags(), parts[1]);
        }
        // 같은 말이 되풀이돼 어느 것인지 알 수 없는 경우
        Project repeated = oneRowProject(RowKind.LINE, "네 네 네", segment(1, "ko", "네", 1_000, "네", 2_000, "네", 3_000));
        assertEquals(List.of(Flag.TEXT_UNSURE), secondOfSplit(repeated, 0, "네", "네").flags());
        Row unedited = secondOfSplit(repeated, 0, "네", "네 네");
        assertEquals(2_000L, unedited.startMs());
        assertEquals(List.of(), unedited.flags());
    }

    /** 앞 칸을 두고 뒤 칸에만 같은 말을 더하면, 앞 행의 말인지 뒤 행의 말인지 알 수 없다. */
    @Test
    void repeatedWordAddedToSecondTextIsMarked() {
        Project project = oneRowProject(RowKind.LINE, "안녕하세요 네 맞습니다",
                segment(1, "ko", "안녕하세요", 1_000, "네", 2_000, "맞습니다", 3_000));
        Row second = secondOfSplit(project, 0, "안녕하세요 네", "네 맞습니다");
        assertEquals(3_000L, second.startMs());
        assertEquals(List.of(Flag.TEXT_UNSURE), second.flags());
    }

    /** 단어 시각이 없는 구간은 구간 시작이 첫 단어 시각이라고 볼 수 없다. */
    @Test
    void segmentWithoutWordTimesIsMarked() {
        Project project = oneRowProject(RowKind.LINE, "앞말입니다 뒷말입니다",
                new SttSegment(1, 1_000, 5_000, "앞말입니다", "ko", "S1", List.of(), null),
                new SttSegment(2, 6_000, 9_000, "뒷말입니다", "ko", "S1", List.of(), null));
        Row second = secondOfSplit(project, 1, "앞말입니다", "뒷말입니다");
        assertEquals(6_000L, second.startMs());
        assertEquals(List.of(Flag.TEXT_UNSURE), second.flags());
    }

    /** 구간마다 고친 것인지 말을 옮긴 것인지 알 수 없으면 막지 않고 표시한다. */
    @Test
    void correctingBothSidesOfSegmentBoundaryIsKeptAndMarked() {
        Project project = oneRowProject(RowKind.LINE, "좋습니다 네 내 생각입니다",
                segment(1, "ko", "좋습니다", 1_000, "네", 2_000), segment(2, "ko", "내", 5_000, "생각입니다", 5_500));
        Project split = RowSplitMerge.splitRow(project, 0, 1, "좋습니다", "네네 생각입니다", null, null);
        assertEquals("좋습니다", split.rows().get(0).ko());
        Row second = split.rows().get(1);
        assertEquals("네네 생각입니다", second.ko());
        assertEquals(5_000L, second.startMs());
        assertEquals(List.of(2), second.segIds());
        assertEquals(List.of(Flag.TEXT_UNSURE), second.flags());
    }

    @Test
    void movingTextAcrossSegmentBoundaryIsRejected() {
        Project project = oneRowProject(RowKind.LINE, "안녕하세요. 반갑습니다. 시작하겠습니다 네 좋습니다",
                segment(1, "ko", "안녕하세요.", 1_000, "반갑습니다.", 5_400),
                segment(2, "ko", "시작하겠습니다", 11_100, "네", 12_000, "좋습니다", 12_500));
        for (String[] parts : new String[][] {
                {"안녕하세요.", "반갑습니다. 시작하겠습니다 네 좋습니다"},
                {"안녕하세요. 반갑습니다. 시작하겠습니다", "네 좋습니다"},
                {"안녕하세요. 반갑습니다. 시작하겠습니다 네", "좋습니다"}}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> secondOfSplit(project, 1, parts[0], parts[1]), String.join(" / ", parts));
            assertEquals(RowSplitMerge.TEXT_CROSSES_SEGMENTS, e.getMessage());
        }
        // 옮기면서 고치면 교정과 가릴 수 없어 나누고 표시한다.
        for (String[] parts : new String[][] {
                {"안녕하세요.", "반갑슴니다 시작하겠습니다 네 좋습니다"},
                {"안녕하세요. 반갑슴니다. 시작하겠습니다", "네 좋습니다"}}) {
            assertEquals(List.of(Flag.TEXT_UNSURE), secondOfSplit(project, 1, parts[0], parts[1]).flags(), parts[1]);
        }

        Project question = oneRowProject(RowKind.QUESTION_JA, "こんにちは 今日の試合は どうでしたか",
                segment(1, "ja", "こんにちは", 1_000, "今日の試合は", 2_000), segment(2, "ja", "どうでしたか", 5_000));
        assertThrows(IllegalArgumentException.class, () -> RowSplitMerge.splitRow(
                question, 0, 1, null, null, "こんにちは", "今日の試合は どうでしたか"));
        Row corrected = RowSplitMerge.splitRow(
                question, 0, 1, null, null, "こんにちは 今日の試合わ", "どうでしたか?").rows().get(1);
        assertEquals(List.of(2), corrected.segIds());
        assertEquals(List.of(), corrected.flags());
        // 일본어 질문은 시각이 없지만 구간이 어긋났을 수 있어 똑같이 표시한다.
        assertEquals(List.of(Flag.TEXT_UNSURE), RowSplitMerge.splitRow(
                question, 0, 1, null, null, "こんにちは", "今日の試合わ どうでしたか").rows().get(1).flags());
    }

    @Test
    void correctingTextWithinSegmentsIsNotRejected() {
        Project project = oneRowProject(RowKind.LINE, "안녕하세요 반갑습니다 네 네 생각은 다릅니다",
                segment(1, "ko", "안녕하세요", 1_000, "반갑습니다", 5_400, "네", 6_000),
                segment(2, "ko", "네", 11_100, "생각은", 11_500, "다릅니다", 12_000));
        for (String[] parts : new String[][] {
                {"안녕하세요 반갑습니다 네", "네 생각은 다릅니다"},
                {"안녕하세요 반갑습니다 네에", "네 생각은 다릅니다"},
                {"안녕하세요, 여러분. 반갑슴니다 네.", "네, 제 생각은 달라요."},
                {"네", "네 생각은 다릅니다"}}) {
            Row second = secondOfSplit(project, 1, parts[0], parts[1]);
            assertEquals(11_100L, second.startMs(), String.join(" / ", parts));
            assertEquals(List.of(), second.flags(), String.join(" / ", parts));
            assertEquals(List.of(2), second.segIds());
        }
        // 지우거나 다시 써서 어느 `네`부터인지 알 수 없으면 표시하지만 막지는 않는다. 시각은 고른 구간 안에서 고른다.
        for (String[] parts : new String[][] {
                {"안녕하세요 반갑습니다", "네 생각은 다릅니다"},
                {"처음부터 다시 쓴 앞 문장입니다", "네 생각은 다릅니다"},
                {"앞을 모두 다시 씀", "뒤도 새로 적은 아주 긴 다른 문장으로 바꿈"}}) {
            Row marked = secondOfSplit(project, 1, parts[0], parts[1]);
            assertEquals(List.of(Flag.TEXT_UNSURE), marked.flags(), String.join(" / ", parts));
            assertTrue(marked.startMs() >= 11_100L, String.join(" / ", parts));
            assertEquals(List.of(2), marked.segIds());
        }
    }

    @Test
    void ownSplitDraftsAreNeverRejected() {
        SttSegment[] segs = {
                segment(1, "ko", "안녕하세요.", 1_000, "저는", 2_000, "이번", 2_500, "대회", 3_000),
                segment(2, "ko", "우승했습니다.", 5_000, "감사합니다.", 6_000),
                segment(3, "ko", "다음", 9_000, "질문", 9_500, "받겠습니다", 10_000)};
        // 구간 경계가 문장 끝이 아니라, 비율과 문장 끝으로 자르면 경계를 넘는다.
        Project project = oneRowProject(RowKind.LINE,
                "안녕하세요. 저는 이번 대회 우승햇습니다. 정말 감사합니다. 다음 질문을 받겠습니다", segs);
        for (int i = 1; i < segs.length; i++) {
            SplitPlan plan = RowSplitMerge.splitPlanAtSegment(project, 0, i);
            assertTrue(plan.textPreservedFromRow());
            Row second = secondOfSplit(project, i, plan.firstKo(), plan.secondKo());
            assertEquals(segs[i].startMs(), second.startMs(), plan.toString());
            assertEquals(List.of(), second.flags(), plan.toString());
        }
        assertEquals("우승햇습니다. 정말 감사합니다. 다음 질문을 받겠습니다",
                RowSplitMerge.splitPlanAtSegment(project, 0, 1).secondKo());

        // 일본어는 띄어쓰기가 없어 글자 사이에서 자른다.
        Project question = oneRowProject(RowKind.QUESTION_JA, "こんにちは。今日の試合わ、どうでしたか",
                segment(1, "ja", "こんにちは", 1_000, "今日の試合は", 2_000), segment(2, "ja", "どうでしたか", 5_000));
        SplitPlan plan = RowSplitMerge.splitPlanAtSegment(question, 0, 1);
        assertEquals("こんにちは。今日の試合わ、", plan.firstJa());
        assertEquals("どうでしたか", plan.secondJa());
        assertEquals(List.of(2), RowSplitMerge.splitRow(question, 0, 1, null, null, plan.firstJa(), plan.secondJa())
                .rows().get(1).segIds());
    }

    /** 안내대로 경계에서 먼저 나누고, 걸친 행을 다시 나눠 병합하면 원하는 행이 나온다. */
    @Test
    void textAcrossSegmentsIsReachableBySplittingTwiceAndMerging() {
        Project project = oneRowProject(RowKind.LINE, "안녕하세요. 반갑습니다. 시작하겠습니다",
                segment(1, "ko", "안녕하세요.", 1_000, "반갑습니다.", 5_400), segment(2, "ko", "시작하겠습니다", 11_100));
        Project atBoundary = RowSplitMerge.splitRow(project, 0, 1, "안녕하세요. 반갑습니다.", "시작하겠습니다", null, null);
        Project again = RowSplitMerge.splitRow(atBoundary, 0, 0, "안녕하세요.", "반갑습니다.", null, null);
        Row merged = RowSplitMerge.mergeRows(again, 1).rows().get(1);
        assertEquals("반갑습니다. 시작하겠습니다", merged.ko());
        assertEquals(5_400L, merged.startMs());
        assertEquals(List.of(1, 2), merged.segIds());
        assertEquals(List.of(), merged.flags());
    }

    @Test
    void changingToQuestionJaPutsOriginalBackInsteadOfTranslation() {
        Project line = oneRowProject(RowKind.LINE, "오늘 경기는 어땠나요",
                segment(1, "ja", "今日の試合は", 1_000, "どうでしたか", 2_000));
        Project translated = ReviewEdits.setRowJa(line, 0, "本日の対戦はいかがでしたか");
        String warning = ReviewEdits.kindChangeWarning(translated, 0, RowKind.QUESTION_JA, null);
        assertTrue(warning.contains("今日の試合は どうでしたか"), warning);
        assertTrue(ReviewEdits.replacesJa(translated, 0, RowKind.QUESTION_JA, null));
        Row question = ReviewEdits.setRowKind(translated, 0, RowKind.QUESTION_JA, null, true).rows().getFirst();
        assertEquals("今日の試合は どうでしたか", question.ja());
        assertEquals(List.of(), question.flags());

        // 띄어쓰기만 다르면 사람이 고친 글을 그대로 둔다.
        Project spaced = ReviewEdits.setRowJa(line, 0, "今日の試合はどうでしたか");
        assertFalse(ReviewEdits.replacesJa(spaced, 0, RowKind.QUESTION_JA, null));
        assertEquals("今日の試合はどうでしたか",
                ReviewEdits.setRowKind(spaced, 0, RowKind.QUESTION_JA, null, true).rows().getFirst().ja());

        // 한국어로 인식된 구간은 일본어 원문이 없다. 지금 글이 번역문일 수 있어 표시한다.
        Project korean = ReviewEdits.setRowJa(
                oneRowProject(RowKind.LINE, "반갑습니다", segment(1, "ko", "반갑습니다", 1_000)), 0, "よろしくお願いします");
        Row unknown = ReviewEdits.setRowKind(korean, 0, RowKind.QUESTION_JA, null, true).rows().getFirst();
        assertEquals("よろしくお願いします", unknown.ja());
        assertEquals(List.of(Flag.TEXT_UNSURE), unknown.flags());
    }

    /** 구조화 전에 나눈 행은 구간의 어디까지가 자기 것인지 몰라, 구간 전문을 원문으로 보지 않는다. */
    @Test
    void changingSplitRowToQuestionJaKeepsItsOwnJapanese() {
        SttSegment seg = new SttSegment(1, 1_000, 6_000, "最初の質問 次の質問", "ja", "S1",
                List.of(new Word(1_000, 2_000, "最初の質問"), new Word(4_000, 5_000, "次の質問")),
                new KoCandidate("첫 질문 다음 질문", List.of(new Word(1_000, 1_500, "첫"), new Word(1_500, 2_000, "질문"),
                        new Word(4_000, 4_500, "다음"), new Word(4_500, 5_000, "질문"))));
        Project project = ReviewEdits.setRowJa(
                oneRowProject(RowKind.LINE, "첫 질문 다음 질문", seg), 0, "最初の質問 次の質問");
        Project split = RowSplitMerge.splitRow(project, 0, 0, "첫 질문", "다음 질문", "最初の質問", "次の質問");
        // 앞 행을 지워 구간을 혼자 쓰게 돼도 나눈 행이다.
        for (Project p : List.of(split, with(split, List.of(split.rows().get(1))))) {
            int last = p.rows().size() - 1;
            assertFalse(ReviewEdits.replacesJa(p, last, RowKind.QUESTION_JA, null));
            Row question = ReviewEdits.setRowKind(p, last, RowKind.QUESTION_JA, null, true).rows().get(last);
            assertEquals("次の質問", question.ja());
            assertEquals(List.of(Flag.TEXT_UNSURE), question.flags());
        }

        // 예전 버전은 나눈 행을 병합하면 번호를 ID 가운데에 남겼다.
        for (String ja : new String[] {"次の質問", null}) {
            Project old = with(split, List.of(
                    new Row("r1_2+m", RowKind.LINE, 4_000L, "S1", "다음 질문", ja, List.of(1), List.of())));
            Row question = ReviewEdits.setRowKind(old, 0, RowKind.QUESTION_JA, null, true).rows().getFirst();
            assertEquals(ja == null ? "" : ja, question.ja());
            assertEquals(List.of(Flag.TEXT_UNSURE), question.flags());
        }
    }

    /** 예전 버전의 병합 ID에는 뒤 행의 번호가 남지 않는다. 뒤 행이 나눈 행이었을 수 있으므로 구간 전문을 원문으로 보지 않는다. */
    @Test
    void changingOldMergedRowToQuestionJaKeepsItsOwnJapanese() {
        Project base = oneRowProject(RowKind.LINE, "",
                segment(1, "ja", "第一問", 1_000), segment(2, "ja", "第二問", 3_000, "第三問", 4_000));
        Row rest = new Row("r2_2", RowKind.LINE, 4_000L, "S1", "셋째 질문", "第三問", List.of(2), List.of());
        // r1과 r2_1을 예전 버전에서 병합한 행, 그 행을 지금 버전에서 다시 병합한 행.
        for (String id : List.of("r1+m", "r1+m.r3")) {
            Project old = with(base, List.of(
                    new Row(id, RowKind.LINE, 1_000L, "S1", "첫째 질문 둘째 질문", "第一問 第二問", List.of(1, 2), List.of()), rest));
            assertFalse(ReviewEdits.replacesJa(old, 0, RowKind.QUESTION_JA, null), id);
            Row question = ReviewEdits.setRowKind(old, 0, RowKind.QUESTION_JA, null, true).rows().getFirst();
            assertEquals("第一問 第二問", question.ja(), id);
            assertEquals(List.of(Flag.TEXT_UNSURE), question.flags(), id);
        }
    }

    /** 시각·화자·한국어가 비어 있어도 일본어가 바뀌면 묻지 않고 바꾸지 않는다. */
    @Test
    void changingToQuestionJaNeverReplacesJapaneseSilently() {
        Project line = oneRowProject(RowKind.LINE, "", segment(1, "ja", "今日の試合は", 1_000));
        Project onlyJa = with(line, List.of(new Row("r1", RowKind.LINE, null, null, "", "直した文", List.of(1), List.of())));
        assertThrows(IllegalStateException.class, () -> ReviewEdits.setRowKind(onlyJa, 0, RowKind.QUESTION_JA));
    }
}
