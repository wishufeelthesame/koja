package koja.ui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.SequencedMap;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import koja.core.Project;
import koja.core.Project.Flag;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import koja.core.Project.SttSegment;
import koja.core.Project.Word;
import koja.core.StageStore.RowsResult;
import koja.core.StageStore.Unit;
import koja.core.TranslationValidator;

/**
 * 검수 행 분리·인접 행 병합의 순수 편집 연산(JavaFX 비의존).
 * segIds 순서·합집합, 타임라인(startMs), 텍스트, 플래그 일관성을 유지한다.
 */
final class RowSplitMerge {
    /** 행 분리 대화상자에 미리 채울 초안. textPreservedFromRow가 true면 부모 구간 대신 현재 행 텍스트를 보존했다. */
    record SplitPlan(
            int segSplitIndex,
            String firstKo,
            String secondKo,
            String firstJa,
            String secondJa,
            Long secondStartMs,
            boolean textPreservedFromRow) {}

    private RowSplitMerge() {}

    static SplitPlan defaultSplitPlan(Project project, int rowIndex) {
        return defaultSplitPlan(project, rowIndex, null);
    }

    /** 행 분리 대화상자에서 기본으로 제안할 분리 지점과 앞/뒤 텍스트를 계산한다. */
    static SplitPlan defaultSplitPlan(Project project, int rowIndex, RowsResult rowsResult) {
        Row row = ReviewEdits.rowAt(project, rowIndex);
        if (row.segIds().size() >= 2) {
            return splitPlanAtSegment(project, rowIndex, row.segIds().size() / 2, rowsResult);
        }
        if (row.kind() == RowKind.QUESTION_JA) {
            String[] jaParts = splitTextNear(row.ja(), 0.5);
            return new SplitPlan(0, null, null, jaParts[0], jaParts[1], null, false);
        }
        String[] koParts = splitTextNear(row.ko(), 0.5);
        String[] jaParts = ReviewEdits.isBlank(row.ja()) ? new String[] { row.ja(), null } : splitTextNear(row.ja(), 0.5);
        Long secondStart = estimateSecondStartMs(project, row, 0, koParts[0], koParts[1], rowsResult);
        return new SplitPlan(0, koParts[0], koParts[1], jaParts[0], jaParts[1], secondStart, false);
    }

    static SplitPlan splitPlanAtSegment(Project project, int rowIndex, int segSplitIndex) {
        return splitPlanAtSegment(project, rowIndex, segSplitIndex, null);
    }

