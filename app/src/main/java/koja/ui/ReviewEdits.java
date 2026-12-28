package koja.ui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import koja.core.Project;
import koja.core.Project.Flag;
import koja.core.Project.KoCandidate;
import koja.core.Project.Meta;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import koja.core.Project.Speaker;
import koja.core.Project.SttSegment;
import koja.core.Project.VideoType;
import koja.core.Project.Word;
import koja.core.ProjectFiles;
import koja.core.StageStore;
import koja.core.StageStore.RowsResult;
import koja.core.StageStore.Unit;
import koja.core.StageStore.UnitRow;
import koja.engine.Pipeline;

/**
 * 검수 화면의 순수 데이터 편집 연산(JavaFX 비의존).
 * 모든 메서드는 원본 {@link Project}를 변경하지 않고 새 {@link Project}를 돌려준다.
 * 행 분리·병합은 {@link RowSplitMerge}에 위임한다.
 */
final class ReviewEdits {
    private static final String KOREAN = "ko";
    private static final String JAPANESE = "ja";

    /** 숨긴 구간 패널에 표시할 항목(전체 STT 구간 또는 어느 행에도 없는 rows.json 절, D-033·D-106). */
    record HiddenItem(
            int segId,
            Integer unitId,
            long startMs,
            long endMs,
            String speakerId,
            String lang,
            String text,
            KoCandidate ko,
            List<Word> words) {
        boolean isUnit() {
            return unitId != null;
        }

        long displayStartMs() {
            List<Word> target = KOREAN.equals(lang) || ko == null ? words : ko.words();
            return target == null || target.isEmpty() ? startMs : target.getFirst().startMs();
        }
    }

    private ReviewEdits() {}

    static Project setVideoType(Project project, VideoType videoType) {
        Objects.requireNonNull(project, "project");
        return copy(project, videoType, project.speakers(), project.rows(), project.ignoredSegIds());
    }

    /** 앞뒤 공백·빈 출연자만 다른 입력은 변경으로 보지 않고 그대로 돌려준다(D-093). */
    static Project setMeta(Project project, Meta meta) {
        Objects.requireNonNull(project, "project");
        Meta old = project.meta();
        Meta before = normalized(old);
        Meta next = normalized(meta);
        if (next.equals(before)) {
            return project;
        }
        if (old != null) {
            // 고치지 않은 칸은 앞뒤 공백·줄바꿈까지 그대로 둔다(D-098).
            next = new Meta(next.title().equals(before.title()) ? old.title() : next.title(),
                    next.topic().equals(before.topic()) ? old.topic() : next.topic(),
                    next.participants().equals(before.participants()) ? old.participants() : next.participants());
        }
        return new Project(project.version(), project.source(), next, project.videoType(), project.speakers(),
                project.sttSegments(), project.rows(), project.ignoredSegIds(), project.glossary(), project.stages());
    }

    static Meta normalized(Meta meta) {
        if (meta == null) {
            return new Meta("", "", List.of());
        }
        return new Meta(meta.title() == null ? "" : meta.title().strip(), meta.topic() == null ? "" : meta.topic().strip(),
                meta.participants() == null ? List.of() : meta.participants().stream()
                        .filter(p -> p != null && !p.isBlank()).map(String::strip).toList());
    }

    static Project setRowKo(Project project, int rowIndex, String ko) {
        Row row = rowAt(project, rowIndex);
        if (row.kind() == RowKind.QUESTION_JA) {
            return project;
        }
        String next = ko == null ? "" : ko;
        if (next.equals(row.ko())) {
            return project;
        }
        Row updated = new Row(row.id(), row.kind(), row.startMs(), row.speakerId(), next, row.ja(),
                row.segIds(), row.flags());
        return replaceRow(project, rowIndex, updated);
    }

    static Project setRowJa(Project project, int rowIndex, String ja) {
        Row row = rowAt(project, rowIndex);
        String next = ja == null ? "" : ja;
        if (next.equals(row.ja())) {
            return project;
        }
        Row updated = new Row(row.id(), row.kind(), row.startMs(), row.speakerId(), row.ko(), next,
                row.segIds(), row.flags());
        return replaceRow(project, rowIndex, updated);
    }

    /** rows.json 연결 결과. 손상되었거나 현재 project.json과 맞지 않으면 rows는 null이고 warning에 이유를 담는다. */
    record RowsLoadResult(RowsResult rows, String warning) {
        boolean hasWarning() {
            return warning != null && !warning.isBlank();
        }
    }

