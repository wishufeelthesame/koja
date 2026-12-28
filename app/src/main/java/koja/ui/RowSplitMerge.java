package koja.ui;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SequencedMap;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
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
            SecondStart secondStart,
            boolean textPreservedFromRow) {}

    /** 뒤 행의 시작 시각. exact가 false면 뒤 본문이 STT의 어느 단어부터인지 확실하지 않아 추정한 값이다(D-115). */
    record SecondStart(Long startMs, boolean exact) {}

    /** 비교용으로 다듬은 STT 단어({@link #letters}). timed가 거짓이면 단어 시각이 없어 구간이나 절 전체를 한 단어로 본 것이다. */
    private record SpokenWord(long startMs, String letters, boolean timed) {}

    /** 이 행이 가진 STT 단어와, 그중 고른 구간 경계보다 앞에 있는 단어 수. */
    private record Spoken(List<SpokenWord> words, int boundary) {
        List<String> texts() {
            return words.stream().map(SpokenWord::letters).toList();
        }

        String before() {
            return String.join("", texts().subList(0, boundary));
        }

        String after() {
            return String.join("", texts().subList(boundary, words.size()));
        }
    }

    /** 시각이 없는 일본어 질문 행. */
    private static final SecondStart NO_START = new SecondStart(null, true);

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
            return new SplitPlan(0, null, null, jaParts[0], jaParts[1], NO_START, false);
        }
        String[] koParts = splitTextNear(row.ko(), 0.5);
        String[] jaParts = ReviewEdits.isBlank(row.ja()) ? new String[] { row.ja(), null } : splitTextNear(row.ja(), 0.5);
        SecondStart secondStart = findSecondStart(project, row, 0, koParts[0], koParts[1], rowsResult);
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
                return new SplitPlan(segSplitIndex, null, null, sliced[0], sliced[1], NO_START, false);
            }
            double ratio = splitRatio(leftJa, rightJa, segSplitIndex, row.segIds().size());
            String[] parts = splitCorrectedText(row.ja(), ratio, spoken(project, row, segSplitIndex, rowsResult));
            return new SplitPlan(segSplitIndex, null, null, parts[0], parts[1], NO_START, true);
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
            String[] parts = splitCorrectedText(row.ko(), ratio, spoken(project, row, segSplitIndex, rowsResult));
            firstKo = parts[0];
            secondKo = parts[1];
        }
        double jaRatio = splitRatio(firstKo, secondKo, segSplitIndex, row.segIds().size());
        String[] jaParts = ReviewEdits.isBlank(row.ja()) ? new String[] { row.ja(), null } : splitTextNear(row.ja(), jaRatio);
        SecondStart secondStart = findSecondStart(project, row, segSplitIndex, firstKo, secondKo, rowsResult);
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
     * 복수 구간 행이면 segSplitIndex로 segIds를 나누고, 단일 구간(또는 구간 없음) 행이면 두 행이 원래 segIds를 공유한다.
     * 뒤 행 시각은 뒤 본문이 시작하는 STT 단어의 시각이다. 그 단어를 확실히 찾지 못하면 뒤 행에 TEXT_UNSURE를 단다(D-115).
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
        String firstText = questionJa ? firstJa : firstKo;
        String secondText = questionJa ? secondJa : secondKo;
        if (row.segIds().size() >= 2
                && movedAcrossBoundary(spoken(project, row, segSplitIndex, rowsResult), firstText, secondText)) {
            throw new IllegalArgumentException(TEXT_CROSSES_SEGMENTS);
        }
        SecondStart secondStart = findSecondStart(project, row, segSplitIndex, firstText, secondText, rowsResult);
        String ko1 = questionJa ? null : (firstKo == null ? "" : firstKo.trim());
        String ko2 = questionJa ? null : (secondKo == null ? "" : secondKo.trim());
        String ja1 = normalizeOptionalText(firstJa, row.ja() == null);
        String ja2 = normalizeOptionalText(secondJa, row.ja() == null);
        if (questionJa && ReviewEdits.isBlank(ja1) && ReviewEdits.isBlank(ja2)) {
            throw new IllegalArgumentException("분리할 일본어 질문 내용이 비어 있습니다");
        }
        List<String> ids = splitIds(project, row, firstSegIds, secondSegIds,
                questionJa ? ja1 : ko1, questionJa ? ja2 : ko2, rowsResult);
        // 없어질 행의 ID와는 같아도 된다. 피하려고 번호를 붙이면 온전한 절이 일부만 든 것으로 바뀐다(D-114).
        List<Row> nextRows = new ArrayList<>(project.rows());
        nextRows.remove(rowIndex);
        String firstId = ReviewEdits.nextRowId(nextRows, ids.getFirst());
        nextRows.add(rowIndex,
                new Row(firstId, row.kind(), row.startMs(), row.speakerId(), ko1, ja1, firstSegIds, row.flags()));
        String secondId = ReviewEdits.nextRowId(nextRows, ids.getLast());
        nextRows.add(rowIndex + 1,
                new Row(secondId, row.kind(), secondStart.startMs(), row.speakerId(), ko2, ja2, secondSegIds,
                        secondStart.exact() ? row.flags() : ReviewEdits.withFlag(row.flags(), Flag.TEXT_UNSURE)));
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

    static final String TEXT_CROSSES_SEGMENTS =
            "글이 고른 구간 경계를 넘어갔습니다. 구간 분리 지점을 글에 맞게 고르세요. 구간 중간에서 나누려면 경계에서 먼저 나눈 뒤, "
                    + "그 행을 다시 나누고 이어질 행과 병합하세요";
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
        List<Row> nextRows = new ArrayList<>(project.rows());
        nextRows.subList(firstIndex, firstIndex + 2).clear();
        // 두 행의 절을 나중에도 찾을 수 있게 출처를 모두 남긴다(D-105). 없어질 두 행의 ID와는 같아도 된다(D-114).
        String mergedId = ReviewEdits.nextRowId(nextRows, new RowOrigins(rowsResult).mergedId(first, second));
        nextRows.add(firstIndex,
                new Row(mergedId, first.kind(), startMs, speakerId, ko, ja, List.copyOf(segUnion), flags));
        return ReviewEdits.copy(project, project.videoType(), project.speakers(), List.copyOf(nextRows),
                project.ignoredSegIds());
    }

    /**
     * 뒤 본문이 시작하는 STT 단어의 시각을 찾는다(D-040·절대 규칙 1). 본문을 교정하면 글자 수나 완전 일치로는 찾을 수 없어,
     * 두 본문을 가장 적게 고친 것으로 보이는 단어 경계를 나눈 자리로 본다. 그런 자리가 고른 구간 경계 하나뿐이고 이웃한 말이 단어와 맞을 때만
     * 확실한 것으로 본다(D-115). 일본어 질문은 시각이 없어 구간 경계가 맞는지만 본다.
     */
    static SecondStart findSecondStart(
            Project project, Row row, int segSplitIndex, String firstText, String secondText, RowsResult rowsResult) {
        Spoken spoken = spoken(project, row, segSplitIndex, rowsResult);
        if (row.kind() == RowKind.QUESTION_JA) {
            return new SecondStart(null, row.segIds().size() < 2 || fitsBoundary(spoken, firstText, secondText));
        }
        List<SpokenWord> words = spoken.words();
        int last = words.size() - 1;
        if (spoken.boundary() > last) {
            List<SttSegment> secondSegs = ReviewEdits.lookupSegments(
                    project, row.segIds().subList(segSplitIndex, row.segIds().size()));
            boolean ownSegs = segSplitIndex > 0 && !secondSegs.isEmpty();
            return new SecondStart(ownSegs ? ReviewEdits.firstKoStartMs(secondSegs) : row.startMs(), false);
        }
        String first = letters(firstText);
        String second = letters(secondText);
        // 앞 칸에 글이 있으면 첫 단어는 앞 행의 것이다. 뒤 칸이 그 단어로 시작할 때만 예외다.
        int from = Math.max(spoken.boundary(),
                first.isEmpty() || startsAt(second, words.getFirst()) ? 0 : Math.min(1, last));
        int[] costs = cutCosts(spoken.texts(), first, second);
        int cut = cheapest(costs, from, last);
        boolean onlyCut = Arrays.stream(costs).filter(c -> c <= costs[cut]).count() == 1;
        boolean atBoundary = row.segIds().size() < 2 || cut == spoken.boundary();
        boolean nextToWords = startsAt(second, words.get(cut))
                || cut > 0 && first.endsWith(words.get(cut - 1).letters());
        return new SecondStart(words.get(cut).startMs(), onlyCut && atBoundary && nextToWords && words.get(cut).timed());
    }

    /** 뒤 본문이 이 단어로 시작하는지. 단어 뒷부분을 지워 더 짧아진 본문도 포함한다. */
    private static boolean startsAt(String second, SpokenWord word) {
        return !second.isEmpty() && (second.startsWith(word.letters()) || word.letters().startsWith(second));
    }

    /** 비용이 가장 낮은 자리. 같으면 뒤쪽이다. 지웠거나 되풀이한 말과 문장부호를 앞 행의 것으로 본다. */
    private static int cheapest(int[] costs, int from, int to) {
        return IntStream.rangeClosed(from, to).boxed()
                .min(Comparator.<Integer>comparingInt(k -> costs[k]).thenComparing(Comparator.reverseOrder())).orElseThrow();
    }

    /**
     * 글자를 하나도 고치지 않았는데 고른 구간 경계가 아닌 곳에서 나뉘었는지(D-115). 이대로 나누면 segIds와 시각이 본문과 어긋난다.
     * 고친 본문은 옮긴 것인지 고친 것인지 가릴 수 없어 막지 않고 뒤 행에 표시한다.
     */
    private static boolean movedAcrossBoundary(Spoken spoken, String firstText, String secondText) {
        String first = letters(firstText);
        return (first + letters(secondText)).equals(spoken.before() + spoken.after())
                && first.length() != spoken.before().length();
    }

    /** 단어 k개 뒤에서 나눴다고 볼 때 앞·뒤 본문이 그 단어들과 다른 글자 수(편집 거리의 합). */
    private static int[] cutCosts(List<String> words, String first, String second) {
        String all = String.join("", words);
        int[] before = prefixDistances(first, all);
        int[] after = prefixDistances(reversed(second), reversed(all));
        int[] costs = new int[words.size() + 1];
        int at = 0;
        for (int k = 0; k < costs.length; k++) {
            costs[k] = before[at] + after[all.length() - at];
            at += k < words.size() ? words.get(k).length() : 0;
        }
        return costs;
    }

    /** text와 target 앞 j글자의 편집 거리. */
    private static int[] prefixDistances(String text, String target) {
        int[] distances = IntStream.rangeClosed(0, target.length()).toArray();
        for (int i = 1; i <= text.length(); i++) {
            int diagonal = distances[0];
            distances[0] = i;
            for (int j = 1; j <= target.length(); j++) {
                int replaced = diagonal + (text.charAt(i - 1) == target.charAt(j - 1) ? 0 : 1);
                diagonal = distances[j];
                distances[j] = Math.min(replaced, 1 + Math.min(distances[j - 1], distances[j]));
            }
        }
        return distances;
    }

    private static String reversed(String text) {
        return new StringBuilder(text).reverse().toString();
    }

    /** 비교용 글자·숫자. 띄어쓰기와 문장부호는 교정해도 같은 말이다. */
    private static String letters(String text) {
        return text == null ? "" : text.codePoints().filter(Character::isLetterOrDigit).map(Character::toLowerCase)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
    }

    private static Spoken spoken(Project project, Row row, int segSplitIndex, RowsResult rowsResult) {
        Map<Integer, SttSegment> segments = ReviewEdits.segmentMap(project);
        List<SpokenWord> words = new ArrayList<>();
        int boundary = 0;
        for (int i = 0; i < row.segIds().size(); i++) {
            if (i == segSplitIndex) {
                boundary = words.size();
            }
            SttSegment seg = segments.get(row.segIds().get(i));
            if (seg == null) {
                continue;
            }
            List<Word> own = row.kind() == RowKind.QUESTION_JA
                    ? questionJaWords(seg, row, rowsResult) : rowWords(project, seg, row, rowsResult);
            Set<Word> timed = new HashSet<>(ReviewEdits.koWords(seg));
            unitsForSegmentSubset(row, List.of(seg.id()), rowsResult).forEach(u -> timed.addAll(timedKoWords(u)));
            for (Word w : own) {
                String letters = letters(w.text());
                if (!letters.isEmpty()) {
                    words.add(new SpokenWord(w.startMs(), letters, timed.contains(w)));
                }
            }
        }
        return new Spoken(words, boundary);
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
        return inRowSpan(project, seg.id(), row, units, rowsResult,
                words.isEmpty() ? wordsOrWhole(ReviewEdits.koWords(seg), seg.startMs(), seg.endMs(), ReviewEdits.koText(seg)) : words);
    }

    /** 일본어 질문 행은 시각이 없어 구간 안의 어느 단어를 가졌는지 모른다. 절이나 구간의 1차 원문 단어를 모두 본다. */
    private static List<Word> questionJaWords(SttSegment seg, Row row, RowsResult rowsResult) {
        List<Unit> units = unitsForSegmentSubset(row, List.of(seg.id()), rowsResult);
        return units.isEmpty()
                ? wordsOrWhole(seg.words(), seg.startMs(), seg.endMs(), seg.text())
                : units.stream().flatMap(u -> wordsOrWhole(u.words(), u.startMs(), u.endMs(), u.text()).stream()).toList();
    }

    private static List<Word> wordsOrWhole(List<Word> words, long startMs, long endMs, String text) {
        return words.isEmpty() ? List.of(new Word(startMs, endMs, text)) : words;
    }

    private static List<Word> timedKoWords(Unit u) {
        return "ko".equals(u.lang()) || u.ko() == null ? u.words() : u.ko().words();
    }

    private static List<Word> unitKoWords(Unit u) {
        return wordsOrWhole(timedKoWords(u), u.startMs(), u.endMs(), ReviewEdits.unitKoText(u));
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

    /**
     * 교정한 본문을 비율로 자르되, 구간 경계와 맞지 않으면 STT 단어와 가장 잘 맞는 띄어쓰기에서 자른다.
     * 일본어처럼 띄어쓰기가 없거나 모자라면 글자 사이에서 자른다.
     */
    private static String[] splitCorrectedText(String raw, double ratio, Spoken spoken) {
        String[] parts = splitTextNear(raw, ratio);
        if (!fitsBoundary(spoken, parts[0], parts[1])) {
            parts = cutNearWords(raw, List.of(raw.trim().split("\\s+")), spoken);
        }
        return fitsBoundary(spoken, parts[0], parts[1])
                ? parts : cutNearWords(raw, raw.codePoints().mapToObj(Character::toString).toList(), spoken);
    }

    /** 두 본문이 고른 구간 경계에서 나뉜 것으로 보이는지. 그보다 더 잘 맞는 자리가 없어야 한다. */
    private static boolean fitsBoundary(Spoken spoken, String firstText, String secondText) {
        int[] costs = cutCosts(spoken.texts(), letters(firstText), letters(secondText));
        return costs[spoken.boundary()] == Arrays.stream(costs).min().orElseThrow()
                && !movedAcrossBoundary(spoken, firstText, secondText);
    }

    /** raw를 이은 조각 사이 중 구간 경계 앞·뒤의 STT 단어와 가장 잘 맞는 곳에서 자른다. */
    private static String[] cutNearWords(String raw, List<String> pieces, Spoken spoken) {
        if (pieces.size() < 2) {
            return new String[] { raw.trim(), "" };
        }
        int[] costs = cutCosts(pieces.stream().map(RowSplitMerge::letters).toList(), spoken.before(), spoken.after());
        int cut = cheapest(costs, 1, pieces.size() - 1);
        return sliceAfterCompactChars(raw, compactLength(String.join("", pieces.subList(0, cut))));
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
