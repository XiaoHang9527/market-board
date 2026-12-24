package cn.marketboard.tv;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;

import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DecoderCounters;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** 视频以原比例居中，缩放只作用在纹理上，裁边不会越过播放区域。 */
@OptIn(markerClass = UnstableApi.class)
final class BoardVideoPlayer extends TextureView implements TextureView.SurfaceTextureListener {
    private static final long PROGRESS_CHECK_MS = 2_000;
    private static final long STALL_TIMEOUT_MS = 18_000;

    interface Listener {
        void onReady();
        void onFirstFrame();
        void onFinished();
        void onError(String reason);
    }

    private final Matrix transform = new Matrix();
    private final Runnable playbackWatchdog = this::checkPlaybackProgress;
    private Surface surface;
    private File file;
    private Listener listener;
    private MediaPlayer player;
    private ExoPlayer legacyPlayer;
    private boolean legacyFrameRendered;
    private boolean prepared;
    private boolean firstFrame;
    private boolean errorPending;
    private boolean trackFrames;
    private String decoder = "";
    private String inputInfo = "";
    private final java.util.ArrayDeque<long[]> samples = new java.util.ArrayDeque<>();
    private int worstDrop;

    private void samplePerformance(long now) {
        if (legacyPlayer == null) return;
        DecoderCounters counters = legacyPlayer.getVideoDecoderCounters();
        if (counters == null) return;
        counters.ensureUpdated();
        samples.addLast(new long[]{now, counters.renderedOutputBufferCount, counters.droppedBufferCount});
        while (samples.size() > 1 && now - samples.getFirst()[0] > 30_000) samples.removeFirst();
        worstDrop = counters.maxConsecutiveDroppedBufferCount;
    }

    String diagnostics() {
        String size = inputInfo.isEmpty() ? (videoWidth > 0 && videoHeight > 0
                ? videoWidth + "×" + videoHeight : "等待画面信息") : inputInfo;
        String detail = size + " · " + (decoder.isEmpty() ? "系统播放器" : decoder);
        if (samples.size() < 2) return detail;
        long[] start = samples.getFirst();
        long[] end = samples.getLast();
        long dropped = end[2] - start[2];
        long total = dropped + end[1] - start[1];
        if (total <= 0 || dropped < 0 || end[1] < start[1]) return detail;
        String hint = total >= 120 && dropped * 100 >= total * 5 ? "\n掉帧较多，可试用流畅版" : "";
        return detail + String.format(java.util.Locale.ROOT,
                "\n近 %d 秒掉帧 %.1f%% · 本次最长连续掉帧 %d",
                (end[0] - start[0]) / 1000, dropped * 100.0 / total, worstDrop) + hint;
    }
    private long lastFrameTimestamp;
    private long lastProgressAt;
    private long lastPosition = -1;
    private boolean fill;
    private int videoWidth;
    private int videoHeight;

    BoardVideoPlayer(Context context) {
        super(context);
        setOpaque(false);
        setFocusable(false);
        setSurfaceTextureListener(this);
    }

    void play(File source, Listener callbacks) {
        stopPlayback();
        file = source;
        listener = callbacks;
        openVideo();
    }

    boolean setPlaybackOptions(boolean loop, float volume) {
        if (!prepared || errorPending) return false;
        try {
            if (legacyPlayer != null) {
                legacyPlayer.setRepeatMode(loop ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
                legacyPlayer.setVolume(volume);
            } else {
                player.setLooping(loop);
                player.setVolume(volume, volume);
            }
            return true;
        } catch (RuntimeException error) {
            fail("电视无法继续播放这条视频。", error);
            return false;
        }
    }

    void start() {
        if (!prepared || errorPending) return;
        try {
            if (legacyPlayer != null) {
                legacyPlayer.play();
            } else {
                player.start();
            }
        } catch (RuntimeException error) {
            fail("电视无法开始播放这条视频。", error);
        }
    }

    void setFill(boolean fill) {
        if (this.fill != fill) {
            this.fill = fill;
            updateTransform();
        }
    }

    void stopPlayback() {
        file = null;
        listener = null;
        releasePlayer();
    }

    private void openVideo() {
        if (file == null || surface == null || player != null || legacyPlayer != null || errorPending) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            openLegacyVideo();
            return;
        }
        MediaPlayer current;
        try {
            current = new MediaPlayer();
        } catch (RuntimeException error) {
            fail("电视暂时无法启动视频播放器。", error);
            return;
        }
        player = current;
        current.setOnPreparedListener(media -> {
            if (player == media && !errorPending) {
                prepared = true;
                setVideoSize(media.getVideoWidth(), media.getVideoHeight());
                listener.onReady();
            }
        });
        current.setOnVideoSizeChangedListener((media, width, height) -> {
            if (player == media) setVideoSize(width, height);
        });
        current.setOnInfoListener((media, what, detail) -> {
            if (player == media && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                notifyFirstFrame();
                return true;
            }
            return false;
        });
        current.setOnCompletionListener(media -> {
            if (player != media || errorPending) return;
            if (firstFrame) {
                listener.onFinished();
            } else {
                fail("视频结束前没有显示画面。", null);
            }
        });
        current.setOnErrorListener((media, what, detail) -> {
            if (player == media) {
                Log.w("MarketBoardVideo", "Video playback failed: " + what + "/" + detail
                        + ", first frame rendered: " + firstFrame);
                if (detail == MediaPlayer.MEDIA_ERROR_UNSUPPORTED || what == MediaPlayer.MEDIA_ERROR_UNSUPPORTED) {
                    fail("这台电视无法解码这条视频。", null);
                } else if (detail == MediaPlayer.MEDIA_ERROR_MALFORMED) {
                    fail("电视读到的视频内容有损坏或格式不兼容。", null);
                } else {
                    fail(firstFrame ? "这条视频播放中断。" : "这台电视无法开始播放这条视频。", null);
                }
            }
            return true;
        });
        try (FileInputStream input = new FileInputStream(file)) {
            current.setDataSource(input.getFD(), 0, file.length());
            current.setSurface(surface);
            current.prepareAsync();
        } catch (IOException | RuntimeException error) {
            fail("电视无法打开这条视频。", error);
        }
    }

