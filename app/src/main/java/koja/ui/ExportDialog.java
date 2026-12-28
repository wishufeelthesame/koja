package koja.ui;

import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import javafx.application.HostServices;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.Separator;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.stage.WindowEvent;
import koja.core.Project;
import koja.core.Project.Meta;
import koja.export.GoogleAuth;
import koja.export.SheetLayout;
import koja.export.SheetsExporter;
import koja.runtime.ModelStore.CancelToken;
import koja.runtime.SecretStore;

/**
 * Google 시트 내보내기 창: 영상 정보·폴더·OAuth 클라이언트를 받고(D-092·D-093) 로그인 → 시트 만들기 → 쓰기를 돌린다(D-091).
 * 실패·취소해도 입력을 다시 하지 않게 입력 창은 성공할 때까지 열어 둔다.
 */
final class ExportDialog {
    private static final Duration SIGN_IN_TIMEOUT = Duration.ofMinutes(5);
    private static final String SIGNING_IN = "브라우저 로그인 대기";

    /**
     * client는 없으면 null. saved면 환경 변수·시스템 속성이 아니라 앱에서 입력해 저장한 것이다.
     * problem은 지우기에 실패했거나 저장된 로그인을 읽지 못했을 때 보일 안내, 없으면 null.
     * 로그인을 읽지 못해도 로그아웃으로 지울 수 있게 signedIn을 켠다(D-103).
     */
    record Account(SecretStore secrets, GoogleAuth.Client client, boolean saved, boolean signedIn, String problem) {}

    @FunctionalInterface
    interface SecretAction {
        void run(SecretStore secrets) throws IOException;
    }

    private final HostServices host;
    private final Function<Meta, Project> applyMeta;
    private final Stage dialog = new Stage();
    private final MetaFields fields;
    private final TextField folder = new TextField();
    private final TextField clientId = new TextField();
    private final PasswordField clientSecret = new PasswordField();
    private final VBox clientBox = new VBox(6);
    private final Label accountStatus = new Label();
    private final Button signOut = new Button("로그아웃");
    private final Button changeClient = new Button("클라이언트 다시 입력");
    private final Button export = new Button("내보내기");
    private Account account;

    /** 제목·주제·출연자 입력칸. 입력칸은 줄바꿈을 지우거나 이름을 나누므로, 고치지 않은 칸은 원래 값을 그대로 쓴다(D-098). */
    static final class MetaFields {
        final TextField title = new TextField();
        final TextField topic = new TextField();
        final TextArea participants = new TextArea();
        private Meta original;
        private String shownTitle;
        private String shownTopic;
        private String shownParticipants;

        MetaFields(Meta original) {
            Meta meta = ReviewEdits.normalized(original);
            this.original = original == null ? meta : original;
            title.setText(meta.title());
            topic.setText(meta.topic());
            participants.setText(String.join("\n", meta.participants()));
            rememberShown();
        }

        /** 제출할 값. 내보내기가 실패해 다시 제출할 때 앞서 고치기 전 값이 돌아오지 않게, 낸 값을 새 기준으로 삼는다. */
        Meta submit() {
            original = new Meta(
                    title.getText().equals(shownTitle) ? original.title() : title.getText(),
                    topic.getText().equals(shownTopic) ? original.topic() : topic.getText(),
                    participants.getText().equals(shownParticipants) ? original.participants()
                            : participants.getText().lines().toList());
            rememberShown();
            return original;
        }

        private void rememberShown() {
            shownTitle = title.getText();
            shownTopic = topic.getText();
            shownParticipants = participants.getText();
        }
    }

    /** applyMeta는 고친 영상 정보를 검수 화면에 반영하고 내보낼 프로젝트를 돌려준다. */
    static void show(Window owner, Project project, HostServices host, Function<Meta, Project> applyMeta) {
        new ExportDialog(owner, project, host, applyMeta).open();
    }