    /**
     * 복수 STT 구간으로 묶인 행에서 특정 구간 경계 기준의 분리 초안을 만든다.
     * 현재 행 텍스트가 부모 구간 전체 원문과 다르면(교정·일부 절 제외) 부모 원문으로 덮지 않고 현재 행 텍스트를 보존해 나눈다.
     */
    static SplitPlan splitPlanAtSegment(Project project, int rowIndex, int segSplitIndex, RowsResult rowsResult) {
        Row row = ReviewEdits.rowAt(project, rowIndex);
        if (row.segIds().size() < 2) {
            throw new IllegalArgumentException("구간 경계 분리는 2개 이상의 구간을 가진 행에서만 가능합니다");
        }
        if (segSplitIndex <= 0 || segSplitIndex >= row.segIds().size()) {
            throw new IllegalArgumentException("잘못된 구간 분리 위치입니다: " + segSplitIndex);
        }
        List<Integer> firstSegIds = row.segIds().subList(0, segSplitIndex);
        List<Integer> secondSegIds = row.segIds().subList(segSplitIndex, row.segIds().size());
        List<SttSegment> firstSegs = ReviewEdits.lookupSegments(project, firstSegIds);
        List<SttSegment> secondSegs = ReviewEdits.lookupSegments(project, secondSegIds);
        List<Unit> unitLeft = unitsForSegmentSubset(row, firstSegIds, rowsResult);
        List<Unit> unitRight = unitsForSegmentSubset(row, secondSegIds, rowsResult);
        if (row.kind() == RowKind.QUESTION_JA) {
            String leftJa = !unitLeft.isEmpty() || !unitRight.isEmpty()
                    ? joinUnitText(unitLeft)
                    : ReviewEdits.joinSegmentText(project, firstSegIds);
            String rightJa = !unitLeft.isEmpty() || !unitRight.isEmpty()
                    ? joinUnitText(unitRight)
                    : ReviewEdits.joinSegmentText(project, secondSegIds);
            String fullJa = joinOptionalText(leftJa, rightJa);
            if (!ReviewEdits.isBlank(fullJa) && compactEquals(fullJa, row.ja())) {
                // STT 원문은 경계 글자 수 계산에만 쓰고 실제 텍스트는 교정한 띄어쓰기를 유지한 현재 행에서 자른다.
                String[] sliced = sliceAfterCompactChars(row.ja(), compactLength(leftJa));
                return new SplitPlan(segSplitIndex, null, null, sliced[0], sliced[1], null, false);
            }
            double ratio = splitRatio(leftJa, rightJa, segSplitIndex, row.segIds().size());
            String[] parts = splitTextNear(row.ja(), ratio);
            return new SplitPlan(segSplitIndex, null, null, parts[0], parts[1], null, true);
        }
        String leftKo = rowKo(project, row, firstSegs, unitLeft, unitRight, rowsResult);
        String rightKo = rowKo(project, row, secondSegs, unitRight, unitLeft, rowsResult);
        String fullKo = joinOptionalText(leftKo, rightKo);
        boolean exactMatch = !ReviewEdits.isBlank(fullKo) && compactEquals(fullKo, row.ko());
        String firstKo;
        String secondKo;
        if (exactMatch) {
            String[] sliced = sliceAfterCompactChars(row.ko(), compactLength(leftKo));
            firstKo = sliced[0];
            secondKo = sliced[1];
        } else {
            double ratio = splitRatio(leftKo, rightKo, segSplitIndex, row.segIds().size());
            String[] parts = splitTextNear(row.ko(), ratio);
            firstKo = parts[0];
            secondKo = parts[1];
        }
        double jaRatio = splitRatio(firstKo, secondKo, segSplitIndex, row.segIds().size());
        String[] jaParts = ReviewEdits.isBlank(row.ja()) ? new String[] { row.ja(), null } : splitTextNear(row.ja(), jaRatio);
        Long secondStart = estimateSecondStartMs(project, row, segSplitIndex, firstKo, secondKo, rowsResult);
        return new SplitPlan(segSplitIndex, firstKo, secondKo, jaParts[0], jaParts[1], secondStart, !exactMatch);
    }

    static Project splitRow(
            Project project,
            int rowIndex,
            int segSplitIndex,
            String firstKo,
            String secondKo,
            String firstJa,
            String secondJa) {
        return splitRow(project, rowIndex, segSplitIndex, firstKo, secondKo, firstJa, secondJa, null);
    }

