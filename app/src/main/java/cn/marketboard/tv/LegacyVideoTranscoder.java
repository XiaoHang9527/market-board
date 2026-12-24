package cn.marketboard.tv;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Normalizes uploads for reliable playback on TV decoders. */
final class LegacyVideoTranscoder {
    private static final String TAG = "MarketBoardVideo";
    private static final String AVC = "video/avc";
    private static final int MAX_OUTPUT_LONG_EDGE = 1920;
    private static final int MAX_OUTPUT_SHORT_EDGE = 1080;
    static final long STALL_TIMEOUT_MS = 12_000L;

    private static final int FULL_HD_BIT_RATE = 8_000_000;
    private static final int COMPATIBILITY_BIT_RATE = 1_800_000;
    private static final int MACROBLOCK_ALIGNMENT = 16;

    interface OutputCheck {
        long inspect(File output) throws IOException;
    }

    static long convert(File source, File output, File audioOutput, VideoStore.Active active,
                        VideoStore.Quality quality, VideoStore.Conversion progress, long sourceDurationUs,
                        OutputCheck checkOutput) throws IOException {
        File audioFile = source;
        long audioStartUs = 0;
        MediaFormat sourceVideo;
        String stage = "读取视频轨道";
        MediaExtractor audio = new MediaExtractor();
        try {
            boolean opened = openContainer(audio, source);
            int video = opened ? findTrack(audio, "video/") : -1;
            if (video >= 0) {
                sourceVideo = audio.getTrackFormat(video);
            } else {
                try (Mp4TrackSource fallback = new Mp4TrackSource(source, Mp4TrackSource.VIDEO, active)) {
                    sourceVideo = fallback.format();
                }
            }
            stage = "读取或转换音轨";
            progress.stage("正在处理音轨…");
            int track = opened ? findTrack(audio, "audio/") : -1;
            if (track >= 0) {
                MediaFormat format = audio.getTrackFormat(track);
                if (!VideoAudioTranscoder.AAC.equals(format.getString(MediaFormat.KEY_MIME))) {
                    audio.selectTrack(track);
                    audioStartUs = VideoAudioTranscoder.convert(format, audioOutput, active,
                            (codec, index) -> queueSample(audio, codec, index));
                    audioFile = audioOutput;
                }
            } else if (video < 0) {
                try (Mp4TrackSource fallback = new Mp4TrackSource(source, Mp4TrackSource.AUDIO, active)) {
                    if (fallback.hasTrack()) {
                        audioStartUs = VideoAudioTranscoder.convert(fallback.format(), audioOutput, active,
                                (codec, index) -> fallback.queueSample(codec, index) < 0);
                        audioFile = audioOutput;
                    }
                }
            }
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Failed at " + stage, error);
            throw new VideoStore.Rejected(stage + "失败。请尝试普通 MP4（H.264、AAC）。");
        } finally {
            audio.release();
        }
        int width = sourceVideo.getInteger(MediaFormat.KEY_WIDTH);
        int height = sourceVideo.getInteger(MediaFormat.KEY_HEIGHT);
        int declaredFrameRate = readFrameRate(sourceVideo);
        IOException exhausted = new IOException("Video conversion failed at every output size");
        boolean[] softwareAttempts = {false, true};
        // Old TVs can accept the same resolution with the previous, more conservative frame timing.
        boolean[] compatibilityAttempts = Build.VERSION.SDK_INT < Build.VERSION_CODES.N
                ? new boolean[]{false, true} : new boolean[]{false};
        Set<Size> sizes = outputSizes(width, height, quality);
        for (Size size : sizes) {
            for (boolean software : softwareAttempts) {
                for (boolean compatible : compatibilityAttempts) {
                    checkActive(active);
                    VideoFrameSelection selection = compatible ? VideoFrameSelection.compatibility()
                            : new VideoFrameSelection(declaredFrameRate);
                    String attempt = size + (software ? " software" : " platform")
                            + (compatible ? " conservative frame timing" : " timeline frame timing")
                            + ", source fps=" + declaredFrameRate;
                    try {
                        progress.begin(size.getWidth(), size.getHeight(), sourceDurationUs);
                        convert(source, audioFile, audioStartUs, output, size, software, active, selection, progress);
                        progress.attemptStage("校验成片");
                        long durationUs = checkOutput.inspect(output);
                        if (compatible) Log.i(TAG, "Video conversion accepted with " + attempt);
                        return durationUs;
                    } catch (IOException | RuntimeException failure) {
                        exhausted.addSuppressed(failure);
                        if (output.exists() && !output.delete()) {
                            throw new IOException("Could not clear partial conversion", exhausted);
                        }
                        checkActive(active);
                        Log.w(TAG, "Conversion attempt failed at " + attempt + " / " + progress.current.message, failure);
                        // Changing only frame timing cannot fix a failure before the first frame.
                        if (!selection.hasSelectedFrame() && selection.frameRate == 30) break;
                    }
                }
            }
        }
        throw exhausted;
    }

