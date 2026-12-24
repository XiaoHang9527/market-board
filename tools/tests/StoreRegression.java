package cn.marketboard.tv;

import android.content.SharedPreferences;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

/** Runs Android's disk and media APIs in a test folder independent of the installed app. */
public final class StoreRegression {
    public static void main(String[] args) throws Exception {
        File root = new File(args[0]);
        boolean videoOnly = args.length > 1 && "video".equals(args[1]);
        testFrameSelection();
        testConversionProgress();
        testQuality();
        testFrameRateMetadata();
        if (!videoOnly) {
            testPriceDisplay();
            testMenu(directory(root, "menus"));
        }
        testVideos(directory(root, "videos"), new File(root, "sample.mp4"));
        String menu = videoOnly ? "" : "menu recovery, draft publication, backup/undo, ";
        System.out.println("PASS: " + menu + "video recovery, quota, upload and removal");
    }

    private static void testPriceDisplay() {
        require("2.4".equals(MenuStore.adjustedPrice("2.30", 10)), "add one jiao exactly");
        require("3.99".equals(MenuStore.adjustedPrice("4.99", -100)), "preserve cents");
        require("0".equals(MenuStore.adjustedPrice("0.10", -10)), "zero price boundary");
        for (String input : new String[]{"0", "999.99", "", "0.001", "-2", "1e1"}) {
            try {
                MenuStore.adjustedPrice(input, input.equals("0") ? -10 : 100);
                throw new AssertionError("invalid adjustment " + input);
            } catch (IllegalArgumentException expected) { }
        }
        require(PricePages.tickerEnds(new int[]{2, 2, 2, 2, 2}, 8).equals(Arrays.asList(3, 5)),
                "five short labels split three and two");
        require(PricePages.tickerEnds(new int[]{9, 3, 3}, 8).equals(Arrays.asList(1, 3)),
                "wide name isolated");
        require(PricePages.tickerEnds(new int[0], 0).isEmpty(), "empty ticker");
        require(PricePages.step(0, -1, 6) == 5 && PricePages.step(5, 1, 6) == 0
                && PricePages.step(0, 1, 1) == 0, "remote page wrap");

        MenuStore.Item out = new MenuStore.Item("售罄", "2", "斤", true, true);
        MenuStore.Item first = new MenuStore.Item("番茄", "2", "斤", false);
        MenuStore.Item pick = new MenuStore.Item("主推", "3", "斤", false, true);
        MenuStore.Item last = new MenuStore.Item("菠菜", "4", "斤", false);
        java.util.List<MenuStore.Item> original = Arrays.asList(out, first, pick, last);
        require(PricePages.ordered(original, true).equals(Arrays.asList(pick, first, last, out))
                && PricePages.ordered(original, false).get(0) == out, "stable order without mutating the menu");
        for (int n = 1; n <= MenuStore.MAX_ITEMS; n++) {
            java.util.List<MenuStore.Item> items = new java.util.ArrayList<>();
            int[] widths = new int[n];
            for (int i = 0; i < n; i++) {
                items.add(new MenuStore.Item("菜" + i, "999.99", "公斤", i == 1, i < 3));
                widths[i] = 250;
            }
            PricePages pages = new PricePages(items);
            java.util.Set<MenuStore.Item> shown = new java.util.HashSet<>(pages.featured());
            int min = 8, max = 0;
            for (int p = 0; p < pages.count(); p++) {
                java.util.List<MenuStore.Item> rows = pages.at(p);
                min = Math.min(min, rows.size());
                max = Math.max(max, rows.size());
                for (MenuStore.Item item : rows) require(shown.add(item), "no duplicate prices");
            }
            require(min >= 1 && max <= 8 && max - min <= 1 && shown.containsAll(items),
                    "balanced split pages cover every price");
            require(PricePages.tickerEnds(widths, 1200).size() == (n + 3) / 4, "four short labels per page");
            for (int i = 0; i < n; i++) widths[i] = 230 + (i * 137) % 540;
            int start = 0;
            for (int end : PricePages.tickerEnds(widths, 1200)) {
                int used = 0;
                for (int i = start; i < end; i++) used += widths[i];
                require(end > start && end <= start + 4 && used <= 1200, "ticker fits its width budget");
                start = end;
            }
            require(start == n, "ticker covers all prices");
        }
    }