    private void openLegacyVideo() {
        try {
            // Older Amlogic firmware can lose its TextureView output buffers mid-playback,
            // even for valid AVC. Prefer its software decoder and keep alternatives for unsupported formats.
            DefaultRenderersFactory renderers = new DefaultRenderersFactory(getContext())
                    .setMediaCodecSelector(BuildConfig.LEGACY_PREFER_SOFTWARE_AVC
                            ? BoardVideoPlayer::legacyDecoders : MediaCodecSelector.DEFAULT)
                    .setEnableDecoderFallback(true);
            ExoPlayer current = new ExoPlayer.Builder(getContext(), renderers).build();
            legacyPlayer = current;
            current.addAnalyticsListener(new AnalyticsListener() {
                @Override
                public void onVideoDecoderInitialized(EventTime eventTime, String decoderName,
                                                      long initializedTimestampMs, long initializationDurationMs) {
                    if (legacyPlayer != current) return;
                    decoder = decoderName;
                    samples.clear();
                    Log.i("MarketBoardVideo", "Legacy video decoder: " + decoderName
                            + ", preferSoftwareAvc=" + BuildConfig.LEGACY_PREFER_SOFTWARE_AVC);
                }

                @Override
                public void onVideoInputFormatChanged(EventTime eventTime, Format format,
                                                      DecoderReuseEvaluation decoderReuseEvaluation) {
                    if (legacyPlayer != current) return;
                    String dimensions = format.width > 0 && format.height > 0
                            ? format.width + "x" + format.height : "unknown";
                    String frameRate = format.frameRate > 0 ? String.valueOf(format.frameRate) : "unknown";
                    inputInfo = dimensions + (format.frameRate > 0 ? " · " + frameRate + " fps" : "");
                    Log.i("MarketBoardVideo", "Legacy video input: " + dimensions + ", fps=" + frameRate);
                }
            });
            current.addListener(new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int state) {
                    if (legacyPlayer != current || errorPending) return;
                    if (state == Player.STATE_READY && !prepared) {
                        prepared = true;
                        listener.onReady();
                        if (legacyFrameRendered) notifyFirstFrame();
                    } else if (state == Player.STATE_ENDED) {
                        if (firstFrame) {
                            logLegacyPlayback(current, "reached the end at", current.getCurrentPosition());
                            listener.onFinished();
                        } else {
                            fail("视频结束前没有显示画面。", null);
                        }
                    }
                }

                @Override
                public void onVideoSizeChanged(VideoSize size) {
                    if (legacyPlayer == current) {
                        setVideoSize(Math.round(size.width * size.pixelWidthHeightRatio), size.height);
                    }
                }

                @Override
                public void onRenderedFirstFrame() {
                    if (legacyPlayer != current || errorPending) return;
                    legacyFrameRendered = true;
                    notifyFirstFrame();
                }

                @Override
                public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
                    if (legacyPlayer == current && reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                        logLegacyPlayback(current, "looped after", oldPosition.positionMs);
                    }
                }

                @Override
                public void onPlayerError(PlaybackException error) {
                    if (legacyPlayer == current) {
                        fail(firstFrame ? "这条视频播放中断。" : "这台电视无法开始播放这条视频。", error);
                    }
                }
            });
            current.setVideoSurface(surface);
            current.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)));
            current.prepare();
        } catch (RuntimeException error) {
            fail("电视暂时无法启动视频播放器。", error);
        }
    }

    private static void logLegacyPlayback(ExoPlayer player, String event, long positionMs) {
        DecoderCounters counters = player.getVideoDecoderCounters();
        String summary = "Legacy video " + event + " " + positionMs + " ms";
        if (counters != null) {
            counters.ensureUpdated();
            summary += ", rendered=" + counters.renderedOutputBufferCount
                    + ", dropped=" + counters.droppedBufferCount
                    + ", maxConsecutiveDropped=" + counters.maxConsecutiveDroppedBufferCount;
        }
        Log.i("MarketBoardVideo", summary);
    }

    private static List<MediaCodecInfo> legacyDecoders(String mime, boolean secure, boolean tunneling)
            throws androidx.media3.exoplayer.mediacodec.MediaCodecUtil.DecoderQueryException {
        List<MediaCodecInfo> candidates = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling);
        if (MimeTypes.VIDEO_H264.equals(mime)) {
            for (int i = 1; i < candidates.size(); i++) {
                if ("OMX.google.h264.decoder".equals(candidates.get(i).name)) {
                    List<MediaCodecInfo> preferred = new ArrayList<>(candidates);
                    preferred.add(0, preferred.remove(i));
                    return preferred;
                }
            }
        }
        return candidates;
    }

    private void notifyFirstFrame() {
        if (!prepared || firstFrame || errorPending) return;
        firstFrame = true;
        lastProgressAt = SystemClock.uptimeMillis();
        postDelayed(playbackWatchdog, PROGRESS_CHECK_MS);
        listener.onFirstFrame();
    }

    private void checkPlaybackProgress() {
        if (!firstFrame || errorPending || (player == null && legacyPlayer == null)) return;
        long now = SystemClock.uptimeMillis();
        samplePerformance(now);
        if (!trackFrames) {
            try {
                long position = legacyPlayer != null ? legacyPlayer.getCurrentPosition() : player.getCurrentPosition();
                if (position >= 0 && position != lastPosition) lastProgressAt = now;
                lastPosition = position;
            } catch (RuntimeException error) {
                fail("电视无法继续播放这条视频。", error);
                return;
            }
        }
        if (now - lastProgressAt >= STALL_TIMEOUT_MS) {
            fail("这条视频播放停滞，已停止播放。", null);
        } else {
            postDelayed(playbackWatchdog, PROGRESS_CHECK_MS);
        }
    }

    private void fail(String reason, Throwable error) {
        if (errorPending) return;
        if (error != null) Log.w("MarketBoardVideo", reason, error);
        errorPending = true;
        MediaPlayer current = player;
        ExoPlayer legacy = legacyPlayer;
        Listener callbacks = listener;
        post(() -> {
            if (listener == callbacks && player == current && legacyPlayer == legacy && errorPending) {
                callbacks.onError(reason);
            }
        });
    }

    private void releasePlayer() {
        removeCallbacks(playbackWatchdog);
        MediaPlayer old = player;
        ExoPlayer oldLegacy = legacyPlayer;
        player = null;
        legacyPlayer = null;
        legacyFrameRendered = false;
        prepared = false;
        firstFrame = false;
        errorPending = false;
        trackFrames = false;
        decoder = "";
        inputInfo = "";
        samples.clear();
        worstDrop = 0;
        lastFrameTimestamp = 0;
        lastPosition = -1;
        videoWidth = 0;
        videoHeight = 0;
        if (old != null) old.release();
        if (oldLegacy != null) {
            if (oldLegacy.getVideoDecoderCounters() != null) {
                logLegacyPlayback(oldLegacy, "stopped at", oldLegacy.getCurrentPosition());
            }
            oldLegacy.release();
        }
        updateTransform();
    }

    private void setVideoSize(int width, int height) {
        if (width > 0 && height > 0) {
            videoWidth = width;
            videoHeight = height;
            updateTransform();
        }
    }

    private void updateTransform() {
        int width = getWidth();
        int height = getHeight();
        if (width == 0 || height == 0 || videoWidth == 0 || videoHeight == 0) {
            setTransform(null);
            return;
        }
        float scale = fill ? Math.max((float) width / videoWidth, (float) height / videoHeight)
                : Math.min((float) width / videoWidth, (float) height / videoHeight);
        transform.setScale(videoWidth * scale / width, videoHeight * scale / height,
                width / 2f, height / 2f);
        setTransform(transform);
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        surface = new Surface(texture);
        openVideo();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
        updateTransform();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        releasePlayer();
        surface.release();
        surface = null;
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {
        // 部分系统播放器只更新纹理，不发 MEDIA_INFO_VIDEO_RENDERING_START。
        if (legacyPlayer == null) notifyFirstFrame();
        if (!firstFrame || errorPending) return;
        long timestamp = texture.getTimestamp();
        if (timestamp != 0 && timestamp != lastFrameTimestamp) {
            // 画面可能在声音继续播放时停住。能读到连续的帧时间时，优先监测画面。
            trackFrames |= lastFrameTimestamp != 0;
            lastFrameTimestamp = timestamp;
            lastProgressAt = SystemClock.uptimeMillis();
        }
    }
}
