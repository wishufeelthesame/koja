package koja.ui;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.TextArea;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;
import koja.core.Glossary;
import koja.core.Project;
import koja.core.ProjectFiles;
import koja.core.ProjectStore;
import koja.core.StageStore;
import koja.core.TranslationValidator;
import koja.engine.Diarizer;
import koja.engine.LlamaModel;
import koja.engine.LlamaServerClient;
import koja.engine.LlmClient;
import koja.engine.LocalEngines;
import koja.engine.Pipeline;
import koja.engine.Transcriber;
import koja.runtime.AppPaths;
import koja.runtime.AppSettings;
import koja.runtime.AppSettings.LoadResult;
import koja.runtime.EngineStore;
import koja.runtime.LocalServer;
import koja.runtime.ModelStore;
import koja.runtime.ModelStore.CancelToken;
import koja.runtime.ModelStore.ModelSpec;
import koja.runtime.WhisperServer;

/**
 * 처리 창: 빠진 모델·엔진(윈도우)을 받고(처음 한 번) STT → 화자 구분 → 5단계 구조화 → 7단계 번역을 돌린다(D-072·D-074·D-078·D-080·D-081·D-087).
 * FX 스레드에서 부른다. 끝나면 onDone(저장된 프로젝트)을, 취소·실패면 안내한 뒤 onStopped를 부른다.
 * 완료된 단계는 남아 다시 실행하면 이어서 한다.
 */
final class PipelineDialog {
    private PipelineDialog() {}

