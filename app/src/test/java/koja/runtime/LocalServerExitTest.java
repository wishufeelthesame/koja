package koja.runtime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 엔진을 내리는 도중 앱이 끝나도 서버가 GPU를 잡은 채 남지 않는지(절대 규칙 5, D-117). */
class LocalServerExitTest {
    /** 앱 역할. 종료 신호에 늦게 반응하는 서버를 띄우고, 내리는 도중에 끝난다. */
    static final class FakeApp {
        public static void main(String[] args) throws Exception {
            LocalServer server = LocalServer.builder("exit-test", port -> FakeLocalServer.command("stubborn", port))
                    .healthCheck(LocalServer.HealthCheck.httpOk("/"))
                    .startupTimeout(Duration.ofSeconds(15))
                    .pollInterval(Duration.ofMillis(100))
                    .shutdownGracePeriod(Duration.ofMillis(500))
                    .start();
            System.out.println("SERVER_PID=" + server.pid());
            System.out.flush();
            Thread worker = new Thread(() -> {
                try {
                    server.close();
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            // 처리 창의 작업 스레드처럼 데몬이라 JVM이 기다려 주지 않는다.
            worker.setDaemon(true);
            worker.start();
            Thread.sleep(100);
            System.exit(0);
        }
    }

    @Test
    void serverStopsWhenAppExitsWhileClosing() throws Exception {
        List<String> command = new ArrayList<>(FakeLocalServer.command("", 0));
        int main = command.indexOf(FakeLocalServer.class.getName());
        command.set(main, FakeApp.class.getName());
        Process app = new ProcessBuilder(command.subList(0, main + 1)).redirectErrorStream(true).start();
        ProcessHandle server = serverOf(app);
        try {
            assertTrue(app.waitFor(20, TimeUnit.SECONDS));
            assertDoesNotThrow(() -> server.onExit().get(3, TimeUnit.SECONDS),
                    "앱이 끝났는데 서버(PID " + server.pid() + ")가 남아 있습니다");
        } finally {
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
