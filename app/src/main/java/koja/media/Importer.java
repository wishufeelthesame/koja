package koja.media;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import koja.core.ProjectFiles;
import koja.runtime.FileMoves;

/**
 * 가져오기 1단계: 원본 → audio.wav, proxy.mp4 (설계 4장). 인스턴스 하나로 한 번만 가져온다.
 * cancel()은 다른 스레드에서 불러도 된다.
 */
public final class Importer {
    /** 진행 상황. fraction은 0~1, 길이를 모르면 -1. */
    public interface Listener {
        void progress(String step, double fraction);
    }

    /** proxyEncoder가 null이면 프록시를 못 만들었다(D-038). warnings는 가져오기는 됐지만 사용자에게 알릴 것(D-116). */
    public record Result(long durationMs, String proxyEncoder, String proxyError, List<String> warnings) {}

    /** 취소와 결과 확정 중 먼저 온 쪽만 이긴다. */
    private enum State { RUNNING, CANCELLED, DONE }

    private static final int LOG_LINES = 20;
    /** 끝난 변환을 버리지 않도록 저장(1초)보다 오래 기다린다. 작업 스레드에서만 돈다. */
    private static final Duration LOCK_PATIENCE = Duration.ofSeconds(15);
    private static final Duration DELETE_PATIENCE = Duration.ofSeconds(1);
    /** 앱 종료를 붙잡는 한도. 임시 파일 둘과 옮긴 결과 둘의 DELETE_PATIENCE를 덮는다. */
    private static final Duration EXIT_PATIENCE = Duration.ofSeconds(4);

    private final String ffmpeg;
    private final List<String> encoders;
    private final List<String> av1Decode;
    private final AtomicReference<State> state = new AtomicReference<>(State.RUNNING);
    private volatile Process current;

    /** av1Decode는 AV1 입력에 먼저 시도할 디코드 옵션. 비어 있거나 실패하면 옵션 없이 한다. */
    public Importer(String ffmpeg, List<String> encoders, List<String> av1Decode) {
        this.ffmpeg = ffmpeg;
        this.encoders = encoders;
        this.av1Decode = av1Decode;
    }

    /** 취소를 받아들였으면 true. 결과가 이미 확정됐으면 아무것도 하지 않고 false이며, run은 성공한다. */
    public boolean cancel() {
        state.compareAndSet(State.RUNNING, State.CANCELLED);
        if (!cancelled()) {
            return false;
        }
        Process p = current;
        if (p != null) {
            p.destroyForcibly();
        }
        return true;
    }

    private boolean cancelled() {
        return state.get() == State.CANCELLED;
    }

