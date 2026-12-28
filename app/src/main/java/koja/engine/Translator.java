package koja.engine;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.DoubleConsumer;
import koja.core.Glossary;
import koja.core.Project.Row;
import koja.core.Project.Speaker;
import koja.core.TranslationValidator;
import koja.engine.LlmClient.ContextLengthExceededException;
import koja.engine.LlmClient.Message;
import koja.engine.LlmClient.OutputTruncatedException;
import koja.engine.LlmClient.Request;

/**
 * 7단계 번역(D-080): 번역할 한국어 행을 이어진 것끼리 8행까지 묶어 앞 4행 문맥·용어집·화자와 함께 묻는다(poc/translate.py와 같은 크기).
 * 응답은 TranslationValidator로 검증하고, 틀리면 최신 오류를 덧붙여 한 번 더 묻고, 그래도 틀리면 행 하나씩 묻는다
 * (id는 맞고 일부 행 번역만 불량이면 그 행만, D-089). 그 답도 불량이면 앞 문맥을 빼고 마지막으로 한 번 더 묻는다(D-099).
 * 번역이 옆 행으로 밀린 것으로 의심되는 묶음은 바로 행 하나씩 묻고, 그래도 확실하지 않으면 번역을 두고 TEXT_UNSURE를 단다(D-109).
 * 그래도 못 받은 행은 ja를 비워 둔다(모르면 비움, 절대 규칙 2).
 */
public final class Translator {
    static final int BATCH = 8;
    static final int CONTEXT = 4;
    static final int TRIES = 2;
    static final int MAX_TOKENS = 2048;

    /** 실행 통계. 평가·로그용이다. */
    public record Stats(int batches, int firstTry, int retries, int fallbackBatches, int failedRows) {}

    /** rows는 입력 행에 ja만 채운 것(확실하지 않은 행은 TEXT_UNSURE도), translations는 이번에 채운 행 id → ja(행 순서). */
    public record Result(List<Row> rows, Map<String, String> translations, Stats stats) {}

    /** 묶음 하나를 끝낼 때마다 그때까지 번역한 전체 행을 받는다(D-108). 저장 실패·취소는 그대로 던져 번역을 멈춘다. */
    @FunctionalInterface
    public interface Checkpoint {
        void save(List<Row> rows) throws IOException, InterruptedException;
    }

    /** 묶음 답(batch 순서, 못 받은 행은 null). suspect면 밀린 것으로 의심되는 답이라 하나씩 물어 못 받을 때만 쓴다. */
    private record Answer(List<String> ja, boolean suspect) {}

    private Translator() {}

    public static Result run(LlmClient llm, List<Row> rows, List<Speaker> speakers, Glossary glossary,
            DoubleConsumer progress) throws IOException, InterruptedException {
        return run(llm, rows, speakers, glossary, progress, r -> {});
    }

