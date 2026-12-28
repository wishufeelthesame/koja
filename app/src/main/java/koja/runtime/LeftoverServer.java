package koja.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * 앱이 강제 종료돼 남은 엔진 서버를 다음 처리가 시작될 때 끝낸다(절대 규칙 5, D-117).
 * 띄운 서버의 PID·시작 시각·실행 파일을 적어 두고, 셋이 모두 같은 프로세스만 끝낸다. PID는 다른 프로그램이 다시 쓸 수 있다.
 */
public final class LeftoverServer {
    private static volatile Path recordFile;

    private LeftoverServer() {}

    /**
     * 지난번에 남은 서버를 끝내고, 이제부터 띄우는 서버를 {@code file}에 적는다. 끝내지 못하면 두 서버가 GPU를 같이 쓰지 않게 던진다.
     * 다른 앱이 쓰는 중인 서버를 끝내지 않도록 처리 잠금({@link AppPaths#pipelineLockFile})을 잡은 뒤에만 부른다.
     */
    public static void cleanUp(Path file) throws IOException {
        recordFile = file;
        Optional<ProcessHandle> left = find(file);
        if (left.isPresent()) {
            LocalServer.killTree(left.get());
        }
        stopped();
    }

    /** 서버를 띄운 직후 적는다. */
    static void started(ProcessHandle server) {
        Path file = recordFile;
        Optional<String> identity = identity(server);
        if (file == null || identity.isEmpty()) {
            return;
        }
        try {
            Files.writeString(file, identity.get(), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // 강제 종료에 대비한 기록일 뿐이라, 못 적었다고 처리를 막지 않는다.
        }
    }

    /** 서버가 끝난 것을 확인한 뒤 지운다. */
    static void stopped() {
        Path file = recordFile;
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // 남아 있어도 이미 끝난 프로세스라 다음 실행에서 맞는 것이 없다.
        }
    }

    /** 테스트가 끝난 뒤 기록을 멈춘다. */
    static void forget() {
        recordFile = null;
    }

    private static Optional<ProcessHandle> find(Path file) {
        try {
            String recorded = Files.readString(file, StandardCharsets.UTF_8);
            long pid = Long.parseLong(recorded.lines().findFirst().orElse(""));
            return ProcessHandle.of(pid).filter(p -> identity(p).filter(recorded::equals).isPresent());
        } catch (IOException | NumberFormatException e) {
            // 기록이 없거나 쓰다 만 것이다. 어느 프로세스인지 모르면 끝내지 않는다.
            return Optional.empty();
        }
    }

    /** PID, 시작 시각(ms), 실행 파일을 한 줄씩. OS가 하나라도 알려 주지 않으면 비어 있다. */
    static Optional<String> identity(ProcessHandle process) {
        ProcessHandle.Info info = process.info();
        return info.startInstant().flatMap(start -> info.command()
                .map(command -> process.pid() + "\n" + start.toEpochMilli() + "\n" + command));
    }
}