    /**
     * 실패하면 IOException, 취소하면 CancellationException. 결과는 둘 다 끝난 뒤에만 audio.wav·proxy.mp4로 옮긴다.
     * 이미 있는 파일은 덮지 않고 실패한다. 이번 실행이 만든 파일만 지운다.
     * 옮긴 결과를 되돌리지 못하면 취소했더라도 남은 파일을 적은 IOException으로 알린다.
     * 도중에 앱이 끝나도 ffmpeg를 끝내고 임시 파일을 지운다.
     */
    public Result run(Path source, Path projectDir, Listener listener) throws IOException {
        Path src = source.toAbsolutePath();
        Path dir = projectDir.toAbsolutePath();
        Path audio = dir.resolve(ProjectFiles.AUDIO);
        Path proxy = dir.resolve(ProjectFiles.PROXY);
        for (Path out : List.of(audio, proxy)) {
            if (Files.exists(out)) {
                throw new IOException(out.getFileName() + "가 이미 있습니다: " + dir);
            }
        }
        CountDownLatch finished = new CountDownLatch(1);
        Thread exitHook = new Thread(() -> {
            cancel();
            try {
                finished.await(EXIT_PATIENCE.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "koja-import-shutdown");
        Runtime.getRuntime().addShutdownHook(exitHook);
        try {
            return convertInto(src, dir, audio, proxy, listener);
        } finally {
            finished.countDown();
            try {
                Runtime.getRuntime().removeShutdownHook(exitHook);
            } catch (IllegalStateException e) {
                // 이미 종료 중이다.
            }
        }
    }

    private Result convertInto(Path src, Path dir, Path audio, Path proxy, Listener listener) throws IOException {
        Path audioPart = Files.createTempFile(dir, "audio", ".wav.part");
        Path proxyPart = Files.createTempFile(dir, "proxy", ".mp4.part");
        List<Path> moved = new ArrayList<>();
        try {
            Result r = convert(src, audioPart, proxyPart, listener);
            moveWhenUnlocked(audioPart, audio);
            moved.add(audio);
            if (r.proxyEncoder() != null) {
                moveWhenUnlocked(proxyPart, proxy);
                moved.add(proxy);
            }
            // 여기서 확정한다. 뒤의 임시 파일 정리 중에는 취소를 받지 않는다.
            if (!state.compareAndSet(State.RUNNING, State.DONE)) {
                throw new CancellationException();
            }
            return r;
        } catch (IOException | CancellationException e) {
            List<String> left = moved.stream().filter(f -> !deleteQuietly(f)).map(f -> f.getFileName().toString()).toList();
            if (left.isEmpty()) {
                throw e;
            }
            // 남은 파일은 같은 폴더로 다시 가져오는 것을 막는다. 취소로 끝내면 사용자가 알 수 없다.
            throw new IOException((cancelled() ? "가져오기를 취소했지만 " : e.getMessage() + "\n\n") + String.join(", ", left)
                    + " 파일을 지우지 못했습니다. 다른 프로그램이 잡고 있을 수 있습니다. "
                    + "이 폴더로 다시 가져오려면 잠시 뒤 그 파일을 지우세요.\n" + dir, e);
        } finally {
            deleteQuietly(audioPart);
            deleteQuietly(proxyPart);
        }
    }

    /** 윈도우에서 백신·색인 프로그램이 방금 쓴 파일을 잠깐 잡고 있어도 변환 결과를 버리지 않는다(D-104). */
    private void moveWhenUnlocked(Path from, Path to) throws IOException {
        FileMoves.retry(() -> {
            if (cancelled()) {
                throw new CancellationException();
            }
            Files.move(from, to);
        }, LOCK_PATIENCE);
    }

    /** 지웠거나 없으면 true. 임시 파일은 정리하지 못해도 가져오기 결과나 먼저 난 오류를 바꾸지 않는다. */
    private static boolean deleteQuietly(Path file) {
        try {
            FileMoves.retry(() -> Files.deleteIfExists(file), DELETE_PATIENCE);
            return true;
        } catch (IOException e) {
            System.err.println("[koja] 가져오기 파일을 지우지 못함: " + e);
            return false;
        }
    }

    private Result convert(Path src, Path audioPart, Path proxyPart, Listener listener) throws IOException {
        listener.progress("영상 정보 읽는 중", -1);
        // 0이면 길이를 몰라 진행률 없이 돈다.
        Run info = exec(FfmpegArgs.probe(ffmpeg, src), 0, null, null);
        long durationMs = Math.max(0, info.durationMs);

        Run a = exec(FfmpegArgs.audio(ffmpeg, src, audioPart), durationMs, listener, "오디오 추출 중");
        if (a.exit != 0) {
            throw new IOException("오디오를 추출할 수 없습니다(오디오 트랙이 없거나 읽을 수 없는 파일).\n" + a.tail());
        }

        boolean truncated = a.truncated;
        int audioTracks = FfmpegArgs.audioTracks(info.streams);
        List<String> errors = new ArrayList<>();
        // 옵션 없이도 해 보므로 AV1 하드웨어가 없는 맥에서도 소프트웨어 디코더가 있는 ffmpeg면 된다.
        List<List<String>> decodes = av1Decode.isEmpty() || !FfmpegArgs.av1(info.streams)
                ? List.of(List.of()) : List.of(av1Decode, List.of());
        for (String encoder : encoders) {
            for (List<String> decode : decodes) {
                Run p = exec(FfmpegArgs.proxy(ffmpeg, decode, src, proxyPart, encoder), durationMs, listener,
                        "프록시 만드는 중 (" + encoder + ")");
                truncated |= p.truncated;
                if (p.exit == 0) {
                    return new Result(durationMs, encoder, null, warnings(audioTracks, truncated));
                }
                errors.add(encoder + ": " + p.tail());
            }
        }
        return new Result(durationMs, null,
                errors.isEmpty() ? "이 OS에서 쓸 H.264 인코더가 없습니다." : String.join("\n", errors),
                warnings(audioTracks, truncated));
    }

    private static List<String> warnings(int audioTracks, boolean truncated) {
        List<String> warnings = new ArrayList<>();
        if (truncated) {
            // 영상만 잘려도 같은 로그가 나온다. 발언이 빠졌는지는 알 수 없다.
            warnings.add("원본 파일의 일부를 읽지 못해 읽은 부분만 처리합니다. 발언이 빠졌을 수 있습니다. "
                    + "복사나 다운로드가 덜 끝난 파일이면 다시 받아 새로 가져오세요.");
        }
        if (audioTracks > 1) {
            warnings.add("오디오 트랙이 " + audioTracks + "개인데 첫 번째 트랙만 씁니다. "
                    + "다른 트랙에만 녹음된 발언은 전사와 검수 영상에 나오지 않습니다.");
        }
        return List.copyOf(warnings);
    }

    /**
     * log는 stderr 마지막 몇 줄이다. 나머지는 줄이 밀려나도 남게 읽으면서 뽑는다.
     * durationMs는 처음 본 Duration(없으면 -1), streams는 입력 트랙 줄, truncated는 원본이 끊겼다는 로그가 있었는지.
     */
    private record Run(int exit, List<String> log, long durationMs, List<String> streams, boolean truncated) {
        String tail() {
            return String.join("\n", log);
        }
    }

    private Run exec(List<String> args, long durationMs, Listener listener, String step) throws IOException {
        if (cancelled()) {
            throw new CancellationException();
        }
        Process p;
        try {
            p = new ProcessBuilder(args).start();
        } catch (IOException e) {
            throw new IOException("ffmpeg를 실행할 수 없습니다(" + ffmpeg + "). PATH에 ffmpeg를 두거나 KOJA_FFMPEG를 지정하세요.", e);
        }
        current = p;
        try {
            // start() 도중 cancel()이 불렸으면 current가 비어 있어 종료하지 못했다.
            if (cancelled()) {
                throw new CancellationException();
            }
            p.getOutputStream().close();
            ArrayDeque<String> log = new ArrayDeque<>();
            AtomicLong duration = new AtomicLong(-1);
            List<String> streams = new ArrayList<>();
            AtomicBoolean truncated = new AtomicBoolean();
            // stderr를 따로 비우지 않으면 파이프가 차서 ffmpeg가 멈춘다.
            Thread drain = Thread.ofVirtual().start(() -> readLines(p.getErrorStream(), line -> {
                if (duration.get() < 0) {
                    FfmpegArgs.durationMs(line).ifPresent(duration::set);
                }
                if (FfmpegArgs.truncated(line)) {
                    truncated.set(true);
                }
                synchronized (log) {
                    if (line.stripLeading().startsWith("Stream #0:")) {
                        streams.add(line);
                    }
                    log.addLast(line);
                    if (log.size() > LOG_LINES) {
                        log.removeFirst();
                    }
                }
            }));
            readLines(p.getInputStream(), line -> {
                long ms = FfmpegArgs.progressMs(line);
                if (listener != null && ms >= 0) {
                    listener.progress(step, durationMs > 0 ? Math.min(1, (double) ms / durationMs) : -1);
                }
            });
            int exit = p.waitFor();
            drain.join();
            if (cancelled()) {
                throw new CancellationException();
            }
            synchronized (log) {
                return new Run(exit, List.copyOf(log), duration.get(), List.copyOf(streams), truncated.get());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } finally {
            p.destroyForcibly();
            current = null;
        }
    }

    private static void readLines(InputStream in, Consumer<String> sink) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) {
                sink.accept(line);
            }
        } catch (IOException e) {
            // 프로세스를 강제 종료하면 파이프가 끊긴다. 결과는 종료 코드로 판단한다.
        }
    }
}