    /**
     * 선택한 행을 앞·뒤 두 행으로 나눈다.
     * 복수 구간 행이면 segSplitIndex로 segIds를 나누고 뒤 행 시각은 뒤 첫 구간(rows.json이 있으면 비무시 절) STT 단어 시각에서 가져온다.
     * 단일 구간(또는 구간 없음) 행이면 두 행이 원래 segIds를 공유하며, 현재 행 startMs의 단어부터 세어 뒤 행 시각을 맞춘다.
     */
    static Project splitRow(
            Project project,
            int rowIndex,
            int segSplitIndex,
            String firstKo,
            String secondKo,
            String firstJa,
            String secondJa,
            RowsResult rowsResult) {
        Row row = ReviewEdits.rowAt(project, rowIndex);
        List<Integer> firstSegIds;
        List<Integer> secondSegIds;
        if (row.segIds().size() >= 2) {
            if (segSplitIndex <= 0 || segSplitIndex >= row.segIds().size()) {
                throw new IllegalArgumentException("잘못된 구간 분리 위치입니다: " + segSplitIndex);
            }
            firstSegIds = List.copyOf(row.segIds().subList(0, segSplitIndex));
            secondSegIds = List.copyOf(row.segIds().subList(segSplitIndex, row.segIds().size()));
        } else {
            firstSegIds = row.segIds();
            secondSegIds = row.segIds();
        }
        boolean questionJa = row.kind() == RowKind.QUESTION_JA;
        Long secondStart = questionJa ? null : estimateSecondStartMs(project, row, segSplitIndex, firstKo, secondKo, rowsResult);
        String ko1 = questionJa ? null : (firstKo == null ? "" : firstKo.trim());
        String ko2 = questionJa ? null : (secondKo == null ? "" : secondKo.trim());
        String ja1 = normalizeOptionalText(firstJa, row.ja() == null);
        String ja2 = normalizeOptionalText(secondJa, row.ja() == null);
        if (questionJa && ReviewEdits.isBlank(ja1) && ReviewEdits.isBlank(ja2)) {
            throw new IllegalArgumentException("분리할 일본어 질문 내용이 비어 있습니다");
        }
        List<String> ids = splitIds(project, row, firstSegIds, secondSegIds,
                questionJa ? ja1 : ko1, questionJa ? ja2 : ko2, rowsResult);
        String firstId = ReviewEdits.nextRowId(project.rows(), ids.getFirst());
        Row first = new Row(firstId, row.kind(), row.startMs(), row.speakerId(), ko1, ja1, firstSegIds, row.flags());
        List<Row> withFirst = new ArrayList<>(project.rows().size() + 1);
        withFirst.addAll(project.rows());
        withFirst.add(first);
        String secondId = ReviewEdits.nextRowId(withFirst, ids.getLast());
        Row second = new Row(secondId, row.kind(), secondStart, row.speakerId(), ko2, ja2, secondSegIds, row.flags());

        List<Row> nextRows = new ArrayList<>(project.rows().size() + 1);
        for (int i = 0; i < project.rows().size(); i++) {
            if (i == rowIndex) {
                nextRows.add(first);
                nextRows.add(second);
            } else {
                nextRows.add(project.rows().get(i));
            }
        }
        return ReviewEdits.copy(project, project.videoType(), project.speakers(), List.copyOf(nextRows),
                project.ignoredSegIds());
    }

    /** 나눈 앞·뒤 행의 ID. 어느 절이 어느 쪽에 들었는지 아는 만큼 남긴다(D-105). */
    private static List<String> splitIds(Project project, Row row, List<Integer> firstSegIds, List<Integer> secondSegIds,
            String firstText, String secondText, RowsResult rowsResult) {
        RowOrigins origins = new RowOrigins(rowsResult);
        if (row.segIds().size() >= 2) {
            String first = origins.idWithin(row, firstSegIds);
            return first == null ? origins.splitIds(row) : List.of(first, origins.idWithin(row, secondSegIds));
        }
        RowOrigins.Origin own = origins.of(row);
        boolean questionJa = row.kind() == RowKind.QUESTION_JA;
        SequencedMap<Integer, Integer> lengths = new LinkedHashMap<>();
        Set<Integer> whole = new HashSet<>();
        StringBuilder text = new StringBuilder();
        for (Unit u : own.units()) {
            String full = compactString(questionJa ? u.text() : joinWords(unitKoWords(u)));
            // 일본어 질문은 시각이 없어, 나눈 적이 있으면 어느 단어를 가졌는지 찾을 수 없다.
            String part = questionJa ? own.exact() ? full : ""
                    : compactString(joinWords(inRowSpan(project, u.segId(), row, List.of(u), rowsResult, unitKoWords(u))));
            if (!part.isEmpty()) {
                lengths.put(u.id(), part.length());
                text.append(part);
            }
            if (part.equals(full)) {
                whole.add(u.id());
            }
        }
        // 교정한 본문은 원래 단어와 맞춰 볼 수 없다. 틀린 절을 적으면 그 말이 겹치거나 사라지므로 모른다고 남긴다.
        boolean untouched = !text.isEmpty() && compactEquals(text.toString(), questionJa ? row.ja() : row.ko())
                && text.toString().equals(compactString(firstText) + compactString(secondText));
        return untouched ? origins.splitIds(row, lengths, whole, compactString(firstText).length()) : origins.splitIds(row);
    }