    private ExportDialog(Window owner, Project project, HostServices host, Function<Meta, Project> applyMeta) {
        this.host = host;
        this.applyMeta = applyMeta;

        fields = new MetaFields(project.meta());
        fields.participants.setPromptText("한 줄에 한 명");
        fields.participants.setPrefRowCount(3);
        folder.setPromptText("https://drive.google.com/drive/folders/… (비우면 내 드라이브)");

        GridPane form = new GridPane();
        form.setHgap(12);
        form.setVgap(8);
        addField(form, 0, "제목", fields.title);
        addField(form, 1, "주제", fields.topic);
        addField(form, 2, "출연자", fields.participants);
        addField(form, 3, "드라이브 폴더", folder);

        GridPane clientForm = new GridPane();
        clientForm.setHgap(12);
        clientForm.setVgap(8);
        addField(clientForm, 0, "클라이언트 ID", clientId);
        addField(clientForm, 1, "클라이언트 시크릿", clientSecret);
        clientBox.getChildren().addAll(
                note("구글 OAuth 데스크톱 앱 클라이언트를 한 번만 입력합니다. 로그인에 성공하면 OS 보관소에 저장합니다."), clientForm);

        SheetLayout.Checks checks = SheetLayout.checks(project);
        Label summary = new Label("화자 확인 " + checks.speaker() + " · 내용 확인 " + checks.text()
                + " · 번역 빈 행 " + checks.translation());
        accountStatus.setWrapText(true);
        signOut.setOnAction(e -> loadAccount(secrets -> new GoogleAuth(account.client(), secrets).signOut()));
        changeClient.setOnAction(e -> {
            if (confirm("클라이언트 다시 입력", "저장된 클라이언트 ID·시크릿과 구글 로그인 정보를 지웁니다. 계속할까요?")) {
                loadAccount(account == null ? GoogleAuth.Client::forgetUnreadable : GoogleAuth.Client::forgetSaved);
            }
        });
        HBox accountButtons = new HBox(8, signOut, changeClient);

        Button cancel = new Button("닫기");
        cancel.setCancelButton(true);
        cancel.setOnAction(e -> dialog.close());
        export.setDefaultButton(true);
        export.setOnAction(e -> submit());
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox actions = new HBox(8, spacer, cancel, export);
        actions.setAlignment(Pos.CENTER_RIGHT);

        VBox root = new VBox(10, form, new Separator(), accountStatus, clientBox, accountButtons, new Separator(), summary,
                note("한국어 원문과 일본어 번역이 사용자의 Google 드라이브로 전송됩니다. 내보낼 때마다 새 시트를 만듭니다."), actions);
        root.setPadding(new Insets(14));
        dialog.initOwner(owner);
        dialog.initModality(Modality.WINDOW_MODAL);
        dialog.setTitle("Google 시트로 내보내기");
        dialog.setScene(new Scene(root, 560, 490));
    }

    private void open() {
        dialog.show();
        loadAccount(secrets -> {});
    }

    /** before를 실행한 뒤 클라이언트·로그인 상태를 다시 읽는다. 보관소는 외부 프로세스를 띄우므로 작업 스레드에서 부른다. */
    private void loadAccount(SecretAction before) {
        export.setDisable(true);
        showNode(clientBox, false);
        showNode(signOut, false);
        showNode(changeClient, false);
        accountStatus.setText("로그인 정보를 확인하는 중");
        Task<Account> task = new Task<>() {
            @Override
            protected Account call() throws IOException {
                return readAccount(SecretStore.system(), GoogleAuth.Client.fromEnvironment(), before);
            }
        };
        task.setOnSucceeded(e -> {
            account = task.getValue();
            showNode(clientBox, account.client() == null);
            showNode(signOut, account.signedIn());
            showNode(changeClient, account.saved());
            accountStatus.setText(account.signedIn() ? "구글 계정에 로그인돼 있습니다." : "내보내면 브라우저에서 구글 로그인을 합니다.");
            export.setDisable(false);
            if (account.problem() != null) {
                showAccountError(account.problem());
            }
        });
        task.setOnFailed(e -> {
            account = null;
            showNode(changeClient, true);
            showAccountError("로그인 정보를 읽을 수 없습니다. 창을 닫고 다시 여세요. 계속 안 되면 클라이언트를 다시 입력하세요.\n"
                    + message(task.getException()));
        });
        start(task, "koja-export-account");
    }

    /** before가 실패해도 지금 상태를 읽는다. 그래야 쓰고 있는 클라이언트에 맞는 단추만 남아 다시 시도할 수 있다. */
    static Account readAccount(SecretStore secrets, Optional<GoogleAuth.Client> fromEnvironment, SecretAction before)
            throws IOException {
        String problem = null;
        try {
            before.run(secrets);
        } catch (IOException e) {
            problem = "저장된 정보를 지우지 못했습니다. 잠시 뒤 다시 시도하세요.\n" + message(e);
        }
        GoogleAuth.Client client;
        try {
            client = fromEnvironment.isPresent() ? fromEnvironment.get() : GoogleAuth.Client.saved(secrets).orElse(null);
        } catch (IOException e) {
            throw problem == null ? e : new IOException(problem + "\n" + message(e), e);
        }
        boolean signedIn = false;
        if (client != null) {
            try {
                signedIn = new GoogleAuth(client, secrets).signedIn();
            } catch (IOException e) {
                signedIn = true;
                if (problem == null) {
                    problem = "저장된 로그인을 읽을 수 없습니다. 창을 닫고 다시 여세요. 계속 안 되면 로그아웃한 뒤 내보내세요.\n" + message(e);
                }
            }
        }
        return new Account(secrets, client, client != null && fromEnvironment.isEmpty(), signedIn, problem);
    }

