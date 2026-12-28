package koja.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class FfmpegArgsTest {
    private final Path src = Path.of("영상 폴더", "인터뷰 1.mov").toAbsolutePath();

    @Test
    void audioArgsKeepPathAsOneArgument() {
        Path out = Path.of("프로젝트 1", "audio.wav.part");
        List<String> args = FfmpegArgs.audio("ffmpeg", src, out);
        assertEquals(src.toString(), args.get(args.indexOf("-i") + 1));
        assertEquals(out.toString(), args.getLast());
        assertEquals("16000", args.get(args.indexOf("-ar") + 1));
        assertEquals("1", args.get(args.indexOf("-ac") + 1));
        assertEquals("wav", args.get(args.indexOf("-f") + 1));
        // 늦게 시작하는 오디오도 0초부터 채운다(STT 시간 = 영상 시간).
        assertEquals("aresample=async=1:first_pts=0", args.get(args.indexOf("-af") + 1));
    }

    @Test
    void proxyArgsUseEncoderAndKeyframes() {
        List<String> vt = FfmpegArgs.proxy("ffmpeg", List.of(), src, Path.of("p.part"), "h264_videotoolbox");
        assertEquals("h264_videotoolbox", vt.get(vt.indexOf("-c:v") + 1));
        assertEquals("expr:gte(t,n_forced*1)", vt.get(vt.indexOf("-force_key_frames") + 1));
        assertTrue(vt.contains("-allow_sw"));
        assertEquals("mp4", vt.get(vt.indexOf("-f") + 1));

        List<String> nv = FfmpegArgs.proxy("ffmpeg", List.of(), src, Path.of("p.part"), "h264_nvenc");
        assertTrue(!nv.contains("-allow_sw"));
        assertTrue(!nv.contains("libx264"));
        assertEquals("1", nv.get(nv.indexOf("-forced-idr") + 1));
    }

    @Test
    void parsesDuration() {
        assertEquals(OptionalLong.of(3_723_450), FfmpegArgs.durationMs("  Duration: 01:02:03.45, start: 0.000000"));
        assertEquals(OptionalLong.of(5_007), FfmpegArgs.durationMs("Duration: 00:00:05.007, start"));
        assertEquals(OptionalLong.empty(), FfmpegArgs.durationMs("  Duration: N/A, bitrate: N/A"));
    }

    @Test
    void countsAudioTracksOnce() {
        assertEquals(1, FfmpegArgs.audioTracks(List.of(
                "  Stream #0:0[0x1](und): Video: h264 (High) (avc1 / 0x31637661), yuv420p, 1280x720",
                "  Stream #0:1[0x2](und): Audio: aac (LC) (mp4a / 0x6134706D), 44100 Hz, mono, fltp, 69 kb/s (default)")));
        // TS는 프로그램마다 같은 트랙을 다시 적는다.
        assertEquals(2, FfmpegArgs.audioTracks(List.of(
                "  Stream #0:1[0x101](kor): Audio: aac (LC) ([15][0][0][0] / 0x000F), 48000 Hz, stereo, fltp",
                "    Stream #0:1[0x101](kor): Audio: aac (LC) ([15][0][0][0] / 0x000F), 48000 Hz, stereo, fltp",
                "  Stream #0:2: Audio: pcm_s16le, 48000 Hz, mono, s16, 768 kb/s",
                "    title           : Stream #0:7: Audio: 제목",
                "  Stream #0:3(kor): Subtitle: subrip (srt)")));
    }

    @Test
    void findsAv1InFirstVideoTrack() {
        String av1 = "  Stream #0:0(eng): Video: av1 (libdav1d) (Main), yuv420p(tv), 1280x720";
        String h264 = "  Stream #0:1: Video: h264 (High), yuv420p, 1280x720";
        assertTrue(FfmpegArgs.av1(List.of("  Stream #0:2: Audio: opus, 48000 Hz", av1, h264)));
        assertFalse(FfmpegArgs.av1(List.of(h264, av1)));
        assertFalse(FfmpegArgs.av1(List.of()));
    }

    @Test
    void recognizesTruncationMessages() {
        assertTrue(FfmpegArgs.truncated(
                "[in#0/mov,mp4,m4a,3gp,3g2,mj2 @ 0x79bd018000] stream 1, offset 0x455903: partial file"));
        assertTrue(FfmpegArgs.truncated("[in#0/matroska,webm @ 0x7b6b018000] File ended prematurely"));
        // 이전 ffmpeg는 [in#0/…] 대신 형식 이름만 적는다.
        assertTrue(FfmpegArgs.truncated("[matroska,webm @ 0x7b6b018000] File ended prematurely at pos. 12 (0xc)"));
        assertFalse(FfmpegArgs.truncated("[h264 @ 0x7b6b018000] error while decoding MB 3 4, bytestream -5"));
        assertFalse(FfmpegArgs.truncated("Error opening output file /영상/partial file"));
    }

    @Test
    void parsesProgress() {
        assertEquals(1_500, FfmpegArgs.progressMs("out_time_us=1500000"));
        assertEquals(-1, FfmpegArgs.progressMs("out_time_us=N/A"));
        assertEquals(-1, FfmpegArgs.progressMs("progress=continue"));
    }
}