    private static void testConversionProgress() {
        VideoStore.Conversion progress = new VideoStore.Conversion();
        progress.begin(1920, 1080, 10_000_000);
        progress.frame(3_000_000);
        require(progress.current.percent == 0, "normalize time offset");
        progress.frame(8_000_000);
        progress.frame(7_000_000);
        require(progress.current.percent == 50, "monotone progress within attempt");
        progress.frame(14_000_000);
        require(progress.current.percent == 99, "do not claim completion before validation");
        progress.begin(1280, 720, 10_000_000);
        require(progress.current.percent < 0 && progress.current.message.contains("第 2 次")
                && progress.current.message.contains("1280×720"), "retry reports its own output size");
        progress.frame(0);
        require(progress.current.percent == 0, "retry resets timing");
        progress.attemptStage("校验成片");
        require(progress.current.percent < 0 && progress.current.message.contains("1280×720")
                && progress.current.message.contains("校验成片"), "validation identifies attempt without percentage");
    }

    private static void testQuality() {
        android.util.Size hd = LegacyVideoTranscoder.outputSizes(3840, 2160, VideoStore.Quality.HD).iterator().next();
        require(hd.getWidth() == 1920 && hd.getHeight() == 1080, "default HD priority");
        for (android.util.Size size : LegacyVideoTranscoder.outputSizes(2160, 3840, VideoStore.Quality.SMOOTH)) {
            require(size.getWidth() <= 720 && size.getHeight() <= 1280, "portrait smooth limit");
        }
        android.util.Size smooth = LegacyVideoTranscoder.outputSizes(1280, 720,
                VideoStore.Quality.SMOOTH).iterator().next();
        require(smooth.getWidth() == 1280 && smooth.getHeight() == 720, "preserve 720p on upload");
        android.util.Size copy = LegacyVideoTranscoder.outputSizes(1280, 720,
                VideoStore.Quality.SMOOTH_COPY).iterator().next();
        require(copy.getWidth() < 1280 && copy.getHeight() < 720, "reduce existing 720p for a second copy");
        for (android.util.Size size : LegacyVideoTranscoder.outputSizes(720, 720, VideoStore.Quality.SMOOTH_COPY)) {
            require(size.getWidth() <= 540 && size.getHeight() <= 540, "square retry stays below source");
        }
    }

    private static void testFrameSelection() {
        VideoFrameSelection variable = new VideoFrameSelection(30);
        long startUs = 2_000_000L;
        for (int frame = 0; frame < 300; frame++) {
            long timestamp = startUs + Math.round(frame * 1_000_000.0 / 30.0)
                    - (frame % 2 == 0 ? 0 : 1_333);
            require(variable.keep(timestamp), "preserve near-30 fps frames with short intervals");
            require(!variable.keep(timestamp), "duplicate frame");
        }

        VideoFrameSelection fast = new VideoFrameSelection(60);
        require(fast.frameRate == 30, "60 fps encoding target");
        for (int frame = 0; frame < 600; frame++) {
            long timestamp = startUs + Math.round(frame * 1_000_000.0 / 60.0);
            require(fast.keep(timestamp) == (frame % 2 == 0), "even 60 to 30 fps decimation");
        }

        VideoFrameSelection boundary = new VideoFrameSelection(30);
        require(boundary.keep(0) && boundary.keep(58_200) && !boundary.keep(58_400)
                && boundary.keep(75_000), "ignore nearly coincident frames across a slot boundary");

        VideoFrameSelection compatible = VideoFrameSelection.compatibility();
        require(compatible.frameRate == 30 && compatible.keep(0) && !compatible.keep(32_000)
                && compatible.keep(66_667) && compatible.keep(100_000), "legacy frame timing fallback");
    }