    /** 마지막 묶음 뒤에는 checkpoint를 부르지 않는다. 호출자가 결과를 완료 표시와 함께 저장한다. */
    public static Result run(LlmClient llm, List<Row> rows, List<Speaker> speakers, Glossary glossary,
            DoubleConsumer progress, Checkpoint checkpoint) throws IOException, InterruptedException {
        List<List<Integer>> batches = batches(rows);
        int total = batches.stream().mapToInt(List::size).sum();
        // 다음 묶음의 문맥에 앞 묶음 번역이 보이도록 진행하면서 고친다.
        List<Row> working = new ArrayList<>(rows);
        Map<String, String> done = new LinkedHashMap<>();
        int[] st = new int[5];
        int finished = 0;
        for (List<Integer> batch : batches) {
            if (Thread.interrupted()) {
                throw new InterruptedException("취소");
            }
            progress.accept((double) finished / total);
            st[0]++;
            int filled = done.size();
            Answer answer;
            try {
                answer = ask(llm, working, batch, speakers, glossary, CONTEXT, st);
            } catch (ContextLengthExceededException | OutputTruncatedException e) {
                answer = new Answer(Collections.nCopies(batch.size(), null), false);
            }
            // 번역 불량으로 막힌 행만 하나씩 묻고, 같은 묶음에서 검증을 통과한 번역은 그대로 쓴다. 밀림이 의심되면 모두 하나씩 묻는다.
            boolean fallback = false;
            for (int k = 0; k < batch.size(); k++) {
                int i = batch.get(k);
                String ko = working.get(i).ko();
                String t = answer.ja().get(k);
                boolean unsure = answer.suspect() || t != null && TranslationValidator.lengthOff(ko, t);
                if (t == null || unsure) {
                    fallback = true;
                    String one = askOne(llm, working, i, speakers, glossary, batch.size() == 1);
                    if (one != null) {
                        t = one;
                        unsure = TranslationValidator.lengthOff(ko, one);
                    }
                }
                if (t == null) {
                    st[4]++;
                } else {
                    fill(working, done, i, t, unsure);
                }
            }
            if (fallback) {
                st[3]++;
            }
            finished += batch.size();
            if (finished < total && done.size() > filled) {
                checkpoint.save(List.copyOf(working));
            }
        }
        progress.accept(1);
        return new Result(List.copyOf(working), Collections.unmodifiableMap(done),
                new Stats(st[0], st[1], st[2], st[3], st[4]));
    }

    private static void fill(List<Row> working, Map<String, String> done, int i, String ja, boolean unsure) {
        Row r = working.get(i);
        done.put(r.id(), ja);
        working.set(i, TranslationValidator.apply(List.of(r), Map.of(r.id(), ja), unsure ? Set.of(r.id()) : Set.of())
                .getFirst());
    }

