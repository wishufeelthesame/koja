package koja.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import koja.runtime.SecretStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 실제 구글 대신 로컬 가짜 토큰 서버를 쓴다. */
class GoogleAuthTest {
    static final class MemoryStore implements SecretStore {
        final Map<String, String> map = new HashMap<>();
        /** 있는데 읽지 못하는 값(윈도우에서 풀 수 없게 된 DPAPI 파일 등). */
        final Set<String> unreadable = new HashSet<>();
        /** 지우지 못하는 값(다른 프로그램이 잡고 있는 파일 등). */
        final Set<String> undeletable = new HashSet<>();

        @Override
        public Optional<String> get(String name) throws IOException {
            if (unreadable.contains(name)) {
                throw new IOException("읽을 수 없음");
            }
            return Optional.ofNullable(map.get(name));
        }

        @Override
        public void put(String name, String value) {
            map.put(name, value);
        }

        @Override
        public void delete(String name) throws IOException {
            if (undeletable.contains(name)) {
                throw new IOException("지울 수 없음");
            }
            map.remove(name);
            unreadable.remove(name);
        }
    }

    private final List<Map<String, String>> tokenRequests = new CopyOnWriteArrayList<>();
    private final MemoryStore store = new MemoryStore();
    private HttpServer tokenServer;
    private GoogleAuth auth;
    private volatile int status = 200;
    private volatile String response;
    /** 켜면 머리글과 본문 첫 바이트만 보내고 release까지 멈춘다. */
    private volatile boolean stallBody;
    private final CountDownLatch stalled = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private ExecutorService handlers;

