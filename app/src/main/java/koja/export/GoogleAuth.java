package koja.export;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import koja.runtime.SecretStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구글 OAuth Desktop 로그인(루프백 + PKCE, D-009). 리프레시 토큰과 앱에서 입력한 클라이언트는
 * OS 보관소에 두고(D-056·D-092), 액세스 토큰은 메모리에만 둔다. 토큰 값은 로그·예외 메시지에 넣지 않는다.
 */
public final class GoogleAuth {
    public static final String SCOPE = "https://www.googleapis.com/auth/drive.file";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    static final String CLIENT_ID_KEY = "google-client-id";
    static final String CLIENT_SECRET_KEY = "google-client-secret";

    /**
     * OAuth 클라이언트(D-058). 데스크톱 클라이언트의 secret은 배포물에 들어가 비밀이 아니지만 저장소에는 두지 않는다.
     */
    public record Client(String id, String secret) {
        /** 환경 변수 {@code KOJA_GOOGLE_CLIENT_ID}·{@code KOJA_GOOGLE_CLIENT_SECRET}, 없으면 같은 이름의 시스템 속성. */
        public static Optional<Client> fromEnvironment() {
            String id = setting("KOJA_GOOGLE_CLIENT_ID", "koja.google.clientId");
            String secret = setting("KOJA_GOOGLE_CLIENT_SECRET", "koja.google.clientSecret");
            return id == null || secret == null ? Optional.empty() : Optional.of(new Client(id, secret));
        }

        private static String setting(String env, String property) {
            String v = System.getenv(env);
            if (v == null || v.isBlank()) {
                v = System.getProperty(property);
            }
            return v == null || v.isBlank() ? null : v.strip();
        }

        /** 앱에서 입력받아 OS 보관소에 둔 클라이언트(D-092). */
        public static Optional<Client> saved(SecretStore secrets) throws IOException {
            Optional<String> id = secrets.get(CLIENT_ID_KEY);
            Optional<String> secret = id.isEmpty() ? Optional.empty() : secrets.get(CLIENT_SECRET_KEY);
            return secret.isEmpty() ? Optional.empty() : Optional.of(new Client(id.get(), secret.get()));
        }

        /** 사용자 입력. 맥 보관소가 출력 가능한 ASCII만 받으므로 로그인 전에 거른다. */
        public static Client entered(String id, String secret) {
            return new Client(checkEntered("클라이언트 ID", id), checkEntered("클라이언트 시크릿", secret));
        }

        private static String checkEntered(String label, String value) {
            String v = value == null ? "" : value.strip();
            if (v.isEmpty()) {
                throw new IllegalArgumentException(label + " 칸이 비었습니다.");
            }
            if (v.chars().anyMatch(c -> c < 0x20 || c > 0x7e)) {
                throw new IllegalArgumentException(label + " 칸에 쓸 수 없는 문자가 있습니다. 영문·숫자·기호만 입력하세요.");
            }
            return v;
        }

        /** 저장한 클라이언트와 그 로그인을 지운다. 중간에 실패해도 다시 지울 수 있게 토큰을 찾는 ID는 토큰 뒤에 지운다(D-098). */
        public static void forgetSaved(SecretStore secrets) throws IOException {
            Optional<String> id = secrets.get(CLIENT_ID_KEY);
            if (id.isPresent()) {
                secrets.delete(refreshKey(id.get()));
            }
            secrets.delete(CLIENT_ID_KEY);
            secrets.delete(CLIENT_SECRET_KEY);
        }

        /**
         * 보관소 값이 깨져 {@link #saved}가 계속 실패할 때 지운다(D-103). 토큰은 ID로 찾으므로 ID를 못 읽으면 남지만,
         * 새로 입력한 클라이언트는 남은 토큰을 쓰지 않는다(D-098). ID를 읽었으면 토큰을 못 지웠을 때 ID도 남기고 실패한다.
         */
        public static void forgetUnreadable(SecretStore secrets) throws IOException {
            try {
                secrets.get(CLIENT_ID_KEY);
            } catch (IOException e) {
                secrets.delete(CLIENT_ID_KEY);
                secrets.delete(CLIENT_SECRET_KEY);
                return;
            }
            forgetSaved(secrets);
        }

        private void save(SecretStore secrets) throws IOException {
            secrets.put(CLIENT_ID_KEY, id);
            secrets.put(CLIENT_SECRET_KEY, secret);
        }
    }

    private final Client client;
    private final SecretStore secrets;
    private final String refreshKey;
    private final HttpClient http;
    private final URI authEndpoint;
    private final URI tokenEndpoint;
    private final Duration timeout;
    private String accessToken;
    private Instant accessExpiry = Instant.EPOCH;

    public GoogleAuth(Client client, SecretStore secrets) {
        this(client, secrets, HttpClient.newHttpClient(),
                URI.create("https://accounts.google.com/o/oauth2/v2/auth"),
                URI.create("https://oauth2.googleapis.com/token"), Duration.ofSeconds(30));
    }

    GoogleAuth(Client client, SecretStore secrets, HttpClient http, URI authEndpoint, URI tokenEndpoint, Duration timeout) {
        this.client = client;
        this.secrets = secrets;
        this.refreshKey = refreshKey(client.id());
        this.http = http;
        this.authEndpoint = authEndpoint;
        this.tokenEndpoint = tokenEndpoint;
        this.timeout = timeout;
    }

    public boolean signedIn() throws IOException {
        return secrets.get(refreshKey).isPresent();
    }