    /**
     * project.json과 같은 구조화 실행의 rows.json만 연결한다.
     * 같은 폴더의 백업 파일(project.json이 아님)이나 엔진·구간 범위가 어긋난 rows.json은 연결하지 않으며,
     * 파일이 손상된 경우 오류를 삼키지 않고 경고 문구로 알린다(D-073).
     */
    static RowsLoadResult loadRowsResult(Path projectFile, Project project) {
        if (projectFile == null || project == null) {
            return new RowsLoadResult(null, null);
        }
        // 폴더의 rows.json은 project.json 전용이다. 백업 파일에는 연결하지 않는다.
        if (!ProjectFiles.PROJECT.equals(projectFile.getFileName().toString())) {
            return new RowsLoadResult(null, null);
        }
        Project.Stage stage = project.stages() == null ? null : project.stages().get(Pipeline.ROWS);
        if (stage == null || !stage.done() || "segment-1to1".equals(stage.engine())) {
            return new RowsLoadResult(null, null);
        }
        Path rowsFile = projectFile.toAbsolutePath().resolveSibling(ProjectFiles.ROWS);
        if (!Files.isRegularFile(rowsFile)) {
            return new RowsLoadResult(null, null);
        }
        RowsResult loaded;
        try {
            loaded = StageStore.loadRows(rowsFile);
        } catch (IOException e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            return new RowsLoadResult(null,
                    "rows.json을 읽을 수 없어 일부 숨긴 절을 표시하지 못했습니다(" + msg
                            + "). 처리 → 전사·화자 구분·구조화·번역 실행으로 구조화를 다시 실행할 수 있습니다.");
        }
        if (!isConsistentWithProject(project, stage.engine(), loaded)) {
            return new RowsLoadResult(null,
                    "현재 폴더의 rows.json이 이 프로젝트의 구조화 결과와 일치하지 않아 일부 숨긴 절 연결을 비활성화했습니다.");
        }
        return new RowsLoadResult(loaded, null);
    }

    static boolean isConsistentWithProject(Project project, String stageEngine, RowsResult rowsResult) {
        if (!Objects.equals(stageEngine, rowsResult.engine())) {
            return false;
        }
        Map<Integer, SttSegment> byId = segmentMap(project);
        Map<Integer, Unit> unitById = unitMap(rowsResult);
        for (Unit u : rowsResult.units()) {
            SttSegment parent = byId.get(u.segId());
            if (parent == null) {
                return false;
            }
            if (u.startMs() < parent.startMs() || u.endMs() > parent.endMs()) {
                return false;
            }
            if (!Objects.equals(u.lang(), parent.lang())) {
                return false;
            }
        }
        Map<String, List<Integer>> unitRowSegIds = new HashMap<>(rowsResult.rows().size() * 2);
        for (UnitRow ur : rowsResult.rows()) {
            Set<Integer> segs = new TreeSet<>();
            for (Integer uid : ur.unitIds()) {
                Unit u = unitById.get(uid);
                if (u != null) {
                    segs.add(u.segId());
                }
            }
            unitRowSegIds.put(ur.id(), List.copyOf(segs));
        }
        for (Row row : project.rows()) {
            List<Integer> expectedSegs = unitRowSegIds.get(row.id());
            if (expectedSegs != null && !expectedSegs.equals(row.segIds())) {
                return false;
            }
        }
        return true;
    }

    /** 종류를 바꾸면 사라지는 값을 알리는 글. 사라지는 값이 없으면 null. */
    static String kindChangeWarning(Project project, int rowIndex, RowKind targetKind, RowsResult rowsResult) {
        Objects.requireNonNull(targetKind, "targetKind");
        Row row = rowAt(project, rowIndex);
        if (targetKind != RowKind.QUESTION_JA || row.kind() == RowKind.QUESTION_JA) {
            return null;
        }
        List<String> lost = new ArrayList<>();
        if (!isBlank(row.ko()) || row.speakerId() != null || row.startMs() != null) {
            lost.add("일본어 질문(QUESTION_JA)으로 바꾸면 이 행의 타임라인·화자·한국어 원문이 비워집니다.");
        }
        if (replacesJa(project, rowIndex, targetKind, rowsResult)) {
            lost.add("일본어 칸의 지금 글(번역문이거나 고친 글)은 음성 인식 원문으로 바뀝니다.\n원문: "
                    + japaneseSource(project, row, rowsResult));
        }
        return lost.isEmpty() ? null : String.join("\n", lost);
    }

    /** QUESTION_JA로 바꾸면 지금 일본어가 원문으로 덮이는지. 띄어쓰기만 다르면 덮지 않는다. */
    static boolean replacesJa(Project project, int rowIndex, RowKind targetKind, RowsResult rowsResult) {
        Row row = rowAt(project, rowIndex);
        String source = japaneseSource(project, row, rowsResult);
        return targetKind == RowKind.QUESTION_JA && row.kind() != RowKind.QUESTION_JA
                && !isBlank(row.ja()) && !source.isEmpty() && !RowSplitMerge.compactEquals(source, row.ja());
    }

    /** 이 행의 일본어 원문. 일본어로 인식된 구간·절이 없거나 그중 어디까지가 이 행인지 모르면 빈 글이다. */
    private static String japaneseSource(Project project, Row row, RowsResult rowsResult) {
        RowOrigins origins = new RowOrigins(rowsResult);
        if (!usesParentSegments(project, rowsResult)) {
            return joinJapaneseUnitText(origins.of(row).exactUnits());
        }
        return origins.undivided(row) ? joinJapaneseSegmentText(project, row.segIds()) : "";
    }

