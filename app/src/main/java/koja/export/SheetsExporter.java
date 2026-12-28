package koja.export;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import koja.core.Project;
import koja.runtime.ModelStore.CancelToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;

/**
 * 새 Google 시트를 만들고 내용을 한 번에 쓴다(D-091). 실패·취소하면 이번에 만든 시트를 지운다.
 * 만들기는 멱등이 아니라 자동으로 다시 시도하지 않는다. 토큰·요청 본문은 오류 문구에 넣지 않는다.
 */
public final class SheetsExporter {
    public static final String CREATING = "시트 만들기";
    public static final String WRITING = "내용 쓰기";

    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(180);
    /** 폴더에 만들 권한이 없다는 403 사유(추정). API 비활성·할당량 403은 여기 없어 그대로 실패한다. */
    private static final Set<String> FOLDER_DENIED =
            Set.of("insufficientFilePermissions", "insufficientParentPermissions", "appNotAuthorizedToFile");
    private static final Pattern FOLDER_ID = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern FOLDER_URL = Pattern.compile("/folders/([A-Za-z0-9_-]+)(?=[/?#]|$)");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** folderFallback이면 고른 폴더 대신 내 드라이브에 만들었다. */
    public record Result(String url, boolean folderFallback) {}

    private final HttpClient http;
    private final URI drive;
    private final URI sheets;
    private final Duration timeout;

