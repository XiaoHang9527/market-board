package cn.marketboard.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** 保存本机视频及播放选择，写入和校验完成后才加入轮播库。 */
final class VideoStore {
    static final int MAX_VIDEOS = 12;
    static final long LIBRARY_LIMIT_BYTES = 1536L * 1024 * 1024;
    private static final long RESERVED_BYTES = 128L * 1024 * 1024;
    private static final long MIN_VIDEO_WORK_BYTES = 4L * 1024 * 1024;
    private static final String VIDEO_MODE = "video_mode";
    private static final String VIDEO_MUTED = "video_muted";
    private static final String VIDEO_VOLUME = "video_volume";
    private static final String VIDEO_FILL = "video_fill";
    // Keep the saved preference from the first version of fullscreen.
    private static final String BOARD_FULLSCREEN = "video_fullscreen";
    private static final String LEGACY_ID = "legacy";
    private static final String TAG = "MarketBoardVideo";
    static final String COMPATIBLE_EXPORT = "请试用普通画质的 MP4（H.264、720p、30 帧/秒，声音用 AAC）。";
    private static VideoStore instance;

    interface Active { boolean isActive(); }

    static final class Rejected extends IOException {
        Rejected(String message) { super(message); }
    }

    static final class UploadBusy extends IOException {
        UploadBusy() { super("电视正在接收另一个文件，请稍后继续上传。"); }
    }

    enum UploadState { SENDING, PROCESSING, CANCELLING, CANCELLED, SAVED, FAILED, MISSING }

    static final class UploadCancelled extends IOException {
        UploadCancelled() { super("已取消上传，未保存这个文件。"); }
    }

    enum Quality { HD, SMOOTH, SMOOTH_COPY }

    static final class Progress {
        final String message;
        final int percent;

        Progress(String message, int percent) {
            this.message = message;
            this.percent = percent;
        }
    }

    // Only the worker writes these counters. Publish one immutable snapshot per percent or stage.
    static final class Conversion {
        volatile Progress current = new Progress("正在检查文件…", -1);
        private String label;
        private int attempt;
        private long firstUs;
        private long durationUs;

        void stage(String message) {
            current = new Progress(message, -1);
        }

        void begin(int width, int height, long duration) {
            durationUs = duration;
            firstUs = -1;
            label = "第 " + (++attempt) + " 次转换 · " + width + "×" + height;
            attemptStage("读取原片");
        }

        void attemptStage(String phase) {
            stage(label + " · " + phase);
        }

        void frame(long timestampUs) {
            if (timestampUs < 0 || durationUs <= 0) return;
            if (firstUs < 0) firstUs = timestampUs;
            int percent = (int) Math.min(99, (timestampUs - firstUs) * 100.0 / durationUs);
            if (percent > current.percent) current = new Progress(label + " · 转码 " + percent + "%", percent);
        }
    }

    private static final class UploadJob implements Active {
        final String id;
        private final Active connection;
        volatile boolean processing;
        volatile boolean cancelled;

        final boolean local;
        final String sourceId;
        final Conversion conversion = new Conversion();

        UploadJob(String id, Active connection, boolean local, String sourceId) {
            this.local = local;
            this.sourceId = sourceId;
            this.id = id;
            this.connection = connection;
        }

        @Override public boolean isActive() {
            return !cancelled && connection.isActive();
        }
    }

    static final class Clip {
        final String id;
        final String title;
        final File file;
        final boolean selected;
        final long size;
        final long durationUs;
        final long sourceSize;
        final boolean image;

        Clip(String id, String title, File file, boolean selected, long size, long durationUs, long sourceSize, boolean image) {
            this.id = id;
            this.title = title;
            this.file = file;
            this.selected = selected;
            this.size = size;
            this.durationUs = durationUs;
            this.sourceSize = sourceSize;
            this.image = image;
        }

        boolean isIntact() {
            return file.isFile() && file.length() == size;
        }
    }

    static final class State {
        final List<Clip> clips;
        final List<Clip> playlist;
        final long revision;
        final long generation;
        final boolean showVideo;
        final boolean failed;
        final int playableCount;
        final Map<String, String> playbackErrors;
        final boolean muted;
        final int volume;
        final boolean fill;
        final boolean fullscreen;
        final long usedBytes;
        final long libraryAvailableBytes;
        final long diskAvailableBytes;
        final boolean recovered;
        private final boolean selectedImages;
        private final boolean selectedVideos;

        State(List<Clip> clips, long revision, long generation, boolean videoMode,
              Map<String, String> playbackErrors,
              boolean muted, int volume, boolean fill, boolean fullscreen,
              long usedBytes, long libraryAvailableBytes, long diskAvailableBytes, boolean recovered) {
            this.clips = clips;
            List<Clip> selected = new ArrayList<>();
            int playable = 0;
            boolean images = false;
            boolean videos = false;
            for (Clip clip : clips) {
                if (clip.selected) {
                    selected.add(clip);
                    images |= clip.image;
                    videos |= !clip.image;
                    if (!playbackErrors.containsKey(clip.id)) playable++;
                }
            }
            playlist = Collections.unmodifiableList(selected);
            selectedImages = images;
            selectedVideos = videos;
            this.revision = revision;
            this.generation = generation;
            this.playableCount = playable;
            this.showVideo = videoMode && playable > 0;
            this.failed = videoMode && !playlist.isEmpty() && playable == 0;
            this.playbackErrors = Collections.unmodifiableMap(new LinkedHashMap<>(playbackErrors));
            this.muted = muted;
            this.volume = volume;
            this.fill = fill;
            this.fullscreen = fullscreen;
            this.usedBytes = usedBytes;
            this.libraryAvailableBytes = libraryAvailableBytes;
            this.diskAvailableBytes = diskAvailableBytes;
            this.recovered = recovered;
        }