    @BeforeEach
    void start() throws IOException {
        tokenServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        tokenServer.createContext("/token", ex -> {
            tokenRequests.add(LoopbackReceiver.query(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, body.length);
            if (stallBody) {
                ex.getResponseBody().write(body, 0, 1);
                ex.getResponseBody().flush();
                stalled.countDown();
                try {
                    release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    return;
                }
            }
            ex.getResponseBody().write(body, stallBody ? 1 : 0, body.length - (stallBody ? 1 : 0));
            ex.close();
        });
        handlers = Executors.newCachedThreadPool();
        tokenServer.setExecutor(handlers);
        tokenServer.start();
        auth = auth(Duration.ofSeconds(30));
    }

    private GoogleAuth auth(Duration timeout) {
        URI base = URI.create("http://127.0.0.1:" + tokenServer.getAddress().getPort());
        return new GoogleAuth(new GoogleAuth.Client("cid", "csecret"), store, HttpClient.newHttpClient(),
                base.resolve("/auth"), base.resolve("/token"), timeout);
    }

    @AfterEach
    void stop() {
        release.countDown();
        tokenServer.stop(0);
        handlers.shutdownNow();
    }

    @Test
    void authorizationUriHasPkceAndScope() {
        Map<String, String> q = LoopbackReceiver.query(
                auth.authorizationUri(URI.create("http://127.0.0.1:5000/"), "chal", "st").getRawQuery());
        assertEquals("cid", q.get("client_id"));
        assertEquals("http://127.0.0.1:5000/", q.get("redirect_uri"));
        assertEquals(GoogleAuth.SCOPE, q.get("scope"));
        assertEquals("chal", q.get("code_challenge"));
        assertEquals("S256", q.get("code_challenge_method"));
        assertEquals("st", q.get("state"));
        assertEquals("code", q.get("response_type"));
        assertEquals("offline", q.get("access_type"));
    }

    @Test
    void signInExchangesCodeWithVerifierAndStoresRefreshToken() throws Exception {
        response = "{\"access_token\":\"at1\",\"expires_in\":3600,\"refresh_token\":\"rt1\"}";
        // 브라우저 대신: 인가 주소의 state·redirect_uri로 루프백에 코드를 보낸다.
        String[] challenge = new String[1];
        CompletableFuture<Integer> callbackStatus = new CompletableFuture<>();
        String token = auth.signIn(uri -> {
            Map<String, String> q = LoopbackReceiver.query(uri.getRawQuery());
            challenge[0] = q.get("code_challenge");
            URI callback = URI.create(q.get("redirect_uri") + "?code=the-code&state=" + q.get("state"));
            Thread.ofVirtual().start(() -> {
                try {
                    callbackStatus.complete(LoopbackReceiverTest.get(callback));
                } catch (Exception e) {
                    callbackStatus.completeExceptionally(e);
                }
            });
        }, Duration.ofSeconds(5));

        assertEquals(200, callbackStatus.get(5, TimeUnit.SECONDS)); // 브라우저가 안내 페이지를 받았다
        assertEquals("at1", token);
        assertEquals("rt1", store.map.get(GoogleAuth.refreshKey("cid")));
        Map<String, String> req = tokenRequests.getFirst();
        assertEquals("authorization_code", req.get("grant_type"));
        assertEquals("the-code", req.get("code"));
        assertEquals(challenge[0], Pkce.challengeOf(req.get("code_verifier")));
        assertTrue(req.get("redirect_uri").startsWith("http://127.0.0.1:"));
        assertEquals("cid", req.get("client_id"));
        assertTrue(auth.signedIn());
    }

    @Test
    void refreshUsesStoredTokenAndCaches() throws Exception {
        store.put(GoogleAuth.refreshKey("cid"), "rt1");
        response = "{\"access_token\":\"at2\",\"expires_in\":3600}";
        assertEquals("at2", auth.accessToken());
        assertEquals("at2", auth.accessToken());
        assertEquals(1, tokenRequests.size());
        assertEquals("refresh_token", tokenRequests.getFirst().get("grant_type"));
        assertEquals("rt1", tokenRequests.getFirst().get("refresh_token"));
    }

    @Test
    void invalidGrantForgetsRefreshToken() throws Exception {
        store.put(GoogleAuth.refreshKey("cid"), "rt1");
        status = 400;
        response = "{\"error\":\"invalid_grant\",\"error_description\":\"Token has been expired or revoked.\"}";
        IOException e = assertThrows(IOException.class, auth::accessToken);
        assertFalse(e.getMessage().contains("rt1"));
        assertFalse(auth.signedIn());
    }

    @Test
    void refreshTokenIsPerClient() {
        assertTrue(GoogleAuth.refreshKey("a.apps.googleusercontent.com").matches("google-refresh-[0-9a-f]{16}"));
        assertFalse(GoogleAuth.refreshKey("a").equals(GoogleAuth.refreshKey("b")));
    }

    @Test
    void notSignedIn() {
        assertThrows(IOException.class, auth::accessToken);
    }

    /** 브라우저 대신 루프백에 답을 보낸다. */
    private static void answer(URI authUri, String query) {
        Map<String, String> q = LoopbackReceiver.query(authUri.getRawQuery());
        URI callback = URI.create(q.get("redirect_uri") + "?" + query + "&state=" + q.get("state"));
        HttpClient.newHttpClient().sendAsync(HttpRequest.newBuilder(callback).build(), HttpResponse.BodyHandlers.discarding());
    }

    @Test
    void savedClientRoundTrip() throws Exception {
        assertEquals(Optional.empty(), GoogleAuth.Client.saved(store));
        response = "{\"access_token\":\"at1\",\"expires_in\":3600,\"refresh_token\":\"rt1\"}";
        assertEquals("at1", auth.authorize(uri -> answer(uri, "code=c"), Duration.ofSeconds(5), true));
        assertEquals(Optional.of(new GoogleAuth.Client("cid", "csecret")), GoogleAuth.Client.saved(store));
    }

    @Test
    void reenteringClientForgetsItsLogin() throws Exception {
        response = "{\"access_token\":\"at-old\",\"expires_in\":3600,\"refresh_token\":\"rt-old\"}";
        auth.authorize(uri -> answer(uri, "code=c"), Duration.ofSeconds(5), true);
        store.put(GoogleAuth.refreshKey("other"), "rt-other");

        GoogleAuth.Client.forgetSaved(store);
        // 저장한 클라이언트와 그 로그인만 지운다. 다른 ID를 입력해도 옛 토큰이 남지 않는다.
        assertEquals(Map.of(GoogleAuth.refreshKey("other"), "rt-other"), store.map);
        GoogleAuth.Client.forgetSaved(store);
    }

    @Test
    void unreadableStoreCanBeReset() throws Exception {
        String refresh = GoogleAuth.refreshKey("cid");
        // 토큰만 깨졌으면 로그아웃으로 풀린다.
        store.put(refresh, "broken");
        store.unreadable.add(refresh);
        assertThrows(IOException.class, auth::signedIn);
        auth.signOut();
        assertFalse(auth.signedIn());

        for (String broken : List.of(GoogleAuth.CLIENT_ID_KEY, GoogleAuth.CLIENT_SECRET_KEY)) {
            store.map.putAll(Map.of(GoogleAuth.CLIENT_ID_KEY, "cid", GoogleAuth.CLIENT_SECRET_KEY, "csecret", refresh, "rt"));
            store.unreadable.add(broken);
            assertThrows(IOException.class, () -> GoogleAuth.Client.saved(store));
            GoogleAuth.Client.forgetUnreadable(store);
            assertEquals(Optional.empty(), GoogleAuth.Client.saved(store));
            // ID를 읽었으면 그 로그인도 지운다. 못 읽었으면 어느 토큰인지 몰라 남는다.
            assertEquals(broken.equals(GoogleAuth.CLIENT_ID_KEY), store.map.containsKey(refresh));
        }
    }

    /** 읽기가 잠깐 실패했다가 돌아온 뒤 토큰만 잠겨 있으면, 토큰을 찾을 ID를 남기고 실패를 알려야 한다. */
    @Test
    void resetKeepsClientWhenTokenCannotBeDeleted() throws Exception {
        String refresh = GoogleAuth.refreshKey("cid");
        Map<String, String> saved =
                Map.of(GoogleAuth.CLIENT_ID_KEY, "cid", GoogleAuth.CLIENT_SECRET_KEY, "csecret", refresh, "rt");
        store.map.putAll(saved);
        store.undeletable.add(refresh);
        assertThrows(IOException.class, () -> GoogleAuth.Client.forgetUnreadable(store));
        assertEquals(saved, store.map);

        store.undeletable.clear();
        GoogleAuth.Client.forgetUnreadable(store);
        assertEquals(Map.of(), store.map);
    }

    @Test
    void newlyEnteredClientAlwaysOpensBrowser() throws Exception {
        // 앞 버전에서 다시 입력했거나 환경 변수로 로그인했던 ID는 토큰이 남아 있을 수 있다.
        store.put(GoogleAuth.refreshKey("cid"), "rt-old");
        response = "{\"access_token\":\"at-new\",\"expires_in\":3600,\"refresh_token\":\"rt-new\"}";
        boolean[] opened = new boolean[1];
        auth.authorize(uri -> {
            opened[0] = true;
            answer(uri, "code=c");
        }, Duration.ofSeconds(5), true);
        assertTrue(opened[0]);
        assertEquals("rt-new", store.map.get(GoogleAuth.refreshKey("cid")));
        assertEquals(List.of("authorization_code"), tokenRequests.stream().map(r -> r.get("grant_type")).toList());
    }

    @Test
    void stalledTokenBodyTimesOut() {
        store.put(GoogleAuth.refreshKey("cid"), "rt1");
        response = "{\"access_token\":\"at1\",\"expires_in\":3600}";
        stallBody = true;
        IOException e = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(IOException.class,
                () -> auth(Duration.ofMillis(300)).authorize(uri -> {}, Duration.ofSeconds(5), false)));
        assertTrue(e.getMessage().contains("시간이 지났습니다"), e.getMessage());
        assertEquals("rt1", store.map.get(GoogleAuth.refreshKey("cid")));
    }

