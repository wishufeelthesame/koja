package koja.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import koja.core.Project.Flag;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import org.junit.jupiter.api.Test;

class TranslationValidatorTest {
    static final List<String> IDS = List.of("r1", "r3");
    static final List<String> KO = List.of("하나", "셋");

    static String items(String... idJa) {
        StringBuilder sb = new StringBuilder("{\"items\":[");
        for (int i = 0; i < idJa.length; i += 2) {
            sb.append(i == 0 ? "" : ",").append("{\"id\":\"").append(idJa[i]).append("\",\"ja\":\"").append(idJa[i + 1])
                    .append("\"}");
        }
        return sb.append("]}").toString();
    }

    @Test
    void acceptsExactIdsInOrder() {
        TranslationValidator.Parsed p = TranslationValidator.parse(items("r1", " 一 ", "r3", "三"), IDS, KO, Glossary.EMPTY);
        assertNull(p.error());
        assertEquals(List.of("一", "三"), p.ja());
    }

    @Test
    void rejectsMissingDuplicateUnknownOrderAndBlank() {
        assertTrue(TranslationValidator.parse(items("r1", "一"), IDS, KO, Glossary.EMPTY).error().contains("빠진 id [r3]"));
        assertTrue(TranslationValidator.parse(items("r1", "一", "r1", "一"), IDS, KO, Glossary.EMPTY).error().contains("중복 id [r1]"));
        assertTrue(TranslationValidator.parse(items("r1", "一", "r9", "九"), IDS, KO, Glossary.EMPTY).error().contains("요청에 없는 id [r9]"));
        assertTrue(TranslationValidator.parse(items("r3", "三", "r1", "一"), IDS, KO, Glossary.EMPTY).error().contains("순서"));
        assertTrue(TranslationValidator.parse(items("r1", "一", "r3", " "), IDS, KO, Glossary.EMPTY).error().contains("r3"));
        assertTrue(TranslationValidator.parse(items("r1", "一", "r3", "\u00a0\u3000"), IDS, KO, Glossary.EMPTY).error().contains("r3"));
        assertTrue(TranslationValidator.parse("[", IDS, KO, Glossary.EMPTY).error().contains("JSON"));
        assertTrue(TranslationValidator.parse("{\"items\":[{\"id\":1,\"ja\":\"一\"}]}", List.of("1"), List.of("하나"), Glossary.EMPTY).error()
                .contains("문자열"));
        assertTrue(TranslationValidator.parse("{\"items\":[{\"id\":\"r3\",\"id\":\"r1\",\"ja\":\"一\"},"
                + "{\"id\":\"r3\",\"ja\":\"三\"}]}", IDS, KO, Glossary.EMPTY).error().contains("JSON"));
        assertTrue(TranslationValidator.parse("{\"rows\":[]}", IDS, KO, Glossary.EMPTY).error().contains("items"));
        assertTrue(TranslationValidator.parse("{\"items\":[{\"id\":1,\"ja\":\"一\"},{\"id\":\"r3\",\"ja\":\"三\"}]}", IDS, KO, Glossary.EMPTY)
                .error() != null);
    }

    static TranslationValidator.Parsed one(String ko, String ja) {
        return TranslationValidator.parse(items("r1", ja), List.of("r1"), List.of(ko), Glossary.EMPTY);
    }

    @Test
    void rejectsOnlyTheBadRowAndKeepsTheRest() {
        TranslationValidator.Parsed p = TranslationValidator.parse(items("r1", "一", "r3", "셋"), IDS, KO, Glossary.EMPTY);
        assertTrue(p.error().contains("r3") && p.error().contains("한글"));
        assertFalse(p.error().contains("r1"));
        assertEquals("一", p.ja().get(0));
        assertNull(p.ja().get(1));
    }

    @Test
    void rejectsHangulLeftInTranslation() {
        assertNotNull(one("오늘 경기 좋았어요", "오늘 경기 좋았어요").error());
        assertNotNull(one("오늘 경기 좋았어요", "今日の경기は良かったです").error());
        // 번역 대신 원문을 인용한 해설문
        assertNotNull(one("오늘 경기 좋았어요", "（※原文「오늘」は文脈が不明なため訳せません）").error());
        assertNotNull(one("ㅋㅋㅋ", "ㅋㅋㅋ").error());
    }