    /**
     * 로그인돼 있으면 저장된 토큰으로, 아니면 브라우저 로그인으로 액세스 토큰을 받는다.
     * saveClient면 새로 입력한 클라이언트다. 다른 계정을 고를 수 있게 남은 토큰을 쓰지 않고 브라우저로 로그인하며(D-098),
     * 토큰을 받은 뒤에만 클라이언트를 저장한다. 먼저 저장하면 틀린 ID를 되돌릴 수 없다(D-092).
     */
    public synchronized String authorize(Consumer<URI> openBrowser, Duration timeout, boolean saveClient)
            throws IOException, InterruptedException {
        String token = null;
        if (!saveClient && signedIn()) {
            try {
                token = accessToken();
            } catch (TokenException e) {
                if (!"invalid_grant".equals(e.error)) {
                    throw e;
                }
            }
        }
        if (token == null) {
            token = signIn(openBrowser, timeout);
        }
        if (saveClient) {
            client.save(secrets);
        }
        return token;
    }

    /** 브라우저로 로그인하고 액세스 토큰을 돌려준다. {@code openBrowser}는 UI가 기본 브라우저로 연다. */
    public synchronized String signIn(Consumer<URI> openBrowser, Duration timeout)
            throws IOException, InterruptedException {
        Pkce pkce = Pkce.create();
        String state = Pkce.randomToken();
        String code;
        URI redirect;
        try (LoopbackReceiver receiver = new LoopbackReceiver(state)) {
            redirect = receiver.redirectUri();
            openBrowser.accept(authorizationUri(redirect, pkce.challenge(), state));
            code = receiver.awaitCode(timeout);
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("code_verifier", pkce.verifier());
        form.put("redirect_uri", redirect.toString());
        JsonNode token = postToken(form);
        String refresh = token.path("refresh_token").asString("");
        if (refresh.isEmpty()) {
            // access_type=offline + prompt=consent면 항상 온다. 안 오면 다음 실행에서 다시 로그인해야 한다.
            throw new IOException("구글이 리프레시 토큰을 주지 않았다");
        }
        secrets.put(refreshKey, refresh);
        return remember(token);
    }

    /** 저장된 리프레시 토큰으로 액세스 토큰을 받는다. 만료 1분 전까지는 메모리 값을 다시 쓴다. */
    public synchronized String accessToken() throws IOException, InterruptedException {
        if (accessToken != null && Instant.now().isBefore(accessExpiry.minusSeconds(60))) {
            return accessToken;
        }
        String refresh = secrets.get(refreshKey)
                .orElseThrow(() -> new IOException("구글 로그인이 필요하다"));
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", refresh);
        try {
            return remember(postToken(form));
        } catch (TokenException e) {
            if ("invalid_grant".equals(e.error)) {
                // 사용자가 권한을 철회했거나 토큰이 만료됐다. 다시 로그인하게 지운다.
                secrets.delete(refreshKey);
            }
            throw e;
        }
    }

    public synchronized void signOut() throws IOException {
        accessToken = null;
        secrets.delete(refreshKey);
    }

    /** 클라이언트가 바뀌면 다른 클라이언트의 토큰을 쓰거나 지우지 않게 클라이언트 ID별로 둔다. */
    static String refreshKey(String clientId) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(clientId.getBytes(StandardCharsets.UTF_8));
            return "google-refresh-" + HexFormat.of().formatHex(h, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    URI authorizationUri(URI redirect, String challenge, String state) {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("client_id", client.id());
        q.put("redirect_uri", redirect.toString());
        q.put("response_type", "code");
        q.put("scope", SCOPE);
        q.put("code_challenge", challenge);
        q.put("code_challenge_method", "S256");
        q.put("state", state);
        q.put("access_type", "offline");
        q.put("prompt", "consent");
        return URI.create(authEndpoint + "?" + encode(q));
    }

    private String remember(JsonNode token) throws IOException {
        String access = token.path("access_token").asString("");
        if (access.isEmpty()) {
            throw new IOException("토큰 응답에 access_token이 없다");
        }
        accessToken = access;
        accessExpiry = Instant.now().plusSeconds(token.path("expires_in").asLong(0));
        return access;
    }

    private JsonNode postToken(Map<String, String> form) throws IOException, InterruptedException {
        form.put("client_id", client.id());
        form.put("client_secret", client.secret());
        HttpRequest req = HttpRequest.newBuilder(tokenEndpoint)
                .timeout(timeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encode(form)))
                .build();
        HttpResponse<String> res;
        try {
            res = SheetsExporter.send(http, req, true);
        } catch (HttpTimeoutException e) {
            throw new IOException("구글 로그인 서버의 응답을 기다리다 시간이 지났습니다. 다시 시도하세요.", e);
        } catch (IOException e) {
            // 오프라인의 ConnectException은 메시지가 비어 있다. 인증서 오류 등은 메시지가 있어야 원인을 안다.
            String reason = e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            throw new IOException("구글 로그인 서버와 통신하지 못했습니다. 인터넷 연결을 확인하고 다시 시도하세요.\n(" + reason + ")", e);
        }
        JsonNode body;
        try {
            body = MAPPER.readTree(res.body());
        } catch (RuntimeException e) {
            throw new IOException("토큰 응답을 읽을 수 없다(HTTP " + res.statusCode() + ")");
        }
        if (res.statusCode() != 200) {
            // 오류 응답에는 error·error_description만 있다. 본문 전체는 넣지 않는다.
            throw new TokenException(body.path("error").asString("unknown"),
                    body.path("error_description").asString(""), res.statusCode());
        }
        return body;
    }

    static String encode(Map<String, String> params) {
        return params.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    static final class TokenException extends IOException {
        final String error;

        TokenException(String error, String description, int status) {
            super("구글 토큰 요청 실패(HTTP " + status + "): " + error + (description.isEmpty() ? "" : " " + description));
            this.error = error;
        }
    }
}
