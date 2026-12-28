package koja.core;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import koja.core.Project.Flag;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 7단계 번역 응답 검증과 반영(D-080). LLM은 행 id와 ja만 돌려주고, 시간·원문·segIds는 코드가 행에서 그대로 옮긴다(절대 규칙 1).
 */
public final class TranslationValidator {
    // 한 객체에 id가 두 번 오면 Jackson은 마지막 값만 남겨 엉뚱한 행이 검증을 통과한다.
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    /**
     * ja는 요청 id 순서. 틀리면 error에 다시 물을 때 덧붙일 이유가 있다. id가 틀리면 ja가 null이고,
     * id는 맞는데 일부 행 번역만 틀리면(번역 불량) ja에서 그 행만 null이다(한 행 때문에 묶음의 다른 번역을 버리지 않으려고).
     */
    public record Parsed(List<String> ja, String error) {}

    // 뜻 없는 머뭇거림 낱말. 네·응처럼 답으로 쓰는 음절은 넣지 않는다.
    private static final Pattern HESITATION = Pattern.compile("[어음아으흠엄에]*");
    // 그·저는 뜻 있는 말이기도 해서 원문이 말줄임표로 흐렸고 한 글자 낱말일 때만 머뭇거림으로 본다(저그…·그저…는 아니다).
    private static final Pattern TRAILING_HESITATION = Pattern.compile("[어음아으흠엄에]*|[그저]");
    private static final Pattern ELLIPSIS = Pattern.compile("…|‥|\\.{3}");
    // 번역 대신 넣은 설명. 괄호 없는 ※나 （笑）는 정당한 번역에도 나와 보지 않는다.
    private static final Pattern NOTE = Pattern.compile("[（(\\[［【〔]\\s*(?:※|訳注|訳者注|注[:：]|原文)");
    private static final Pattern LATIN_OR_DIGITS = Pattern.compile("[a-z0-9]+");

    // 아래 두 값은 추정이다(실측 전, D-109). 의심이면 다시 묻거나 표시만 하고 번역을 버리지는 않는다.
    /** 한국어 글자 수 대비 일본어 글자 수의 보통 비율. */
    private static final double USUAL_RATIO = Math.log(1.3);
    /** 이어진 행들의 번역 길이가 제 원문보다 옆 행 원문에 이만큼 더 맞으면 밀린 것으로 의심한다. */
    private static final double SHIFT_SCORE = 1.5;

    private TranslationValidator() {}

    /**
     * 번역 대상: 한국어 행 중 원문이 있고 ja가 아직 없는 것. 검수 화면은 비운 셀을 빈 문자열로 저장하므로 공백도 없음으로 본다.
     * QUESTION_JA와 사람이 채운 ja는 건드리지 않는다.
     */
    public static boolean needsTranslation(Row r) {
        return (r.kind() == RowKind.LINE || r.kind() == RowKind.QUESTION_KO) && blank(r.ja()) && !blank(r.ko());
    }

    /**
     * {"items":[{"id","ja"}]}가 요청 id를 같은 순서로 한 번씩 담고 행마다 번역 불량(rowError)이 없을 때만 받아들인다.
     * ko는 ids와 같은 순서의 원문, glossary는 프롬프트에 준 용어집이다.
     */
    public static Parsed parse(String content, List<String> ids, List<String> ko, Glossary glossary) {
        JsonNode items;
        try {
            items = JSON.readTree(content).path("items");
        } catch (JacksonException e) {
            return fail("JSON이 아닙니다.");
        }
        if (!items.isArray()) {
            return fail("items 배열이 없습니다.");
        }
        List<String> got = new ArrayList<>();
        List<String> ja = new ArrayList<>();
        for (JsonNode n : items) {
            // 숫자 1을 문자열 "1"로 바꿔 받아들이지 않는다.
            if (!n.path("id").isString()) {
                return fail("id는 문자열이어야 합니다: " + n.path("id"));
            }
            got.add(n.path("id").asString());
            ja.add(n.path("ja").isString() ? n.path("ja").asString().strip() : "");
        }
        if (!got.equals(ids)) {
            return fail(idError(got, ids));
        }
        List<String> errors = new ArrayList<>();
        String[] partial = ja.toArray(String[]::new);
        for (int i = 0; i < ja.size(); i++) {
            String e = rowError(ko.get(i), ja.get(i), glossary);
            if (e != null) {
                errors.add("행 " + ids.get(i) + "의 ja" + e);
                partial[i] = null;
            }
        }
        if (!errors.isEmpty()) {
            return new Parsed(Collections.unmodifiableList(Arrays.asList(partial)), String.join(" ", errors));
        }
        return new Parsed(List.copyOf(ja), null);
    }