    static void run(Window owner, Path projectFile, Consumer<Project> onDone, Runnable onStopped) {
        // 폴더의 stt.json·diar.json·rows.json·translation.json은 project.json의 것이다. 같은 폴더의 다른 json으로 돌리면 덮어쓴다.
        if (!ProjectFiles.PROJECT.equals(projectFile.getFileName().toString())) {
            alert(owner, Alert.AlertType.ERROR, "처리할 수 없습니다", ProjectFiles.PROJECT
                    + "만 처리할 수 있습니다. 가져오기로 만든 프로젝트 폴더의 " + ProjectFiles.PROJECT + "를 여세요.");
            return;
        }
        boolean stt;
        boolean diar;
        boolean rebuildsRows;
        boolean translate;
        Project project;
        String expectedStamp;
        try {
            ProjectStore.Loaded loaded = KojaApp.loadProject(projectFile);
            project = loaded.project();
            expectedStamp = loaded.sha256();
            stt = Pipeline.pending(projectFile, project, Pipeline.STT);
            diar = Pipeline.pending(projectFile, project, Pipeline.DIAR);
            rebuildsRows = Pipeline.rebuildsRows(projectFile, project);
            translate = Pipeline.pending(projectFile, project, Pipeline.TRANSLATE);
        } catch (IOException e) {
            alert(owner, Alert.AlertType.ERROR, "처리할 수 없습니다", e.getMessage());
            return;
        }
        // audio.wav가 이 프로젝트의 가져오기 결과인지 본다. 다른 영상 가져오기가 남긴 폴더에 만든 더미 등은 거부한다.
        Project.Stage imported = project.stages() == null ? null : project.stages().get("import");
        if (imported == null || !imported.done()) {
            alert(owner, Alert.AlertType.ERROR, "처리할 수 없습니다", "가져오기로 만든 프로젝트가 아닙니다. 파일 → 가져오기로 영상을 가져오세요.");
            return;
        }
        // rows.json이 손상되었거나 project.json과 불일치하면 확인 후 다시 만든다. 옛 파일은 새 결과를 저장할 때 바뀐다(D-110).
        RowsFileCheck rowsCheck = inspectRowsFile(projectFile, project);
        Set<String> redo = Set.of();
        if (rowsCheck.state() == RowsFileState.ACCESS_ERROR) {
            alert(owner, Alert.AlertType.ERROR, "처리할 수 없습니다",
                    "rows.json 파일에 접근할 수 없습니다(" + rowsCheck.detail()
                            + ").\n파일을 지우지 말고 권한이나 잠금 상태를 해결한 뒤 다시 실행하세요.");
            return;
        } else if (rowsCheck.state() == RowsFileState.CORRUPT || rowsCheck.state() == RowsFileState.MISMATCH) {
            String title = rowsCheck.state() == RowsFileState.CORRUPT ? "손상된 rows.json 복구" : "일치하지 않는 rows.json 교체";
            String reason = rowsCheck.state() == RowsFileState.CORRUPT
                    ? "rows.json이 손상되어 읽을 수 없습니다(" + rowsCheck.detail() + ")."
                    : "현재 폴더의 rows.json이 이 project.json의 구조화 결과와 일치하지 않습니다.";
            String message = reason + "\n"
                    + (hasSavedReviewState(project)
                            ? "저장된 검수 내용(행 " + project.rows().size() + "개, 숨긴 구간 " + project.ignoredSegIds().size()
                                    + "개)을 구조화·번역 결과로 새로 만들고 rows.json을 다시 생성할까요?"
                            : "기존 rows.json을 교체하고 구조화·번역을 다시 실행할까요?");
            if (!confirm(owner, title, message)) {
                return;
            }
            redo = Set.of(Pipeline.ROWS);
            rebuildsRows = true;
            translate = true;
        } else if (rowsCheck.state() == RowsFileState.TYPE_CHANGED && !rebuildsRows) {
            // 이미 행을 다시 만들 차례면 아래 확인으로 충분하다. 그때도 지정한 유형으로 만든다.
            if (hasSavedReviewState(project)
                    && !confirm(owner, "바꾼 영상 유형으로 다시 만들기", typeChangedMessage(project, rowsCheck.detail()))) {
                return;
            }
            redo = Set.of(Pipeline.ROWS);
            rebuildsRows = true;
            translate = true;
        } else if (hasSavedReviewState(project) && rebuildsRows && !confirm(owner, "행 다시 만들기",
                "저장된 검수 내용(행 " + project.rows().size() + "개, 숨긴 구간 " + project.ignoredSegIds().size()
                        + "개)을 구조화·번역 결과로 새로 만듭니다. 계속할까요?")) {
            return;
        }
        // 번역까지 끝났는데 일본어가 빈 행이 남았으면 그 행만 다시 번역할지 묻는다(D-108).
        long untranslated = project.rows().stream().filter(TranslationValidator::needsTranslation).count();
        if (!rebuildsRows && !translate && untranslated > 0) {
            if (!confirm(owner, "번역이 빈 행 다시 번역", "모든 단계가 끝났고, 일본어 칸이 빈 행이 " + untranslated
                    + "개 있습니다. 이 행만 다시 번역할까요?\n"
                    + "이미 채워진 번역은 바꾸지 않습니다. 일부러 비워 둔 칸도 함께 채워집니다.")) {
                return;
            }
            redo = Set.of(Pipeline.TRANSLATE);
            translate = true;
        }
        // 모델 다운로드를 시작하기 전에 오디오 존재를 먼저 본다(더미 프로젝트 등).
        if ((stt || diar) && !Files.isRegularFile(projectFile.toAbsolutePath().resolveSibling(ProjectFiles.AUDIO))) {
            alert(owner, Alert.AlertType.ERROR, "처리할 수 없습니다", ProjectFiles.AUDIO
                    + "가 프로젝트 폴더에 없습니다. 파일 → 가져오기로 영상을 가져오세요.");
            return;
        }
        LoadResult settingsResult = AppSettings.loadSafely();
        if (settingsResult.hasWarning()) {
            alert(owner, Alert.AlertType.WARNING, "설정 기본값 사용", settingsResult.warning());
        }
        LlamaModel llmModel = SettingsDialog.resolveModel(settingsResult.settings());
        String glossaryId = resolveGlossaryId(settingsResult.settings());
        // 모델·엔진 다운로드 필요 여부를 구조화·번역 둘 다 기준으로 판정한다(발언 0개·번역 대상 0행이면 LLM 미사용, D-074·D-080).
        boolean needLlmDownload = needsLlm(rebuildsRows, translate, stt, projectFile, project);
        Set<String> redoStages = redo;
        // Pipeline은 STT·화자 구분을 새로 돌리지 않으면 있던 검수 내용을 번역까지 끝난 뒤에 바꾼다(D-118).
        boolean keepsReview = rebuildsRows && !stt && !diar && hasSavedReviewState(project);

        Path modelsDir;
        Path enginesDir;
        Path glossaryDir;
        try {
            modelsDir = AppPaths.modelsDir();
            enginesDir = AppPaths.enginesDir();
            glossaryDir = LocalEngines.glossaryDir();
        } catch (IllegalStateException e) {
            alert(owner, Alert.AlertType.ERROR, "처리할 수 없습니다", e.getMessage());
            return;
        }
        // 번역이 예정돼 있으면 대용량 모델 다운로드·STT 전에 용어집을 먼저 확인한다(D-079·D-087).
        if (translate) {
            try {
                validateGlossary(glossaryId, glossaryDir);
            } catch (IOException e) {
                alert(owner, Alert.AlertType.ERROR, "처리할 수 없습니다", e.getMessage());
                return;
            }
        }
        if (stt) {
            try {
                WhisperServer.requireExecutable();
            } catch (IOException e) {
                alert(owner, Alert.AlertType.ERROR, "처리할 수 없습니다", e.getMessage());
                return;
            }
        }
        ModelStore store = new ModelStore(modelsDir);
        EngineStore engines = new EngineStore(enginesDir);
        List<ModelSpec> missing = missingModels(store, stt, diar, needLlmDownload, llmModel);
        List<ModelSpec> ensure = modelsToEnsure(store, stt, diar, needLlmDownload, llmModel);
        List<EngineStore.Engine> requiredEngines = EngineStore.required(stt, needLlmDownload);
        List<EngineStore.Engine> missingEngines = engines.missing(requiredEngines);
        if ((!missing.isEmpty() || !missingEngines.isEmpty())
                && !confirmDownload(owner, store, missing, engines, missingEngines, needLlmDownload ? llmModel : null)) {
            store.close();
            engines.close();
            return;
        }
        CancelToken token = new CancelToken();
        Label step = new Label("준비 중");
        ProgressBar bar = new ProgressBar(-1);
        bar.setMaxWidth(Double.MAX_VALUE);
        Button cancel = new Button("취소");

        Task<Project> task = new Task<>() {
            @Override
            protected Project call() throws Exception {
                // Pipeline 잠금은 이 JVM 안에서만 통한다. 앱을 두 번 띄워도 GPU 단계가 겹치지 않게 OS 파일 잠금을 건다(절대 규칙 5).
                Path lockFile = AppPaths.pipelineLockFile();
                Files.createDirectories(lockFile.getParent());
                try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                        FileLock lock = channel.tryLock()) {
                    if (lock == null) {
                        throw new IOException("다른 koja 창에서 전사·화자 구분·구조화·번역을 하고 있습니다. 끝난 뒤 다시 실행하세요.");
                    }
                    return process();
                }
            }

            private Project process() throws Exception {
                long engineBytes = EngineStore.downloadSize(missingEngines);
                long total = engineBytes + ensure.stream().mapToLong(ModelSpec::expectedSize).sum();
                if (!missingEngines.isEmpty()) {
                    updateMessage("엔진 받는 중: " + missingEngines.stream().map(EngineStore.Engine::dir)
                            .collect(Collectors.joining(", ")));
                }
                // 확인창에서 보인 엔진만 받는다. 정리는 필요한 엔진 전체를 보고 지난번에 못 지운 zip을 지운다.
                engines.install(missingEngines, (done, unused) -> updateProgress(done, total), token);
                engines.cleanup(requiredEngines);
                long before = engineBytes;
                for (int i = 0; i < ensure.size(); i++) {
                    ModelSpec spec = ensure.get(i);
                    updateMessage("모델 확인·받는 중 (" + (i + 1) + "/" + ensure.size() + "): " + spec.relativePath());
                    long offset = before;
                    store.ensureDownloaded(spec, (done, unused) -> updateProgress(offset + done, total), token);
                    before += spec.expectedSize();
                }
                Pipeline.Opener<LlmClient> llmOpener = openLlm(store, llmModel);
                return executePipeline(projectFile, LocalEngines.transcriber(store), LocalEngines.diarizer(store),
                        llmOpener, glossaryId, glossaryDir, expectedStamp, redoStages, (stage, f) -> {
                            updateMessage(label(stage, llmModel));
                            updateProgress(f < 0 ? -1 : f, 1);
                        });
            }
        };
        step.textProperty().bind(task.messageProperty());
        bar.progressProperty().bind(task.progressProperty());

