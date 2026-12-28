package koja.core;

import java.nio.file.Files;
import java.nio.file.Path;

/** 프로젝트 폴더(project.json이 있는 폴더) 안의 파일 위치. */
public final class ProjectFiles {
    /** 가져오기가 만드는 프로젝트 파일. 단계 파일(stt.json …)은 폴더에 하나뿐이라 이 파일만 처리한다. */
    public static final String PROJECT = "project.json";
    public static final String PROXY = "proxy.mp4";
    /** STT 입력(16kHz 모노). */
    public static final String AUDIO = "audio.wav";
    /** 단계 결과 파일(설계 5장). */
    public static final String STT = "stt.json";
    public static final String DIAR = "diar.json";
    /** 실행 ID가 없는 옛 프로젝트의 구조화 결과. 위치는 {@link #rows}로 찾는다. */
    public static final String ROWS = "rows.json";
    public static final String TRANSLATION = "translation.json";

    private ProjectFiles() {}

    /** 이 project.json의 행을 만든 구조화 결과. 구조화할 때마다 새 파일이라 행과 짝이 어긋나지 않는다(D-118). */
    public static Path rows(Path projectFile, Project project) {
        Project.Stage stage = project.stages() == null ? null : project.stages().get("rows");
        return projectFile.toAbsolutePath().resolveSibling(
                stage == null || stage.run() == null ? ROWS : "rows-" + stage.run() + ".json");
    }

    /** 검수 화면에서 재생할 영상. 프록시가 있으면 프록시, 없으면 원본(상대 경로는 프로젝트 폴더 기준). */
    public static Path playbackVideo(Path projectFile, Project project) {
        Path dir = projectFile.toAbsolutePath().getParent();
        Path proxy = dir.resolve(PROXY);
        return Files.isRegularFile(proxy) ? proxy : dir.resolve(project.source().path());
    }
}