    @Test
    void rejectsPunctuationOnlyTranslationOfText() {
        assertNotNull(one("그래서 그 라운드는 저희가 준비한 대로 했습니다", ".").error());
        assertNotNull(one("그래서 그 라운드는 저희가 준비한 대로 했습니다", "。").error());
        assertNotNull(one("그래서 그 라운드는 저희가 준비한 대로 했습니다", "…").error());
        assertNotNull(one("네", ".").error());
        // 짧아도 뜻 있는 원문을 말줄임표로 대신한 것
        assertNotNull(one("네", "…").error());
        assertNotNull(one("1대0", "…").error());
        assertNotNull(one("이겼어", "...").error());
        assertNotNull(one("GG", "‥").error());
    }

    @Test
    void keepsLegitimateTranslations() {
        // 원문이 기호·숫자·라틴뿐
        assertNull(one("...", "…").error());
        assertNull(one("?", "？").error());
        assertNull(one("GG", "GG").error());
        assertNull(one("3", "3").error());
        // 짧은 감탄사
        assertNull(one("아", "あ").error());
        assertNull(one("어?", "え？").error());
        assertNull(one("ㅋㅋ", "（笑）").error());
        // 짧은 머뭇거림의 말줄임표
        assertNull(one("어…", "…").error());
        assertNull(one("음...", "...").error());
        assertNull(one("어, 어, 어, 어…", "…").error());
        assertNull(one("으음", "……").error());
        // isLetterOrDigit 밖의 숫자 표기
        assertNull(one("1", "①").error());
        assertNull(one("IV", "Ⅳ").error());
        // 번역에 라틴·숫자·괄호·※가 정당하게 있음
        assertNull(one("VCT 결승에서 2대1로 이겼어요", "VCTの決勝で2対1で勝ちました").error());
        assertNull(one("저는(웃음) 괜찮아요", "私は（笑）大丈夫です").error());
        assertNull(one("주의 사항입니다", "※注意事項です").error());
        // 원문이 일본어인 행
        assertNull(one("ありがとうございます", "ありがとうございます").error());
    }

    @Test
    void glossaryHangulSpellingIsAllowedOnlyForMatchedTerms() {
        Glossary g = new Glossary(Glossary.CURRENT_VERSION, "t", "T",
                List.of(new Glossary.Term("별빛", "별빛", null), new Glossary.Term("달빛", "달빛", null)));
        assertNull(TranslationValidator.parse(items("r1", "チーム「별빛」です"), List.of("r1"), List.of("별빛 팀이에요"), g)
                .error());
        // 원문에 없는 용어 표기, 용어 밖 원문 복사는 그대로 거른다.
        assertNotNull(TranslationValidator.parse(items("r1", "チーム「달빛」です"), List.of("r1"), List.of("별빛 팀이에요"), g)
                .error());
        assertNotNull(TranslationValidator.parse(items("r1", "별빛 팀이에요"), List.of("r1"), List.of("별빛 팀이에요"), g)
                .error());
    }

    static TranslationValidator.Parsed withTerms(String ko, String ja, String... terms) {
        List<Glossary.Term> t = java.util.Arrays.stream(terms).map(x -> new Glossary.Term(x, x, null)).toList();
        return TranslationValidator.parse(items("r1", ja), List.of("r1"), List.of(ko),
                new Glossary(Glossary.CURRENT_VERSION, "t", "T", t));
    }

    @Test
    void glossarySpansDoNotDependOnOrderOrDeletion() {
        // 짧은 표기가 먼저 등록돼도 긴 표기 구간을 쓴다.
        assertNull(withTerms("별빛 팀이에요", "チーム「별빛」です", "별", "별빛").error());
        assertNull(withTerms("별빛 팀이에요", "チーム「별빛」です", "별빛", "별").error());
        // 지운 자리에 새로 생긴 표기는 예외가 아니다.
        assertNotNull(withTerms("별빛 달빛", "両チームは「달별빛빛」です", "별빛", "달빛").error());
        assertNotNull(withTerms("별빛 달빛 달별빛빛", "별빛 달빛 달별빛빛", "별빛", "달빛").error());
        assertNull(withTerms("별빛 달빛", "「별빛」と「달빛」です", "별빛", "달빛").error());
    }

    @Test
    void adjacentGlossarySpellingsAreAcceptedInAnyOrder() {
        String ko = "마법 탄막과 마법탄";
        String ja = "「마법탄막」と「마법탄」です";
        assertNull(withTerms(ko, ja, "마법", "탄막", "마법탄").error());
        assertNull(withTerms(ko, ja, "마법탄", "탄막", "마법").error());
        assertNotNull(withTerms(ko, "「마법탄막이」です", "마법", "탄막", "마법탄").error());
    }