    static final String OUT_OF_ORDER_MERGE =
            "STT 구간 순서가 엇갈려 병합하면 본문 순서가 뒤바뀝니다. 사이에 되살린 행을 다시 숨기고, 묶인 행을 먼저 분리한 뒤 되살리세요";
    static final String QUESTION_JA_MERGE = "일본어 질문 행과 한국어 행은 열이 달라 병합할 수 없습니다";

    /** 두 행을 병합할 수 없으면 그 이유, 병합할 수 있으면 null. */
    static String mergeBlockedReason(Row first, Row second, RowsResult rowsResult) {
        if ((first.kind() == RowKind.QUESTION_JA) != (second.kind() == RowKind.QUESTION_JA)) {
            return QUESTION_JA_MERGE;
        }
        // 앞 행에 뒤 행보다 나중 구간·절이 있으면(비연속 행 사이를 되살린 경우, D-088) 본문을 이어 붙일 수 없다.
        boolean segsOutOfOrder = !first.segIds().isEmpty() && !second.segIds().isEmpty()
                && Collections.max(first.segIds()) > Collections.min(second.segIds());
        return segsOutOfOrder || unitsOutOfOrder(new RowOrigins(rowsResult), first, second) ? OUT_OF_ORDER_MERGE : null;
    }

    /** 나눈 행처럼 어느 절이 들어 있는지 모르면, 어느 절이든 순서가 뒤바뀌는 경우만 막는다. */
    private static boolean unitsOutOfOrder(RowOrigins origins, Row first, Row second) {
        return origins.of(first).latest() > origins.of(second).earliest();
    }

    static boolean canMerge(Row first, Row second) {
        return canMerge(first, second, null);
    }

    static boolean canMerge(Row first, Row second, RowsResult rowsResult) {
        return first != null && second != null && mergeBlockedReason(first, second, rowsResult) == null;
    }

    /**
     * 인접한 두 행(firstIndex, firstIndex + 1)을 하나로 합친다.
     * segIds는 오름차순 합집합을 유지하고, startMs는 두 행 중 이른 시각(QUESTION_JA는 null)을 쓴다.
     */
    static Project mergeRows(Project project, int firstIndex) {
        return mergeRows(project, firstIndex, null);
    }

    static Project mergeRows(Project project, int firstIndex, RowsResult rowsResult) {
        Objects.requireNonNull(project, "project");
        if (firstIndex < 0 || firstIndex + 1 >= project.rows().size()) {
            throw new IllegalArgumentException("병합할 인접 행이 없습니다: " + firstIndex);
        }
        Row first = project.rows().get(firstIndex);
        Row second = project.rows().get(firstIndex + 1);
        String blocked = mergeBlockedReason(first, second, rowsResult);
        if (blocked != null) {
            throw new IllegalArgumentException(blocked);
        }
        boolean questionJa = first.kind() == RowKind.QUESTION_JA;
        Set<Integer> segUnion = new TreeSet<>(first.segIds());
        segUnion.addAll(second.segIds());
        Long startMs = questionJa ? null : minNonNull(first.startMs(), second.startMs());
        String speakerId = questionJa ? null : (first.speakerId() != null ? first.speakerId() : second.speakerId());
        String ko = questionJa ? null : joinOptionalText(first.ko(), second.ko());
        String ja = joinOptionalText(first.ja(), second.ja());
        List<Flag> flags = ReviewEdits.unionFlags(first.flags(), second.flags());
        if (!questionJa && first.speakerId() != null && second.speakerId() != null
                && !first.speakerId().equals(second.speakerId())) {
            flags = ReviewEdits.withFlag(flags, Flag.SPEAKER_UNSURE);
        }
        // 한쪽만 번역이 비었으면 합친 뒤에는 `번역 확인`이 사라지므로 내용 확인으로 남긴다(D-107).
        if (!ReviewEdits.isBlank(ja)
                && (TranslationValidator.needsTranslation(first) || TranslationValidator.needsTranslation(second))) {
            flags = ReviewEdits.withFlag(flags, Flag.TEXT_UNSURE);
        }
        // 두 행의 절을 나중에도 찾을 수 있게 ID를 모두 남긴다(D-105).
        String mergedId = ReviewEdits.nextRowId(project.rows(), new RowOrigins(rowsResult).mergedId(first, second));
        Row merged = new Row(mergedId, first.kind(), startMs, speakerId, ko, ja, List.copyOf(segUnion), flags);

        List<Row> nextRows = new ArrayList<>(project.rows().size() - 1);
        for (int i = 0; i < project.rows().size(); i++) {
            if (i == firstIndex) {
                nextRows.add(merged);
                i++;
            } else {
                nextRows.add(project.rows().get(i));
            }
        }
        return ReviewEdits.copy(project, project.videoType(), project.speakers(), List.copyOf(nextRows),
                project.ignoredSegIds());
    }