        String playbackKind() {
            return selectedImages ? (selectedVideos ? "图片和视频" : "图片") : "视频";
        }

        String playAction() {
            return selectedImages && selectedVideos ? "开始轮播" : "播放" + playbackKind();
        }

        int playlistIndex(String id) {
            for (int index = 0; index < playlist.size(); index++) {
                if (playlist.get(index).id.equals(id)) return index;
            }
            return -1;
        }
    }

    private final File directory;
    private final File staging;
    private final File converted;
    private final File convertedAudio;
    private final AtomicFile library;
    private final SharedPreferences preferences;
    private final AtomicBoolean uploading = new AtomicBoolean();
    private final Map<String, String> uploadFailures = new LinkedHashMap<>();
    private final Set<String> cancelledUploads = new LinkedHashSet<>();
    private UploadJob uploadJob;
    private final Map<String, String> playbackErrors = new LinkedHashMap<>();
    private boolean videoMode;
    private boolean muted;
    private int volume;
    private boolean fill;
    private boolean fullscreen;
    private List<Clip> clips;
    private long revision;
    private long generation;
    private boolean recovered;

    static synchronized VideoStore open(Context context) {
        if (instance == null) {
            instance = new VideoStore(context.getFilesDir(),
                    context.getSharedPreferences("board-media", Context.MODE_PRIVATE));
        }
        return instance;
    }

    private VideoStore(File files, SharedPreferences preferences) {
        this.preferences = preferences;
        directory = new File(files, "board-media");
        staging = new File(directory, "incoming.part");
        converted = new File(directory, "converted.part");
        convertedAudio = new File(directory, "audio.part");
        library = new AtomicFile(new File(directory, "library.json"));
        staging.delete();
        converted.delete();
        convertedAudio.delete();
        videoMode = preferences.getBoolean(VIDEO_MODE, false);
        muted = preferences.getBoolean(VIDEO_MUTED, true);
        volume = Math.max(0, Math.min(100, preferences.getInt(VIDEO_VOLUME, 50)));
        fill = preferences.getBoolean(VIDEO_FILL, false);
        fullscreen = preferences.getBoolean(BOARD_FULLSCREEN, false);
        clips = Collections.unmodifiableList(readLibrary());
        exitEmptyPlaylist();
        if (recovered) {
            try {
                saveLibrary(new ArrayList<>(clips));
            } catch (IOException error) {
                Log.w(TAG, "Could not save recovered video library", error);
            }
        }
    }

    synchronized String playbackError(String id) {
        return playbackErrors.get(id);
    }

    synchronized State snapshot() {
        long used = usedBytes();
        long libraryAvailable = clips.size() >= MAX_VIDEOS ? 0 : Math.max(0, LIBRARY_LIMIT_BYTES - used);
        return new State(clips, revision, generation, videoMode, playbackErrors, muted, volume, fill, fullscreen,
                used, libraryAvailable, diskAvailableBytes(), recovered);
    }

    private long usedBytes() {
        long total = 0;
        for (Clip clip : clips) total += clip.size;
        return total;
    }

    private long diskAvailableBytes() {
        File location = directory.isDirectory() ? directory : directory.getParentFile();
        return Math.max(0, location.getUsableSpace() - RESERVED_BYTES);
    }

    synchronized void setFill(boolean fill) throws IOException {
        if (this.fill == fill) return;
        if (!preferences.edit().putBoolean(VIDEO_FILL, fill).commit()) {
            throw new IOException("无法保存视频显示方式");
        }
        this.fill = fill;
    }

    synchronized void setFullscreen(boolean fullscreen) throws IOException {
        if (this.fullscreen == fullscreen) return;
        if (!preferences.edit().putBoolean(BOARD_FULLSCREEN, fullscreen).commit()) {
            throw new IOException("无法保存播放布局");
        }
        this.fullscreen = fullscreen;
    }

    synchronized void setAudio(boolean muted, int volume) throws IOException {
        if (volume < 0 || volume > 100) {
            throw new Rejected("视频音量必须在 0% 到 100% 之间。");
        }
        if (this.muted == muted && this.volume == volume) {
            return;
        }
        if (!preferences.edit().putBoolean(VIDEO_MUTED, muted).putInt(VIDEO_VOLUME, volume).commit()) {
            throw new IOException("无法保存视频声音设置");
        }
        this.muted = muted;
        this.volume = volume;
    }

    synchronized void setVideoMode(boolean enabled) throws IOException {
        if (enabled && snapshot().playlist.isEmpty()) {
            throw new Rejected(clips.isEmpty() ? "请先上传图片或视频。" : "请先勾选要轮播的内容。");
        }
        if (videoMode == enabled && (!enabled || playbackErrors.isEmpty())) {
            return;
        }
        if (videoMode != enabled && !preferences.edit().putBoolean(VIDEO_MODE, enabled).commit()) {
            throw new IOException("无法保存播放设置");
        }
        videoMode = enabled;
        if (enabled) playbackErrors.clear();
        generation++;
    }