        Stage dialog = new Stage();
        dialog.initOwner(owner);
        dialog.initModality(Modality.WINDOW_MODAL);
        dialog.setTitle("전사·화자 구분·구조화·번역 - " + projectFile.toAbsolutePath().getParent().getFileName());
        VBox box = new VBox(10, step, bar, cancel);
        box.setPadding(new Insets(16));
        dialog.setScene(new Scene(box, 500, 140));

        Thread worker = new Thread(task, "koja-pipeline");
        worker.setDaemon(true);
        // 작업 스레드가 엔진(서버 프로세스)을 내리고 끝나야 창이 닫힌다. 그 전에 다시 실행하면 GPU를 둘이 쓰게 된다.
        Runnable stop = () -> {
            cancel.setDisable(true);
            step.textProperty().unbind();
            step.setText("취소하는 중 (엔진을 내리고 있습니다)");
            token.cancel();
            worker.interrupt();
        };
        cancel.setOnAction(e -> stop.run());
        dialog.setOnCloseRequest(e -> {
            e.consume();
            stop.run();
        });

        task.setOnSucceeded(e -> {
            dialog.close();
            store.close();
            engines.close();
            onDone.accept(task.getValue());
        });
        task.setOnFailed(e -> {
            dialog.close();
            store.close();
            engines.close();
            Throwable t = task.getException();
            // 모델 해시 검사 중 interrupt는 ClosedByInterruptException 등으로 올 수 있어 사용자가 누른 취소를 기준으로 본다.
            boolean cancelled = token.isCancelled() || t instanceof InterruptedException || t instanceof CancellationException;
            boolean conflict = !cancelled && t instanceof ProjectStore.ConflictException;
            if (conflict) {
                alert(owner, Alert.AlertType.ERROR, "저장 충돌",
                        (t.getMessage() == null ? t.toString() : t.getMessage())
                                + "\n\n다른 창에서 저장한 내용을 보존하기 위해 처리 결과를 덮어쓰지 않았습니다. 최신 프로젝트를 다시 불러옵니다.");
            } else {
                Alert alert = stoppedAlert(cancelled, t, keepsReview && reviewKept(projectFile, project));
                alert.initOwner(owner);
                alert.showAndWait();
            }
            // 끝난 단계가 디스크에 저장됐다. 화면이 옛 프로젝트를 들고 있으면 저장할 때 그 완료 표시를 덮는다.
            onStopped.run();
        });

