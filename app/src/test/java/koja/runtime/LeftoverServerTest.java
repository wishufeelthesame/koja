package koja.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 앱이 어떻게 끝나도 엔진 서버가 GPU를 잡은 채 남지 않는지(절대 규칙 5, D-117). */
class LeftoverServerTest {
    /** 앱 역할. 서버를 띄우고 pid를 알린 뒤, 기다리거나 서버를 내리는 도중에 끝난다. */
    static final class FakeApp {
        public static void main(String[] args) throws Exception {
            LeftoverServer.cleanUp(Path.of(args[0]));
            LocalServer server = start(args[1]);
            System.out.println("SERVER_PID=" + server.pid());
            System.out.flush();
            if ("wait".equals(args[2])) {
                Thread.sleep(60_000);
            }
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

    @AfterEach
    void stopRecording() {
        LeftoverServer.forget();
    }

    @Test
    void serverStopsWhenAppExitsWhileClosing(@TempDir Path temp) throws Exception {
        Process app = app(temp.resolve("server"), "stubborn", "exit");
        ProcessHandle server = serverOf(app);
        try {
            assertTrue(app.waitFor(20, TimeUnit.SECONDS));
            assertTrue(exited(server), "앱이 끝났는데 서버(PID " + server.pid() + ")가 남아 있습니다");
        } finally {
            server.destroyForcibly();
        }
    }

    @Test
    void nextRunStopsServerLeftByKilledApp(@TempDir Path temp) throws Exception {
        // 윈도우 java.exe는 한글 인자를 코드 페이지에 따라 깨뜨리므로 영문 경로만 넘긴다.
        Path record = temp.resolve("server");
        Process app = app(record, "ok", "wait");
        ProcessHandle server = serverOf(app);
        try {
            app.destroyForcibly().waitFor();
            assertFalse(server.onExit().isDone(), "강제 종료에서는 종료 훅이 돌지 않아 서버가 남는다");

            LeftoverServer.cleanUp(record);

            assertFalse(server.isAlive(), "남은 서버(PID " + server.pid() + ")를 정리하지 않았습니다");
            assertFalse(Files.exists(record));
        } finally {
            server.destroyForcibly();
        }
    }

    @Test
    void leavesProcessAloneUnlessPidStartTimeAndExecutableAllMatch(@TempDir Path temp) throws Exception {
        Path record = temp.resolve("server");
        // koja가 띄운 것이 아닌 다른 프로그램 역할이다.
        Process other = new ProcessBuilder(FakeLocalServer.command("sleeper", 0)).start();
        try {
            String[] id = LeftoverServer.identity(other.toHandle()).orElseThrow().split("\n");
            long start = Long.parseLong(id[1]);
            for (String recorded : List.of(
                    id[0] + "\n" + (start - 1) + "\n" + id[2],
                    id[0] + "\n" + start + "\n" + id[2] + "2",
                    id[0] + "\n" + start,
                    id[0],
                    "",
                    "기록이 아님")) {
                Files.writeString(record, recorded);
                LeftoverServer.cleanUp(record);
                assertFalse(other.waitFor(100, TimeUnit.MILLISECONDS), "다른 프로세스를 끝냈습니다: " + recorded);
                assertFalse(Files.exists(record));
            }

            // 위에서 끝내지 않은 것이 정말 비교 때문인지 본다.
            Files.writeString(record, String.join("\n", id));
            LeftoverServer.cleanUp(record);
            assertFalse(other.isAlive());
        } finally {
            other.destroyForcibly();
        }
    }

    @Test
    void recordsServerOnlyWhileItRuns(@TempDir Path temp) throws Exception {
        Path record = temp.resolve("server");
        LeftoverServer.cleanUp(record);

        try (LocalServer server = start("ok")) {
            assertTrue(Files.readString(record).startsWith(server.pid() + "\n"));
        }

        assertFalse(Files.exists(record));
    }

    private static LocalServer start(String mode) throws IOException {
        return LocalServer.builder("leftover-test", port -> FakeLocalServer.command(mode, port))
                .healthCheck(LocalServer.HealthCheck.httpOk("/"))
                .startupTimeout(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(100))
                .shutdownGracePeriod(Duration.ofMillis(500))
                .start();
    }

    private static Process app(Path record, String mode, String then) throws IOException {
        List<String> command = new ArrayList<>(FakeLocalServer.command(mode, 0));
        command.set(command.indexOf(FakeLocalServer.class.getName()), FakeApp.class.getName());
        command.subList(command.size() - 2, command.size()).clear();
        command.addAll(List.of(record.toString(), mode, then));
        return new ProcessBuilder(command).redirectErrorStream(true).start();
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

    private static boolean exited(ProcessHandle server) throws Exception {
        try {
            server.onExit().get(3, TimeUnit.SECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        }
    }
}