    public SheetsExporter() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build(),
                URI.create("https://www.googleapis.com"), URI.create("https://sheets.googleapis.com"),
                Duration.ofSeconds(30));
    }

    SheetsExporter(HttpClient http, URI drive, URI sheets, Duration timeout) {
        this.http = http;
        this.drive = drive;
        this.sheets = sheets;
        this.timeout = timeout;
    }

    /** 드라이브 폴더 주소나 ID에서 ID를 꺼낸다. 비면 내 드라이브 루트(빈 값). */
    public static Optional<String> folderId(String input) {
        String s = input == null ? "" : input.strip();
        if (s.isEmpty()) {
            return Optional.empty();
        }
        if (FOLDER_ID.matcher(s).matches()) {
            return Optional.of(s);
        }
        Matcher m = FOLDER_URL.matcher(s);
        if (!m.find()) {
            throw new IllegalArgumentException("드라이브 폴더 주소가 아닙니다. 폴더를 연 브라우저 주소(…/folders/…)를 넣거나 비워 두세요.");
        }
        return Optional.of(m.group(1));
    }

    /**
     * 취소는 cancel을 켠 뒤 이 스레드를 interrupt한다. 남긴 것 없이 취소되면 {@link CancellationException},
     * 드라이브에 시트가 남았거나 남았을 수 있으면 취소했더라도 그 사실을 적은 {@link IOException}을 던진다.
     * 다 쓴 뒤에는 {@link CancelToken#finish}로 완료를 확정해 늦은 취소를 받지 않는다.
     */
    public Result export(Project project, Optional<String> folder, String accessToken, CancelToken cancel,
            Consumer<String> onStep) throws IOException, InterruptedException {
        checkCancelled(cancel);
        onStep.accept(CREATING);
        String title = project.meta() == null || project.meta().title() == null ? "" : project.meta().title();
        HttpResponse<String> created = create(title, folder, accessToken);
        boolean fallback = folder.isPresent() && folderRejected(created);
        if (fallback) {
            checkCancelled(cancel);
            created = create(title, Optional.empty(), accessToken);
        }
        if (created.statusCode() >= 500) {
            throw new IOException(failure(CREATING, created) + maybeLeft(title));
        }
        JsonNode file = json(CREATING, created);
        String id = file.path("id").asString("");
        if (id.isEmpty()) {
            throw new IOException("만든 시트의 ID를 받지 못했습니다." + maybeLeft(title));
        }
        String url = file.path("webViewLink").asString("https://docs.google.com/spreadsheets/d/" + id + "/edit");
        try {
            checkCancelled(cancel);
            onStep.accept(WRITING);
            write(project, id, accessToken);
            if (!cancel.finish()) {
                throw new CancellationException();
            }
            return new Result(url, fallback);
        } catch (IOException | InterruptedException | RuntimeException e) {
            boolean cancelled = cancel.isCancelled() || e instanceof InterruptedException;
            if (!delete(id, accessToken)) {
                throw new IOException((cancelled ? "내보내기를 취소했습니다." : e.getMessage())
                        + "\n만든 시트를 지우지 못했습니다. 드라이브에서 직접 지우세요: " + url, e);
            }
            if (cancelled) {
                throw new CancellationException();
            }
            throw e;
        }
    }

    /** ID를 모르면 지울 수 없으므로 취소해도 응답까지 기다린다. */
    private HttpResponse<String> create(String title, Optional<String> folder, String accessToken)
            throws IOException, InterruptedException {
        Map<String, Object> meta = new HashMap<>(Map.of("name", title, "mimeType", "application/vnd.google-apps.spreadsheet"));
        folder.ifPresent(f -> meta.put("parents", List.of(f)));
        HttpRequest req = request(drive, "/drive/v3/files?fields=id,webViewLink&supportsAllDrives=true", accessToken, timeout)
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(meta)))
                .build();
        try {
            return send(http, req, false);
        } catch (ConnectException | HttpConnectTimeoutException e) {
            throw new IOException(disconnected(CREATING, e), e);
        } catch (IOException e) {
            throw new IOException(disconnected(CREATING, e) + maybeLeft(title), e);
        }
    }

    private void write(Project project, String id, String accessToken) throws IOException, InterruptedException {
        String path = "/v4/spreadsheets/" + encode(id);
        JsonNode sheet = json(WRITING, sendWrite(request(sheets,
                path + "?fields=sheets.properties(sheetId,gridProperties)", accessToken, timeout).GET().build()))
                .path("sheets").path(0).path("properties");
        JsonNode sheetId = sheet.path("sheetId");
        JsonNode rowCount = sheet.path("gridProperties").path("rowCount");
        if (!sheetId.isInt() || !rowCount.isInt()) {
            throw new IOException("만든 시트의 정보를 읽을 수 없습니다.");
        }
        String body = MAPPER.writeValueAsString(SheetLayout.batchUpdate(project, sheetId.asInt(), rowCount.asInt()));
        json(WRITING, sendWrite(request(sheets, path + ":batchUpdate", accessToken, WRITE_TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()));
    }

    private HttpResponse<String> sendWrite(HttpRequest req) throws IOException, InterruptedException {
        try {
            return send(http, req, true);
        } catch (IOException e) {
            throw new IOException(disconnected(WRITING, e), e);
        }
    }

    private boolean delete(String id, String accessToken) {
        try {
            int status = send(http, request(drive, "/drive/v3/files/" + encode(id) + "?supportsAllDrives=true", accessToken, timeout)
                    .DELETE().build(), false).statusCode();
            return status >= 200 && status < 300;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    /** req의 timeout을 본문까지 건다. interruptible이 아니면 interrupt가 걸려 있어도 응답이나 제한 시간까지 기다린다. */
    static HttpResponse<String> send(HttpClient http, HttpRequest req, boolean interruptible)
            throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<String>> sent =
                http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        // HttpRequest.timeout은 응답 머리글까지만 잰다. 본문이 멈춰도 끝나게 전체에도 건다.
        CompletableFuture<HttpResponse<String>> bounded = sent.copy()
                .orTimeout(req.timeout().orElseThrow().toMillis(), TimeUnit.MILLISECONDS);
        try {
            return interruptible ? bounded.get() : bounded.join();
        } catch (ExecutionException | CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TimeoutException) {
                throw new HttpTimeoutException("request timed out");
            }
            throw cause instanceof IOException io ? io : new IOException(cause);
        } finally {
            sent.cancel(true);
        }
    }

    private static HttpRequest.Builder request(URI base, String path, String accessToken, Duration timeout) {
        return HttpRequest.newBuilder(URI.create(base + path))
                .timeout(timeout)
                .header("Authorization", "Bearer " + accessToken)
                .header("Content-Type", "application/json; charset=utf-8");
    }

    private static void checkCancelled(CancelToken cancel) {
        if (cancel.isCancelled()) {
            throw new CancellationException();
        }
    }

    private static boolean folderRejected(HttpResponse<String> res) {
        if (res.statusCode() != 403) {
            return res.statusCode() == 404;
        }
        for (JsonNode error : parse(res.body()).path("error").path("errors")) {
            if (FOLDER_DENIED.contains(error.path("reason").asString(""))) {
                return true;
            }
        }
        return false;
    }

    private static JsonNode json(String step, HttpResponse<String> res) throws IOException {
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            throw new IOException(failure(step, res));
        }
        return parse(res.body());
    }

    private static String failure(String step, HttpResponse<String> res) {
        String message = parse(res.body()).path("error").path("message").asString("");
        return step + " 실패(HTTP " + res.statusCode() + ")" + (message.isEmpty() ? "" : ": " + message);
    }

    private static String disconnected(String step, IOException e) {
        return e instanceof HttpTimeoutException ? step + " 응답을 기다리다 시간이 지났습니다."
                : step + " 중 구글 서버와 통신하지 못했습니다(" + e.getClass().getSimpleName() + ").";
    }

    private static String maybeLeft(String title) {
        return "\n드라이브에 빈 시트가 남았을 수 있습니다. 있으면 직접 지우세요: " + title;
    }

    private static JsonNode parse(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (RuntimeException e) {
            return MissingNode.getInstance();
        }
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