    static Long estimateSecondStartMs(
            Project project, Row row, int segSplitIndex, String firstKo, String secondKo, RowsResult rowsResult) {
        if (row.segIds().size() >= 2 && segSplitIndex > 0 && segSplitIndex < row.segIds().size()) {
            List<SttSegment> secondSegs = ReviewEdits.lookupSegments(
                    project, row.segIds().subList(segSplitIndex, row.segIds().size()));
            if (secondSegs.isEmpty()) {
                return row.startMs();
            }
            SttSegment firstOfSecond = secondSegs.getFirst();
            List<Word> candidateWords = rowWords(project, firstOfSecond, row, rowsResult);
            Long matched = wordStartMatchingPrefix(candidateWords, secondKo);
            if (matched != null) {
                return matched;
            }
            if (!candidateWords.isEmpty()) {
                return candidateWords.getFirst().startMs();
            }
            return ReviewEdits.firstKoStartMs(secondSegs);
        }
        if (row.segIds().size() == 1) {
            SttSegment seg = ReviewEdits.segmentMap(project).get(row.segIds().getFirst());
            if (seg != null) {
                return wordStartAfterPrefix(seg, row, rowWords(project, seg, row, rowsResult), firstKo, secondKo);
            }
        }
        return row.startMs();
    }

    /** 나누기 전 원문에서 이쪽 구간에 해당하는 한국어. 절의 일부만 가진 행은 실제로 가진 단어만 잇는다. */
    private static String rowKo(
            Project project, Row row, List<SttSegment> segs, List<Unit> units, List<Unit> otherUnits, RowsResult rowsResult) {
        if (units.isEmpty() && otherUnits.isEmpty()) {
            return ReviewEdits.joinSegmentKo(segs);
        }
        if (!new RowOrigins(rowsResult).of(row).exactUnits().isEmpty()) {
            return ReviewEdits.joinUnitKo(units);
        }
        return joinWords(segs.stream().flatMap(seg -> rowWords(project, seg, row, rowsResult).stream()).toList());
    }

    private static List<Unit> unitsForSegmentSubset(Row row, List<Integer> segSubset, RowsResult rowsResult) {
        return new RowOrigins(rowsResult).of(row).units().stream().filter(u -> segSubset.contains(u.segId())).toList();
    }

    private static String joinUnitText(List<Unit> units) {
        StringBuilder sb = new StringBuilder();
        for (Unit u : units) {
            if (u.text() == null) {
                continue;
            }
            String trimmed = u.text().trim();
            if (!trimmed.isEmpty()) {
                if (!sb.isEmpty()) {
                    sb.append(' ');
                }
                sb.append(trimmed);
            }
        }
        return sb.toString();
    }

    /**
     * 구간에서 이 행이 가진 단어. rows.json이 있으면 이 행의 절에서만 고르고, 행 시각부터 같은 절을 나눠 가진 다음 행의 시각 전까지만 본다.
     * 다른 행이나 무시된 절의 시각을 가져오지 않게 하려는 것이다(D-040·D-105·절대 규칙 1).
     */
    private static List<Word> rowWords(Project project, SttSegment seg, Row row, RowsResult rowsResult) {
        List<Unit> units = unitsForSegmentSubset(row, List.of(seg.id()), rowsResult);
        List<Word> words = units.stream().flatMap(u -> unitKoWords(u).stream()).toList();
        return inRowSpan(project, seg.id(), row, units, rowsResult, words.isEmpty() ? ReviewEdits.koWords(seg) : words);
    }

