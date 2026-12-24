package koja.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import koja.core.Project;
import koja.core.Project.Meta;
import koja.runtime.ModelStore.CancelToken;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 실제 구글 대신 로컬 가짜 Drive·Sheets 서버를 쓴다. */
class SheetsExporterTest {
    private static final String TOKEN = "fake-access-token";
    private static final String URL = "https://docs.example/sheet1";
    private static final String CREATE = "POST /drive/v3/files";
    private static final String READ = "GET /v4/spreadsheets/sheet1";
    private static final String WRITE = "POST /v4/spreadsheets/sheet1:batchUpdate";
    private static final String DELETE = "DELETE /drive/v3/files/sheet1";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private record Reply(int status, String body) {}

    private record Call(String name, String query, String authorization, String body) {}

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final Queue<Reply> creates = new ArrayDeque<>();
    private final CancelToken cancel = new CancelToken();
    private final Project project = SheetLayoutTest.project(new Meta("제목", "", List.of()),
            SheetLayoutTest.line("a", 398_000, "S1", "가", "あ"));
    private volatile int sheetId = 42;
    private volatile Reply write = new Reply(200, "{}");
    private volatile Reply delete = new Reply(204, "");
    /** 이 호출이 오면 도착을 알리고 release까지 응답을 미룬다. */
    private volatile String hold;
    private volatile boolean stallCreateBody;
    private final CountDownLatch arrived = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer server;
    private ExecutorService handlers;
    private URI base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
        handlers.shutdownNow();
    }

    private void handle(HttpExchange ex) throws IOException {
        String name = ex.getRequestMethod() + " " + ex.getRequestURI().getPath();
        calls.add(new Call(name, ex.getRequestURI().getQuery(), ex.getRequestHeaders().getFirst("Authorization"),
                new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
        if (stallCreateBody && name.equals(CREATE)) {
            ex.sendResponseHeaders(200, 100);
            ex.getResponseBody().flush();
        }
        if (name.equals(hold)) {
            arrived.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                return;
            }
        }
        Reply reply = switch (name) {
            case CREATE -> creates.isEmpty()
                    ? new Reply(200, "{\"id\":\"sheet1\",\"webViewLink\":\"" + URL + "\"}") : creates.remove();
            case READ -> new Reply(200, "{\"sheets\":[{\"properties\":{\"sheetId\":" + sheetId + ","
                    + "\"gridProperties\":{\"rowCount\":2,\"columnCount\":26}}}]}");
            case WRITE -> write;
            default -> delete;
        };
        byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    private SheetsExporter exporter(Duration timeout) {
        return new SheetsExporter(HttpClient.newHttpClient(), base, base, timeout);
    }

    private SheetsExporter.Result export(String folder) throws IOException, InterruptedException {
        return exporter(Duration.ofSeconds(10)).export(project, Optional.ofNullable(folder), TOKEN, cancel, step -> {});
    }

    private List<String> names() {
        return calls.stream().map(Call::name).toList();
    }

    private static Reply error(int status, String reason, String message) {
        return new Reply(status, "{\"error\":{\"code\":" + status + ",\"message\":\"" + message
                + "\",\"errors\":[{\"reason\":\"" + reason + "\"}]}}");
    }

    private IOException fails(String folder) {
        IOException e = assertThrows(IOException.class, () -> export(folder));
        for (Throwable t = e; t != null; t = t.getCause()) {
            assertFalse(String.valueOf(t.getMessage()).contains(TOKEN));
        }
        return e;
    }

    @Test
    void createsReadsAndWritesOnce() throws Exception {
        List<String> steps = new ArrayList<>();
        SheetsExporter.Result result = exporter(Duration.ofSeconds(10))
                .export(project, Optional.of("folder1"), TOKEN, cancel, steps::add);

        assertEquals(new SheetsExporter.Result(URL, false), result);
        assertEquals(List.of(CREATE, READ, WRITE), names());
        assertEquals(List.of(SheetsExporter.CREATING, SheetsExporter.WRITING), steps);
        assertTrue(calls.stream().allMatch(c -> c.authorization().equals("Bearer " + TOKEN)));
        assertEquals("fields=id,webViewLink&supportsAllDrives=true", calls.get(0).query());
        assertEquals("fields=sheets.properties(sheetId,gridProperties)", calls.get(1).query());
        JsonNode meta = MAPPER.readTree(calls.get(0).body());
        assertEquals("제목", meta.path("name").asString());
        assertEquals("application/vnd.google-apps.spreadsheet", meta.path("mimeType").asString());
        assertEquals("folder1", meta.path("parents").path(0).asString());

        JsonNode requests = MAPPER.readTree(calls.get(2).body()).path("requests");
        JsonNode grow = requests.path(0).path("updateSheetProperties").path("properties");
        assertEquals(42, grow.path("sheetId").asInt());
        assertEquals(3, grow.path("gridProperties").path("rowCount").asInt());
        for (JsonNode sheetId : requests.findValues("sheetId")) {
            assertEquals(42, sheetId.asInt());
        }
    }

    /** 새 시트의 첫 탭은 sheetId가 0이다. 기본값이라고 빠뜨리면 구글이 요청을 거부한다. */
    @Test
    void firstSheetIdIsZero() throws Exception {
        sheetId = 0;
        export(null);
        List<JsonNode> ids = MAPPER.readTree(calls.getLast().body()).path("requests").findValues("sheetId");
        assertFalse(ids.isEmpty());
        for (JsonNode id : ids) {
            assertTrue(id.isInt() && id.asInt() == 0, id.toString());
        }
        for (JsonNode range : MAPPER.readTree(calls.getLast().body()).findValues("range")) {
            assertTrue(range.has("sheetId"), range.toString());
        }
    }

    @Test
    void withoutFolderCreatesInMyDrive() throws Exception {
        export(null);
        assertFalse(MAPPER.readTree(calls.getFirst().body()).has("parents"));
    }

    @Test
    void fallsBackToMyDriveWhenFolderIsRejected() throws Exception {
        for (Reply rejected : List.of(error(404, "notFound", "File not found"),
                error(403, "insufficientFilePermissions", "denied"))) {
            calls.clear();
            creates.add(rejected);
            assertEquals(new SheetsExporter.Result(URL, true), export("folder1"));
            assertEquals(List.of(CREATE, CREATE, READ, WRITE), names());
            assertFalse(MAPPER.readTree(calls.get(1).body()).has("parents"));
        }
    }

    @Test
    void otherForbiddenReasonsDoNotFallBack() {
        creates.add(error(403, "accessNotConfigured", "Drive API is disabled"));
        IOException e = fails("folder1");
        assertTrue(e.getMessage().contains("403") && e.getMessage().contains("Drive API is disabled"), e.getMessage());
        assertEquals(List.of(CREATE), names());
    }

    @Test
    void folderlessNotFoundIsAnError() {
        creates.add(error(404, "notFound", "File not found"));
        fails(null);
        assertEquals(List.of(CREATE), names());
    }

    @Test
    void deletesSheetWhenWriteFails() {
        write = error(400, "badRequest", "Invalid requests[3]");
        IOException e = fails(null);
        assertTrue(e.getMessage().contains("Invalid requests[3]"), e.getMessage());
        assertFalse(e.getMessage().contains(URL));
        assertEquals(List.of(CREATE, READ, WRITE, DELETE), names());
        assertEquals("supportsAllDrives=true", calls.getLast().query());
    }

    @Test
    void tellsLinkWhenCleanupFails() {
        write = error(400, "badRequest", "Invalid requests[3]");
        delete = error(500, "backendError", "oops");
        IOException e = fails(null);
        assertTrue(e.getMessage().contains("Invalid requests[3]") && e.getMessage().contains(URL), e.getMessage());
    }

    @Test
    void nonJsonErrorBody() {
        write = new Reply(502, "<html>Bad Gateway</html>");
        IOException e = fails(null);
        assertTrue(e.getMessage().contains("502"), e.getMessage());
        assertFalse(e.getMessage().contains("<html>"));
        assertEquals(DELETE, names().getLast());
    }

    @Test
    void ambiguousCreateSaysSheetMayRemain() {
        creates.add(new Reply(200, "not json"));
        assertTrue(fails(null).getMessage().contains("남았을 수 있습니다"));
        creates.add(new Reply(503, ""));
        assertTrue(fails(null).getMessage().contains("남았을 수 있습니다"));

        hold = CREATE;
        IOException e = assertThrows(IOException.class, () -> exporter(Duration.ofSeconds(1))
                .export(project, Optional.empty(), TOKEN, cancel, step -> {}));
        assertTrue(e.getMessage().contains("시간이 지났습니다") && e.getMessage().contains("남았을 수 있습니다"), e.getMessage());
        assertEquals(List.of(CREATE, CREATE, CREATE), names());
    }

    @Test
    void stalledResponseBodyTimesOut() {
        stallCreateBody = true;
        hold = CREATE;
        IOException e = assertThrows(IOException.class, () -> exporter(Duration.ofSeconds(1))
                .export(project, Optional.empty(), TOKEN, cancel, step -> {}));
        assertTrue(e.getMessage().contains("시간이 지났습니다"), e.getMessage());
    }

    @Test
    void unreachableServerLeavesNothing() {
        server.stop(0);
        assertFalse(fails(null).getMessage().contains("남았을 수 있습니다"));
    }

    @Test
    void cancelDuringCreateWaitsForIdThenDeletes() throws Exception {
        assertInstanceOf(CancellationException.class, cancelDuring(CREATE, true));
        assertEquals(List.of(CREATE, DELETE), names());
    }

    @Test
    void cancelDuringWriteDeletes() throws Exception {
        assertInstanceOf(CancellationException.class, cancelDuring(WRITE, false));
        assertEquals(List.of(CREATE, READ, WRITE, DELETE), names());
    }

    @Test
    void cancelledButNotDeletedTellsLink() throws Exception {
        delete = error(500, "backendError", "oops");
        Throwable t = cancelDuring(WRITE, false);
        assertInstanceOf(IOException.class, t);
        assertTrue(t.getMessage().contains(URL), t.getMessage());
    }

    @Test
    void cancelBeforeStartSendsNothing() {
        cancel.cancel();
        assertThrows(CancellationException.class, () -> export(null));
        assertEquals(List.of(), names());
    }

    /** 완료가 먼저 확정되면 늦은 취소는 먹지 않는다. 시트가 남는데 취소·정리 중이라고 보이면 안 된다. */
    @Test
    void cancelAfterFinishIsIgnored() throws Exception {
        export(null);
        assertFalse(cancel.cancel());
        assertFalse(cancel.isCancelled());
        assertEquals(List.of(CREATE, READ, WRITE), names());
    }

    /** 처리 창처럼 cancel을 켠 뒤 작업 스레드를 interrupt하고, 작업이 던진 예외를 돌려준다. */
    private Throwable cancelDuring(String call, boolean mustWait) throws Exception {
        hold = call;
        CompletableFuture<Throwable> thrown = new CompletableFuture<>();
        Thread worker = Thread.ofPlatform().daemon().start(() -> {
            try {
                export(null);
                thrown.complete(null);
            } catch (Throwable t) {
                thrown.complete(t);
            }
        });
        assertTrue(arrived.await(10, TimeUnit.SECONDS));
        cancel.cancel();
        worker.interrupt();
        if (mustWait) {
            Thread.sleep(200);
            assertFalse(thrown.isDone());
            release.countDown();
        }
        return thrown.get(10, TimeUnit.SECONDS);
    }

    @Test
    void readsFolderIdFromAddressOrId() {
        assertEquals(Optional.of("1aB_c-9"), SheetsExporter.folderId("https://drive.google.com/drive/folders/1aB_c-9"));
        assertEquals(Optional.of("1aB_c-9"), SheetsExporter.folderId("https://drive.google.com/drive/u/0/folders/1aB_c-9"));
        assertEquals(Optional.of("1aB_c-9"),
                SheetsExporter.folderId(" https://drive.google.com/drive/folders/1aB_c-9?usp=sharing "));
        assertEquals(Optional.of("1aB_c-9"), SheetsExporter.folderId("1aB_c-9"));
        assertEquals(Optional.empty(), SheetsExporter.folderId("  "));
        assertEquals(Optional.empty(), SheetsExporter.folderId(null));
        for (String bad : List.of("내 폴더", "https://docs.google.com/spreadsheets/d/1aB/edit",
                "https://drive.google.com/drive/folders/", "https://drive.google.com/drive/folders/1aB%20c")) {
            assertThrows(IllegalArgumentException.class, () -> SheetsExporter.folderId(bad), bad);
        }
    }
}