    synchronized void recordPlaybackError(long expected, String id, String message) {
        if (generation == expected && videoMode) playbackErrors.put(id, message);
    }

    synchronized void saveSelection(long expected, List<String> ids) throws IOException {
        checkRevision(expected);
        Set<String> remaining = new HashSet<>(ids);
        if (remaining.size() != ids.size()) {
            throw new Rejected("重复选择文件，请刷新页面后再试。");
        }
        List<Clip> next = new ArrayList<>(clips.size());
        boolean changed = false;
        for (Clip clip : clips) {
            boolean selected = remaining.remove(clip.id);
            changed |= selected != clip.selected;
            next.add(new Clip(clip.id, clip.title, clip.file, selected, clip.size, clip.durationUs, clip.sourceSize, clip.image));
        }
        if (!remaining.isEmpty()) {
            throw new Rejected("部分文件已不存在，请刷新页面。");
        }
        if (changed) saveLibrary(next);
    }

    synchronized void remove(long expected, String id) throws IOException {
        checkRevision(expected);
        List<Clip> next = new ArrayList<>(clips);
        for (Clip clip : clips) {
            if (clip.id.equals(id)) {
                if (uploadJob != null && id.equals(uploadJob.sourceId)) {
                    throw new Rejected("正在用这条视频生成流畅版，请完成或取消后再删除。");
                }
                next.remove(clip);
                saveLibrary(next);
                if (!clip.file.delete()) Log.w(TAG, "Could not remove an unlisted video");
                return;
            }
        }
        throw new Rejected("这个文件已不存在，请刷新页面。");
    }

    private void checkRevision(long expected) throws Rejected {
        if (revision != expected) {
            throw new Rejected("轮播库已更新，请刷新页面再操作。");
        }
    }

    synchronized boolean hasUpload(String id) {
        Clip clip = findClip(id);
        return clip != null && clip.isIntact();
    }

    static boolean validUploadId(String id) {
        return id != null && id.matches("[a-f0-9]{32}");
    }

    static final class MigrationState {
        final long revision;
        final List<Clip> clips;
        final JSONObject settings;

        MigrationState(long revision, List<Clip> clips, JSONObject settings) {
            this.revision = revision;
            this.clips = clips;
            this.settings = settings;
        }
    }

    synchronized String restoreVersion(long menuRevision) {
        return menuRevision + "-" + revision + "-" + videoMode + "-" + muted
                + "-" + volume + "-" + fill + "-" + fullscreen;
    }

    synchronized MigrationState migrationState() throws IOException {
        try {
            JSONObject settings = new JSONObject().put("enabled", videoMode).put("muted", muted)
                    .put("volume", volume).put("fill", fill).put("fullscreen", fullscreen);
            return new MigrationState(revision, clips, settings);
        } catch (JSONException error) {
            throw new IOException("无法读取播放设置。", error);
        }
    }

    static synchronized void recoverMigration(Context context) throws IOException {
        MigrationBackup.recoverAtStartup(context.getFilesDir(),
                context.getSharedPreferences("board-media", Context.MODE_PRIVATE));
    }

    File migrationRoot() { return directory.getParentFile(); }

    long migrationFreeBytes() { return diskAvailableBytes(); }

    boolean isReceivingMedia() {
        return uploading.get();
    }

    boolean beginMigration() { return uploading.compareAndSet(false, true); }

    void endMigration() { uploading.set(false); }

    static void validateMigrationSettings(JSONObject settings) throws JSONException, IOException {
        settings.getBoolean("enabled");
        settings.getBoolean("muted");
        settings.getBoolean("fill");
        settings.getBoolean("fullscreen");
        int volume = settings.getInt("volume");
        if (volume < 0 || volume > 100) throw new IOException("备份中的音量设置无效。");
    }

    static long validateMigrationMedia(File file, long size, boolean image, Active active) throws IOException {
        if (!image) return inspectVideo(file, false, active);
        UploadedImage.load(file, UploadedImage.bounds(file)).recycle();
        return 0;
    }

    static void writeMigrationSettings(SharedPreferences preferences, JSONObject settings)
            throws IOException, JSONException {
        if (!preferences.edit().putBoolean(VIDEO_MODE, settings.getBoolean("enabled"))
                .putBoolean(VIDEO_MUTED, settings.getBoolean("muted")).putInt(VIDEO_VOLUME, settings.getInt("volume"))
                .putBoolean(VIDEO_FILL, settings.getBoolean("fill"))
                .putBoolean(BOARD_FULLSCREEN, settings.getBoolean("fullscreen")).commit()) {
            throw new IOException("无法恢复播放设置。");
        }
    }