    private static List<Word> unitKoWords(Unit u) {
        List<Word> words = "ko".equals(u.lang()) || u.ko() == null ? u.words() : u.ko().words();
        return words.isEmpty() ? List.of(new Word(u.startMs(), u.endMs(), ReviewEdits.unitKoText(u))) : words;
    }

    private static String joinWords(List<Word> words) {
        return words.stream().map(w -> w.text().strip()).collect(Collectors.joining(" "));
    }

    /** 행 시각부터, 이 절들을 나눠 가진 다음 행의 시각 전까지의 단어. */
    private static List<Word> inRowSpan(
            Project project, int segId, Row row, List<Unit> units, RowsResult rowsResult, List<Word> words) {
        RowOrigins origins = new RowOrigins(rowsResult);
        long from = row.startMs() == null ? 0 : row.startMs();
        // 사이에 되살린 절처럼 이 행의 절이 아닌 행은 경계가 아니다.
        long until = project.rows().stream()
                .filter(r -> r.startMs() != null && r.startMs() > from && r.segIds().contains(segId)
                        && (units.isEmpty() || !Collections.disjoint(origins.of(r).units(), units)))
                .mapToLong(Row::startMs).min().orElse(Long.MAX_VALUE);
        return words.stream().filter(w -> w.startMs() >= from && w.startMs() < until).toList();
    }

    /**
     * 뒤 행의 텍스트(secondKo)가 뒤 첫 STT 구간의 중간 절부터 시작할 때 실제 첫 단어 시각을 찾는다(D-040).
     */
    private static Long wordStartMatchingPrefix(List<Word> words, String secondKo) {
        String target = compactString(secondKo);
        if (target.isEmpty() || words == null || words.isEmpty()) {
            return null;
        }
        for (int i = 0; i < words.size(); i++) {
            StringBuilder candidate = new StringBuilder();
            for (int j = i; j < words.size(); j++) {
                candidate.append(compactString(words.get(j).text()));
                if (candidate.length() >= target.length()) {
                    if (candidate.substring(0, target.length()).equals(target)) {
                        return words.get(i).startMs();
                    }
                    break;
                }
                if (!target.startsWith(candidate.toString())) {
                    break;
                }
            }
            if (!candidate.isEmpty() && target.startsWith(candidate.toString())) {
                return words.get(i).startMs();
            }
        }
        return null;
    }

    /**
     * 단일 구간에서 선택한 행에 속한 단어 범위 안에서 앞쪽 텍스트 글자 수를 세어 뒤쪽 첫 단어 시각을 찾는다.
     * 같은 부모 구간을 쓰는 다른 행의 단어나 무시된 절의 시각으로 넘어가지 않는다(D-040·절대 규칙 1).
     */
    private static Long wordStartAfterPrefix(
            SttSegment seg, Row row, List<Word> words, String firstKo, String secondKo) {
        Long rowStartMs = row.startMs();
        int targetLen = compactLength(firstKo);
        if (targetLen <= 0) {
            return rowStartMs;
        }
        int seen = 0;
        for (int i = 0; i < words.size() - 1; i++) {
            seen += compactLength(words.get(i).text());
            if (seen >= targetLen) {
                int afterIdx = i + 1;
                Long matchedSecond = wordStartMatchingPrefix(words.subList(afterIdx, words.size()), secondKo);
                long candidate = matchedSecond != null ? matchedSecond : words.get(afterIdx).startMs();
                long floor = rowStartMs == null ? seg.startMs() : Math.max(seg.startMs(), rowStartMs);
                return Math.min(seg.endMs(), Math.max(floor, candidate));
            }
        }
        return rowStartMs;
    }

