package koja.ui;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.media.Media;
import javafx.scene.media.MediaPlayer;
import javafx.scene.media.MediaView;
import javafx.util.Duration;
import koja.core.Timecode;

/** 검수 화면 왼쪽의 영상 재생 패널. */
final class VideoPlayerPane extends BorderPane {
    private final MediaView mediaView = new MediaView();
    private final Label videoMessage = new Label("파일 > 열기로 project.json을 여세요");
    private final Label timeLabel = new Label(Timecode.format(0L));
    private final Button playButton = new Button("재생");
    private boolean ended;
    private Long seekWhenReady;

    VideoPlayerPane() {
        StackPane screen = new StackPane(mediaView, videoMessage);
        screen.setMinSize(0, 0);
        screen.setStyle("-fx-background-color: black;");
        videoMessage.setStyle("-fx-text-fill: white;");
        videoMessage.setWrapText(true);
        mediaView.setPreserveRatio(true);
        mediaView.fitWidthProperty().bind(screen.widthProperty());
        mediaView.fitHeightProperty().bind(screen.heightProperty());

        playButton.setDisable(true);
        playButton.setOnAction(e -> togglePlay());
        HBox controls = new HBox(8, playButton, timeLabel);
        controls.setAlignment(Pos.CENTER_LEFT);
        controls.setPadding(new Insets(6));

        setCenter(screen);
        setBottom(controls);
    }

    void load(Path video) {
        dispose();
        timeLabel.setText(Timecode.format(0L));
        if (!Files.isRegularFile(video)) {
            videoMessage.setText("영상 파일이 없습니다: " + video);
            return;
        }
        MediaPlayer player;
        try {
            player = new MediaPlayer(new Media(mediaUrl(video.toUri())));
        } catch (RuntimeException e) {
            // MediaException 말고도 주소를 풀지 못하면 IllegalArgumentException 등이 온다. 재생만 포기하고 검수는 열려야 한다.
            videoMessage.setText("재생할 수 없는 영상입니다: " + video + "\n" + e.getMessage());
            return;
        }
        videoMessage.setText("");
        player.setOnReady(() -> {
            playButton.setDisable(false);
            seek(seekWhenReady);
        });
        player.setOnError(() -> videoMessage.setText("영상 오류: " + player.getError().getMessage()));
        player.setOnPlaying(() -> playButton.setText("일시정지"));
        player.setOnPaused(() -> playButton.setText("재생"));
        player.setOnEndOfMedia(() -> {
            player.pause();
            playButton.setText("재생");
            ended = true;
        });
        player.currentTimeProperty().addListener((obs, old, now) ->
                timeLabel.setText(Timecode.format((long) now.toMillis())));
        mediaView.setMediaPlayer(player);
    }

    /**
     * 윈도우 네트워크 경로(\\서버\공유)의 주소는 file://서버/공유/…인데 JavaFX 재생기는 서버 이름이 따로 있는 file: 주소를 열지 못한다.
     * 서버 이름까지 경로에 넣은 file:////서버/공유/…로 바꾼다.
     */
    static String mediaUrl(URI video) {
        String server = video.getRawAuthority();
        return server == null ? video.toString() : "file:////" + server + video.getRawPath();
    }

    void seek(Long ms) {
        MediaPlayer player = mediaView.getMediaPlayer();
        if (player != null && ms != null) {
            ended = false;
            // 준비되기 전의 이동은 무시되므로 준비된 뒤에 한다.
            seekWhenReady = player.getStatus() == MediaPlayer.Status.UNKNOWN ? ms : null;
            player.seek(Duration.millis(ms));
            // 첫 재생 전에는 seek가 currentTime을 갱신하지 않는다.
            timeLabel.setText(Timecode.format(ms));
        }
    }

    void dispose() {
        MediaPlayer old = mediaView.getMediaPlayer();
        if (old != null) {
            old.dispose();
            mediaView.setMediaPlayer(null);
        }
        ended = false;
        seekWhenReady = null;
        playButton.setText("재생");
        playButton.setDisable(true);
    }

    private void togglePlay() {
        MediaPlayer player = mediaView.getMediaPlayer();
        if (player == null) {
            return;
        }
        if (player.getStatus() == MediaPlayer.Status.PLAYING) {
            player.pause();
        } else {
            // 끝에서 그대로 재생하면 끝에 멈춘 채 재생 중 상태가 되고, 그 뒤로는 행을 눌러도 이동하지 않는다.
            if (ended) {
                seek(0L);
            }
            player.play();
        }
    }
}
