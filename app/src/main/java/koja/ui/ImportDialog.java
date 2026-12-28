package koja.ui;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;
import koja.media.Importer;
import koja.runtime.Ffmpeg;

/** 변환 진행 창. FX 스레드에서 부른다. 끝나면 onDone(성공), onError(실패) 중 하나를 부르고, 취소하면 아무것도 안 부른다. */
final class ImportDialog {
    private ImportDialog() {}

    static void run(Window owner, Path source, Path projectDir,
            Consumer<Importer.Result> onDone, Consumer<Throwable> onError) {
        Importer importer = new Importer(Ffmpeg.executable(), Ffmpeg.h264Encoders(), Ffmpeg.av1Decode());
        Task<Importer.Result> task = new Task<>() {
            @Override
            protected Importer.Result call() throws Exception {
                return importer.run(source, projectDir, (name, fraction) -> {
                    updateMessage(name);
                    updateProgress(fraction < 0 ? -1 : fraction, 1);
                });
            }
        };
        create(owner, source, task, importer::cancel, onDone, onError).show();
        Thread worker = new Thread(task, "koja-import");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * 띄우지 않은 진행 창. 작업이 끝나면 스스로 닫힌다. 그때까지 owner도 닫히지 않는다.
     * cancelTask는 취소를 받아들였는지 돌려준다.
     */
    static <T> Stage create(Window owner, Path source, Task<T> task, BooleanSupplier cancelTask,
            Consumer<T> onDone, Consumer<Throwable> onError) {
        Label step = new Label("준비 중");
        ProgressBar bar = new ProgressBar(-1);
        bar.setMaxWidth(Double.MAX_VALUE);
        Button cancel = new Button("취소");
        step.textProperty().bind(task.messageProperty());
        bar.progressProperty().bind(task.progressProperty());

        Stage dialog = new Stage();
        dialog.initOwner(owner);
        dialog.initModality(Modality.WINDOW_MODAL);
        dialog.setTitle("가져오기 - " + source.getFileName());
        VBox box = new VBox(10, new Label(source.toString()), step, bar, cancel);
        box.setPadding(new Insets(16));
        dialog.setScene(new Scene(box, 480, 160));

        // 작업 스레드가 ffmpeg 종료와 임시 파일 정리를 끝내면 CancellationException으로 실패하고, 그때 창이 닫힌다.
        Runnable stop = () -> {
            cancel.setDisable(true);
            step.textProperty().unbind();
            step.setText(cancelTask.getAsBoolean() ? "취소하는 중" : "이미 끝나서 취소할 수 없습니다. 마무리하는 중");
        };
        cancel.setOnAction(e -> stop.run());
        Runnable allowClose = ExportDialog.holdOpen(stop, owner, dialog);

        task.setOnSucceeded(e -> {
            allowClose.run();
            dialog.close();
            onDone.accept(task.getValue());
        });
        task.setOnFailed(e -> {
            allowClose.run();
            dialog.close();
            if (!(task.getException() instanceof CancellationException)) {
                onError.accept(task.getException());
            }
        });
        return dialog;
    }

    /** 가져오기는 끝났지만 사용자가 알아야 할 것. 없으면 빈 문자열. */
    static String warning(Importer.Result result) {
        List<String> parts = new ArrayList<>(result.warnings());
        if (result.proxyEncoder() == null) {
            parts.add("검수용 프록시 영상을 만들지 못했습니다. 검수 화면은 원본 영상을 재생합니다. "
                    + "원본 형식에 따라 재생되지 않을 수 있습니다.\n" + result.proxyError());
        }
        return String.join("\n\n", parts);
    }
}