    /** 오프라인이면 예외 이름이 아니라 할 일을 알리고 로그인은 남긴다. */
    @Test
    void offlineSaysToCheckTheNetworkAndKeepsLogin() {
        store.put(GoogleAuth.refreshKey("cid"), "rt1");
        tokenServer.stop(0);
        IOException e = assertThrows(IOException.class, () -> auth.authorize(uri -> {}, Duration.ofSeconds(5), false));
        assertTrue(e.getMessage() != null && e.getMessage().contains("인터넷 연결을 확인"), String.valueOf(e));
        assertEquals("rt1", store.map.get(GoogleAuth.refreshKey("cid")));
    }

    /** 연결은 됐는데 다른 이유로 실패하면 그 이유도 화면에 나와야 한다. */
    @Test
    void brokenTokenResponseKeepsTheCause() {
        store.put(GoogleAuth.refreshKey("cid"), "rt1");
        tokenServer.removeContext("/token");
        tokenServer.createContext("/token", HttpExchange::close);
        IOException e = assertThrows(IOException.class, () -> auth.authorize(uri -> {}, Duration.ofSeconds(5), false));
        String cause = e.getCause().getMessage();
        assertFalse(cause == null || cause.isBlank(), String.valueOf(e.getCause()));
        assertTrue(e.getMessage().contains(cause), e.getMessage());
    }