    private static double splitRatio(String left, String right, int segSplitIndex, int segCount) {
        int l = compactLength(left);
        int r = compactLength(right);
        if (l + r > 0) {
            return (double) l / (l + r);
        }
        return (double) segSplitIndex / segCount;
    }

    static boolean compactEquals(String a, String b) {
        return compactString(a).equals(compactString(b));
    }

    private static String compactString(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isWhitespace(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static int compactLength(String text) {
        if (text == null) {
            return 0;
        }
        int count = 0;
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            if (!Character.isWhitespace(cp)) {
                count++;
            }
            i += Character.charCount(cp);
        }
        return count;
    }

    /** 공백 제외 nonWsCount 글자가 끝나는 위치에서 원본 텍스트를 둘로 나눠 기존 띄어쓰기 교정을 보존한다. */
    private static String[] sliceAfterCompactChars(String raw, int nonWsCount) {
        if (raw == null || raw.isBlank()) {
            return new String[] { "", "" };
        }
        String text = raw.trim();
        if (nonWsCount <= 0) {
            return new String[] { "", text };
        }
        int seen = 0;
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            int next = i + Character.charCount(cp);
            if (!Character.isWhitespace(cp)) {
                seen++;
                if (seen >= nonWsCount) {
                    return new String[] { text.substring(0, next).trim(), text.substring(next).trim() };
                }
            }
            i = next;
        }
        return new String[] { text, "" };
    }

    private static String[] splitTextNear(String raw, double ratio) {
        if (raw == null || raw.isBlank()) {
            return new String[] { "", "" };
        }
        String text = raw.trim();
        if (text.codePointCount(0, text.length()) < 2) {
            return new String[] { text, "" };
        }
        int target = Math.max(1, Math.min(text.length() - 1, (int) Math.round(text.length() * ratio)));
        int bestSentence = -1;
        int bestSentenceDist = Integer.MAX_VALUE;
        for (int i = 1; i < text.length() - 1; i++) {
            char c = text.charAt(i);
            if ((c == '.' || c == '?' || c == '!' || c == '。' || c == '？' || c == '！')
                    && Math.abs(i + 1 - target) < bestSentenceDist) {
                bestSentence = i + 1;
                bestSentenceDist = Math.abs(i + 1 - target);
            }
        }
        if (bestSentence > 0) {
            return new String[] { text.substring(0, bestSentence).trim(), text.substring(bestSentence).trim() };
        }
        int bestSpace = -1;
        int bestSpaceDist = Integer.MAX_VALUE;
        for (int i = 1; i < text.length() - 1; i++) {
            if (Character.isWhitespace(text.charAt(i)) && Math.abs(i - target) < bestSpaceDist) {
                bestSpace = i;
                bestSpaceDist = Math.abs(i - target);
            }
        }
        int cut = bestSpace > 0 ? bestSpace : snapToCodePointBoundary(text, target);
        return new String[] { text.substring(0, cut).trim(), text.substring(cut).trim() };
    }

    /** UTF-16 서로게이트 쌍 중간을 자르지 않도록 유효한 유니코드 코드포인트 경계로 맞춘다. */
    private static int snapToCodePointBoundary(String text, int index) {
        if (index <= 0 || index >= text.length()) {
            return index;
        }
        if (!Character.isLowSurrogate(text.charAt(index))) {
            return index;
        }
        if (index + 1 < text.length()) {
            return index + 1;
        }
        return index - 1;
    }

    private static String joinOptionalText(String first, String second) {
        String a = first == null ? "" : first.trim();
        String b = second == null ? "" : second.trim();
        if (a.isEmpty() && b.isEmpty()) {
            return first == null && second == null ? null : "";
        }
        if (a.isEmpty()) {
            return b;
        }
        if (b.isEmpty()) {
            return a;
        }
        return a + " " + b;
    }

    private static String normalizeOptionalText(String value, boolean preferNullWhenEmpty) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty() && preferNullWhenEmpty) {
            return null;
        }
        return trimmed;
    }

    private static Long minNonNull(Long a, Long b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return Math.min(a, b);
    }
}