    @Test
    void rejectsBracketedNoteInsteadOfTranslation() {
        assertTrue(one("오늘 경기 좋았어요", "（※前の行と同じ内容です）").error().contains("해설"));
        assertNotNull(one("오늘 경기 좋았어요", "今日の試合は良かったです。(※ 冗談です)").error());
        assertNotNull(one("오늘 경기 좋았어요", "［訳注：冗談です］").error());
        assertNotNull(one("오늘 경기 좋았어요", "（原文が途中で切れています）").error());
        // 괄호·※가 원문에도 있으면 옮긴 것일 수 있다.
        assertNull(one("오늘 경기(※ 연습 경기) 좋았어요", "今日の試合（※練習試合）は良かったです").error());
        assertNull(one("힘들었어요", "大変でした（笑）").error());
        assertNull(one("조심하세요", "（注意してください）").error());
    }

    @Test
    void trailingOneSyllableHesitationMayBecomeEllipsis() {
        assertNull(one("그…", "…").error());
        assertNull(one("저...", "……").error());
        assertNull(one("어, 그…", "…").error());
        // 말줄임표로 흐리지 않았거나, 한 글자 낱말이 아니거나, 뜻 있는 말이 섞였다.
        assertNotNull(one("저.", "…").error());
        assertNotNull(one("저그…", "…").error());
        assertNotNull(one("그저…", "…").error());
        assertNotNull(one("그… 이겼어요", "…").error());
    }

    static boolean shifted(List<String> ko, String... ja) {
        return TranslationValidator.shifted(ko, java.util.Arrays.asList(ja), new Glossary(Glossary.CURRENT_VERSION, "t", "T",
                List.of(new Glossary.Term("스파이크", "スパイク", null))));
    }

    @Test
    void lengthOffOnlyForExtremeMismatch() {
        assertTrue(TranslationValidator.lengthOff("네", "その時は私たちが準備した作戦がうまくいきました"));
        assertTrue(TranslationValidator.lengthOff("그때는 저희가 준비한 작전이 잘 통해서 이길 수 있었던 것 같아요", "はい"));
        assertFalse(TranslationValidator.lengthOff("고마워", "ありがとうございます"));
        assertFalse(TranslationValidator.lengthOff("제발", "どうかお願いいたします"));
        // 되풀이한 글자는 번역에서 줄어드는 것이 정상이다.
        assertFalse(TranslationValidator.lengthOff("ㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋㅋ", "（笑）"));
        assertFalse(TranslationValidator.lengthOff("어, 어, 어, 어, 어, 어, 어, 어, 어, 어…", "…"));
    }

    @Test
    void detectsTranslationsShiftedToNeighbourRows() {
        List<String> ko = List.of("오늘 경기는 저희가 준비한 대로 잘 풀렸어요", "네", "다음 경기도 열심히 준비하겠습니다", "감사합니다");
        assertFalse(shifted(ko, "今日の試合は私たちが準備した通りにうまくいきました", "はい", "次の試合も頑張って準備します", "ありがとうございます"));
        // 한 행씩 앞으로 밀림: 짧은 원문에 긴 번역이 온다.
        assertTrue(shifted(ko, "今日の試合は私たちが準備した通りにうまくいきました", "次の試合も一生懸命に準備しますので", "ありがとうございます", "はい"));

        // 옆 행과 원문 길이가 같아 비교할 수 없어도 길이가 크게 어긋난 행 하나로 의심한다.
        assertTrue(shifted(List.of("네", "네"), "その時は私たちが準備した作戦がうまくいきました", "はい"));

        // 길이가 비슷하면 용어·숫자·영문이 옆 행으로 갔는지로 안다. 전각 숫자와 대소문자는 같은 표기로 본다.
        List<String> marks = List.of("스파이크를 설치했어요", "2대1로 이겼습니다", "GG 치고 나왔습니다");
        assertFalse(shifted(marks, "スパイクを設置しました", "２対１で勝ちました", "ggを打って出てきました"));
        assertTrue(shifted(marks, "2対1で勝ちました", "GGを打って出ました", "ありがとうございました"));
        assertTrue(shifted(marks, "その時は設置しました", "スパイクを設置しました", "2対1で勝ちました"));
        // 10에 든 1은 1이 아니고, 번역이 용어를 빠뜨리기만 한 것은 밀림이 아니다.
        assertFalse(shifted(List.of("1세트는요", "10점이나요"), "第一セットは", "10点もですか"));
        assertFalse(shifted(marks, "それを設置しました", "２対１で勝ちました", "ggを打って出てきました"));
    }