        dialog.show();
        worker.start();
    }

    /** 서버 로그는 최대 100줄이라 본문에 넣으면 안내와 단추가 화면 밖으로 밀린다. 접어 둔 세부정보에 넣는다(D-117). */
    static Alert stoppedAlert(boolean cancelled, Throwable t, boolean keepsReview) {
        Alert alert = new Alert(cancelled ? Alert.AlertType.INFORMATION : Alert.AlertType.ERROR,
                stoppedMessage(cancelled, t, keepsReview));
        alert.setHeaderText(cancelled ? "취소했습니다" : "처리에 실패했습니다");
        List<String> logs = LocalServer.logsOf(t);
        if (!cancelled && !logs.isEmpty()) {
            TextArea log = new TextArea(String.join("\n", logs));
            log.setEditable(false);
            alert.getDialogPane().setExpandableContent(log);
        }
        return alert;
    }

    /** 취소·실패 안내. 중간 저장은 실패해도 번역을 이어 가므로(D-108) 번역한 묶음이 모두 남았다고 말하지 않는다. */
    static String stoppedMessage(boolean cancelled, Throwable t, boolean keepsReview) {
        return (cancelled ? "" : (t.getMessage() == null ? t.toString() : t.getMessage()) + "\n\n")
                + (keepsReview
                        ? "새로 만들던 행과 번역은 저장하지 않았고, 저장된 검수 내용은 그대로입니다. 받은 모델은 남아 있습니다."
                                + " 다시 실행하면 구조화부터 다시 합니다(처리 → 전사·화자 구분·구조화·번역 실행)."
                        : "끝난 단계, 저장된 번역, 받은 모델은 남아 있습니다. 다시 실행하면 이어서 합니다(처리 → 전사·화자 구분·구조화·번역 실행)."
                                + " 저장하지 못한 번역은 그때 다시 번역합니다.")
                + (cancelled ? "" : "\n오류가 " + ProjectFiles.STT + "·" + ProjectFiles.DIAR + "·"
                        + ProjectFiles.ROWS + "·" + ProjectFiles.TRANSLATION
                        + "의 형식·내용이 잘못됐다는 것이면 그 파일을 지우고 다시 실행하면 그 단계부터 다시 합니다."
                        + " 권한·잠금 오류면 지우지 말고 원인을 해결한 뒤 다시 실행하세요.");
    }

    /** 새로 만들어지는 것과 남는 것은 {@link Pipeline}이 실제로 바꾸는 것과 같아야 한다(D-118). */
    static String typeChangedMessage(Project project, String builtType) {
        return "지금 행은 영상 유형 '" + builtType + "'에 맞춰 만들었는데, 지정한 유형은 '"
                + ReviewCells.videoTypeLabel(project.videoType()) + "'입니다. 지정한 유형으로 구조화와 번역을 다시 할까요?\n\n"
                + "새로 만드는 것: 행 " + project.rows().size() + "개, 숨긴 구간 " + project.ignoredSegIds().size()
                + "개, 일본어 번역. 직접 고친 글·종류·화자 지정·확인 표시와 나누거나 병합한 행이 사라집니다.\n"
                + "그대로 두는 것: 음성 인식·화자 구분 결과, 화자 이름, 영상 정보.\n\n"
                + "번역까지 끝나야 바뀝니다. 도중에 취소하거나 실패하면 지금 검수 내용이 남습니다.\n"
                + "지금 행을 계속 쓰려면 취소한 뒤 영상 유형을 되돌리고 저장하세요.";
    }

    /** 저장된 검수 내용이 처리 전과 같은지. 새 결과를 저장한 뒤 엔진을 내리다 실패할 수도 있어 디스크를 본다(D-118). */
    static boolean reviewKept(Path projectFile, Project before) {
        try {
            Project now = KojaApp.loadProject(projectFile).project();
            return now.rows().equals(before.rows()) && now.ignoredSegIds().equals(before.ignoredSegIds());
        } catch (IOException e) {
            return false;
        }
    }

    static boolean hasSavedReviewState(Project project) {
        return !project.rows().isEmpty() || !project.ignoredSegIds().isEmpty();
    }

    enum RowsFileState { OK, CORRUPT, MISMATCH, TYPE_CHANGED, ACCESS_ERROR }

    record RowsFileCheck(RowsFileState state, String detail) {}

    /**
     * 완료 표시가 있는 구조화 rows.json의 상태를 판별한다. TYPE_CHANGED의 detail은 rows.json을 만든 유형의 이름이다(D-118).
     * 파일 접근 오류(권한·잠금)는 손상과 구분해 파일을 삭제하지 않고 오류로 알린다.
     */
    static RowsFileCheck inspectRowsFile(Path projectFile, Project project) {
        Project.Stage stage = project.stages() == null ? null : project.stages().get(Pipeline.ROWS);
        if (stage == null || !stage.done() || "segment-1to1".equals(stage.engine())) {
            return new RowsFileCheck(RowsFileState.OK, null);
        }
        Path rowsFile = projectFile.toAbsolutePath().resolveSibling(ProjectFiles.ROWS);
        if (!Files.isRegularFile(rowsFile)) {
            return new RowsFileCheck(RowsFileState.OK, null);
        }
        StageStore.RowsResult loaded;
        try {
            loaded = StageStore.loadRows(rowsFile);
        } catch (FileSystemException e) {
            return new RowsFileCheck(RowsFileState.ACCESS_ERROR, e.getMessage() == null ? e.toString() : e.getMessage());
        } catch (IOException e) {
            return new RowsFileCheck(RowsFileState.CORRUPT, e.getMessage() == null ? e.toString() : e.getMessage());
        }
        if (!ReviewEdits.isConsistentWithProject(project, stage.engine(), loaded)) {
            return new RowsFileCheck(RowsFileState.MISMATCH, "엔진 또는 구간 불일치");
        }
        // project.json의 유형은 사용자가 지정했을 때만 있다. 자동 판별한 유형은 rows.json에만 있다.
        if (project.videoType() != null && project.videoType() != loaded.videoType()) {
            return new RowsFileCheck(RowsFileState.TYPE_CHANGED, ReviewCells.videoTypeLabel(loaded.videoType()));
        }
        return new RowsFileCheck(RowsFileState.OK, null);
    }

    /** 설정의 용어집 ID를 번역 단계에 넘길 값으로 정규화한다. 빈 문자열("사용 안 함")이면 null. */
    static String resolveGlossaryId(AppSettings settings) {
        String raw = settings == null ? AppSettings.DEFAULT_GLOSSARY : settings.glossary();
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    /** 번역 단계를 돌리기 전에 설정 용어집이 실제로 읽히는지 확인한다(대용량 모델 다운로드·STT 전 빠른 실패). */
    static Glossary validateGlossary(String glossaryId, Path glossaryDir) throws IOException {
        return Glossary.load(glossaryId, glossaryDir);
    }

    /**
     * 구조화(5단계)와 번역(7단계)에 같은 Opener 객체를 넘겨 llama-server 하나를 이어 쓰고 끝나면 닫는다(D-081, 절대 규칙 5).
     */
    static Project executePipeline(
            Path projectFile,
            Pipeline.Opener<? extends Transcriber> stt,
            Pipeline.Opener<? extends Diarizer> diar,
            Pipeline.Opener<? extends LlmClient> llmOpener,
            String glossaryId,
            Path glossaryDir,
            Pipeline.Listener listener) throws IOException, InterruptedException {
        return executePipeline(projectFile, stt, diar, llmOpener, glossaryId, glossaryDir, null, Set.of(), listener);
    }

    /**
     * 승인 시점 지문({@code expectedStamp})을 함께 넘겨 다운로드·대기 중 외부 저장과 충돌하면 중단한다(D-087).
     * {@code redo}는 사용자가 다시 돌리겠다고 확인한 단계다(D-108·D-110).
     */
    static Project executePipeline(
            Path projectFile,
            Pipeline.Opener<? extends Transcriber> stt,
            Pipeline.Opener<? extends Diarizer> diar,
            Pipeline.Opener<? extends LlmClient> llmOpener,
            String glossaryId,
            Path glossaryDir,
            String expectedStamp,
            Set<String> redo,
            Pipeline.Listener listener) throws IOException, InterruptedException {
        return Pipeline.run(projectFile, stt, diar, llmOpener, llmOpener, glossaryId, glossaryDir, expectedStamp, redo,
                listener);
    }

    static boolean needsLlm(
            boolean rebuildsRows, boolean translatePending, boolean sttPending, Path projectFile, Project project) {
        if (rebuildsRows) {
            if (sttPending || !project.sttSegments().isEmpty()) {
                return true;
            }
            Path sttFile = projectFile.toAbsolutePath().resolveSibling(ProjectFiles.STT);
            if (!Files.isRegularFile(sttFile)) {
                return true;
            }
            try {
                return !StageStore.loadStt(sttFile).segments().isEmpty();
            } catch (IOException e) {
                // stt.json이 손상됐으면 Pipeline.run이 오류를 보고하도록 LLM 필요로 둔다.
                return true;
            }
        }
        return translatePending && project.rows().stream().anyMatch(TranslationValidator::needsTranslation);
    }

    static List<ModelSpec> missingModels(
            ModelStore store, boolean stt, boolean diar, boolean needLlm, LlamaModel llmModel) {
        List<ModelSpec> result = new ArrayList<>(LocalEngines.missing(store, stt, diar));
        if (needLlm && !store.isInstalled(llmModel.spec())) {
            result.add(llmModel.spec());
        }
        return List.copyOf(result);
    }

    static List<ModelSpec> modelsToEnsure(
            ModelStore store, boolean stt, boolean diar, boolean needLlm, LlamaModel llmModel) {
        List<ModelSpec> result = new ArrayList<>(LocalEngines.toEnsure(store, stt, diar));
        // 대용량 LLM GGUF(5~17GB)는 whisper 모델과 마찬가지로 받을 때만 해시를 보고, 이미 설치됐으면 실행마다 다시 재지 않는다.
        if (needLlm && !store.isInstalled(llmModel.spec())) {
            result.add(llmModel.spec());
        }
        return List.copyOf(result);
    }

    static Pipeline.Opener<LlmClient> openLlm(ModelStore store, LlamaModel model) {
        return () -> {
            Path modelPath = store.pathOf(model.spec());
            // 확인창·다운로드 단계 뒤에 파일이 사라졌으면 몰래 받지 않고 중단해 다음 실행의 확인 절차를 밟게 한다(D-078).
            if (!Files.isRegularFile(modelPath)) {
                throw new IOException("LLM 모델 파일이 없습니다: " + modelPath
                        + "\n다시 실행하면 다운로드 확인 후 모델을 받습니다.");
            }
            try {
                return LlamaServerClient.builder(modelPath)
                        .modelName(model.id())
                        .start();
            } catch (IOException e) {
                // 시작에 실패했을 때만 해시를 검사해 손상된 GGUF를 지우고 다음 실행에서 다시 받게 한다.
                if (!(e instanceof LlmClient.OutOfMemoryException)
                        && Files.isRegularFile(modelPath)
                        && !store.verify(model.spec())) {
                    Files.delete(modelPath);
                    IOException corrupt = new IOException(
                            "LLM 모델 파일이 손상돼 지웠습니다. 다시 실행하면 새로 받습니다: " + modelPath);
                    corrupt.addSuppressed(e);
                    throw corrupt;
                }
                throw e;
            }
        };
    }

    private static void alert(Window owner, Alert.AlertType type, String header, String text) {
        Alert alert = new Alert(type, text);
        alert.initOwner(owner);
        alert.setHeaderText(header);
        alert.showAndWait();
    }

    private static boolean confirm(Window owner, String header, String text) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, text, ButtonType.OK, ButtonType.CANCEL);
        alert.initOwner(owner);
        alert.setHeaderText(header);
        return alert.showAndWait().filter(ButtonType.OK::equals).isPresent();
    }

    private static boolean confirmDownload(
            Window owner,
            ModelStore store,
            List<ModelSpec> missing,
            EngineStore engines,
            List<EngineStore.Engine> missingEngines,
            LlamaModel llmModel) {
        StringBuilder text = new StringBuilder();
        if (!missing.isEmpty()) {
            text.append(String.format(Locale.ROOT, "처음 한 번 로컬 모델 %d개(약 %s)를 받습니다.%n저장 위치: %s%n",
                    missing.size(), size(missing.stream().mapToLong(ModelSpec::expectedSize).sum()), store.modelsDir()));
            if (llmModel != null && missing.contains(llmModel.spec())) {
                text.append("선택한 LLM(구조화·번역): ").append(llmModel.displayName()).append('\n');
            }
        }
        // 엔진은 공식 릴리스를 사용자가 직접 받는 것이라 라이선스를 받기 전에 알린다(D-078).
        if (!missingEngines.isEmpty()) {
            text.append(String.format(Locale.ROOT,
                    "로컬 AI 엔진(%s, 약 %s)을 공식 릴리스에서 받습니다.%n"
                            + "라이선스: whisper.cpp·llama.cpp MIT, NVIDIA CUDA 런타임은 NVIDIA CUDA Toolkit EULA%n"
                            + "저장 위치: %s%n",
                    missingEngines.stream().map(EngineStore.Engine::dir).collect(Collectors.joining(", ")),
                    size(EngineStore.downloadSize(missingEngines)), engines.enginesDir()));
        }
        text.append("중간에 취소해도 받은 만큼은 남아 다음에 이어 받습니다.");
        text.append(store.spaceWarning(missing, engines.spaceNeeded(missingEngines)));
        return confirm(owner, "모델·엔진 다운로드", text.toString());
    }

    private static String size(long bytes) {
        return bytes >= 1e9 ? String.format(Locale.ROOT, "%.1f GB", bytes / 1e9)
                : String.format(Locale.ROOT, "%d MB", Math.max(1, Math.round(bytes / 1e6)));
    }

    static String label(String stage, LlamaModel llmModel) {
        return switch (stage) {
            case Pipeline.STT -> "음성 인식(STT)";
            case Pipeline.DIAR -> "화자 구분";
            case Pipeline.ROWS -> llmModel == null ? "구조화" : "구조화 (" + llmModel.displayName() + ")";
            case Pipeline.TRANSLATE -> llmModel == null ? "번역" : "번역 (" + llmModel.displayName() + ")";
            default -> stage;
        };
    }
}