    /**
     * 번역 불량이면 이유, 아니면 null. 확실한 것만 본다(D-089·D-109): 비었거나, 한글이 남았거나(원문 복사·일부만 번역·한글을 인용한
     * 해설문), 괄호·※ 없는 원문에 괄호 해설(`（※…`·`（訳注…`)이 붙었거나, 원문에 글자·숫자가 있는데 번역에 하나도 없는 것(`.`·`。`만 돌려줌).
     * 라틴·숫자·그 밖의 괄호·※는 정당한 번역에도 나와 보지 않는다.
     * 원문에 나온 용어의 용어집 표기는 한글이어도 지시대로 쓴 것이라 한글 검사에서 뺀다.
     * 원문 낱말이 모두 머뭇거림이면 말줄임표 번역을 받아들인다.
     */
    static String rowError(String ko, String ja, Glossary glossary) {
        if (blank(ja)) {
            return "가 비었습니다.";
        }
        if (hangulOutsideTerms(ja, glossary.matching(ko))) {
            return "에 한글이 남았습니다.";
        }
        if (NOTE.matcher(ja).find() && ko.codePoints().noneMatch(c -> "※（([［【〔".indexOf(c) >= 0)) {
            return "에 번역이 아닌 해설이 있습니다.";
        }
        if (ko.codePoints().anyMatch(TranslationValidator::content) && ja.codePoints().noneMatch(TranslationValidator::content)
                && !(ELLIPSIS.matcher(ja).find() && hesitation(ko))) {
            return "에 글자가 없습니다.";
        }
        return null;
    }

    /**
     * ja를 한글 아닌 글자와 용어의 지정 표기만으로 처음부터 끝까지 이을 수 없는지. 표기가 맞붙어 있어도(마법+탄막) 등록 순서·길이와
     * 상관없이 판정하고, 표기 조각이 섞여 새로 생긴 한글(달+별빛+빛)은 용어로 보지 않는다.
     */
    private static boolean hangulOutsideTerms(String ja, List<Glossary.Term> terms) {
        boolean[] reached = new boolean[ja.length() + 1];
        reached[0] = true;
        for (int i = 0; i < ja.length(); i++) {
            if (!reached[i]) {
                continue;
            }
            if (Character.UnicodeScript.of(ja.charAt(i)) != Character.UnicodeScript.HANGUL) {
                reached[i + 1] = true;
            }
            for (Glossary.Term t : terms) {
                if (ja.startsWith(t.ja(), i)) {
                    reached[i + t.ja().length()] = true;
                }
            }
        }
        return !reached[ja.length()];
    }

    private static boolean hesitation(String ko) {
        Pattern word = ELLIPSIS.matcher(ko).find() ? TRAILING_HESITATION : HESITATION;
        return Arrays.stream(ko.split("[^\\p{L}\\p{N}]+")).allMatch(w -> word.matcher(w).matches());
    }

    /**
     * 번역 길이가 원문과 크게 어긋나는지(D-109). 옆 행 내용이 들어왔거나 지어낸 번역일 수 있지만 확실하지는 않다.
     */
    public static boolean lengthOff(String ko, String ja) {
        int k = length(ko);
        int j = length(ja);
        return j > 3 * k + 8 || k > 4 * j + 8;
    }

