package cn.marketboard.tv;

import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Streams migration archives without holding a full copy in TV storage or memory. */
final class MigrationBackup {
    private static final String TAG = "MarketBoardBackup";
    private static final String MANIFEST = "market-board.json";
    private static final String COMPLETE = "complete";
    private static final String STAGING = "migration.part";
    private static final String JOURNAL = "migration-rollback.json";
    private static final int VERSION = 1;
    private static final int MAX_MANIFEST = 128 * 1024;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static boolean restoring;
    static final long MAX_ARCHIVE_BYTES = VideoStore.LIBRARY_LIMIT_BYTES + 16L * 1024 * 1024;

    static final class Invalid extends IOException {
        Invalid(String message) { super(message); }
    }

    private MigrationBackup() {}

    static InputStream exportBackup(MenuStore menus, VideoStore videos) throws IOException {
        List<InputStream> streams = new ArrayList<>();
        JSONObject manifest;
        try {
            synchronized (videos) {
                VideoStore.MigrationState state = videos.migrationState();
                JSONObject menu;
                synchronized (menus) {
                    menu = new JSONObject(menus.backupJson());
                }
                JSONArray entries = new JSONArray();
                if (state.clips.size() > VideoStore.MAX_VIDEOS) {
                    throw new Invalid("轮播库文件过多，请整理后再下载完整备份。");
                }
                long total = 0;
                for (VideoStore.Clip clip : state.clips) {
                    total += clip.size;
                    if (!clip.isIntact() || total > VideoStore.LIBRARY_LIMIT_BYTES
                            || (clip.image && clip.size > UploadedImage.MAX_BYTES)) {
                        throw new Invalid("轮播库有丢失、损坏或超出容量的文件，请整理后再下载完整备份。");
                    }
                    entries.put(new JSONObject().put("title", clip.title)
                            .put("selected", clip.selected).put("image", clip.image).put("size", clip.size));
                    // Open before releasing the lock. On Android the open file remains readable if removed later.
                    streams.add(new FileInputStream(clip.file));
                }
                manifest = new JSONObject().put("version", VERSION).put("menu", menu)
                        .put("playback", state.settings).put("media", entries);
            }
            byte[] data = manifest.toString().getBytes(StandardCharsets.UTF_8);
            if (data.length > MAX_MANIFEST) throw invalid();
            PipedInputStream input = new PipedInputStream(BUFFER_SIZE);
            PipedOutputStream output = new PipedOutputStream(input);
            Thread writer = new Thread(() -> writeArchive(data, streams, output), "migration-backup");
            writer.setDaemon(true);
            writer.start();
            return input;
        } catch (JSONException | IOException | RuntimeException error) {
            closeFiles(streams);
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("无法生成完整备份。", error);
        }
    }

    private static void writeArchive(byte[] manifest, List<InputStream> files, PipedOutputStream pipe) {
        try (ZipOutputStream zip = new ZipOutputStream(pipe)) {
            // Media is already compressed. Avoid consuming encoding CPU during playback.
            zip.setLevel(0);
            zip.putNextEntry(new ZipEntry(MANIFEST));
            zip.write(manifest);
            zip.closeEntry();
            byte[] buffer = new byte[BUFFER_SIZE];
            for (int i = 0; i < files.size(); i++) {
                zip.putNextEntry(new ZipEntry(mediaEntry(i)));
                InputStream source = files.get(i);
                int count;
                while ((count = source.read(buffer)) != -1) zip.write(buffer, 0, count);
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry(COMPLETE));
            zip.write(VERSION);
            zip.closeEntry();
        } catch (IOException error) {
            Log.d(TAG, "Backup transfer ended", error);
        } finally {
            closeFiles(files);
        }
    }

    private static void closeFiles(List<InputStream> streams) {
        for (InputStream input : streams) {
            try {
                input.close();
            } catch (IOException error) {
                Log.d(TAG, "Could not close backup media", error);
            }
        }
    }

    static void importBackup(InputStream input, long length, MenuStore menus, VideoStore videos,
                             VideoStore.Active active) throws IOException, MenuStore.Conflict {
        importBackup(input, length, menus, videos, active, null);
    }

    static void importBackup(InputStream input, long length, MenuStore menus, VideoStore videos,
                             VideoStore.Active active, String expected) throws IOException, MenuStore.Conflict {
        if (length <= 0 || length > MAX_ARCHIVE_BYTES) throw invalid();
        if (!videos.beginMigration()) {
            throw new Invalid("电视正在接收文件。请等当前上传或恢复结束后再试。");
        }
        File staging = new File(videos.migrationRoot(), STAGING);
        boolean prepared = false;
        try {
            beginStaging(staging);
            prepared = true;
            VideoStore.MigrationState before;
            MenuStore.Menu oldMenu;
            synchronized (videos) {
                oldMenu = menus.snapshot();
                if (expected != null && !videos.restoreVersion(oldMenu.revision).equals(expected)) {
                    throw new MenuStore.Conflict();
                }
                before = videos.migrationState();
            }
            restoreArchive(input, length, menus, videos, before, oldMenu, stageCheck(active, videos), staging);
        } finally {
            if (prepared) endStaging(staging);
            videos.endMigration();
        }
    }