    /** 부모 STT 구간 전체 폴백은 M2(1:1) 행에만 허용한다. 구조화 프로젝트에서 rows.json이나 절 대응을 잃었으면 비워 둔다. */
    private static boolean usesParentSegments(Project project, RowsResult rowsResult) {
        return rowsResult == null && !isStructuredProject(project);
    }

    static Project setRowKind(Project project, int rowIndex, RowKind kind) {
        return setRowKind(project, rowIndex, kind, null, false);
    }

    static Project setRowKind(Project project, int rowIndex, RowKind kind, RowsResult rowsResult) {
        return setRowKind(project, rowIndex, kind, rowsResult, false);
    }

    /**
     * 행 종류를 바꾼다. QUESTION_JA로 바꿀 때 한국어·화자·시각이 지워지거나 일본어가 원문으로 덮이면 allowDiscardFields=true 확인을 요구한다.
     * 원문을 찾지 못하면 지금 일본어를 두고, 번역문일 수 있어 TEXT_UNSURE를 단다(D-115).
     * rows.json이 있으면 해당 행에 실제로 속한 절(Unit)만 참조하고, 대응을 잃었으면 시각을 0으로 만들지 않고 비운다(절대 규칙 1·2).
     */
    static Project setRowKind(
            Project project, int rowIndex, RowKind kind, RowsResult rowsResult, boolean allowDiscardFields) {
        Objects.requireNonNull(kind, "kind");
        Row row = rowAt(project, rowIndex);
        if (row.kind() == kind) {
            return project;
        }
        String warning = kindChangeWarning(project, rowIndex, kind, rowsResult);
        if (!allowDiscardFields && warning != null) {
            throw new IllegalStateException(warning);
        }
        List<Unit> matchedUnits = new RowOrigins(rowsResult).of(row).exactUnits();
        boolean useParentSegmentFallback = usesParentSegments(project, rowsResult);
        if (kind == RowKind.QUESTION_JA) {
            List<Flag> flags = withoutFlag(row.flags(), Flag.SPEAKER_UNSURE);
            String source = japaneseSource(project, row, rowsResult);
            String ja = isBlank(row.ja()) || replacesJa(project, rowIndex, kind, rowsResult) ? source : row.ja();
            if (source.isEmpty()) {
                flags = withFlag(flags, Flag.TEXT_UNSURE);
            }
            Row updated = new Row(row.id(), kind, null, null, null, ja, row.segIds(), flags);
            return replaceRow(project, rowIndex, updated);
        }
        if (row.kind() == RowKind.QUESTION_JA) {
            Long startMs;
            String speakerId;
            String ko;
            boolean autoFilledNonKorean = false;
            if (!useParentSegmentFallback) {
                if (!matchedUnits.isEmpty()) {
                    startMs = firstKoUnitStartMs(matchedUnits);
                    speakerId = matchedUnits.getFirst().speakerId();
                    if (isBlank(row.ko())) {
                        ko = joinUnitKo(matchedUnits);
                        autoFilledNonKorean = matchedUnits.stream().anyMatch(u -> !KOREAN.equals(u.lang()));
                    } else {
                        ko = row.ko();
                    }
                } else {
                    // 절 대응을 복원할 수 없으면 시각을 0초로 지어내지 않고 비워 둔다(절대 규칙 1·2).
                    startMs = null;
                    speakerId = null;
                    ko = isBlank(row.ko()) ? "" : row.ko();
                }
            } else {
                List<SttSegment> segs = lookupSegments(project, row.segIds());
                startMs = segs.isEmpty() ? null : firstKoStartMs(segs);
                speakerId = segs.isEmpty() ? null : segs.getFirst().speakerId();
                if (isBlank(row.ko())) {
                    ko = joinSegmentKo(segs);
                    autoFilledNonKorean = segs.stream().anyMatch(s -> !KOREAN.equals(s.lang()));
                } else {
                    ko = row.ko();
                }
            }
            List<Flag> flags = row.flags();
            if (speakerId == null || !isSpeakerConfirmed(project, speakerId)) {
                flags = withFlag(flags, Flag.SPEAKER_UNSURE);
            }
            if (isBlank(ko) || autoFilledNonKorean) {
                flags = withFlag(flags, Flag.TEXT_UNSURE);
            }
            Row updated = new Row(row.id(), kind, startMs, speakerId, ko, row.ja(), row.segIds(), flags);
            return replaceRow(project, rowIndex, updated);
        }
        Row updated = new Row(row.id(), kind, row.startMs(), row.speakerId(), row.ko(), row.ja(),
                row.segIds(), row.flags());
        return replaceRow(project, rowIndex, updated);
    }