    synchronized void installMigration(MigrationState expected, JSONObject settings, List<Clip> staged,
                                       MenuStore menus, MenuStore.Menu oldMenu, MenuStore.Menu imported)
            throws IOException, JSONException, MenuStore.Conflict {
        MigrationState current = migrationState();
        if (current.revision != expected.revision || !current.settings.toString().equals(expected.settings.toString())) {
            throw new Rejected("播放设置或轮播库已更新，请重新恢复。");
        }
        synchronized (menus) {
            if (menus.snapshot().revision != oldMenu.revision) throw new MenuStore.Conflict();
            synchronized (MigrationBackup.class) {
                File root = migrationRoot();
                MigrationBackup.recover(root, preferences);
                if (!directory.isDirectory() && !directory.mkdirs()) {
                    throw new IOException("无法创建轮播目录。");
                }
                List<Clip> oldClips = clips;
                List<Clip> next = new ArrayList<>();
                JSONArray newFileNames = new JSONArray();
                for (Clip clip : staged) {
                    File destination = fileFor(clip.id, clip.image);
                    if (destination.exists()) throw new IOException("无法创建轮播文件。");
                    next.add(new Clip(clip.id, clip.title, destination, clip.selected, clip.size,
                            clip.durationUs, clip.sourceSize, clip.image));
                    newFileNames.put(destination.getName());
                }
                MigrationBackup.saveJournal(root, menus.migrationJournal(), libraryJson(revision, oldClips),
                        current.settings, newFileNames);
                try {
                    for (int i = 0; i < staged.size(); i++) {
                        Os.rename(staged.get(i).file.getPath(), next.get(i).file.getPath());
                    }
                    try {
                        syncDirectory();
                    } catch (ErrnoException error) {
                        Log.w(TAG, "Could not sync restored media directory", error);
                    }
                    writeMigrationSettings(preferences, settings);
                    MigrationBackup.writeJson(library, libraryJson(revision + 1, next));
                    menus.writeMigrationMenu(oldMenu, imported);
                    MigrationBackup.finishJournal(root);
                } catch (IOException | ErrnoException | JSONException | MenuStore.Conflict | RuntimeException error) {
                    try {
                        MigrationBackup.recover(root, preferences);
                    } catch (IOException rollbackError) {
                        error.addSuppressed(rollbackError);
                        Log.e(TAG, "Backup rollback will be retried at startup", rollbackError);
                    }
                    if (error instanceof MenuStore.Conflict) throw (MenuStore.Conflict) error;
                    throw new IOException("无法保存完整备份。请检查电视存储后重试。", error);
                }
                // Do not change the running board until both stores have been written.
                menus.finishMigrationMenu(imported);
                videoMode = settings.getBoolean("enabled");
                applyLibrary(next);
                muted = settings.getBoolean("muted");
                volume = settings.getInt("volume");
                fill = settings.getBoolean("fill");
                fullscreen = settings.getBoolean("fullscreen");
                recovered = false;
                playbackErrors.clear();
                for (Clip clip : oldClips) {
                    if (!clip.file.delete()) Log.w(TAG, "Could not remove previous media after backup restore");
                }
            }
        }
    }

    private Clip findClip(String id) {
        for (Clip clip : clips) {
            if (clip.id.equals(id)) return clip;
        }
        return null;
    }

    synchronized Progress uploadProgress(String id) {
        return uploadJob != null && !uploadJob.local && id.equals(uploadJob.id) && uploadJob.processing
                ? uploadJob.conversion.current : null;
    }

    synchronized boolean isConvertingVideo() {
        return uploadJob != null && uploadJob.processing && uploadJob.conversion.current.percent >= 0;
    }

    synchronized Progress localProgress() {
        return uploadJob != null && uploadJob.local && uploadJob.processing
                ? uploadJob.conversion.current : null;
    }

    synchronized String uploadFailure(String id) {
        return uploadFailures.get(id);
    }

    synchronized UploadState uploadState(String id) {
        if (uploadJob != null && id.equals(uploadJob.id)) {
            if (uploadJob.cancelled) return UploadState.CANCELLING;
            return uploadJob.processing ? UploadState.PROCESSING : UploadState.SENDING;
        }
        if (hasUpload(id)) return UploadState.SAVED;
        if (cancelledUploads.contains(id)) return UploadState.CANCELLED;
        return uploadFailures.containsKey(id) ? UploadState.FAILED : UploadState.MISSING;
    }

    synchronized UploadState cancelUpload(String id) {
        if (hasUpload(id)) return UploadState.SAVED;
        uploadFailures.remove(id);
        // Remember recent cancellations so a POST arriving after its cancellation cannot start.
        cancelledUploads.add(id);
        if (cancelledUploads.size() > MAX_VIDEOS * 2) {
            cancelledUploads.remove(cancelledUploads.iterator().next());
        }
        if (uploadJob != null && id.equals(uploadJob.id)) {
            uploadJob.cancelled = true;
            return UploadState.CANCELLING;
        }
        return UploadState.CANCELLED;
    }

    boolean receive(InputStream input, long length, String filename, String uploadId, Active connection) throws IOException {
        return receive(input, length, filename, uploadId, connection, false);
    }

    boolean receive(InputStream input, long length, String filename, String uploadId, Active connection,
                    boolean smooth) throws IOException {
        return receive(input, length, filename, uploadId, connection, false,
                smooth ? Quality.SMOOTH : Quality.HD, null);
    }

    boolean receiveLocal(InputStream input, long length, String filename, String id, Active active) throws IOException {
        return receive(input, length, filename, id, active, true, Quality.HD, null);
    }

    void makeSmoothCopy(Clip clip, Active active) throws IOException {
        receive(null, clip.size, "流畅版 · " + clip.title, null, active, true, Quality.SMOOTH_COPY, clip);
    }

    synchronized boolean hasLocalImport(String id) {
        Clip clip = findClip(id);
        return clip != null && clip.isIntact();
    }