    private static synchronized void beginStaging(File staging) throws IOException {
        if (restoring) throw new Invalid("已有一份完整备份正在恢复，请稍后再试。");
        clearStaging(staging);
        if (!staging.mkdirs()) throw new IOException("无法创建备份临时目录。");
        restoring = true;
    }

    private static synchronized void endStaging(File staging) {
        clearStaging(staging);
        restoring = false;
    }

    private static VideoStore.Active stageCheck(VideoStore.Active active, VideoStore videos) {
        return new VideoStore.Active() {
            private long nextSpaceCheck;
            private boolean enoughSpace = true;

            @Override public boolean isActive() {
                if (!active.isActive() || !enoughSpace) return false;
                long now = SystemClock.elapsedRealtime();
                if (now >= nextSpaceCheck) {
                    nextSpaceCheck = now + 1_000;
                    enoughSpace = videos.migrationFreeBytes() > 0;
                }
                return enoughSpace;
            }
        };
    }

    private static void restoreArchive(InputStream input, long length, MenuStore menus, VideoStore videos,
                                       VideoStore.MigrationState before, MenuStore.Menu oldMenu,
                                       VideoStore.Active active, File stage)
            throws IOException, MenuStore.Conflict {
        RequestBody body = new RequestBody(input, length);
        try (ZipInputStream zip = new ZipInputStream(body)) {
            expect(zip, MANIFEST);
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            byte[] buffer = new byte[BUFFER_SIZE];
            int count;
            while ((count = zip.read(buffer)) != -1) {
                if (text.size() + count > MAX_MANIFEST) throw invalid();
                text.write(buffer, 0, count);
            }
            JSONObject manifest = new JSONObject(text.toString("UTF-8"));
            if (manifest.getInt("version") != VERSION) throw invalid();
            MenuStore.Menu nextMenu = MenuStore.readMigrationMenu(manifest.getJSONObject("menu"), oldMenu);
            JSONObject settings = manifest.getJSONObject("playback");
            VideoStore.validateMigrationSettings(settings);
            JSONArray entries = manifest.getJSONArray("media");
            if (entries.length() > VideoStore.MAX_VIDEOS) throw invalid();
            long total = 0;
            List<VideoStore.Clip> clips = new ArrayList<>();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.getJSONObject(i);
                long size = item.getLong("size");
                boolean image = item.getBoolean("image");
                boolean selected = item.getBoolean("selected");
                if (size <= 0 || size > VideoStore.LIBRARY_LIMIT_BYTES - total
                        || (image && size > UploadedImage.MAX_BYTES)) throw invalid();
                total += size;
                String id = UUID.randomUUID().toString().replace("-", "");
                File staged = new File(stage, id);
                clips.add(new VideoStore.Clip(id, VideoStore.titleFor(item.getString("title"), image),
                        staged, selected, size, 0, size, image));
            }
            if (total > videos.migrationFreeBytes()) throw insufficientSpace();
            for (int i = 0; i < clips.size(); i++) {
                VideoStore.Clip clip = clips.get(i);
                expect(zip, mediaEntry(i));
                long received = 0;
                try (FileOutputStream destination = new FileOutputStream(clip.file)) {
                    while ((count = zip.read(buffer)) != -1) {
                        requireActive(active);
                        received += count;
                        if (received > clip.size) throw invalid();
                        destination.write(buffer, 0, count);
                    }
                    if (received != clip.size) throw invalid();
                    destination.getFD().sync();
                }
                requireActive(active);
                long duration = VideoStore.validateMigrationMedia(clip.file, clip.size, clip.image, active);
                clips.set(i, new VideoStore.Clip(clip.id, clip.title, clip.file, clip.selected,
                        clip.size, duration, clip.sourceSize, clip.image));
            }
            expect(zip, COMPLETE);
            if (zip.read() != VERSION || zip.read() != -1 || zip.getNextEntry() != null) throw invalid();
            while (body.read(buffer) != -1) requireActive(active);
            synchronized (MigrationBackup.class) {
                requireActive(active);
                videos.installMigration(before, settings, clips, menus, oldMenu, nextMenu);
            }
        } catch (JSONException | IllegalArgumentException | java.util.zip.ZipException error) {
            throw invalid();
        }
    }

    private static void requireActive(VideoStore.Active active) throws IOException {
        if (!active.isActive()) throw new IOException("备份传输已结束，或电视剩余空间不足。");
    }

    private static void expect(ZipInputStream zip, String name) throws IOException {
        ZipEntry entry = zip.getNextEntry();
        if (entry == null || entry.isDirectory() || !name.equals(entry.getName())) throw invalid();
    }

    private static String mediaEntry(int index) {
        return "media/" + (index + 1);
    }

    private static Invalid invalid() {
        return new Invalid("这份完整备份不兼容或已损坏。请重新下载菜牌的完整备份 ZIP。");
    }

    private static Invalid insufficientSpace() {
        return new Invalid("电视空间不足。恢复时需要同时存放原有文件和备份中的轮播文件。");
    }

    private static void clearStaging(File staging) {
        File[] files = staging.listFiles((parent, name) -> VideoStore.validUploadId(name));
        if (files != null) for (File file : files) file.delete();
        staging.delete();
    }

    // The HTTP socket can carry another request after this one. Never read beyond Content-Length.
    private static final class RequestBody extends InputStream {
        private final InputStream input;
        private long left;
        RequestBody(InputStream input, long length) { this.input = input; this.left = length; }
        @Override public int read() throws IOException {
            if (left == 0) return -1;
            int value = input.read();
            if (value < 0) throw new IOException("未收到完整的备份文件。");
            left--;
            return value;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (left == 0) return -1;
            int count = input.read(bytes, offset, (int) Math.min(left, length));
            if (count < 0) throw new IOException("未收到完整的备份文件。");
            left -= count;
            return count;
        }
    }

    /** Save the old metadata before replacing either store, so a restart can roll both back. */
    static void saveJournal(File root, JSONObject menu, JSONObject oldLibrary,
                            JSONObject oldSettings, JSONArray newFileNames) throws IOException {
        try {
            JSONObject rollback = new JSONObject().put("menu", menu).put("library", oldLibrary)
                    .put("playback", oldSettings).put("newFiles", newFileNames);
            if (rollback.toString().getBytes(StandardCharsets.UTF_8).length > MAX_MANIFEST) {
                throw new IOException("恢复前的数据过大，无法安全替换。");
            }
            AtomicFile record = new AtomicFile(new File(root, JOURNAL));
            writeJson(record, rollback);
            if (!record.getBaseFile().isFile()) throw new IOException("无法保留恢复前的数据。");
        } catch (JSONException error) {
            throw new IOException("无法保留恢复前的数据。", error);
        }
    }

    static synchronized void recoverAtStartup(File root, SharedPreferences preferences) throws IOException {
        // An Activity can be recreated while a previous instance is still receiving a backup.
        if (restoring) return;
        clearStaging(new File(root, STAGING));
        recover(root, preferences);
    }

    static synchronized void recover(File root, SharedPreferences preferences) throws IOException {
        AtomicFile journal = new AtomicFile(new File(root, JOURNAL));
        JSONObject rollback;
        FileInputStream input;
        try {
            input = journal.openRead();
        } catch (FileNotFoundException missing) {
            return;
        }
        try (FileInputStream source = input) {
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = source.read(buffer)) != -1) {
                if (text.size() + count > MAX_MANIFEST) throw invalid();
                text.write(buffer, 0, count);
            }
            rollback = new JSONObject(text.toString("UTF-8"));
        } catch (JSONException error) {
            throw new IOException("无法读取恢复前的备份。", error);
        }
        try {
            File media = new File(root, "board-media");
            writeJson(new AtomicFile(new File(root, "menu.json")), rollback.getJSONObject("menu"));
            writeJson(new AtomicFile(new File(media, "library.json")), rollback.getJSONObject("library"));
            VideoStore.writeMigrationSettings(preferences, rollback.getJSONObject("playback"));
            JSONArray files = rollback.getJSONArray("newFiles");
            for (int i = 0; i < files.length(); i++) {
                String name = files.getString(i);
                if (name.matches("clip-[a-f0-9]{32}\\.(mp4|img)")) new File(media, name).delete();
            }
            finishJournal(root);
        } catch (JSONException error) {
            throw new IOException("无法读取恢复前的数据。", error);
        }
    }

    static void finishJournal(File root) throws IOException {
        File file = new File(root, JOURNAL);
        new AtomicFile(file).delete();
        if (file.exists() || new File(root, JOURNAL + ".bak").exists()) {
            throw new IOException("无法结束备份恢复。");
        }
    }

    static void writeJson(AtomicFile file, JSONObject json) throws IOException {
        FileOutputStream output = file.startWrite();
        try {
            output.write(json.toString().getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
            file.finishWrite(output);
        } catch (IOException | RuntimeException error) {
            file.failWrite(output);
            throw error;
        }
    }
}