    /** 행의 화자를 바꾼다. QUESTION_JA는 화자가 없으므로 바꾸지 않는다. */
    static Project setRowSpeaker(Project project, int rowIndex, String speakerId) {
        Row row = rowAt(project, rowIndex);
        if (row.kind() == RowKind.QUESTION_JA) {
            return project;
        }
        if (speakerId != null && findSpeaker(project, speakerId) == null) {
            throw new IllegalArgumentException("존재하지 않는 화자 ID입니다: " + speakerId);
        }
        List<Flag> flags = speakerId == null || !isSpeakerConfirmed(project, speakerId)
                ? withFlag(row.flags(), Flag.SPEAKER_UNSURE)
                : withoutFlag(row.flags(), Flag.SPEAKER_UNSURE);
        Row updated = new Row(row.id(), row.kind(), row.startMs(), speakerId, row.ko(), row.ja(),
                row.segIds(), flags);
        return replaceRow(project, rowIndex, updated);
    }

    static Project toggleFlag(Project project, int rowIndex, Flag flag) {
        Objects.requireNonNull(flag, "flag");
        Row row = rowAt(project, rowIndex);
        return setFlag(project, rowIndex, flag, !row.flags().contains(flag));
    }

    static Project setFlag(Project project, int rowIndex, Flag flag, boolean enabled) {
        Objects.requireNonNull(flag, "flag");
        Row row = rowAt(project, rowIndex);
        if (enabled && flag == Flag.SPEAKER_UNSURE && row.kind() == RowKind.QUESTION_JA) {
            return project;
        }
        List<Flag> next = enabled ? withFlag(row.flags(), flag) : withoutFlag(row.flags(), flag);
        if (next.equals(row.flags())) {
            return project;
        }
        Row updated = new Row(row.id(), row.kind(), row.startMs(), row.speakerId(), row.ko(), row.ja(),
                row.segIds(), next);
        return replaceRow(project, rowIndex, updated);
    }

    static Project clearAllFlags(Project project, int rowIndex) {
        Row row = rowAt(project, rowIndex);
        if (row.flags().isEmpty()) {
            return project;
        }
        Row updated = new Row(row.id(), row.kind(), row.startMs(), row.speakerId(), row.ko(), row.ja(),
                row.segIds(), List.of());
        return replaceRow(project, rowIndex, updated);
    }