    private void showAccountError(String text) {
        accountStatus.setText(text);
        // 보관소 오류 문구는 몇 줄이 될 수 있다. 아래 단추가 잘리지 않게 모자란 만큼 창을 키운다.
        Region root = (Region) dialog.getScene().getRoot();
        root.applyCss();
        double lacking = root.prefHeight(root.getWidth()) - root.getHeight();
        if (lacking > 0) {
            dialog.setHeight(dialog.getHeight() + lacking);
        }
    }

    private void submit() {
        GoogleAuth.Client client = account.client();
        Optional<String> folderId;
        try {
            if (fields.title.getText().isBlank()) {
                throw new IllegalArgumentException("제목을 입력하세요.");
            }
            folderId = SheetsExporter.folderId(folder.getText());
            if (client == null) {
                client = GoogleAuth.Client.entered(clientId.getText(), clientSecret.getText());
            }
        } catch (IllegalArgumentException e) {
            alert(Alert.AlertType.WARNING, "입력을 확인하세요", new Label(e.getMessage()));
            return;
        }
        Project target = applyMeta.apply(fields.submit());
        run(target, folderId, client);
    }

    private void run(Project project, Optional<String> folderId, GoogleAuth.Client client) {
        SecretStore secrets = account.secrets();
        boolean saveClient = account.client() == null;
        CancelToken token = new CancelToken();
        TextField loginUrl = readOnly("");

        Task<SheetsExporter.Result> task = new Task<>() {
            @Override
            protected SheetsExporter.Result call() throws Exception {
                updateMessage("로그인 확인");
                String accessToken;
                try {
                    // 메모리에 남은 옛 액세스 토큰을 쓰지 않게 매번 새로 만든다.
                    accessToken = new GoogleAuth(client, secrets).authorize(uri -> {
                        updateMessage(SIGNING_IN);
                        Platform.runLater(() -> {
                            loginUrl.setText(uri.toString());
                            host.showDocument(uri.toString());
                        });
                    }, SIGN_IN_TIMEOUT, saveClient);
                } catch (IOException e) {
                    // 보관소 명령이 취소로 끊기면 IOException으로 온다. 아직 만든 시트가 없다.
                    if (token.isCancelled()) {
                        throw new CancellationException();
                    }
                    throw e;
                }
                return new SheetsExporter().export(project, folderId, accessToken, token, this::updateMessage);
            }
        };

        Label step = new Label();
        step.textProperty().bind(task.messageProperty());
        ProgressBar bar = new ProgressBar(-1);
        bar.setMaxWidth(Double.MAX_VALUE);
        VBox loginBox = new VBox(6, note("브라우저가 열리지 않으면 아래 주소를 복사해 여세요. "
                + "브라우저에 클라이언트 오류가 보이면 취소하고 클라이언트 ID를 확인하세요."), loginUrl);
        loginBox.visibleProperty().bind(task.messageProperty().isEqualTo(SIGNING_IN));
        Button cancel = new Button("취소");

        Stage progress = new Stage();
        progress.initOwner(dialog);
        progress.initModality(Modality.WINDOW_MODAL);
        progress.setTitle("Google 시트로 내보내기");
        VBox box = new VBox(10, step, bar, loginBox, cancel);
        box.setPadding(new Insets(16));
        progress.setScene(new Scene(box, 500, 210));

        Thread worker = new Thread(task, "koja-export");
        worker.setDaemon(true);
        // 작업 스레드가 만든 시트를 지우고 끝나야 창이 닫힌다.
        Runnable stop = () -> {
            // 이미 다 썼으면 곧 결과 창이 뜬다. 시트가 남는데 취소하고 정리하는 것처럼 보이지 않게 한다.
            if (token.isCancelled() || !token.cancel()) {
                return;
            }
            cancel.setDisable(true);
            step.textProperty().unbind();
            step.setText("취소하는 중 (만든 시트를 정리하고 있습니다)");
            worker.interrupt();
        };
        cancel.setOnAction(e -> stop.run());
        Runnable allowClose = holdOpen(stop, dialog.getOwner(), dialog, progress);
        task.setOnSucceeded(e -> {
            allowClose.run();
            progress.close();
            dialog.close();
            showResult(task.getValue());
        });
        task.setOnFailed(e -> {
            allowClose.run();
            progress.close();
            Throwable t = task.getException();
            if (t instanceof CancellationException || t instanceof InterruptedException) {
                alert(Alert.AlertType.INFORMATION, "취소했습니다", new Label("드라이브에 남은 시트는 없습니다."));
            } else {
                // 취소했더라도 지우지 못한 시트의 링크가 들어 있을 수 있어 문구를 그대로 보인다.
                TextArea text = new TextArea(message(t));
                text.setEditable(false);
                text.setWrapText(true);
                text.setPrefRowCount(6);
                alert(Alert.AlertType.ERROR, token.isCancelled() ? "취소했습니다" : "내보내지 못했습니다", text);
            }
            // 이번에 로그인했거나 클라이언트를 저장했거나 만료된 토큰을 지웠을 수 있다.
            loadAccount(secretStore -> {});
        });

        progress.show();
        worker.start();
    }

