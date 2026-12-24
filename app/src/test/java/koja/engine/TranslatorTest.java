package koja.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Function;
import koja.core.Glossary;
import koja.core.Project.Flag;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import koja.core.Project.Speaker;
import koja.engine.LlmClient.ContextLengthExceededException;
import koja.engine.LlmClient.OutputTruncatedException;
import koja.engine.LlmClient.Request;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class TranslatorTest {
    static final JsonMapper JSON = JsonMapper.builder().build();

    /** 스키마의 id enum을 보고 답한다. */
    static class FakeLlm implements LlmClient {
        final List<Request> requests = new ArrayList<>();
        Function<List<String>, String> reply = TranslatorTest::reply;

        public String name() { return "fake-mt"; }

        public Response complete(Request request) throws IOException {
            requests.add(request);
            return new Response(reply.apply(ids(request)), null, "stop");
        }

        public void close() {}
    }

    static List<String> ids(Request request) {
        List<String> ids = new ArrayList<>();
        JsonNode schema = JSON.readTree(request.jsonSchema());
        schema.path("properties").path("items").path("items").path("properties").path("id").path("enum")
                .forEach(n -> ids.add(n.asString()));
        return ids;
    }

    static String reply(List<String> ids) {
        StringBuilder sb = new StringBuilder("{\"items\":[");
        for (int i = 0; i < ids.size(); i++) {
            sb.append(i == 0 ? "" : ",").append("{\"id\":\"").append(ids.get(i)).append("\",\"ja\":\"訳")
                    .append(ids.get(i)).append("\"}");
        }
        return sb.append("]}").toString();
    }

    static String user(Request r) {
        return r.messages().get(1).content();
    }

    static Row line(int n) {
        return new Row("r" + n, RowKind.LINE, n * 1_000L, "S1", "발언" + n, null, List.of(n), List.of());
    }

    static List<Row> lines(int n) {
        List<Row> rows = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            rows.add(line(i));
        }
        return rows;
    }

    static final List<Speaker> SPEAKERS = List.of(new Speaker("S1", "선수A", true));

    @Test
    void translatesInBatchesWithPreviousContext() throws Exception {
        FakeLlm llm = new FakeLlm();
        List<Double> progress = new ArrayList<>();

        Translator.Result r = Translator.run(llm, lines(10), SPEAKERS, Glossary.EMPTY, progress::add);

        assertEquals(2, llm.requests.size());
        assertEquals(8, ids(llm.requests.get(0)).size());
        assertEquals(List.of("r9", "r10"), ids(llm.requests.get(1)));
        String second = user(llm.requests.get(1));
        // 앞 4행이 번역과 함께 문맥으로 간다. 그보다 앞 행은 안 간다.
        assertTrue(second.contains("[r8] (선수A) 발언8\n→ 訳r8"));
        assertTrue(second.contains("[r5]"));
        assertFalse(second.contains("[r4]"));
        assertEquals("訳r10", r.rows().get(9).ja());
        assertEquals(10, r.translations().size());
        assertEquals(new Translator.Stats(2, 2, 0, 0, 0), r.stats());
        assertEquals(1.0, progress.getLast());
    }

    @Test
    void keepsJapaneseQuestionAndUsesItAsContext() throws Exception {
        Row q = new Row("q1", RowKind.QUESTION_JA, null, null, null, "質問です", List.of(3), List.of());
        Row edited = new Row("r4", RowKind.LINE, 4_000L, "S2", "고친 행", "人が直した訳", List.of(4), List.of());
        List<Row> rows = List.of(line(1), line(2), q, line(5), edited, line(6));
        FakeLlm llm = new FakeLlm();

        Translator.Result r = Translator.run(llm, rows, SPEAKERS, Glossary.EMPTY, f -> {});

        // 질문 행에서 묶음이 끊긴다. 사람이 고친 ja와 일본어 질문은 다시 묻지 않는다.
        assertEquals(List.of(List.of("r1", "r2"), List.of("r5"), List.of("r6")),
                llm.requests.stream().map(TranslatorTest::ids).toList());
        assertTrue(user(llm.requests.get(1)).contains("[q1] (質問) 質問です"));
        // 미확정 화자는 이름 대신 id로 보인다.
        assertTrue(user(llm.requests.get(2)).contains("[r4] (S2) 고친 행\n→ 人が直した訳"));
        assertEquals(q, r.rows().get(2));
        assertEquals(edited, r.rows().get(4));
        for (int i : new int[] { 0, 1, 3, 5 }) {
            Row in = rows.get(i);
            Row out = r.rows().get(i);
            assertEquals(new Row(in.id(), in.kind(), in.startMs(), in.speakerId(), in.ko(), "訳" + in.id(), in.segIds(),
                    in.flags()), out);
        }
    }

    @Test
    void retriesWithErrorThenFallsBackToSingleRows() throws Exception {
        FakeLlm llm = new FakeLlm();
        // 묶음은 계속 한 행을 빠뜨린다. 하나씩 물으면 r2만 계속 빈 번역.
        llm.reply = ids -> ids.size() > 1 ? reply(ids.subList(0, 1))
                : ids.equals(List.of("r2")) ? "{\"items\":[{\"id\":\"r2\",\"ja\":\"\"}]}" : reply(ids);
        List<Row> rows = new ArrayList<>(lines(3));
        rows.set(1, new Row("r2", RowKind.QUESTION_KO, 2_000L, null, "질문", null, List.of(2), List.of(Flag.SPEAKER_UNSURE)));

        Translator.Result r = Translator.run(llm, rows, SPEAKERS, Glossary.EMPTY, f -> {});

        // 묶음 2번 + 하나씩 3번 + 불량인 r2만 문맥 없이 1번.
        assertEquals(2 + 3 + 1, llm.requests.size());
        String retry = llm.requests.get(1).messages().getLast().content();
        assertTrue(retry.contains("빠진 id [r2, r3]"));
        assertEquals(new Translator.Stats(1, 0, 1, 1, 1), r.stats());
        assertEquals("訳r1", r.rows().get(0).ja());
        assertNull(r.rows().get(1).ja());
        assertEquals("訳r3", r.rows().get(2).ja());
        assertFalse(r.translations().containsKey("r2"));
    }

    @Test
    void badRowInBatchIsAskedAloneAndOthersAreKept() throws Exception {
        FakeLlm llm = new FakeLlm();
        // 묶음에서는 r2에 한글이 남고 r3은 마침표뿐. 하나씩 물으면 r2는 고쳐지고 r3은 여전히 마침표뿐.
        llm.reply = ids -> ids.size() > 1
                ? reply(ids).replace("訳r2", "訳한글").replace("訳r3", "。")
                : reply(ids).replace("訳r3", ".");

        Translator.Result r = Translator.run(llm, lines(4), SPEAKERS, Glossary.EMPTY, f -> {});

        // 묶음 2회 + r2·r3만 하나씩, 끝까지 불량인 r3은 문맥 없이 한 번 더. 통과한 r1·r4는 다시 묻지 않는다.
        assertEquals(List.of(List.of("r1", "r2", "r3", "r4"), List.of("r1", "r2", "r3", "r4"), List.of("r2"),
                List.of("r3"), List.of("r3")), llm.requests.stream().map(TranslatorTest::ids).toList());
        String retry = llm.requests.get(1).messages().getLast().content();
        assertTrue(retry.contains("r2") && retry.contains("한글") && retry.contains("r3"));
        assertEquals(new Translator.Stats(1, 0, 1, 1, 1), r.stats());
        assertEquals("訳r1", r.rows().get(0).ja());
        assertEquals("訳r2", r.rows().get(1).ja());
        assertNull(r.rows().get(2).ja());
        assertEquals("訳r4", r.rows().get(3).ja());
        assertFalse(r.translations().containsKey("r3"));
    }

    @Test
    void badSingleRowIsAskedAgainWithoutContext() throws Exception {
        // 앞 문맥이 있으면 r2를 한글로 돌려주고, 문맥이 없으면 번역한다.
        FakeLlm llm = new FakeLlm() {
            @Override
            public Response complete(Request request) throws IOException {
                Response r = super.complete(request);
                return ids(request).size() > 1 || user(request).contains("直前の文脈")
                        ? new Response(r.content().replace("訳r2", "발언2"), null, "stop") : r;
            }
        };

        Translator.Result r = Translator.run(llm, lines(2), SPEAKERS, Glossary.EMPTY, f -> {});

        // 묶음 2번 → r2 문맥 포함 → r2 문맥 없이.
        assertEquals(List.of(List.of("r1", "r2"), List.of("r1", "r2"), List.of("r2"), List.of("r2")),
                llm.requests.stream().map(TranslatorTest::ids).toList());
        assertTrue(user(llm.requests.get(2)).contains("直前の文脈"));
        assertFalse(user(llm.requests.getLast()).contains("直前の文脈"));
        assertEquals("訳r2", r.rows().get(1).ja());
        assertEquals(new Translator.Stats(1, 0, 1, 1, 0), r.stats());
    }

    @Test
    void badOneRowBatchGoesStraightToNoContext() throws Exception {
        List<Row> rows = new ArrayList<>(lines(3));
        rows.set(1, new Row("q1", RowKind.QUESTION_JA, null, null, null, "質問", List.of(2), List.of()));
        FakeLlm llm = new FakeLlm() {
            @Override
            public Response complete(Request request) throws IOException {
                Response r = super.complete(request);
                return user(request).contains("直前の文脈")
                        ? new Response(r.content().replace("訳r3", "발언3"), null, "stop") : r;
            }
        };

        Translator.Result r = Translator.run(llm, rows, SPEAKERS, Glossary.EMPTY, f -> {});

        // r3 묶음(한 행)은 재시도까지 문맥과 함께 물었으므로 세 번째는 바로 문맥 없이 묻는다.
        assertEquals(List.of("r1", "r3", "r3", "r3"), llm.requests.stream().map(q -> ids(q).getFirst()).toList());
        assertTrue(user(llm.requests.get(2)).contains("直前の文脈"));
        assertFalse(user(llm.requests.get(3)).contains("直前の文脈"));
        assertEquals("訳r3", r.rows().get(2).ja());
        assertEquals(new Translator.Stats(2, 1, 1, 1, 0), r.stats());
    }

    @Test
    void passedRowsSurviveBrokenRetry() throws Exception {
        List<Callable<String>> broken = List.of(
                () -> reply(List.of("r1")),
                () -> "{\"items\":[{\"id\":\"r1\",\"ja\":\"\"},{\"id\":\"r2\",\"ja\":\"\"}]}",
                () -> { throw new OutputTruncatedException("잘림", "", null); },
                () -> { throw new ContextLengthExceededException("넘침", 9000, 8192); });
        for (Callable<String> second : broken) {
            // 첫 묶음 응답은 r2만 불량, 두 번째 묶음 응답은 깨짐. 하나씩 물으면 r1은 마침표뿐, r2는 정상.
            FakeLlm llm = new FakeLlm() {
                @Override
                public Response complete(Request request) throws IOException {
                    List<String> ids = ids(request);
                    if (ids.size() == 1 || requests.isEmpty()) {
                        String c = super.complete(request).content();
                        return new Response(ids.size() == 1 ? c.replace("訳r1", ".") : c.replace("訳r2", "한글"), null,
                                "stop");
                    }
                    requests.add(request);
                    try {
                        return new Response(second.call(), null, "stop");
                    } catch (IOException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
            };

            Translator.Result r = Translator.run(llm, lines(2), SPEAKERS, Glossary.EMPTY, f -> {});

            // r1은 첫 응답의 번역을 그대로 쓰고 다시 묻지 않는다. r2만 하나씩 묻는다.
            assertEquals(List.of(List.of("r1", "r2"), List.of("r1", "r2"), List.of("r2")),
                    llm.requests.stream().map(TranslatorTest::ids).toList());
            assertEquals("訳r1", r.rows().get(0).ja());
            assertEquals("訳r2", r.rows().get(1).ja());
        }
    }

    @Test
    void contextOverflowGoesStraightToSingleRows() throws Exception {
        FakeLlm llm = new FakeLlm() {
            @Override
            public Response complete(Request request) throws IOException {
                if (ids(request).size() > 1) {
                    requests.add(request);
                    throw new ContextLengthExceededException("넘침", 9000, 8192);
                }
                return super.complete(request);
            }
        };

        Translator.Result r = Translator.run(llm, lines(2), SPEAKERS, Glossary.EMPTY, f -> {});

        assertEquals(3, llm.requests.size());
        assertEquals(new Translator.Stats(1, 0, 0, 1, 0), r.stats());
        assertEquals("訳r2", r.rows().get(1).ja());
    }

    @Test
    void singleRowOverflowRetriesOnceWithoutContext() throws Exception {
        List<Row> rows = new ArrayList<>(lines(3));
        rows.set(1, new Row("q1", RowKind.QUESTION_JA, null, null, null, "長い質問", List.of(2), List.of()));
        FakeLlm llm = new FakeLlm() {
            @Override
            public Response complete(Request request) throws IOException {
                if (user(request).contains("直前の文脈")) {
                    requests.add(request);
                    throw new ContextLengthExceededException("넘침", 9000, 8192);
                }
                return super.complete(request);
            }
        };

        Translator.Result r = Translator.run(llm, rows, SPEAKERS, Glossary.EMPTY, f -> {});

        // r3 묶음(한 행)이 넘치면 같은 요청을 다시 보내지 않고 문맥 없이 한 번만 더 묻는다.
        assertEquals(List.of("r1", "r3", "r3"), llm.requests.stream().map(q -> ids(q).getFirst()).toList());
        assertFalse(user(llm.requests.get(2)).contains("直前の文脈"));
        assertEquals("訳r3", r.rows().get(2).ja());
        assertEquals(new Translator.Stats(2, 1, 0, 1, 0), r.stats());
    }

    @Test
    void truncatedSingleRowRetriesWithoutContext() throws Exception {
        FakeLlm llm = new FakeLlm() {
            @Override
            public Response complete(Request request) throws IOException {
                if (ids(request).size() > 1 || user(request).contains("直前の文脈")) {
                    requests.add(request);
                    throw new OutputTruncatedException("잘림", "", null);
                }
                return super.complete(request);
            }
        };

        Translator.Result r = Translator.run(llm, lines(2), SPEAKERS, Glossary.EMPTY, f -> {});

        // 묶음 2번(재시도 포함) → r1(문맥 없음) → r2 문맥 포함 잘림 → r2 문맥 없이.
        assertEquals(5, llm.requests.size());
        assertEquals("訳r2", r.rows().get(1).ja());
        assertEquals(new Translator.Stats(1, 0, 1, 1, 0), r.stats());
    }

    @Test
    void truncatedOneRowBatchGoesStraightToNoContext() throws Exception {
        List<Row> rows = new ArrayList<>(lines(3));
        rows.set(1, new Row("q1", RowKind.QUESTION_JA, null, null, null, "長い質問", List.of(2), List.of()));
        FakeLlm llm = new FakeLlm() {
            @Override
            public Response complete(Request request) throws IOException {
                if (user(request).contains("直前の文脈")) {
                    requests.add(request);
                    throw new OutputTruncatedException("잘림", "", null);
                }
                return super.complete(request);
            }
        };

        Translator.Result r = Translator.run(llm, rows, SPEAKERS, Glossary.EMPTY, f -> {});

        assertEquals(List.of("r1", "r3", "r3"), llm.requests.stream().map(q -> ids(q).getFirst()).toList());
        assertEquals("訳r3", r.rows().get(2).ja());
    }

    @Test
    void firstRowOverflowIsNotResent() throws Exception {
        FakeLlm llm = new FakeLlm() {
            @Override
            public Response complete(Request request) throws IOException {
                requests.add(request);
                throw new ContextLengthExceededException("넘침", 9000, 8192);
            }
        };

        Translator.Result r = Translator.run(llm, lines(1), SPEAKERS, Glossary.EMPTY, f -> {});

        assertEquals(1, llm.requests.size());
        assertNull(r.rows().getFirst().ja());
        assertEquals(new Translator.Stats(1, 0, 0, 1, 1), r.stats());
    }

    @Test
    void putsOnlyMatchingGlossaryTermsInPrompt() throws Exception {
        Glossary g = new Glossary(1, "game", "게임B", List.of(new Glossary.Term("발언1", "発言いち", null),
                new Glossary.Term("없는말", "ない", null)));
        FakeLlm llm = new FakeLlm();

        Translator.run(llm, lines(1), SPEAKERS, g, f -> {});

        String user = user(llm.requests.getFirst());
        assertTrue(user.contains("발언1 → 発言いち"));
        assertFalse(user.contains("없는말"));
        assertTrue(llm.requests.getFirst().messages().getFirst().content().contains("(게임B)"));
    }

    static Row line(int n, String ko) {
        return new Row("r" + n, RowKind.LINE, n * 1_000L, "S1", ko, null, List.of(n), List.of());
    }

    static final String LONG_JA = "その時は私たちが準備した作戦がうまくいきました";

    @Test
    void shiftedBatchIsAskedRowByRow() throws Exception {
        List<Row> rows = List.of(line(1, "오늘 경기 좋았어요"), line(2, "네"), line(3, "그때는 저희가 준비한 작전이 잘 통했습니다"));
        FakeLlm llm = new FakeLlm();
        // 묶음에서는 r3의 번역이 r2로 밀린다. 하나씩 물으면 제 번역이 온다.
        llm.reply = ids -> ids.size() > 1
                ? reply(ids).replace("訳r1", "今日の試合は良かったです").replace("訳r2", LONG_JA).replace("訳r3", "ありがとうございます")
                : reply(ids).replace("訳r1", "今日の試合は良かったです").replace("訳r2", "はい").replace("訳r3", LONG_JA);

        Translator.Result r = Translator.run(llm, rows, SPEAKERS, Glossary.EMPTY, f -> {});

        // 묶음째 다시 묻지 않고, 멀쩡해 보이는 r1까지 하나씩 묻는다.
        assertEquals(List.of(List.of("r1", "r2", "r3"), List.of("r1"), List.of("r2"), List.of("r3")),
                llm.requests.stream().map(TranslatorTest::ids).toList());
        assertEquals(List.of("今日の試合は良かったです", "はい", LONG_JA), r.rows().stream().map(Row::ja).toList());
        assertTrue(r.rows().stream().allMatch(row -> row.flags().isEmpty()));
        assertEquals(new Translator.Stats(1, 0, 0, 1, 0), r.stats());
    }

    @Test
    void doubtfulTranslationIsKeptWithFlagWhenNothingBetterComes() throws Exception {
        List<Row> rows = List.of(line(1, "오늘 경기 좋았어요"), line(2, "네"), line(3, "그때는 저희가 준비한 작전이 잘 통했습니다"));
        FakeLlm llm = new FakeLlm();
        // r2는 하나씩 물어도 길이가 어긋나고, r3은 하나씩 물으면 원문을 그대로 돌려준다.
        llm.reply = ids -> ids.size() > 1
                ? reply(ids).replace("訳r1", "今日の試合は良かったです").replace("訳r2", LONG_JA).replace("訳r3", "ありがとうございます")
                : reply(ids).replace("訳r1", "今日の試合は良かったです").replace("訳r2", LONG_JA + "。").replace("訳r3", "그때는");

        Translator.Result r = Translator.run(llm, rows, SPEAKERS, Glossary.EMPTY, f -> {});

        assertEquals(List.of("今日の試合は良かったです", LONG_JA + "。", "ありがとうございます"),
                r.rows().stream().map(Row::ja).toList());
        assertEquals(List.of(List.of(), List.of(Flag.TEXT_UNSURE), List.of(Flag.TEXT_UNSURE)),
                r.rows().stream().map(Row::flags).toList());
        for (int i = 0; i < rows.size(); i++) {
            Row in = rows.get(i);
            Row out = r.rows().get(i);
            assertEquals(new Row(in.id(), in.kind(), in.startMs(), in.speakerId(), in.ko(), out.ja(), in.segIds(), out.flags()),
                    out);
        }
        assertEquals(0, r.stats().failedRows());
    }

    /** 두 행 묶음의 첫 응답, 다시 물은 응답, 하나씩 물은 응답을 정해 준다. 답은 r1, r2 순서다. */
    static FakeLlm arrivals(List<String> first, List<String> second, List<String> alone) {
        FakeLlm llm = new FakeLlm();
        llm.reply = ids -> {
            List<String> ja = ids.size() == 1 ? alone : llm.requests.size() == 1 ? first : second;
            return reply(ids).replace("訳r1", ja.get(0)).replace("訳r2", ja.get(1));
        };
        return llm;
    }

    static final List<Row> ARRIVALS = List.of(line(1, "1번이 도착했습니다"), line(2, "2번이 도착했습니다"));

    @Test
    void shiftFoundOnRetryAlsoDoubtsRowsKeptFromFirstAnswer() throws Exception {
        // 첫 응답은 r2가 비어 밀림이 보이지 않고, 다시 물은 응답에서 보인다. r1은 하나씩 물어도 답을 못 받는다.
        FakeLlm llm = arrivals(List.of("2番が到着", ""), List.of("2番が到着", "1番が到着"), List.of(".", "2番が到着しました"));

        Translator.Result r = Translator.run(llm, ARRIVALS, SPEAKERS, Glossary.EMPTY, f -> {});

        assertEquals(List.of(List.of("r1", "r2"), List.of("r1", "r2"), List.of("r1"), List.of("r2")),
                llm.requests.stream().map(TranslatorTest::ids).toList());
        assertEquals(List.of("2番が到着", "2番が到着しました"), r.rows().stream().map(Row::ja).toList());
        assertEquals(List.of(List.of(Flag.TEXT_UNSURE), List.of()), r.rows().stream().map(Row::flags).toList());
    }

    @Test
    void shiftVisibleOnlyAfterJoiningTwoAnswersIsAskedRowByRow() throws Exception {
        // 두 응답 모두 한 행씩 비어 따로 보면 밀림이 보이지 않는다.
        FakeLlm llm = arrivals(List.of("2番が到着", ""), List.of("", "1番が到着"), List.of("1番が到着", "2番が到着"));

        Translator.Result r = Translator.run(llm, ARRIVALS, SPEAKERS, Glossary.EMPTY, f -> {});

        assertEquals(List.of("1番が到着", "2番が到着"), r.rows().stream().map(Row::ja).toList());
        assertTrue(r.rows().stream().allMatch(row -> row.flags().isEmpty()));
    }

    @Test
    void oversizedAnswerToOneRowBatchIsAskedWithoutContext() throws Exception {
        List<Row> rows = List.of(line(1, "오늘 경기 좋았어요"),
                new Row("q1", RowKind.QUESTION_JA, null, null, null, "質問", List.of(2), List.of()), line(3, "네"));
        FakeLlm llm = new FakeLlm() {
            @Override
            public Response complete(Request request) throws IOException {
                Response r = super.complete(request);
                return new Response(r.content().replace("訳r1", "今日の試合は良かったです")
                        .replace("訳r3", user(request).contains("直前の文脈") ? LONG_JA : "はい"), null, "stop");
            }
        };

        Translator.Result r = Translator.run(llm, rows, SPEAKERS, Glossary.EMPTY, f -> {});

        assertEquals(List.of("r1", "r3", "r3"), llm.requests.stream().map(q -> ids(q).getFirst()).toList());
        assertEquals("はい", r.rows().get(2).ja());
        assertEquals(List.of(), r.rows().get(2).flags());
    }

    @Test
    void checkpointGetsRowsAfterEachBatchButTheLast() throws Exception {
        FakeLlm llm = new FakeLlm();
        // 둘째 묶음(r9~r16)은 끝까지 불량이라 저장할 것이 없다.
        llm.reply = ids -> Integer.parseInt(ids.getFirst().substring(1)) >= 9 && Integer.parseInt(ids.getFirst().substring(1)) <= 16
                ? reply(ids).replace("訳", "한글") : reply(ids);
        List<List<String>> saved = new ArrayList<>();

        Translator.Result r = Translator.run(llm, lines(26), SPEAKERS, Glossary.EMPTY, f -> {},
                rows -> saved.add(rows.stream().filter(x -> x.ja() != null).map(Row::id).toList()));

        assertEquals(List.of(8, 16), saved.stream().map(List::size).toList());
        assertEquals("r24", saved.getLast().getLast());
        assertEquals(18, r.translations().size());
        assertEquals(8, r.stats().failedRows());
    }

    @Test
    void blankedContextRowIsShownAsUntranslated() throws Exception {
        Row blanked = new Row("r1", RowKind.LINE, 1_000L, "S1", " ", " ", List.of(1), List.of());
        FakeLlm llm = new FakeLlm();

        Translator.run(llm, List.of(blanked, line(2)), SPEAKERS, Glossary.EMPTY, f -> {});

        assertTrue(user(llm.requests.getFirst()).contains("→ (未翻訳)"));
    }

    @Test
    void nothingToTranslateMakesNoRequest() throws Exception {
        FakeLlm llm = new FakeLlm();
        List<Row> rows = List.of(new Row("q1", RowKind.QUESTION_JA, null, null, null, "質問", List.of(1), List.of()));

        Translator.Result r = Translator.run(llm, rows, SPEAKERS, Glossary.EMPTY, f -> {});

        assertEquals(0, llm.requests.size());
        assertEquals(rows, r.rows());
    }
}