    /**
     * 한 묶음의 번역이 옆 행으로 밀린 것으로 의심되는지(D-109). ko·ja는 같은 순서이고, 불량이라 뺀 행의 ja는 null이다.
     * 길이가 크게 어긋난 행이 있거나, 원문의 용어·영문·숫자가 옆 행 번역에만 있거나, 이어진 행들의 길이가 옆 행 원문과 더 잘 맞으면 참이다.
     * 틀리게 의심해도 행을 하나씩 다시 물을 뿐이다.
     */
    public static boolean shifted(List<String> ko, List<String> ja, Glossary glossary) {
        List<Set<String>> marks = ko.stream().map(k -> marks(k, glossary)).toList();
        for (int d : new int[] { 1, -1 }) {
            double score = 0;
            for (int i = 0; i < ja.size(); i++) {
                String own = ja.get(i);
                if (own != null && lengthOff(ko.get(i), own)) {
                    return true;
                }
                int near = i + d;
                if (own == null || near < 0 || near >= ja.size()) {
                    score = 0;
                    continue;
                }
                if (ja.get(near) != null && marks.get(i).stream().anyMatch(m -> !hasMark(own, m)
                        && hasMark(ja.get(near), m) && !marks.get(near).contains(m))) {
                    return true;
                }
                score = Math.max(0, score + mismatch(ko.get(i), own) - mismatch(ko.get(near), own));
                if (score >= SHIFT_SCORE) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 번역에 그대로 나올 표기: 원문에 나온 용어의 지정 표기와 영문·숫자 토막. */
    private static Set<String> marks(String ko, Glossary glossary) {
        Set<String> out = new HashSet<>();
        glossary.matching(ko).forEach(t -> out.add(normalize(t.ja())));
        Matcher m = LATIN_OR_DIGITS.matcher(normalize(ko));
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    // 10에 든 1처럼 다른 토막의 일부는 세지 않는다.
    private static boolean hasMark(String ja, String mark) {
        return Pattern.compile("(?<![a-z0-9])" + Pattern.quote(mark) + "(?![a-z0-9])").matcher(normalize(ja)).find();
    }

    private static String normalize(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static double mismatch(String ko, String ja) {
        return Math.abs(Math.log((length(ja) + 1.0) / (length(ko) + 1.0)) - USUAL_RATIO);
    }

    // 글자·숫자 수. ㅋㅋㅋ·어, 어, 어처럼 되풀이한 글자는 번역에서 줄어드는 것이 정상이라 한 번만 센다.
    private static int length(String s) {
        int n = 0;
        int prev = -1;
        for (int c : s.codePoints().filter(TranslationValidator::content).toArray()) {
            if (c != prev) {
                n++;
            }
            prev = c;
        }
        return n;
    }

    // 원 숫자(①)·로마 숫자(Ⅳ)는 isLetterOrDigit 밖이라 숫자 범주를 함께 본다.
    private static boolean content(int c) {
        int t = Character.getType(c);
        return Character.isLetterOrDigit(c) || t == Character.LETTER_NUMBER || t == Character.OTHER_NUMBER;
    }

    /**
     * 번역을 ja에만 넣은 새 행 목록. 번역 대상이 아닌 행(QUESTION_JA, 이미 ja가 있는 행)이나 없는 id를 가리키면 거부한다.
     */
    public static List<Row> apply(List<Row> rows, Map<String, String> ja) {
        return apply(rows, ja, Set.of());
    }

    /** unsure에 든 행은 번역이 원문과 맞는지 확실하지 않아 TEXT_UNSURE도 단다(D-109). 원문·시간·segIds는 그대로다. */
    public static List<Row> apply(List<Row> rows, Map<String, String> ja, Set<String> unsure) {
        Set<String> used = new HashSet<>();
        List<Row> out = new ArrayList<>(rows.size());
        for (Row r : rows) {
            String t = ja.get(r.id());
            if (t == null) {
                out.add(r);
                continue;
            }
            if (!needsTranslation(r) || !used.add(r.id())) {
                throw new IllegalArgumentException("번역 대상이 아닌 행입니다: " + r.id());
            }
            List<Flag> flags = r.flags();
            if (unsure.contains(r.id())) {
                Set<Flag> marked = EnumSet.of(Flag.TEXT_UNSURE);
                if (flags != null) {
                    marked.addAll(flags);
                }
                flags = List.copyOf(marked);
            }
            out.add(new Row(r.id(), r.kind(), r.startMs(), r.speakerId(), r.ko(), t, r.segIds(), flags));
        }
        if (!used.equals(ja.keySet())) {
            throw new IllegalArgumentException("없는 행 id입니다: " + ja.keySet().stream().filter(id -> !used.contains(id)).toList());
        }
        return List.copyOf(out);
    }

    // String.isBlank는 줄 바꿈 없는 공백(U+00A0) 같은 문자를 공백으로 보지 않는다.
    public static boolean blank(String s) {
        return s == null || s.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c));
    }

    private static String idError(List<String> got, List<String> ids) {
        Set<String> seen = new HashSet<>();
        List<String> dup = got.stream().filter(id -> !seen.add(id)).distinct().toList();
        List<String> missing = ids.stream().filter(id -> !got.contains(id)).toList();
        List<String> unknown = got.stream().filter(id -> !ids.contains(id)).distinct().toList();
        List<String> parts = new ArrayList<>();
        if (!missing.isEmpty()) {
            parts.add("빠진 id " + missing);
        }
        if (!dup.isEmpty()) {
            parts.add("중복 id " + dup);
        }
        if (!unknown.isEmpty()) {
            parts.add("요청에 없는 id " + unknown);
        }
        return (parts.isEmpty() ? "id 순서가 다릅니다" : String.join(", ", parts)) + ".";
    }

    private static Parsed fail(String error) {
        return new Parsed(null, error);
    }
}