    /**
     * 번역할 행 인덱스를 최대 BATCH개씩 묶는다. 사이에 번역하지 않는 행(일본어 질문 등)이 끼면 묶음을 끊어,
     * 그 행이 다음 묶음의 직전 문맥으로 보이게 한다.
     */
    static List<List<Integer>> batches(List<Row> rows) {
        List<List<Integer>> out = new ArrayList<>();
        List<Integer> cur = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            if (!TranslationValidator.needsTranslation(rows.get(i))) {
                continue;
            }
            if (!cur.isEmpty() && (cur.size() == BATCH || cur.getLast() != i - 1)) {
                out.add(cur);
                cur = new ArrayList<>();
            }
            cur.add(i);
        }
        if (!cur.isEmpty()) {
            out.add(cur);
        }
        return out;
    }

    /**
     * 행 하나를 한 번 묻는다. 컨텍스트를 넘거나 응답이 잘리거나(긴 문맥이 출력 자리를 먹은 경우, D-067) 번역이 불량이거나(D-099) 길이가
     * 원문과 크게 어긋나면(D-109) 원문은 그대로 두고 앞 문맥만 빼서 한 번 더 묻는다. 온도 0이라 같은 문맥을 다시 보내면 같은 실패가
     * 되풀이되기 쉽다. contextFailed면 문맥을 넣은 같은 요청이 이미 실패한 것(한 행짜리 묶음)이라 바로 문맥 없이 묻는다.
     * 못 받으면 null. 길이가 어긋난 답도 다른 답이 없으면 돌려준다.
     */
    private static String askOne(LlmClient llm, List<Row> rows, int i, List<Speaker> speakers, Glossary glossary,
            boolean contextFailed) throws IOException, InterruptedException {
        String withContext = null;
        if (!contextFailed) {
            try {
                withContext = ask(llm, rows, List.of(i), speakers, glossary, CONTEXT, null).ja().getFirst();
                if (withContext != null && !TranslationValidator.lengthOff(rows.get(i).ko(), withContext)) {
                    return withContext;
                }
            } catch (ContextLengthExceededException | OutputTruncatedException e) {
                // 아래에서 문맥을 빼고 다시 묻는다.
            }
        }
        // 첫 행은 앞 문맥이 없어 문맥을 빼도 같은 요청이다.
        if (i == 0) {
            return withContext;
        }
        try {
            String plain = ask(llm, rows, List.of(i), speakers, glossary, 0, null).ja().getFirst();
            return plain == null ? withContext : plain;
        } catch (ContextLengthExceededException | OutputTruncatedException e) {
            return withContext;
        }
    }

    /**
     * 번역(batch 순서). 끝까지 검증을 통과하지 못한 행은 null이다. id·순서가 맞은 응답에서 통과한 행은 다음 시도가 깨져도(id 오류·출력 잘림·
     * 재시도 문구로 인한 컨텍스트 초과) 남긴다(D-089). 첫 요청의 컨텍스트 초과는 같은 요청을 다시 보내지 않고 그대로 던진다(D-067).
     * 출력 잘림은 여러 행 묶음이면 검증 실패로 다시 묻고, 한 행이면 던진다.
     * 밀린 것으로 의심되는 응답은 묶음째 다시 묻지 않는다. 다시 받은 답이 일부만 밀리면 검출하지 못할 수 있다(D-109).
     * 재시도에서 의심되면 앞 응답에서 통과한 행도 의심한다.
     * st가 null이면 행 하나씩 묻는 대체 경로라 한 번만 묻고 통계를 세지 않는다.
     */
    private static Answer ask(LlmClient llm, List<Row> rows, List<Integer> batch, List<Speaker> speakers,
            Glossary glossary, int context, int[] st) throws IOException, InterruptedException {
        List<String> ids = TranslationPrompts.ids(rows, batch);
        String schema = TranslationPrompts.schema(ids);
        List<Message> base = TranslationPrompts.messages(rows, batch, speakers, glossary, context);
        List<Message> messages = base;
        List<String> ko = batch.stream().map(i -> rows.get(i).ko()).toList();
        int tries = st == null ? 1 : TRIES;
        String[] passed = new String[ids.size()];
        for (int attempt = 0; attempt < tries; attempt++) {
            String error;
            try {
                TranslationValidator.Parsed p = TranslationValidator.parse(
                        llm.complete(Request.withSchema(messages, schema, MAX_TOKENS)).content(), ids, ko, glossary);
                if (batch.size() > 1 && p.ja() != null && TranslationValidator.shifted(ko, p.ja(), glossary)) {
                    // 앞 응답에서 통과한 행도 같은 묶음 답이라 함께 의심한다. 그때는 옆 행이 불량이라 밀림이 안 보였을 수 있다.
                    for (int k = 0; k < passed.length; k++) {
                        if (passed[k] == null) {
                            passed[k] = p.ja().get(k);
                        }
                    }
                    return new Answer(Arrays.asList(passed), true);
                }
                if (p.error() == null) {
                    if (st != null && attempt == 0) {
                        st[1]++;
                    }
                    return new Answer(p.ja(), false);
                }
                if (p.ja() != null) {
                    for (int k = 0; k < passed.length; k++) {
                        if (p.ja().get(k) != null) {
                            passed[k] = p.ja().get(k);
                        }
                    }
                }
                error = p.error();
            } catch (OutputTruncatedException e) {
                // 한 행 요청이 잘리면 앞 문맥이 출력 자리를 먹은 것이라 같은 요청을 다시 보내지 않고 askOne이 문맥을 빼고 묻게 넘긴다.
                if (batch.size() == 1) {
                    throw e;
                }
                error = "出力が長さ制限で切れました。";
            } catch (ContextLengthExceededException e) {
                // 재시도 문구를 붙여 넘친 것이면 앞 응답에서 통과한 행을 살리고 나머지만 하나씩 묻게 한다.
                if (Arrays.stream(passed).allMatch(Objects::isNull)) {
                    throw e;
                }
                break;
            }
            if (st != null && attempt < tries - 1) {
                st[2]++;
            }
            List<Message> retry = new ArrayList<>(base);
            retry.add(TranslationPrompts.retry(error, ids));
            messages = retry;
        }
        // 두 응답에서 통과한 행을 합쳐야 보이는 밀림도 있다.
        List<String> joined = Arrays.asList(passed);
        return new Answer(joined, batch.size() > 1 && TranslationValidator.shifted(ko, joined, glossary));
    }
}