    static int readFrameRate(MediaFormat format) {
        if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) return 0;
        try {
            return Math.max(0, format.getInteger(MediaFormat.KEY_FRAME_RATE));
        } catch (ClassCastException | NullPointerException ignored) {
            try {
                float rate = format.getFloat(MediaFormat.KEY_FRAME_RATE);
                return rate > 0 && !Float.isInfinite(rate) ? Math.round(rate) : 0;
            } catch (ClassCastException | NullPointerException unavailable) {
                return 0;
            }
        }
    }

    static Set<Size> outputSizes(int width, int height, VideoStore.Quality quality) {
        Set<Size> sizes = new LinkedHashSet<>();
        if (quality != VideoStore.Quality.HD) {
            boolean downsize = quality == VideoStore.Quality.SMOOTH_COPY
                    && Math.max(width, height) <= 1280 && Math.min(width, height) <= 720;
            sizes.add(fit(width, height, downsize ? 960 : 1280, downsize ? 540 : 720, MACROBLOCK_ALIGNMENT));
            int fallback = downsize ? 480 : 720;
            sizes.add(fit(width, height, fallback, fallback, MACROBLOCK_ALIGNMENT));
            return sizes;
        }
        sizes.add(fit(width, height, MAX_OUTPUT_LONG_EDGE, MAX_OUTPUT_SHORT_EDGE, 2));
        // Some older encoders accept only complete macroblocks, even if they advertise looser alignment.
        sizes.add(fit(width, height, MAX_OUTPUT_LONG_EDGE, MAX_OUTPUT_SHORT_EDGE, MACROBLOCK_ALIGNMENT));
        sizes.add(fit(width, height, 1280, 720, MACROBLOCK_ALIGNMENT));
        sizes.add(fit(width, height, 720, 720, MACROBLOCK_ALIGNMENT));
        return sizes;
    }

    private static Size fit(int width, int height, int longEdge, int shortEdge, int alignment) {
        int widthLimit = width >= height ? longEdge : shortEdge;
        int heightLimit = width >= height ? shortEdge : longEdge;
        double scale = Math.min(1, Math.min((double) widthLimit / width, (double) heightLimit / height));
        return new Size(alignedSize(width, widthLimit, scale, alignment),
                alignedSize(height, heightLimit, scale, alignment));
    }

    static boolean isFullHdBounded(int width, int height) {
        return Math.max(width, height) <= MAX_OUTPUT_LONG_EDGE && Math.min(width, height) <= MAX_OUTPUT_SHORT_EDGE;
    }

    private static void convert(File source, File audioFile, long audioStartUs, File output, Size size,
                                boolean software, VideoStore.Active active, VideoFrameSelection selection,
                                VideoStore.Conversion progress)
            throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaExtractor audioExtractor = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        Surface inputSurface = null;
        FrameRenderer renderer = null;
        Mp4TrackSource fallback = null;
        try {
            int video = openContainer(extractor, source) ? findTrack(extractor, "video/") : -1;
            int audio = -1;
            if (openContainer(audioExtractor, audioFile)) {
                audio = findTrack(audioExtractor, "audio/");
            } else if (video >= 0 || !audioFile.equals(source)) {
                throw new IOException("Cannot reopen audio track");
            }
            if (video < 0) fallback = new Mp4TrackSource(source, Mp4TrackSource.VIDEO, active);
            MediaFormat input = fallback == null ? extractor.getTrackFormat(video) : fallback.format();
            String mime = input.getString(MediaFormat.KEY_MIME);
            int rotation = input.containsKey(MediaFormat.KEY_ROTATION) ? input.getInteger(MediaFormat.KEY_ROTATION) : 0;
            input.setInteger(MediaFormat.KEY_ROTATION, 0);
            int width = input.getInteger(MediaFormat.KEY_WIDTH);
            int height = input.getInteger(MediaFormat.KEY_HEIGHT);
            int outputWidth = size.getWidth();
            int outputHeight = size.getHeight();
            int bitrate = Math.max(COMPATIBILITY_BIT_RATE, Math.round((float) FULL_HD_BIT_RATE
                    * outputWidth * outputHeight / (MAX_OUTPUT_LONG_EDGE * MAX_OUTPUT_SHORT_EDGE)));

            MediaFormat format = MediaFormat.createVideoFormat(AVC, outputWidth, outputHeight);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, selection.frameRate);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            boolean legacySoftware = software && Build.VERSION.SDK_INT < Build.VERSION_CODES.N;
            progress.attemptStage("启动编码器");
            encoder = configureVideoEncoder(format, software);
            inputSurface = encoder.createInputSurface();
            encoder.start();

            progress.attemptStage("准备画面缩放");
            renderer = new FrameRenderer();
            renderer.open(inputSurface, outputWidth, outputHeight);
            // The legacy software AVC decoder cannot handle 4K. Keep the device decoder for large inputs.
            boolean useSoftwareDecoder = legacySoftware && AVC.equals(mime)
                    && isFullHdBounded(width, height);
            progress.attemptStage("启动解码器");
            decoder = useSoftwareDecoder ? MediaCodec.createByCodecName("OMX.google.h264.decoder")
                    : MediaCodec.createDecoderByType(mime);
            decoder.configure(input, renderer.output(), null, 0);
            decoder.start();

            progress.attemptStage("创建输出文件");
            muxer = new MediaMuxer(output.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation == 90 || rotation == 180 || rotation == 270) muxer.setOrientationHint(rotation);
            int outAudio = audio < 0 ? -1 : muxer.addTrack(audioExtractor.getTrackFormat(audio));
            if (fallback == null) extractor.selectTrack(video);
            progress.attemptStage("等待首帧");
            int frames = encode(extractor, fallback, decoder, encoder, renderer, muxer, active, selection, progress);
            progress.attemptStage("封装视频");
            if (outAudio >= 0) copyAudio(audioExtractor, audio, muxer, outAudio, audioStartUs, active);
            muxer.stop();
            Log.i(TAG, "Video conversion completed: " + width + "x" + height + " " + mime + " → " + outputWidth + "x" + outputHeight
                    + ", " + frames + " frames, target fps=" + selection.frameRate
                    + ", requested bitrate=" + format.getInteger(MediaFormat.KEY_BIT_RATE)
                    + ", AAC=" + (outAudio >= 0) + ", encoder=" + encoder.getName());
        } finally {
            releaseCodec(decoder);
            releaseCodec(encoder);
            if (renderer != null) renderer.close();
            if (inputSurface != null) inputSurface.release();
            if (muxer != null) {
                try { muxer.release(); } catch (RuntimeException ignored) { }
            }
            extractor.release();
            audioExtractor.release();
            if (fallback != null) fallback.close();
        }
    }

    private static MediaCodec configureVideoEncoder(MediaFormat format, boolean software) throws IOException {
        RuntimeException firstFailure = null;
        int requestedBitrate = format.getInteger(MediaFormat.KEY_BIT_RATE);
        for (int attempt = 0; attempt < 2; attempt++) {
            MediaCodec encoder = openVideoEncoder(software);
            boolean configured = false;
            try {
                if (firstFailure != null) {
                    int supportedBitrate = encoder.getCodecInfo().getCapabilitiesForType(AVC)
                            .getVideoCapabilities().getBitrateRange().clamp(requestedBitrate);
                    if (supportedBitrate == requestedBitrate) throw firstFailure;
                    format.setInteger(MediaFormat.KEY_BIT_RATE, supportedBitrate);
                }
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                configured = true;
                return encoder;
            } catch (RuntimeException failure) {
                if (firstFailure != null) {
                    if (failure != firstFailure) failure.addSuppressed(firstFailure);
                    throw failure;
                }
                firstFailure = failure;
            } finally {
                if (!configured) releaseCodec(encoder);
            }
        }
        throw new IOException("Could not configure AVC encoder", firstFailure);
    }

    private static MediaCodec openVideoEncoder(boolean software) throws IOException {
        if (!software) return MediaCodec.createEncoderByType(AVC);
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                ? MediaCodec.createByCodecName("OMX.google.h264.encoder") : createSoftwareEncoder();
    }

    @android.annotation.TargetApi(29)
    private static MediaCodec createSoftwareEncoder() throws IOException {
        for (MediaCodecInfo codec : new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!codec.isEncoder() || !codec.isSoftwareOnly()) continue;
            for (String type : codec.getSupportedTypes()) {
                if (AVC.equals(type)) return MediaCodec.createByCodecName(codec.getName());
            }
        }
        throw new IOException("No software AVC encoder");
    }

    private static int encode(MediaExtractor extractor, Mp4TrackSource fallback, MediaCodec decoder, MediaCodec encoder,
                              FrameRenderer renderer, MediaMuxer muxer, VideoStore.Active active,
                              VideoFrameSelection selection, VideoStore.Conversion progress) throws IOException {
        MediaCodec.BufferInfo decoded = new MediaCodec.BufferInfo();
        MediaCodec.BufferInfo encoded = new MediaCodec.BufferInfo();
        boolean inputEnded = false;
        boolean decoderEnded = false;
        boolean encoderEnded = false;
        int outVideo = -1;
        int frames = 0;
        long lastInputUs = -1;
        long lastEncodedUs = -1;
        long lastProgress = SystemClock.elapsedRealtime();

        while (!encoderEnded) {
            checkActive(active);
            if (SystemClock.elapsedRealtime() - lastProgress > STALL_TIMEOUT_MS) {
                throw new IOException("Video codec stopped making progress");
            }

            // Drain the encoder before submitting another frame to its input surface.
            int index = encoder.dequeueOutputBuffer(encoded, decoderEnded ? 10_000 : 0);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (outVideo >= 0) throw new IOException("Encoder changed format mid-stream");
                outVideo = muxer.addTrack(encoder.getOutputFormat());
                muxer.start();
            } else if (index >= 0) {
                try {
                    if (encoded.size > 0 && (encoded.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (outVideo < 0) throw new IOException("No encoder output format");
                        ByteBuffer buffer = encoder.getOutputBuffer(index);
                        buffer.position(encoded.offset);
                        buffer.limit(encoded.offset + encoded.size);
                        muxer.writeSampleData(outVideo, buffer, encoded);
                        lastEncodedUs = Math.max(lastEncodedUs, encoded.presentationTimeUs);
                        progress.frame(lastEncodedUs);
                        frames++;
                        lastProgress = SystemClock.elapsedRealtime();
                    }
                    encoderEnded = (encoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                } finally {
                    encoder.releaseOutputBuffer(index, false);
                }
                continue;
            }

            if (!inputEnded) {
                int inputIndex = decoder.dequeueInputBuffer(10_000);
                if (inputIndex >= 0) {
                    if (fallback == null) {
                        lastInputUs = Math.max(lastInputUs, extractor.getSampleTime());
                        inputEnded = queueSample(extractor, decoder, inputIndex);
                    } else {
                        long timestamp = fallback.queueSample(decoder, inputIndex);
                        lastInputUs = Math.max(lastInputUs, timestamp);
                        inputEnded = timestamp < 0;
                    }
                    lastProgress = SystemClock.elapsedRealtime();
                }
            }
            if (!decoderEnded) {
                int decodedIndex = decoder.dequeueOutputBuffer(decoded, 10_000);
                if (decodedIndex >= 0) {
                    lastProgress = SystemClock.elapsedRealtime();
                    long timestamp = decoded.presentationTimeUs;
                    boolean render = decoded.size > 0 && selection.keep(timestamp);
                    decoder.releaseOutputBuffer(decodedIndex, render);
                    if (render) renderer.draw(timestamp);
                    decoderEnded = (decoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (decoderEnded) encoder.signalEndOfInputStream();
                }
            }
        }
        if (frames == 0 || lastInputUs - lastEncodedUs > 500_000L) {
            throw new IOException("Encoder did not produce the complete video");
        }
        return frames;
    }

    static boolean queueSample(MediaExtractor source, MediaCodec codec, int index) throws IOException {
        if (source.getSampleTrackIndex() < 0) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            return true;
        }
        if ((source.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
            throw new IOException("Protected media cannot be converted");
        }
        ByteBuffer buffer = codec.getInputBuffer(index);
        int size = source.readSampleData(buffer, 0);
        if (size < 0 || size > buffer.capacity()) throw new IOException("Sample exceeds decoder input buffer");
        codec.queueInputBuffer(index, 0, size, source.getSampleTime(), 0);
        source.advance();
        return false;
    }

    private static void copyAudio(MediaExtractor source, int inputTrack, MediaMuxer muxer, int outputTrack,
                                  long timestampOffset, VideoStore.Active active) throws IOException {
        source.selectTrack(inputTrack);
        ByteBuffer buffer = ByteBuffer.allocate(256 * 1024);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            checkActive(active);
            buffer.clear();
            int size = source.readSampleData(buffer, 0);
            if (source.getSampleTrackIndex() < 0) return;
            if (size < 0 || size > buffer.capacity()) throw new IOException("Audio sample exceeds muxing buffer");
            if ((source.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                throw new IOException("Protected audio cannot be copied");
            }
            info.set(0, size, source.getSampleTime() + timestampOffset,
                    (source.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            muxer.writeSampleData(outputTrack, buffer, info);
            source.advance();
        }
    }

    static boolean openContainer(MediaExtractor extractor, File source) {
        try {
            extractor.setDataSource(source.getPath());
            return true;
        } catch (IOException | RuntimeException failure) {
            Log.w(TAG, "System extractor could not open container, trying MP4 reader", failure);
            return false;
        }
    }

    private static int findTrack(MediaExtractor extractor, String prefix) {
        for (int index = 0; index < extractor.getTrackCount(); index++) {
            String mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) return index;
        }
        return -1;
    }

    static void checkActive(VideoStore.Active active) throws IOException {
        if (!active.isActive()) {
            throw new IOException("Video conversion was interrupted");
        }
    }

    static void releaseCodec(MediaCodec codec) {
        if (codec == null) return;
        try { codec.stop(); } catch (RuntimeException ignored) { }
        try { codec.release(); } catch (RuntimeException ignored) { }
    }

    private static int alignedSize(int original, int limit, double scale, int alignment) {
        int scaled = (int) Math.round(original * scale);
        int aligned = Math.min(scaled, Math.min(original, limit)) / alignment * alignment;
        return Math.max(64, aligned);
    }

    /** Draws each decoded frame at the actual output size and copies its timestamp to the encoder. */
    private static final class FrameRenderer {
        private final Semaphore frame = new Semaphore(0);
        private final float[] transform = new float[16];
        private final FloatBuffer corners = coordinates(-1, -1, 1, -1, -1, 1, 1, 1);
        private final FloatBuffer texCoords = coordinates(0, 0, 1, 0, 0, 1, 1, 1);
        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface window = EGL14.EGL_NO_SURFACE;
        private SurfaceTexture texture;
        private Surface output;
        private HandlerThread callbacks;

        void open(Surface input, int width, int height) throws IOException {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, new int[1], 0, new int[1], 0)) {
                throw new IOException("Could not initialize EGL");
            }
            int[] attributes = {
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, 0x3142, 1, EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] == 0) {
                throw new IOException("No recordable EGL configuration");
            }
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            window = EGL14.eglCreateWindowSurface(display, configs[0], input, new int[]{EGL14.EGL_NONE}, 0);
            if (context == EGL14.EGL_NO_CONTEXT || window == EGL14.EGL_NO_SURFACE
                    || !EGL14.eglMakeCurrent(display, window, window, context)) {
                throw new IOException("Could not open the encoder's EGL surface");
            }
            setupTexture(width, height);
        }

        private void setupTexture(int width, int height) throws IOException {
            int program = GLES20.glCreateProgram();
            int vertex = shader(GLES20.GL_VERTEX_SHADER,
                    "attribute vec4 position; attribute vec4 coord; uniform mat4 matrix;"
                            + "varying vec2 uv; void main(){gl_Position=position; uv=(matrix*coord).xy;}");
            int fragment = shader(GLES20.GL_FRAGMENT_SHADER, "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float; varying vec2 uv; uniform samplerExternalOES image;"
                    + "void main(){gl_FragColor=texture2D(image,uv);}");
            GLES20.glAttachShader(program, vertex);
            GLES20.glAttachShader(program, fragment);
            GLES20.glLinkProgram(program);
            int[] status = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
            if (status[0] == 0) throw new IOException(GLES20.glGetProgramInfoLog(program));
            GLES20.glDeleteShader(vertex);
            GLES20.glDeleteShader(fragment);
            GLES20.glUseProgram(program);
            int position = GLES20.glGetAttribLocation(program, "position");
            int coord = GLES20.glGetAttribLocation(program, "coord");
            matrix = GLES20.glGetUniformLocation(program, "matrix");
            GLES20.glEnableVertexAttribArray(position);
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, corners);
            GLES20.glEnableVertexAttribArray(coord);
            GLES20.glVertexAttribPointer(coord, 2, GLES20.GL_FLOAT, false, 0, texCoords);
            GLES20.glViewport(0, 0, width, height);
            int target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
            GLES20.glGenTextures(1, status, 0);
            GLES20.glBindTexture(target, status[0]);
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            texture = new SurfaceTexture(status[0]);
            callbacks = new HandlerThread("MarketBoardVideoFrames");
            callbacks.start();
            texture.setOnFrameAvailableListener(ignored -> frame.release(), new Handler(callbacks.getLooper()));
            output = new Surface(texture);
        }

        private int matrix;

        Surface output() {
            return output;
        }

        void draw(long timestampUs) throws IOException {
            try {
                if (!frame.tryAcquire(3, TimeUnit.SECONDS)) throw new IOException("Decoder did not render a frame");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Frame rendering interrupted", interrupted);
            }
            texture.updateTexImage();
            texture.getTransformMatrix(transform);
            GLES20.glUniformMatrix4fv(matrix, 1, false, transform, 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            if (!EGLExt.eglPresentationTimeANDROID(display, window, timestampUs * 1000L)
                    || !EGL14.eglSwapBuffers(display, window)) {
                throw new IOException("Could not submit the resized frame");
            }
        }

        void close() {
            if (output != null) output.release();
            if (texture != null) texture.release();
            if (callbacks != null) callbacks.quitSafely();
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
                EGL14.eglReleaseThread();
                EGL14.eglTerminate(display);
            }
        }

        private static int shader(int type, String source) throws IOException {
            int shader = GLES20.glCreateShader(type);
            GLES20.glShaderSource(shader, source);
            GLES20.glCompileShader(shader);
            int[] status = new int[1];
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
            if (status[0] == 0) throw new IOException(GLES20.glGetShaderInfoLog(shader));
            return shader;
        }

        private static FloatBuffer coordinates(float... values) {
            FloatBuffer buffer = ByteBuffer.allocateDirect(values.length * Float.BYTES)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            buffer.put(values).position(0);
            return buffer;
        }
    }
}