    /**
     * 창들이 닫히지 않게 하고 닫으려 하면 대신 onClose를 부른다. 돌려준 것을 부르면 풀린다.
     * 맥의 Cmd+Q는 모든 창에 닫기를 요청한다. 진행 창만 막으면 부모 창이 닫히며 앱이 끝나
     * 만든 시트나 가져오던 임시 파일이 남는다(D-103).
     */
    static Runnable holdOpen(Runnable onClose, Window... windows) {
        EventHandler<WindowEvent> hold = e -> {
            e.consume();
            onClose.run();
        };
        for (Window window : windows) {
            window.addEventFilter(WindowEvent.WINDOW_CLOSE_REQUEST, hold);
        }
        return () -> {
            for (Window window : windows) {
                window.removeEventFilter(WindowEvent.WINDOW_CLOSE_REQUEST, hold);
            }
        };
    }

    private void showResult(SheetsExporter.Result result) {
        ButtonType open = new ButtonType("시트 열기", ButtonBar.ButtonData.OK_DONE);
        Alert alert = new Alert(Alert.AlertType.INFORMATION, "", open, ButtonType.CLOSE);
        alert.initOwner(dialog.getOwner());
        alert.setHeaderText("Google 시트로 내보냈습니다");
        VBox content = new VBox(8, readOnly(result.url()));
        if (result.folderFallback()) {
            content.getChildren().addFirst(note("고른 폴더에 만들지 못해 내 드라이브에 만들었습니다."));
        }
        content.setPrefWidth(460);
        alert.getDialogPane().setContent(content);
        if (alert.showAndWait().filter(open::equals).isPresent()) {
            host.showDocument(result.url());
        }
    }

    private void alert(Alert.AlertType type, String header, Node content) {
        Alert alert = new Alert(type);
        alert.initOwner(dialog);
        alert.setHeaderText(header);
        alert.getDialogPane().setContent(content);
        alert.showAndWait();
    }

    private boolean confirm(String header, String text) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, text, ButtonType.OK, ButtonType.CANCEL);
        alert.initOwner(dialog);
        alert.setHeaderText(header);
        return alert.showAndWait().filter(ButtonType.OK::equals).isPresent();
    }

    private static void start(Task<?> task, String name) {
        Thread worker = new Thread(task, name);
        worker.setDaemon(true);
        worker.start();
    }

    private static void addField(GridPane grid, int row, String label, Node field) {
        Label l = new Label(label);
        l.setMinWidth(110);
        l.setLabelFor(field);
        GridPane.setHgrow(field, Priority.ALWAYS);
        grid.addRow(row, l, field);
    }

    private static void showNode(Node node, boolean visible) {
        node.setVisible(visible);
        node.setManaged(visible);
    }

    private static TextField readOnly(String text) {
        TextField field = new TextField(text);
        field.setEditable(false);
        return field;
    }

    private static Label note(String text) {
        Label label = new Label(text);
        label.setWrapText(true);
        label.setStyle("-fx-text-fill: #555555; -fx-font-size: 11px;");
        return label;
    }

    private static String message(Throwable t) {
        return t.getMessage() == null ? t.toString() : t.getMessage();
    }
}