    @Test
    void cancelDuringStalledTokenBodyReturnsAtOnce() throws Exception {
        store.put(GoogleAuth.refreshKey("cid"), "rt1");
        response = "{\"access_token\":\"at1\",\"expires_in\":3600}";
        stallBody = true;
        CompletableFuture<Throwable> thrown = new CompletableFuture<>();
        Thread worker = Thread.ofPlatform().daemon().start(() -> {
            try {
                auth.accessToken();
                thrown.complete(null);
            } catch (Throwable t) {
                thrown.complete(t);
            }
        });
        assertTrue(stalled.await(5, TimeUnit.SECONDS));
        worker.interrupt(); // 내보내기 창의 취소가 하는 일
        assertEquals(InterruptedException.class, thrown.get(3, TimeUnit.SECONDS).getClass());
    }

    @Test
    void failedSignInDoesNotSaveClient() {
        status = 401;
        response = "{\"error\":\"invalid_client\",\"error_description\":\"Unauthorized\"}";
        IOException e = assertThrows(IOException.class,
                () -> auth.authorize(uri -> answer(uri, "code=c"), Duration.ofSeconds(5), true));
        assertTrue(e.getMessage().contains("invalid_client"));
        assertThrows(IOException.class,
                () -> auth.authorize(uri -> answer(uri, "error=access_denied"), Duration.ofSeconds(5), true));
        assertThrows(IOException.class, () -> auth.authorize(uri -> {}, Duration.ofMillis(50), true));
        assertThrows(InterruptedException.class,
                () -> auth.authorize(uri -> Thread.currentThread().interrupt(), Duration.ofSeconds(5), true));
        assertEquals(Map.of(), store.map);
    }

    @Test
    void expiredRefreshTokenContinuesToSignIn() throws Exception {
        store.put(GoogleAuth.refreshKey("cid"), "rt-old");
        status = 400;
        response = "{\"error\":\"invalid_grant\"}";
        String token = auth.authorize(uri -> {
            status = 200;
            response = "{\"access_token\":\"at2\",\"expires_in\":3600,\"refresh_token\":\"rt-new\"}";
            answer(uri, "code=c");
        }, Duration.ofSeconds(5), false);
        assertEquals("at2", token);
        assertEquals(Map.of(GoogleAuth.refreshKey("cid"), "rt-new"), store.map);
    }

    @Test
    void serverErrorDoesNotOpenBrowser() {
        store.put(GoogleAuth.refreshKey("cid"), "rt1");
        status = 503;
        response = "{\"error\":\"backend_error\"}";
        boolean[] opened = new boolean[1];
        assertThrows(IOException.class, () -> auth.authorize(uri -> opened[0] = true, Duration.ofMillis(50), false));
        assertFalse(opened[0]);
        assertTrue(store.map.containsKey(GoogleAuth.refreshKey("cid")));
    }

    @Test
    void enteredClientIsStrippedAndChecked() {
        assertEquals(new GoogleAuth.Client("id", "secret"), GoogleAuth.Client.entered(" id\n", "\tsecret "));
        assertThrows(IllegalArgumentException.class, () -> GoogleAuth.Client.entered(" ", "secret"));
        assertThrows(IllegalArgumentException.class, () -> GoogleAuth.Client.entered("id", null));
        assertThrows(IllegalArgumentException.class, () -> GoogleAuth.Client.entered("아이디", "secret"));
        assertThrows(IllegalArgumentException.class, () -> GoogleAuth.Client.entered("i\nd", "secret"));
    }
}