    @Test
    void detectsRunOfRowsWhoseLengthsFitTheNextRow() {
        // 한 행만 보면 극단이 아니지만 이어서 보면 모두 다음 행 길이에 맞는다.
        List<String> ko = List.of("가나다라마바사아자차", "가나다", "가나다라마바사아자차카타", "가나다라", "가나다라마바사아자차카");
        assertFalse(shifted(ko, "あいうえおかきくけこさしす", "あいうえ", "あいうえおかきくけこさしすせそた", "あいうえお",
                "あいうえおかきくけこさしすせ"));
        assertTrue(shifted(ko, "あいうえ", "あいうえおかきくけこさしすせそた", "あいうえお", "あいうえおかきくけこさしすせ", "あい"));
        // 불량이라 뺀 행이 끼면 그 앞뒤를 이어 보지 않는다.
        assertFalse(shifted(ko, "あいうえ", null, "あいうえおかき", null, "あいうえおかきくけ"));
    }

    @Test
    void blankJaRejectsOnlyThatRow() {
        TranslationValidator.Parsed p = TranslationValidator.parse(items("r1", "一", "r3", " "), IDS, KO, Glossary.EMPTY);
        assertEquals("一", p.ja().get(0));
        assertNull(p.ja().get(1));
    }

    static Row row(String id, RowKind kind, String ko, String ja) {
        return new Row(id, kind, kind == RowKind.QUESTION_JA ? null : 1_000L, kind == RowKind.QUESTION_JA ? null : "S1",
                ko, ja, List.of(7), List.of(Flag.TEXT_UNSURE));
    }

    @Test
    void onlyKoreanRowsWithoutJaNeedTranslation() {
        assertTrue(TranslationValidator.needsTranslation(row("r1", RowKind.LINE, "가", null)));
        assertTrue(TranslationValidator.needsTranslation(row("r1", RowKind.QUESTION_KO, "가", null)));
        assertFalse(TranslationValidator.needsTranslation(row("r1", RowKind.QUESTION_JA, null, null)));
        assertFalse(TranslationValidator.needsTranslation(row("r1", RowKind.LINE, "가", "사람이 고침")));
        // 검수 화면에서 비운 셀은 빈 문자열로 저장된다.
        assertTrue(TranslationValidator.needsTranslation(row("r1", RowKind.LINE, "가", "")));
        assertTrue(TranslationValidator.needsTranslation(row("r1", RowKind.LINE, "가", " ")));
        assertTrue(TranslationValidator.needsTranslation(row("r1", RowKind.LINE, "가", "\u00a0")));
        assertFalse(TranslationValidator.needsTranslation(row("r1", RowKind.LINE, " ", null)));
    }

    @Test
    void applyChangesOnlyJaAndKeepsJapaneseQuestion() {
        List<Row> rows = List.of(row("r1", RowKind.QUESTION_JA, null, "質問です"), row("r2", RowKind.LINE, "답변", null));

        List<Row> out = TranslationValidator.apply(rows, Map.of("r2", "回答"));

        assertEquals(rows.get(0), out.get(0));
        Row r2 = rows.get(1);
        assertEquals(new Row(r2.id(), r2.kind(), r2.startMs(), r2.speakerId(), r2.ko(), "回答", r2.segIds(), r2.flags()),
                out.get(1));
        // 확실하지 않은 번역은 TEXT_UNSURE만 더하고 있던 플래그는 남긴다.
        Row s = new Row("r2", RowKind.LINE, 1_000L, "S1", "답변", null, List.of(7), List.of(Flag.SPEAKER_UNSURE));
        assertEquals(List.of(new Row("r2", RowKind.LINE, 1_000L, "S1", "답변", "回答", List.of(7),
                List.of(Flag.SPEAKER_UNSURE, Flag.TEXT_UNSURE))),
                TranslationValidator.apply(List.of(s), Map.of("r2", "回答"), java.util.Set.of("r2")));
        assertThrows(IllegalArgumentException.class, () -> TranslationValidator.apply(rows, Map.of("r1", "上書き")));
        assertThrows(IllegalArgumentException.class, () -> TranslationValidator.apply(rows, Map.of("r9", "九")));
    }
}