    private boolean receive(InputStream input, long length, String filename, String uploadId, Active connection,
                            boolean local, Quality quality, Clip original) throws IOException {
        boolean unknownLength = local && length < 0;
        boolean imageName = original == null && UploadedImage.isImageName(filename);
        if (imageName && length > UploadedImage.MAX_BYTES) throw imageTooLarge();
        if (uploadId != null && !validUploadId(uploadId)) {
            throw new Rejected("上传编号无效，请重新选择视频。");
        }
        if (!unknownLength && length <= 0) {
            throw new Rejected("请选择一个非空文件。");
        }
        UploadJob job = new UploadJob(uploadId, connection, local, original == null ? null : original.id);
        synchronized (this) {
            if (original != null) {
                Clip current = findClip(original.id);
                if (current == null || current.image || !current.file.equals(original.file)
                        || current.size != original.size || !current.isIntact()) {
                    throw new Rejected("原视频已变化或丢失，请刷新轮播列表。");
                }
            }
            if (cancelledUploads.contains(uploadId)) throw new UploadCancelled();
            if (!uploading.compareAndSet(false, true)) throw new UploadBusy();
            uploadFailures.remove(uploadId);
            uploadJob = job;
        }
        try {
            String title = titleFor(filename, imageName);
            boolean replay;
            synchronized (this) {
                Clip received = findClip(uploadId);
                replay = received != null;
                if (received != null) {
                    if (local && received.isIntact()) return false;
                    if (received.sourceSize != length || !received.title.equals(title) || !received.isIntact()) {
                        throw new Rejected("这次上传与已保存的文件不一致，请重新选择文件。");
                    }
                } else if (clips.size() >= MAX_VIDEOS) {
                    throw new Rejected("轮播库已满，请先删除一个文件。");
                } else if (usedBytes() >= LIBRARY_LIMIT_BYTES) {
                    throw new Rejected("轮播库容量已满，请先删除用不到的文件。");
                } else if (imageName && length > LIBRARY_LIMIT_BYTES - usedBytes()) {
                    throw librarySpaceExceeded();
                }
            }
            if (replay) {
                // 直接重传时要读完请求体，否则关连接可能让客户端收不到成功回执。
                copyUpload(input, null, length, job);
                return false;
            }
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("无法创建视频目录");
            }
            File source = original == null ? staging : original.file;
            BitmapFactory.Options imageBounds = null;
            if (original == null) {
                long diskSpace = diskAvailableBytes();
                if (length > diskSpace) throw insufficientSpace();
                if (length > UploadedImage.MAX_BYTES && diskSpace - length < MIN_VIDEO_WORK_BYTES) {
                    throw insufficientVideoSpace();
                }
                try (FileOutputStream output = new FileOutputStream(staging)) {
                    if (unknownLength) {
                        length = copyLocalFile(input, output, diskSpace, imageName, job);
                    } else {
                        copyUpload(input, output, length, job);
                    }
                    output.getFD().sync();
                }
            }
            if (!job.isActive()) throw new UploadCancelled();
            job.processing = true;
            if (original == null) imageBounds = UploadedImage.bounds(staging);
            boolean image = original == null && (imageName || UploadedImage.isImage(imageBounds));
            File stored;
            long durationUs;
            if (image) {
                if (length > UploadedImage.MAX_BYTES) throw imageTooLarge();
                try {
                    UploadedImage.load(staging, imageBounds).recycle();
                } catch (RuntimeException error) {
                    Log.w(TAG, "Image validation failed", error);
                    throw new Rejected("电视无法读取这张图片。请重新导出为 JPG、PNG 或 WebP。");
                }
                stored = staging;
                durationUs = 0;
            } else if (original == null && length <= snapshot().libraryAvailableBytes
                    && canKeepOriginal(staging, filename, job, quality)) {
                durationUs = inspectVideo(staging, true, job);
                stored = staging;
                Log.i(TAG, "Accepted compatible AVC MP4 without transcoding");
            } else {
                if (!job.isActive()) throw new UploadCancelled();
                if (diskAvailableBytes() < MIN_VIDEO_WORK_BYTES) throw insufficientVideoSpace();
                long sourceDuration = inspectVideo(source, false, job);
                ConversionStorage storage = new ConversionStorage(job);
                try {
                    durationUs = LegacyVideoTranscoder.convert(source, converted, convertedAudio, storage,
                            quality, job.conversion, sourceDuration,
                            result -> inspectVideo(result, true, storage));
                } catch (IOException | RuntimeException error) {
                    if (!job.isActive()) throw new UploadCancelled();
                    if (storage.libraryFull) throw librarySpaceExceeded();
                    if (storage.insufficient || diskAvailableBytes() == 0) throw insufficientVideoSpace();
                    if (error instanceof Rejected) throw (Rejected) error;
                    Log.w(TAG, "Video conversion failed", error);
                    throw new Rejected("转换未完成，最后停在「" + job.conversion.current.message + "」。"
                            + (original == null ? COMPATIBLE_EXPORT : "已保留原视频。"));
                }
                try (FileOutputStream output = new FileOutputStream(converted, true)) {
                    output.getFD().sync();
                }
                if (diskAvailableBytes() == 0) throw insufficientVideoSpace();
                stored = converted;
            }
            job.conversion.stage("正在保存到轮播库…");
            long storedLength = stored.length();
            synchronized (this) {
                if (!job.isActive()) throw new UploadCancelled();
                String id = uploadId == null ? UUID.randomUUID().toString().replace("-", "") : uploadId;
                if (storedLength > LIBRARY_LIMIT_BYTES - usedBytes()) throw librarySpaceExceeded();
                File destination = fileFor(id, image);
                try {
                    Os.rename(stored.getPath(), destination.getPath());
                } catch (ErrnoException error) {
                    throw new IOException("无法保存视频", error);
                }
                // 部分旧电视的文件系统不支持同步目录。文件内容已同步，仍可正常入库。
                try {
                    syncDirectory();
                } catch (ErrnoException error) {
                    Log.w(TAG, "Could not sync video directory", error);
                }
                List<Clip> next = new ArrayList<>(clips);
                // Importing a file must not change what customers see.
                next.add(new Clip(id, title, destination, false, storedLength, durationUs, length, image));
                try {
                    saveLibrary(next);
                } catch (IOException error) {
                    destination.delete();
                    throw error;
                }
            }
            return true;
        } catch (IOException error) {
            if (job.cancelled) throw new UploadCancelled();
            if (!local && uploadId != null && job.processing) {
                synchronized (this) {
                    String message = error instanceof Rejected ? error.getMessage() : "文件已收全，电视处理失败，请检查存储。";
                    uploadFailures.put(uploadId, message);
                    if (uploadFailures.size() > MAX_VIDEOS * 2) {
                        uploadFailures.remove(uploadFailures.keySet().iterator().next());
                    }
                }
            }
            throw error;
        } finally {
            staging.delete();
            converted.delete();
            convertedAudio.delete();
            synchronized (this) {
                uploadJob = null;
                uploading.set(false);
            }
        }
    }

    private static Rejected librarySpaceExceeded() {
        return new Rejected("成片超出轮播库剩余容量，请先删除用不到的轮播文件。");
    }

    private static Rejected insufficientVideoSpace() {
        return new Rejected("电视剩余空间不足以同时保存原片、转换后的成片和临时音频，请先释放电视存储空间。");
    }

    private static void copyUpload(InputStream input, OutputStream output, long remaining, Active active) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        while (remaining > 0) {
            if (!active.isActive()) {
                throw new IOException("上传连接已结束");
            }
            int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count < 0) throw new IOException("未收到完整文件");
            if (output != null) output.write(buffer, 0, count);
            remaining -= count;
        }
    }

    /** Some storage providers can only report the file length once their stream has been read. */
    private static long copyLocalFile(InputStream input, OutputStream output, long diskSpace, boolean image,
                                      Active active) throws IOException {
        long limit = image ? Math.min(diskSpace, UploadedImage.MAX_BYTES) : diskSpace - MIN_VIDEO_WORK_BYTES;
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        while (true) {
            if (!active.isActive()) throw new IOException("已取消导入");
            int count = input.read(buffer);
            if (count < 0) break;
            if (count > limit - total) {
                if (image && limit == UploadedImage.MAX_BYTES) throw imageTooLarge();
                throw image ? insufficientSpace() : insufficientVideoSpace();
            }
            output.write(buffer, 0, count);
            total += count;
        }
        if (total == 0) throw new Rejected("请选择一个非空文件。");
        return total;
    }

    private void syncDirectory() throws ErrnoException {
        FileDescriptor descriptor = Os.open(directory.getPath(), OsConstants.O_RDONLY, 0);
        try {
            Os.fsync(descriptor);
        } finally {
            Os.close(descriptor);
        }
    }

    private final class ConversionStorage implements Active {
        private final Active request;
        private long nextSpaceCheck;
        private boolean insufficient;
        private boolean libraryFull;

        ConversionStorage(Active request) {
            this.request = request;
        }

        @Override public boolean isActive() {
            if (insufficient || libraryFull || !request.isActive()) return false;
            long now = SystemClock.elapsedRealtime();
            if (now >= nextSpaceCheck) {
                nextSpaceCheck = now + 1_000;
                insufficient = diskAvailableBytes() == 0;
                // The muxer writes the finished video while the source and any temporary audio remain on disk.
                synchronized (VideoStore.this) {
                    libraryFull = converted.length() > LIBRARY_LIMIT_BYTES - usedBytes();
                }
            }
            return !insufficient && !libraryFull;
        }
    }

    private static Rejected insufficientSpace() {
        return new Rejected("电视剩余空间不足，请先清理轮播库或电视存储。");
    }

    private static Rejected imageTooLarge() {
        return new Rejected("请选择不超过 " + UploadedImage.MAX_MIB + " MB 的图片。");
    }

    private File fileFor(String id, boolean image) {
        return new File(directory, LEGACY_ID.equals(id) ? "current.mp4"
                : "clip-" + id + (image ? ".img" : ".mp4"));
    }

    static String titleFor(String name, boolean image) {
        String local = name == null ? "" : name.replace('\\', '/');
        local = local.substring(local.lastIndexOf('/') + 1)
                .replaceAll("[\\p{Cntrl}\\p{Cf}]", "").trim();
        if (local.isEmpty()) return image ? "图片" : "视频";
        int count = local.codePointCount(0, local.length());
        return count > 80 ? local.substring(0, local.offsetByCodePoints(0, 80)) : local;
    }

    private List<Clip> readLibrary() {
        try (FileInputStream input = library.openRead()) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[2048];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (bytes.size() + count > 65_536) throw new IOException("Video library is too large");
                bytes.write(buffer, 0, count);
            }
            JSONObject index = new JSONObject(bytes.toString("UTF-8"));
            revision = index.optLong("revision", -1);
            if (revision < 0 || revision >= 999999999999999998L) {
                revision = System.currentTimeMillis();
                recovered = true;
            }
            JSONArray saved = index.getJSONArray("clips");
            List<Clip> result = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (int number = 0; number < saved.length(); number++) {
                JSONObject item = saved.optJSONObject(number);
                String id = item == null ? "" : item.optString("id");
                if ((!LEGACY_ID.equals(id) && !validUploadId(id)) || seen.contains(id)) {
                    recovered = true;
                    continue;
                }
                boolean image = !LEGACY_ID.equals(id) && item.optBoolean("image");
                File file = fileFor(id, image);
                long size = item.optLong("size", file.length());
                if (size > 0 && file.isFile() && file.length() == size) {
                    seen.add(id);
                    result.add(new Clip(id, titleFor(item.optString("title"), image), file, item.optBoolean("selected"),
                            size, item.optLong("durationUs", 0), item.optLong("sourceSize", size), image));
                } else {
                    recovered = true;
                }
            }
            return result;
        } catch (FileNotFoundException missing) {
            return recoverLibrary(true);
        } catch (IOException | JSONException error) {
            Log.w(TAG, "Recovering video library", error);
            return recoverLibrary(false);
        }
    }

    private List<Clip> recoverLibrary(boolean missing) {
        List<Clip> found = new ArrayList<>();
        File legacy = fileFor(LEGACY_ID, false);
        if (legacy.isFile() && legacy.length() > 0) {
            found.add(new Clip(LEGACY_ID, "原有视频", legacy, missing, legacy.length(), 0, legacy.length(), false));
        }
        File[] files = directory.listFiles((dir, name) -> name.matches("clip-[a-f0-9]{32}\\.(mp4|img)"));
        if (files != null) {
            Arrays.sort(files, (left, right) -> Long.compare(left.lastModified(), right.lastModified()));
            Set<String> seen = new HashSet<>();
            for (File file : files) {
                String name = file.getName();
                String id = name.substring(5, 37);
                if (file.isFile() && file.length() > 0 && seen.add(id)) {
                    boolean image = name.endsWith(".img");
                    found.add(new Clip(id, (image ? "图片 " : "视频 ") + (found.size() + 1), file,
                            false, file.length(), 0, file.length(), image));
                }
            }
        }
        if (!missing || !found.isEmpty()) {
            recovered = !missing || files != null && files.length > 0;
            revision = Math.max(revision, System.currentTimeMillis());
        }
        return found;
    }

    private static JSONObject libraryJson(long revision, List<Clip> clips) throws JSONException {
        JSONArray items = new JSONArray();
        for (Clip clip : clips) {
            items.put(new JSONObject().put("id", clip.id).put("title", clip.title)
                    .put("selected", clip.selected).put("size", clip.size)
                    .put("durationUs", clip.durationUs).put("sourceSize", clip.sourceSize).put("image", clip.image));
        }
        return new JSONObject().put("revision", revision).put("clips", items);
    }

    private void saveLibrary(List<Clip> next) throws IOException {
        try {
            MigrationBackup.writeJson(library, libraryJson(revision + 1, next));
        } catch (JSONException error) {
            throw new IOException("无法保存视频列表", error);
        }
        applyLibrary(next);
    }

    private void exitEmptyPlaylist() {
        if (!videoMode) return;
        for (Clip clip : clips) if (clip.selected) return;
        videoMode = false;
        if (!preferences.edit().putBoolean(VIDEO_MODE, false).commit()) {
            Log.w(TAG, "Cannot persist empty playlist mode");
        }
    }

    private void applyLibrary(List<Clip> next) {
        clips = Collections.unmodifiableList(next);
        exitEmptyPlaylist();
        revision++;
        generation++;
        Set<String> retained = new HashSet<>();
        for (Clip clip : next) retained.add(clip.id);
        playbackErrors.keySet().retainAll(retained);
    }

    // Skip encoding only for conventional MP4s with one AVC track and optional AAC.
    private static boolean canKeepOriginal(File file, String name, Active active, Quality quality) {
        if (name == null || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".mp4")) return false;
        MediaExtractor extractor = new MediaExtractor();
        try (java.io.DataInputStream input = new java.io.DataInputStream(new FileInputStream(file))) {
            input.readInt();
            if (input.readInt() != 0x66747970) return false; // ftyp
            extractor.setDataSource(file.getPath());
            int video = -1;
            int audio = -1;
            MediaCodecList codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if ("video/avc".equals(mime) && video < 0) {
                    if (!fitsPlayback(format, file.length(), quality)) return false;
                    video = i;
                } else if (VideoAudioTranscoder.AAC.equals(mime) && audio < 0) {
                    if (format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) > 2) return false;
                    audio = i;
                } else return false;
                checkDecoder(codecs, format, mime);
            }
            if (video < 0) return false;
            extractor.selectTrack(video);
            if (audio >= 0) extractor.selectTrack(audio);
            long last = -1;
            int frames = 0;
            do {
                if (!active.isActive() || (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) return false;
                if (extractor.getSampleTrackIndex() == video) {
                    long time = extractor.getSampleTime();
                    if (time < 0 || (last >= 0 && time - last < 32_000)) return false;
                    if (frames == 0 && (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) == 0) return false;
                    last = time;
                    frames++;
                }
            } while (extractor.advance());
            return frames > 1 && last >= extractor.getTrackFormat(video).getLong(MediaFormat.KEY_DURATION) - 500_000L;
        } catch (IOException | RuntimeException incompatible) {
            return false;
        } finally {
            extractor.release();
        }
    }

    private static boolean fitsPlayback(MediaFormat format, long bytes, Quality quality) {
        int width = format.getInteger(MediaFormat.KEY_WIDTH);
        int height = format.getInteger(MediaFormat.KEY_HEIGHT);
        int rate = LegacyVideoTranscoder.readFrameRate(format);
        if (width < 1 || height < 1 || rate <= 0 || rate > 30
                || !LegacyVideoTranscoder.isFullHdBounded(width, height)) return false;
        if (format.containsKey("rotation-degrees") && format.getInteger("rotation-degrees") != 0) return false;
        boolean conservative = quality == Quality.SMOOTH || Build.VERSION.SDK_INT < Build.VERSION_CODES.N;
        if (conservative && (Math.max(width, height) > 1280 || Math.min(width, height) > 720)) return false;
        long duration = format.getLong(MediaFormat.KEY_DURATION);
        return duration > 0 && bytes * 8_000_000.0 / duration <= (conservative ? 4_000_000 : 8_000_000);
    }

    private static long inspectVideo(File file, boolean converted, Active active) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            if (!LegacyVideoTranscoder.openContainer(extractor, file)) {
                if (converted) throw new IOException("Converted container is unreadable");
                try (Mp4TrackSource fallback = new Mp4TrackSource(file, Mp4TrackSource.VIDEO, active)) {
                    return fallback.durationUs();
                }
            }
            MediaCodecList decoders = converted ? new MediaCodecList(MediaCodecList.REGULAR_CODECS) : null;
            int videoTrack = -1;
            long durationUs = 0;
            for (int index = 0; index < extractor.getTrackCount(); index++) {
                MediaFormat format = extractor.getTrackFormat(index);
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = Math.max(durationUs, format.getLong(MediaFormat.KEY_DURATION));
                }
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/")) {
                    if (videoTrack >= 0) {
                        throw new Rejected("这条文件有多路画面，请重新导出为普通视频。");
                    }
                    int width = format.getInteger(MediaFormat.KEY_WIDTH);
                    int height = format.getInteger(MediaFormat.KEY_HEIGHT);
                    if (width <= 0 || height <= 0) {
                        throw new Rejected("电视读不到这条视频的画面尺寸。" + COMPATIBLE_EXPORT);
                    }
                    if (converted && (!"video/avc".equals(mime)
                            || !LegacyVideoTranscoder.isFullHdBounded(width, height))) {
                        throw new IOException("Unexpected converted video format");
                    }
                    videoTrack = index;
                    if (converted) checkDecoder(decoders, format, mime);
                } else if (converted && mime.startsWith("audio/")) {
                    if (!VideoAudioTranscoder.AAC.equals(mime)) {
                        throw new IOException("Unexpected converted audio format");
                    }
                    checkDecoder(decoders, format, mime);
                }
            }
            if (videoTrack >= 0) {
                extractor.selectTrack(videoTrack);
                if (extractor.getSampleTrackIndex() < 0) {
                    throw new Rejected("视频没有可读的画面，请重新选择或导出。");
                }
            } else if (!converted) {
                try (Mp4TrackSource fallback = new Mp4TrackSource(file, Mp4TrackSource.VIDEO, active)) {
                    durationUs = Math.max(durationUs, fallback.durationUs());
                }
            } else {
                throw new IOException("Converted video has no video track");
            }
            if (durationUs <= 0) throw new Rejected("电视无法读取视频时长。" + COMPATIBLE_EXPORT);

            return durationUs;
        } catch (Rejected error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Could not inspect uploaded video", error);
            throw new Rejected("这台电视无法读取该视频，文件可能损坏或格式不兼容。" + COMPATIBLE_EXPORT);
        } finally {
            extractor.release();
        }
    }

    private static void checkDecoder(MediaCodecList decoders, MediaFormat format, String mime) throws Rejected {
        boolean audio = mime.startsWith("audio/");
        MediaFormat probe = format;
        if (audio) {
            // 某些电视把解码后的 PCM 码率填给 MKV 的 AAC 轨道，不能用于查询压缩音频解码器。
            probe = new MediaFormat();
            probe.setString(MediaFormat.KEY_MIME, mime);
            for (String key : new String[]{MediaFormat.KEY_SAMPLE_RATE, MediaFormat.KEY_CHANNEL_COUNT, MediaFormat.KEY_PROFILE}) {
                if (format.containsKey(key)) probe.setInteger(key, format.getInteger(key));
            }
        } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.LOLLIPOP) {
            // API 21 的解码器查询不接受帧率参数。
            probe.setString(MediaFormat.KEY_FRAME_RATE, null);
        }
        if (decoders.findDecoderForFormat(probe) == null) {
            Log.w(TAG, "No decoder declares support for track: " + mime);
            throw new Rejected("这台电视无法解码这条视频的" + (audio ? "声音" : "画面") + "。" + COMPATIBLE_EXPORT);
        }
    }
}