    /**
     * 화자표 항목의 이름과 확정 여부를 수정한다.
     * 미확정에서 확정으로 바뀌면 해당 화자 행의 SPEAKER_UNSURE를 모두 해제하고,
     * 확정에서 미확정으로 바뀌면 해당 화자 행에 SPEAKER_UNSURE를 다시 표시한다.
     */
    static Project updateSpeaker(Project project, String speakerId, String name, boolean confirmed) {
        Objects.requireNonNull(project, "project");
        Objects.requireNonNull(speakerId, "speakerId");
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("화자 이름이 비어 있습니다");
        }
        Speaker old = findSpeaker(project, speakerId);
        if (old == null) {
            throw new IllegalArgumentException("존재하지 않는 화자 ID입니다: " + speakerId);
        }
        List<Speaker> speakers = new ArrayList<>(project.speakers().size());
        for (Speaker s : project.speakers()) {
            speakers.add(s.id().equals(speakerId) ? new Speaker(s.id(), trimmed, confirmed) : s);
        }
        List<Row> rows = project.rows();
        if (old.confirmed() != confirmed) {
            List<Row> updatedRows = new ArrayList<>(rows.size());
            for (Row r : rows) {
                if (speakerId.equals(r.speakerId()) && r.kind() != RowKind.QUESTION_JA) {
                    List<Flag> flags = confirmed
                            ? withoutFlag(r.flags(), Flag.SPEAKER_UNSURE)
                            : withFlag(r.flags(), Flag.SPEAKER_UNSURE);
                    updatedRows.add(new Row(r.id(), r.kind(), r.startMs(), r.speakerId(), r.ko(), r.ja(),
                            r.segIds(), flags));
                } else {
                    updatedRows.add(r);
                }
            }
            rows = List.copyOf(updatedRows);
        }
        return copy(project, project.videoType(), List.copyOf(speakers), rows, project.ignoredSegIds());
    }

    /** 화자표에 새 화자를 추가한다. 자동 화자 구분(S1…)과 겹치지 않도록 수동 접두사 M1, M2…를 부여한다. */
    static Project addSpeaker(Project project, String name, boolean confirmed) {
        Objects.requireNonNull(project, "project");
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("화자 이름이 비어 있습니다");
        }
        Set<String> usedIds = project.speakers().stream().map(Speaker::id).collect(Collectors.toSet());
        int n = 1;
        while (usedIds.contains("M" + n)) {
            n++;
        }
        List<Speaker> speakers = new ArrayList<>(project.speakers());
        speakers.add(new Speaker("M" + n, trimmed, confirmed));
        return copy(project, project.videoType(), List.copyOf(speakers), project.rows(), project.ignoredSegIds());
    }

    /**
     * 숨긴 구간(project.ignoredSegIds)과, 그 밖의 구간에서 어느 행에도 없는 rows.json 절을 시간 순으로 합친다(D-033·D-106).
     * LLM이 무시한 절과 구간을 나눠 쓰는 행을 숨겨 빠진 절이 여기 나온다.
     */
    static List<HiddenItem> hiddenItems(Project project, RowsResult rowsResult) {
        Objects.requireNonNull(project, "project");
        List<HiddenItem> result = new ArrayList<>();
        Map<Integer, SttSegment> byId = segmentMap(project);
        for (Integer id : project.ignoredSegIds()) {
            SttSegment seg = byId.get(id);
            if (seg != null) {
                result.add(new HiddenItem(seg.id(), null, seg.startMs(), seg.endMs(),
                        seg.speakerId(), seg.lang(), seg.text(), seg.ko(), seg.words()));
            }
        }
        RowOrigins origins = new RowOrigins(rowsResult);
        Set<Integer> inRows = origins.unitIdsIn(project.rows());
        for (Unit u : origins.units()) {
            // 글자·숫자가 없는 절은 되살릴 내용이 없어 보이지 않는다(D-088·D-096).
            if (u.hasLetterOrDigit() && !inRows.contains(u.id()) && !project.ignoredSegIds().contains(u.segId())) {
                result.add(new HiddenItem(u.segId(), u.id(), u.startMs(), u.endMs(),
                        u.speakerId(), u.lang(), u.text(), u.ko(), u.words()));
            }
        }
        result.sort(Comparator.comparingLong(HiddenItem::displayStartMs)
                .thenComparingInt(HiddenItem::segId)
                .thenComparingInt(h -> h.unitId() == null ? 0 : h.unitId()));
        return List.copyOf(result);
    }

    static Project restoreHiddenItem(Project project, HiddenItem item, RowsResult rowsResult) {
        Objects.requireNonNull(item, "item");
        if (item.isUnit()) {
            return restoreIgnoredUnit(project, item.unitId(), rowsResult);
        }
        return restoreIgnoredSegment(project, item.segId(), rowsResult);
    }

    static Project restoreIgnoredSegment(Project project, int segId) {
        return restoreIgnoredSegment(project, segId, null);
    }

    /** 숨긴 구간 하나를 LINE 행으로 되살려 시간 순서에 맞는 위치에 넣고 ignoredSegIds에서 뺀다(D-033). */
    static Project restoreIgnoredSegment(Project project, int segId, RowsResult rowsResult) {
        Objects.requireNonNull(project, "project");
        if (!project.ignoredSegIds().contains(segId)) {
            throw new IllegalArgumentException("숨긴 구간 목록에 없는 구간 ID입니다: " + segId);
        }
        Map<Integer, SttSegment> byId = segmentMap(project);
        SttSegment seg = byId.get(segId);
        if (seg == null) {
            throw new IllegalArgumentException("STT 구간 목록에 없는 구간 ID입니다: " + segId);
        }
        // rows.json의 UnitRow ID(r1..rN)와 충돌해 거짓 불일치가 생기지 않도록 전용 접두사(rs)와 예약 ID 회피를 함께 쓴다.
        String id = nextRowId(project.rows(), rowsResult, RowOrigins.RESTORED_SEGMENT_PREFIX + segId);
        Row restored = buildRestoredRow(project, id, segId, seg.lang(), seg.speakerId(),
                seg.text(), seg.ko(), seg.words(), seg.startMs());
        List<Row> rows = insertByTime(project.rows(), restored, segId, byId, new RowOrigins(rowsResult));
        List<Integer> nextIgnored = project.ignoredSegIds().stream()
                .filter(existingId -> existingId != segId)
                .toList();
        return copy(project, project.videoType(), project.speakers(), rows, nextIgnored);
    }

    /** 어느 행에도 없는 rows.json 절을 그 절의 텍스트와 시각으로 LINE 행으로 되살린다(D-073·D-106). */
    static Project restoreIgnoredUnit(Project project, int unitId, RowsResult rowsResult) {
        Objects.requireNonNull(project, "project");
        RowOrigins origins = new RowOrigins(rowsResult);
        Unit target = origins.unit(unitId);
        if (target == null) {
            throw new IllegalArgumentException("rows.json에 없는 단위 ID입니다: " + unitId);
        }
        if (project.ignoredSegIds().contains(target.segId()) || origins.unitIdsIn(project.rows()).contains(unitId)) {
            throw new IllegalArgumentException("숨긴 단위가 아닙니다: " + unitId);
        }
        String rowId = RowOrigins.RESTORED_UNIT_PREFIX + unitId;
        Row restored = buildRestoredRow(project, rowId, target.segId(), target.lang(), target.speakerId(),
                target.text(), target.ko(), target.words(), target.startMs());
        List<Row> rows = insertByTime(project.rows(), restored, target.segId(), segmentMap(project), origins);
        return copy(project, project.videoType(), project.speakers(), rows, project.ignoredSegIds());
    }

    static final String HIDE_NEEDS_SEGMENT = "STT 구간과 이어지지 않은 행이라, 숨기면 되살릴 수 없습니다";
    static final String HIDE_SHARES_TEXT =
            "다른 행이 같은 STT 구간의 같은 말을 함께 쓰고 있어, 이 행만 숨기면 되살릴 수 없습니다. 분리한 행이면 다시 병합한 뒤 숨기세요";

    /**
     * 행을 숨길 수 없으면 그 이유, 숨길 수 있으면 null(D-033·D-106). 숨긴 내용을 숨긴 구간 목록에서 되살릴 수 있을 때만 허용한다.
     * 혼자 쓰는 구간은 구간째로 숨긴다. 다른 행과 나눠 쓰는 구간은 이 행의 절이 다른 행에 없어야 절 단위로 숨길 수 있다.
     */
    static String hideBlockedReason(Project project, int rowIndex, RowsResult rowsResult) {
        Row target = rowAt(project, rowIndex);
        if (target.segIds().isEmpty()) {
            return HIDE_NEEDS_SEGMENT;
        }
        List<Row> others = otherRows(project, rowIndex);
        if (Collections.disjoint(segIdsOf(others), target.segIds())) {
            return null;
        }
        RowOrigins origins = new RowOrigins(rowsResult);
        RowOrigins.Origin own = origins.of(target);
        Set<Integer> inOthers = origins.unitIdsIn(others);
        return own.known() && own.units().stream().noneMatch(u -> u.hasLetterOrDigit() && inOthers.contains(u.id()))
                ? null : HIDE_SHARES_TEXT;
    }

    static boolean canHideRow(Project project, int rowIndex, RowsResult rowsResult) {
        return project != null && rowIndex >= 0 && rowIndex < project.rows().size()
                && hideBlockedReason(project, rowIndex, rowsResult) == null;
    }

    private static List<Row> otherRows(Project project, int rowIndex) {
        List<Row> others = new ArrayList<>(project.rows());
        others.remove(rowIndex);
        return others;
    }

    private static Set<Integer> segIdsOf(List<Row> rows) {
        return rows.stream().flatMap(r -> r.segIds().stream()).collect(Collectors.toSet());
    }

    static boolean canHideRow(Project project, int rowIndex) {
        return canHideRow(project, rowIndex, null);
    }

    /**
     * 이 행을 숨긴 뒤 되살릴 때 교정·번역·화자·종류·묶음 변경이 사라지는지 확인한다.
     * project.json은 숨긴 행을 별도 저장하지 않고 ignoredSegIds만 보관하므로 편집 손실 여부를 사전에 알린다.
     */
    static boolean willLoseEditsOnHide(Project project, int rowIndex, RowsResult rowsResult) {
        Row target = rowAt(project, rowIndex);
        if (target.segIds().size() != 1) {
            return true;
        }
        Integer segId = target.segIds().getFirst();
        Row baseline;
        if (segIdsOf(otherRows(project, rowIndex)).contains(segId)) {
            List<Unit> units = new RowOrigins(rowsResult).of(target).units().stream().filter(Unit::hasLetterOrDigit).toList();
            // 절이 여럿이면 절마다 한 행으로 되살아나 묶음이 풀린다.
            if (units.size() != 1) {
                return true;
            }
            Unit unit = units.getFirst();
            baseline = buildRestoredRow(project, target.id(), unit.segId(), unit.lang(), unit.speakerId(),
                    unit.text(), unit.ko(), unit.words(), unit.startMs());
        } else {
            SttSegment seg = segmentMap(project).get(segId);
            if (seg == null) {
                return true;
            }
            baseline = buildRestoredRow(project, target.id(), seg.id(), seg.lang(), seg.speakerId(),
                    seg.text(), seg.ko(), seg.words(), seg.startMs());
        }
        return !sameEditableContent(target, baseline);
    }

    static Project hideRow(Project project, int rowIndex) {
        return hideRow(project, rowIndex, null, false);
    }

    static Project hideRow(Project project, int rowIndex, RowsResult rowsResult) {
        return hideRow(project, rowIndex, rowsResult, false);
    }

    /**
     * 검수 행을 숨긴다.
     * 되살릴 수 없는 행은 거부하며(hideBlockedReason), 편집·번역 내용이 있는 행은 allowDiscardEdits=true 확인 없이는 숨기지 않는다.
     */
    static Project hideRow(Project project, int rowIndex, RowsResult rowsResult, boolean allowDiscardEdits) {
        Row removed = rowAt(project, rowIndex);
        String blocked = hideBlockedReason(project, rowIndex, rowsResult);
        if (blocked != null) {
            throw new IllegalArgumentException(blocked);
        }
        if (!allowDiscardEdits && willLoseEditsOnHide(project, rowIndex, rowsResult)) {
            throw new IllegalStateException("교정·번역·화자·종류 변경이 있는 행은 확인 없이 숨길 수 없습니다");
        }
        List<Row> remaining = otherRows(project, rowIndex);
        // 다른 행이 아직 쓰는 구간은 넣지 않는다. 빠진 절은 hiddenItems가 rows.json에서 찾는다.
        Set<Integer> stillUsed = segIdsOf(remaining);
        Set<Integer> nextIgnored = new TreeSet<>(project.ignoredSegIds());
        removed.segIds().stream().filter(id -> !stillUsed.contains(id)).forEach(nextIgnored::add);
        return copy(project, project.videoType(), project.speakers(), List.copyOf(remaining), List.copyOf(nextIgnored));
    }

    /** STT 구간에서 한국어 행 시작 시각(첫 단어 시각, 없으면 구간 시작, D-040)을 구한다. */
    static long segmentStartMs(SttSegment seg) {
        List<Word> words = koWords(seg);
        return words.isEmpty() ? seg.startMs() : words.getFirst().startMs();
    }

    static List<Word> koWords(SttSegment seg) {
        return KOREAN.equals(seg.lang()) || seg.ko() == null ? seg.words() : seg.ko().words();
    }

    static String koText(SttSegment seg) {
        return KOREAN.equals(seg.lang()) ? seg.text() : seg.ko() == null ? "" : seg.ko().text();
    }

    static long firstKoStartMs(List<SttSegment> segs) {
        for (SttSegment s : segs) {
            if (!koText(s).isBlank()) {
                return segmentStartMs(s);
            }
        }
        return segmentStartMs(segs.getFirst());
    }

    static List<SttSegment> lookupSegments(Project project, List<Integer> segIds) {
        if (segIds == null || segIds.isEmpty()) {
            return List.of();
        }
        Map<Integer, SttSegment> byId = segmentMap(project);
        List<SttSegment> result = new ArrayList<>(segIds.size());
        for (Integer id : segIds) {
            SttSegment seg = byId.get(id);
            if (seg != null) {
                result.add(seg);
            }
        }
        return result;
    }

    static Map<Integer, SttSegment> segmentMap(Project project) {
        Map<Integer, SttSegment> map = new HashMap<>(project.sttSegments().size() * 2);
        for (SttSegment s : project.sttSegments()) {
            map.put(s.id(), s);
        }
        return map;
    }

    static String joinSegmentText(Project project, List<Integer> segIds) {
        return lookupSegments(project, segIds).stream()
                .map(SttSegment::text)
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.joining(" "));
    }

    static String joinSegmentKo(List<SttSegment> segs) {
        return segs.stream()
                .map(ReviewEdits::koText)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.joining(" "));
    }

    static List<Flag> withFlag(List<Flag> flags, Flag flag) {
        if (flags.contains(flag)) {
            return canonicalFlags(flags);
        }
        List<Flag> next = new ArrayList<>(flags);
        next.add(flag);
        return canonicalFlags(next);
    }

    static List<Flag> withoutFlag(List<Flag> flags, Flag flag) {
        if (!flags.contains(flag)) {
            return flags;
        }
        List<Flag> next = new ArrayList<>(flags.size());
        for (Flag f : flags) {
            if (f != flag) {
                next.add(f);
            }
        }
        return List.copyOf(next);
    }

    static List<Flag> unionFlags(List<Flag> a, List<Flag> b) {
        List<Flag> combined = new ArrayList<>(a);
        for (Flag f : b) {
            if (!combined.contains(f)) {
                combined.add(f);
            }
        }
        return canonicalFlags(combined);
    }

    static String nextRowId(List<Row> rows, String base) {
        return nextRowId(rows, null, base);
    }

    static String nextRowId(List<Row> rows, RowsResult rowsResult, String base) {
        Set<String> used = rows.stream().map(Row::id).collect(Collectors.toCollection(HashSet::new));
        if (rowsResult != null) {
            for (UnitRow ur : rowsResult.rows()) {
                if (ur.id() != null) {
                    used.add(ur.id());
                }
            }
        }
        if (!used.contains(base)) {
            return base;
        }
        int suffix = 2;
        while (used.contains(base + "_" + suffix)) {
            suffix++;
        }
        return base + "_" + suffix;
    }

    static Row rowAt(Project project, int rowIndex) {
        Objects.requireNonNull(project, "project");
        if (rowIndex < 0 || rowIndex >= project.rows().size()) {
            throw new IndexOutOfBoundsException("잘못된 행 인덱스입니다: " + rowIndex);
        }
        return project.rows().get(rowIndex);
    }

    static Project copy(
            Project p,
            VideoType videoType,
            List<Speaker> speakers,
            List<Row> rows,
            List<Integer> ignoredSegIds) {
        return new Project(
                p.version(),
                p.source(),
                p.meta(),
                videoType,
                speakers,
                p.sttSegments(),
                rows,
                ignoredSegIds,
                p.glossary(),
                p.stages());
    }

    static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    static boolean isStructuredProject(Project project) {
        Project.Stage stage = project == null || project.stages() == null ? null : project.stages().get(Pipeline.ROWS);
        return stage != null && !"segment-1to1".equals(stage.engine());
    }

    private static Map<Integer, Unit> unitMap(RowsResult rowsResult) {
        Map<Integer, Unit> map = new HashMap<>(rowsResult.units().size() * 2);
        for (Unit u : rowsResult.units()) {
            map.put(u.id(), u);
        }
        return map;
    }

    private static String joinJapaneseSegmentText(Project project, List<Integer> segIds) {
        return lookupSegments(project, segIds).stream()
                .filter(s -> JAPANESE.equals(s.lang()))
                .map(SttSegment::text)
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.joining(" "));
    }

    private static String joinJapaneseUnitText(List<Unit> units) {
        return units.stream()
                .filter(u -> JAPANESE.equals(u.lang()))
                .map(Unit::text)
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.joining(" "));
    }

    static String unitKoText(Unit u) {
        return KOREAN.equals(u.lang()) ? (u.text() == null ? "" : u.text()) : u.ko() == null ? "" : u.ko().text();
    }

    private static long unitStartMs(Unit u) {
        List<Word> words = KOREAN.equals(u.lang()) || u.ko() == null ? u.words() : u.ko().words();
        return words == null || words.isEmpty() ? u.startMs() : words.getFirst().startMs();
    }

    private static long firstKoUnitStartMs(List<Unit> units) {
        for (Unit u : units) {
            if (!unitKoText(u).isBlank()) {
                return unitStartMs(u);
            }
        }
        return unitStartMs(units.getFirst());
    }

    static String joinUnitKo(List<Unit> units) {
        return units.stream()
                .map(ReviewEdits::unitKoText)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.joining(" "));
    }

    private static boolean sameEditableContent(Row a, Row b) {
        return a.kind() == b.kind()
                && Objects.equals(a.speakerId(), b.speakerId())
                && Objects.equals(normalizeEmpty(a.ko()), normalizeEmpty(b.ko()))
                && Objects.equals(normalizeEmpty(a.ja()), normalizeEmpty(b.ja()))
                && Objects.equals(canonicalFlags(a.flags()), canonicalFlags(b.flags()));
    }

    private static String normalizeEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static Row buildRestoredRow(
            Project project,
            String rowId,
            int segId,
            String lang,
            String speakerId,
            String text,
            KoCandidate koCandidate,
            List<Word> words,
            long fallbackStartMs) {
        boolean korean = KOREAN.equals(lang);
        String ko = korean ? (text == null ? "" : text) : koCandidate == null ? "" : koCandidate.text();
        String ja = JAPANESE.equals(lang) ? text : null;
        List<Word> targetWords = korean || koCandidate == null ? words : koCandidate.words();
        long startMs = targetWords == null || targetWords.isEmpty()
                ? fallbackStartMs
                : targetWords.getFirst().startMs();
        List<Flag> flags = new ArrayList<>(2);
        if (speakerId == null || !isSpeakerConfirmed(project, speakerId)) {
            flags.add(Flag.SPEAKER_UNSURE);
        }
        if (!korean || ko.isBlank()) {
            flags.add(Flag.TEXT_UNSURE);
        }
        return new Row(rowId, RowKind.LINE, startMs, speakerId, ko, ja, List.of(segId), List.copyOf(flags));
    }

    private static List<Row> insertByTime(
            List<Row> existing, Row restored, int segId, Map<Integer, SttSegment> byId, RowOrigins origins) {
        List<Row> rows = new ArrayList<>(existing);
        long startMs = restored.startMs();
        int insertAt = rows.size();
        for (int i = 0; i < rows.size(); i++) {
            Row cur = rows.get(i);
            Long curMs = effectiveStartMs(cur, byId, origins);
            if (curMs == null) {
                continue;
            }
            if (curMs > startMs) {
                insertAt = i;
                break;
            }
            if (curMs == startMs && !cur.segIds().isEmpty() && cur.segIds().getFirst() > segId) {
                insertAt = i;
                break;
            }
        }
        rows.add(insertAt, restored);
        return List.copyOf(rows);
    }

    private static Long effectiveStartMs(Row row, Map<Integer, SttSegment> byId, RowOrigins origins) {
        if (row.startMs() != null) {
            return row.startMs();
        }
        List<Unit> units = origins.of(row).units();
        if (!units.isEmpty()) {
            Unit first = units.getFirst();
            return first.words().isEmpty() ? first.startMs() : first.words().getFirst().startMs();
        }
        for (Integer segId : row.segIds()) {
            SttSegment seg = byId.get(segId);
            if (seg != null) {
                return seg.startMs();
            }
        }
        return null;
    }

    private static Speaker findSpeaker(Project project, String speakerId) {
        for (Speaker s : project.speakers()) {
            if (s.id().equals(speakerId)) {
                return s;
            }
        }
        return null;
    }

    private static boolean isSpeakerConfirmed(Project project, String speakerId) {
        Speaker s = findSpeaker(project, speakerId);
        return s != null && s.confirmed();
    }

    private static List<Flag> canonicalFlags(List<Flag> flags) {
        List<Flag> ordered = new ArrayList<>(flags.size());
        for (Flag f : Flag.values()) {
            if (flags.contains(f)) {
                ordered.add(f);
            }
        }
        return List.copyOf(ordered);
    }

    private static Project replaceRow(Project project, int rowIndex, Row updated) {
        List<Row> rows = new ArrayList<>(project.rows());
        rows.set(rowIndex, updated);
        return copy(project, project.videoType(), project.speakers(), List.copyOf(rows), project.ignoredSegIds());
    }
}
