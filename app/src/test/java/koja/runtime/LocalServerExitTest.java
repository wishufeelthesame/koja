package koja.runtime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 엔진을 내리는 도중 앱이 끝나도 서버가 GPU를 잡은 채 남지 않고, 앱도 바로 끝나는지(절대 규칙 5, D-117). */
class LocalServerExitTest {
    /**
     * 앱 역할. 종료 신호에 늦게 반응하는 서버를 띄우고, 끝나지 않는 HTTP 요청이 있는 채로 내리는 도중에 끝난다.
     * 인자는 작업 스레드가 닫기 전과 앱이 끝나기 전에 기다릴 시간(ms)이다. 짧은 쪽이 먼저 닫는다.
     */
    static final class FakeApp {
        /** 연결만 받고 응답하지 않는다. 참조를 놓으면 GC가 닫아 요청이 끝나므로 필드로 잡아 둔다. */
        private static ServerSocket silent;

        public static void main(String[] args) throws Exception {
            long workerDelay = Long.parseLong(args[0]);
            long exitDelay = Long.parseLong(args[1]);
            LocalServer server = LocalServer.builder("exit-test", port -> FakeLocalServer.command("stubborn", port))
                    .healthCheck(LocalServer.HealthCheck.httpOk("/"))
                    .startupTimeout(Duration.ofSeconds(15))
                    .pollInterval(Duration.ofMillis(100))
                    .shutdownGracePeriod(Duration.ofMillis(500))
                    .start();
            silent = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"));
            URI silentUri = URI.create("http://127.0.0.1:" + silent.getLocalPort() + "/");
            server.httpClient().sendAsync(
                    HttpRequest.newBuilder(silentUri).build(), HttpResponse.BodyHandlers.discarding());
            System.out.println("SERVER_PID=" + server.pid());
            System.out.flush();
            Thread worker = new Thread(() -> {
                try {
                    Thread.sleep(workerDelay);
                    server.close();
                } catch (IOException | InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
            // 처리 창의 작업 스레드처럼 데몬이라 JVM이 기다려 주지 않는다.
            worker.setDaemon(true);
            worker.start();
            Thread.sleep(exitDelay);
            System.exit(0);
        }
    }

    @Test
    void appExitsAndServerStopsWhenWorkerClosesFirst() throws Exception {
        assertAppExitsAndServerStops(0, 100);
    }

    @Test
    void appExitsAndServerStopsWhenShutdownHookClosesFirst() throws Exception {
        assertAppExitsAndServerStops(100, 0);
    }

    private static void assertAppExitsAndServerStops(long workerDelay, long exitDelay) throws Exception {
        List<String> command = new ArrayList<>(FakeLocalServer.command("", 0));
        int main = command.indexOf(FakeLocalServer.class.getName());
        command.set(main, FakeApp.class.getName());
        command.set(main + 1, Long.toString(workerDelay));
        command.set(main + 2, Long.toString(exitDelay));
        Process app = new ProcessBuilder(command).redirectErrorStream(true).start();
        ProcessHandle server = serverOf(app);
        try {
            assertTrue(app.waitFor(10, TimeUnit.SECONDS), "끝나지 않은 HTTP 요청 때문에 앱이 끝나지 않습니다");
            assertDoesNotThrow(() -> server.onExit().get(3, TimeUnit.SECONDS),
                    "앱이 끝났는데 서버(PID " + server.pid() + ")가 남아 있습니다");
        } finally {
            app.destroyForcibly();
            server.destroyForcibly();
        }
    }

    private static ProcessHandle serverOf(Process app) throws IOException {
        StringBuilder output = new StringBuilder();
        BufferedReader reader = app.inputReader();
        for (String line; (line = reader.readLine()) != null; ) {
            if (line.startsWith("SERVER_PID=")) {
                return ProcessHandle.of(Long.parseLong(line.substring("SERVER_PID=".length()).trim())).orElseThrow();
            }
            output.append(line).append('\n');
        }
        throw new AssertionError("서버가 뜨지 않았습니다:\n" + output);
    }
}