    private static void testFrameRateMetadata() {
        MediaFormat format = new MediaFormat();
        require(LegacyVideoTranscoder.readFrameRate(format) == 0, "optional frame rate");
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 50);
        require(LegacyVideoTranscoder.readFrameRate(format) == 50, "integer frame rate");
        format.setFloat(MediaFormat.KEY_FRAME_RATE, 59.94f);
        require(LegacyVideoTranscoder.readFrameRate(format) == 60, "fractional frame rate");
        format.setString(MediaFormat.KEY_FRAME_RATE, "unknown");
        require(LegacyVideoTranscoder.readFrameRate(format) == 0, "unrecognized frame rate is optional");
    }

    private static void testMenu(File root) throws Exception {
        File file = new File(root, "menu.json");
        String original = "{\"revision\":7,\"confirmedDate\":\"2026-02-31\",\"items\":["
                + "{\"name\":\"土豆\",\"price\":\"3.5\",\"unit\":\"斤\"},null,"
                + "{\"name\":\"损坏\",\"price\":\"x\",\"unit\":\"斤\"},"
                + "{\"name\":\"青椒\",\"price\":\"4\",\"unit\":\"斤\"}]}";
        write(file, original);
        MenuStore recovered = new MenuStore(root);
        MenuStore.Menu draft = recovered.snapshot();
        require(draft.items.size() == 2 && !draft.isPublished() && draft.revision > 7, "salvaged draft");
        require(recovered.recoveryMessage().contains("跳过 2 条"), "recovery details");
        File originalCopy = recovered.lastDamagedBackup();
        require(originalCopy != null && originalCopy.length() == original.getBytes(StandardCharsets.UTF_8).length,
                "original menu evidence");
        MenuStore store = new MenuStore(root);
        draft = store.snapshot();
        require(draft.items.size() == 2 && !store.recoveredFromCorruption(), "durable recovery");
        MenuStore.Menu published = store.save(draft.revision, draft.items, draft.recipes, true);
        require(published.isPublished(), "explicit publication");
        JSONObject historical = new JSONObject(store.backupJson())
                .put("confirmedDate", "2025-12-31").put("updatedAt", "11:23");
        MenuStore.Menu imported = store.restore(published.revision, historical.toString());
        require("2025-12-31".equals(imported.confirmedDate) && "11:23".equals(imported.updatedAt), "backup date");
        require(store.save(imported.revision, imported.items, imported.recipes, true) == imported,
                "unchanged save retains undo and revision");
        MenuStore.Menu undone = store.undoImport(imported.revision);
        require(undone.confirmedDate.equals(published.confirmedDate), "undo import");
        imported = store.restore(undone.revision, historical.put("confirmedDate", "").toString());
        require(!imported.isPublished() && imported.previous != null, "import draft with prior prices");
        MenuStore.Menu edited = store.save(imported.revision,
                Arrays.asList(new MenuStore.Item("土豆", "9", "斤", false), imported.items.get(1)),
                imported.recipes, false);
        require(!edited.isPublished() && "3.5".equals(MenuStore.lastPublished(edited).items.get(0).price),
                "remote edit must leave the imported draft unpublished");
        try {
            store.save(imported.revision, edited.items, edited.recipes, true);
            throw new AssertionError("Stale menu revision accepted");
        } catch (MenuStore.Conflict expected) {
            // Only the current draft can be published.
        }
        published = store.save(edited.revision, edited.items, edited.recipes, true);
        require("9".equals(MenuStore.lastPublished(published).items.get(0).price), "published edited price");
        JSONObject damaged = new JSONObject(store.backupJson());
        damaged.getJSONArray("items").getJSONObject(1).put("price", "invalid");
        write(file, damaged.toString());
        for (int restart = 0; restart < 2; restart++) {
            store = new MenuStore(root);
            MenuStore.Menu recoveredMenu = store.snapshot();
            require(recoveredMenu.needsReview && recoveredMenu.previous != null
                    && MenuStore.lastPublished(recoveredMenu) == null, "recovery must not display historic prices");
        }
        draft = store.snapshot();
        published = store.save(draft.revision, draft.items, draft.recipes, true);
        require(!published.needsReview && "9".equals(MenuStore.lastPublished(published).items.get(0).price),
                "review and confirm recovered price");
        write(file, "{");
        MenuStore fallback = new MenuStore(root);
        require(!fallback.snapshot().isPublished() && fallback.recoveredFromCorruption()
                && originalCopy.isFile() && !originalCopy.equals(fallback.lastDamagedBackup()), "isolated fallback copies");
        JSONObject previous = new JSONObject().put("date", "2025-12-31")
                .put("items", new JSONArray().put(new JSONObject().put("name", "土豆")
                        .put("price", "3.5").put("unit", "斤")).put(JSONObject.NULL));
        write(file, new JSONObject().put("revision", 18).put("items", new JSONArray().put(JSONObject.NULL))
                .put("previous", previous).toString());
        MenuStore.Menu recoveredPrevious = new MenuStore(root).snapshot();
        require(!recoveredPrevious.isPublished() && recoveredPrevious.previous == null
                && recoveredPrevious.items.size() == 1 && recoveredPrevious.items.get(0).name.equals("土豆"),
                "salvage damaged history as a draft without showing it to customers");
        require(DailyMenu.batch("2026-02-31") == 0 && DailyMenu.batch("2026-02-28") > 0, "strict menu dates");
    }

    private static void testCancelCopy(VideoStore store, VideoStore.Clip original, File media) throws Exception {
        long revision = store.snapshot().revision;
        try {
            store.makeSmoothCopy(original, () -> {
                require(!new File(media, "incoming.part").exists(), "copy reads original directly");
                try {
                    store.remove(revision, original.id);
                    throw new AssertionError("removed source during conversion");
                } catch (VideoStore.Rejected expected) {
                    require(expected.getMessage().contains("流畅版"), "source deletion guard");
                } catch (java.io.IOException unexpected) {
                    throw new AssertionError(unexpected);
                }
                return false;
            });
            throw new AssertionError("cancelled copy saved");
        } catch (VideoStore.UploadCancelled expected) {
            require(original.isIntact() && store.snapshot().revision == revision
                    && !store.isReceivingMedia() && store.localProgress() == null, "cancel keeps original and ends job");
        }
    }

    private static void testVideos(File root, File sample) throws Exception {
        File media = directory(root, "board-media");
        String first = "00000000000000000000000000000001";
        String second = "00000000000000000000000000000002";
        String orphan = "00000000000000000000000000000003";
        write(clipFile(media, first), "first");
        write(clipFile(media, second), "second");
        write(clipFile(media, orphan), "unlisted");
        JSONArray rows = new JSONArray().put(clip(first, "原题一", false))
                .put(clip("invalid", "坏记录", true)).put(clip(second, "原题二", true))
                .put(clip(first, "重复", true));
        write(new File(media, "library.json"), new JSONObject().put("revision", 8).put("clips", rows).toString());
        VideoStore store = videoStore(root);
        VideoStore.State state = store.snapshot();
        require(state.recovered && state.revision > 8 && state.clips.size() == 2, "local repair of video index");
        require("原题一".equals(state.clips.get(0).title) && state.playlist.size() == 1
                && state.playlist.get(0).id.equals(second), "preserved titles and selection");
        require(clipFile(media, orphan).isFile(), "unlisted file preserved");
        File broken = new File(root, "broken.mp4");
        write(broken, "invalid video contents");
        try (FileInputStream input = new FileInputStream(broken)) {
            store.receive(input, broken.length(), "broken.mp4", null, () -> true);
            throw new AssertionError("Invalid video accepted");
        } catch (VideoStore.Rejected expected) {
            require(store.snapshot().revision == state.revision && !new File(media, "incoming.part").exists(),
                    "invalid upload leaves the library unchanged and cleans up staging");
        }
        String cancelledId = "00000000000000000000000000000005";
        require(store.cancelUpload(cancelledId) == VideoStore.UploadState.CANCELLED, "cancel before request");
        try {
            store.receive(null, sample.length(), "cancelled.mp4", cancelledId, () -> true);
            throw new AssertionError("A cancelled upload started after its cancel request");
        } catch (VideoStore.UploadCancelled expected) {
            require(store.snapshot().revision == state.revision, "cancelled upload leaves the library unchanged");
        }
        String uploadId = "00000000000000000000000000000004";
        require(!store.hasUpload(uploadId), "unknown upload ID");
        store.recordPlaybackError(state.generation, second, "测试视频失败");
        require(store.snapshot().failed, "only selected video failed");
        try (FileInputStream input = new FileInputStream(sample)) {
            require(store.receive(input, sample.length(), "test.mp4", uploadId, () -> true), "first upload saved");
        }
        state = store.snapshot();
        require(state.failed && state.playbackErrors.containsKey(second), "new upload preserves a known failure");
        VideoStore restarted = videoStore(root);
        state = restarted.snapshot();
        require(restarted.hasUpload(uploadId), "a persisted upload can be confirmed after restart");
        require(restarted.cancelUpload(uploadId) == VideoStore.UploadState.SAVED,
                "late cancellation must preserve a saved file");
        try (FileInputStream input = new FileInputStream(sample)) {
            require(!restarted.receive(input, sample.length(), "test.mp4", uploadId, () -> true)
                    && input.read() == -1, "a replay consumes the request and returns the saved result after restart");
        }
        require(restarted.snapshot().revision == state.revision && restarted.snapshot().clips.size() == 3,
                "a replay does not mutate the library");
        VideoStore.Clip uploaded = state.clips.get(2);
        require(uploaded.title.equals("test.mp4") && uploaded.isIntact() && uploaded.durationUs > 0,
                "uploaded video persisted with size and duration");
        checkConvertedVideo(sample, uploaded.file);
        require(!uploaded.selected, "upload keeps a custom playlist");
        testCancelCopy(restarted, uploaded, media);
        restarted.saveSelection(state.revision, Collections.singletonList(uploaded.id));
        state = restarted.snapshot();
        restarted.remove(state.revision, first);
        require(!clipFile(media, first).exists() && videoStore(root).snapshot().playlist.get(0).id.equals(uploaded.id),
                "remove preserves saved selection");
        write(uploaded.file, "short");
        require(videoStore(root).snapshot().clips.size() == 1, "detect truncated video");

        File quotaRoot = directory(root, "quota");
        File quotaMedia = directory(quotaRoot, "board-media");
        for (int index = 1; index <= 3; index++) {
            try (RandomAccessFile file = new RandomAccessFile(clipFile(quotaMedia, String.format("%032x", index)), "rw")) {
                file.setLength(VideoStore.LIBRARY_LIMIT_BYTES / 3);
            }
        }
        VideoStore quota = videoStore(quotaRoot);
        try {
            quota.receive(null, 1, "blocked.mp4", null, () -> true);
            throw new AssertionError("Over-quota upload accepted");
        } catch (VideoStore.Rejected expected) {
            require(expected.getMessage().contains("容量已满"), "total quota message");
        }
    }

    private static void checkConvertedVideo(File source, File converted) throws Exception {
        MediaExtractor input = new MediaExtractor();
        MediaExtractor output = new MediaExtractor();
        try {
            input.setDataSource(source.getPath());
            output.setDataSource(converted.getPath());
            boolean hasSourceAudio = false;
            for (int i = 0; i < input.getTrackCount(); i++) {
                hasSourceAudio |= input.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("audio/");
            }
            boolean hasVideo = false;
            boolean hasAac = false;
            for (int i = 0; i < output.getTrackCount(); i++) {
                MediaFormat format = output.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if ("video/avc".equals(mime)) {
                    hasVideo = true;
                    require(LegacyVideoTranscoder.isFullHdBounded(format.getInteger(MediaFormat.KEY_WIDTH),
                            format.getInteger(MediaFormat.KEY_HEIGHT)), "converted video size");
                } else if ("audio/mp4a-latm".equals(mime)) {
                    hasAac = true;
                }
            }
            require(hasVideo, "converted file has H.264 video");
            require(hasSourceAudio == hasAac, "converted file preserves audio as AAC when present");
        } finally {
            input.release();
            output.release();
        }
    }

    private static VideoStore videoStore(File root) throws Exception {
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> {
                    if ("getBoolean".equals(method.getName()) && "video_mode".equals(args[0])) return true;
                    if ("getBoolean".equals(method.getName()) || "getInt".equals(method.getName())) return args[1];
                    throw new UnsupportedOperationException(method.getName());
                });
        Constructor<VideoStore> constructor = VideoStore.class.getDeclaredConstructor(File.class, SharedPreferences.class);
        constructor.setAccessible(true);
        return constructor.newInstance(root, prefs);
    }

    private static JSONObject clip(String id, String title, boolean selected) throws Exception {
        return new JSONObject().put("id", id).put("title", title).put("selected", selected);
    }

    private static File clipFile(File directory, String id) {
        return new File(directory, "clip-" + id + ".mp4");
    }

    private static File directory(File root, String name) {
        File file = new File(root, name);
        require(file.mkdir(), "create " + name);
        return file;
    }

    private static void write(File file, String text) throws Exception {
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
