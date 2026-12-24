package cn.marketboard.tv;

import android.content.res.AssetManager;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.net.URLDecoder;
import java.security.SecureRandom;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import fi.iki.elonen.NanoHTTPD;

final class PhoneEditor extends NanoHTTPD {
    private static final int PORT = 8765;
    private static final int MAX_FORM_BYTES = 65_536;
    private static final int MAX_CLIENT_CONNECTIONS = 16;
    private final MenuStore store;
    private final VideoStore videos;
    private final AssetManager assets;
    /** 电视端回执：label 为空时用默认文案，手机页沿用/恢复时传入具体动作。 */
    interface SaveListener {
        void onSaved(String label);
    }

    private final SaveListener onSave;
    private final Runnable onVideoChange;
    private final String address;
    private final String path;
    private volatile boolean closed;
    private final AtomicInteger uploadsInFlight = new AtomicInteger();
    private volatile long keepOpenUntil;

    PhoneEditor(String ip, String key, MenuStore store, VideoStore videos, AssetManager assets,
                SaveListener onSave, Runnable onVideoChange) throws IOException {
        super(ip, PORT);
        this.store = store;
        this.videos = videos;
        this.assets = assets;
        this.onSave = onSave;
        this.onVideoChange = onVideoChange;
        path = "/edit/" + key;
        address = ip + ":" + PORT;
        setAsyncRunner(new DefaultAsyncRunner() {
            @Override public void exec(ClientHandler client) {
                if (getRunning().size() >= MAX_CLIENT_CONNECTIONS) {
                    client.close();
                } else {
                    super.exec(client);
                }
            }
        });
        start(5000, true);
    }

    static String newBookmarkKey() {
        byte[] token = new byte[18];
        new SecureRandom().nextBytes(token);
        return Base64.encodeToString(token,
                Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    String url() {
        return "http://" + address + path;
    }

    void close() {
        synchronized (this) {
            closed = true;
        }
        stop();
    }

    boolean hasRecentUpload() {
        return uploadsInFlight.get() > 0 || SystemClock.elapsedRealtime() < keepOpenUntil;
    }

    @Override
    public Response serve(IHTTPSession request) {
        try {
            return route(request);
        } catch (RuntimeException error) {
            Log.w("MarketBoardEditor", "Editor request failed", error);
            return page(Response.Status.INTERNAL_ERROR, "<h1>电视暂时无法处理这次操作</h1><p>请返回手机编辑页后再试。</p>");
        }
    }

    private Response route(IHTTPSession request) {
        if (closed || !address.equals(request.getHeaders().get("host"))) {
            return unavailable();
        }
        if (request.getMethod() == Method.GET && request.getUri().equals(path + "/status")) {
            Response status = newFixedLengthResponse(Response.Status.OK, "text/plain", "online");
            status.addHeader("Cache-Control", "no-store");
            return status;
        }
        if (request.getMethod() == Method.GET) {
            if (request.getUri().equals(path + "/form.js")) {
                return script("form.js");
            }
            if (request.getUri().equals(path + "/backup.js")) {
                return script("backup.js");
            }
            if (request.getUri().equals(path + "/video.js")) {
                return script("video.js");
            }
        }
        if (request.getUri().equals(path + "/video")) {
            if (request.getMethod() == Method.GET) {
                return videoPage(Response.Status.OK, "",
                        Collections.singletonList("1").equals(request.getParameters().get("recipes")));
            }
            if (request.getMethod() == Method.POST) {
                return saveVideoSettings(request);
            }
        }
        if (request.getUri().equals(path + "/video/recipes")) {
            if (request.getMethod() == Method.GET) {
                return recipePlaybackPage(Response.Status.OK, "");
            }
            if (request.getMethod() == Method.POST) {
                return saveRecipePlayback(request);
            }
        }
        if (request.getUri().equals(path + "/video/upload")) {
            if (request.getMethod() == Method.POST) return uploadVideo(request);
            if (request.getMethod() == Method.GET || request.getMethod() == Method.DELETE) {
                return videoUploadStatus(request);
            }
        }
        if (request.getMethod() == Method.GET && request.getUri().equals(path + "/migration.zip")) {
            return downloadMigration();
        }
        if (request.getMethod() == Method.GET && request.getUri().equals(path + "/migration/restore")) {
            return migrationResult(Response.Status.OK, videos.restoreVersion(store.snapshot().revision));
        }
        if (request.getMethod() == Method.POST && request.getUri().equals(path + "/migration/restore")) {
            return restoreMigration(request);
        }
        if (request.getMethod() == Method.GET && request.getUri().equals(path + "/backup")) {
            try {
                return attachment(newFixedLengthResponse(Response.Status.OK,
                        "application/json; charset=UTF-8", store.backupJson()), "menu-backup.json");
            } catch (IOException error) {
                return page(Response.Status.INTERNAL_ERROR, "<h1>无法生成菜价备份</h1><p>请稍后重新下载。</p>");
            }
        }
        if (request.getMethod() == Method.GET && request.getUri().equals(path + "/damaged-backup")) {
            File file = store.lastDamagedBackup();
            if (file == null) return unavailable();
            try {
                return attachment(newFixedLengthResponse(Response.Status.OK, "application/octet-stream",
                        new FileInputStream(file), file.length()), "menu-original.json");
            } catch (IOException error) {
                return page(Response.Status.INTERNAL_ERROR, "<h1>无法读取原始菜价文件</h1>");
            }
        }
        if (request.getMethod() == Method.GET && request.getUri().equals(path + "/saved")) {
            return saveReceipt(request.getParameters());
        }
        if (!path.equals(request.getUri())) {
            return unavailable();
        }
        if (request.getMethod() == Method.GET) {
            MenuStore.Menu menu = store.snapshot();
            return form(Response.Status.OK, menu, menu.items, menu.recipes, "");
        }
        if (request.getMethod() != Method.POST) {
            return page(Response.Status.METHOD_NOT_ALLOWED, "<h1>请重新打开编辑页</h1>");
        }
        return save(request);
    }

    private Response downloadMigration() {
        try {
            return attachment(newChunkedResponse(Response.Status.OK, "application/zip",
                    MigrationBackup.exportBackup(store, videos)), "market-board-backup.zip");
        } catch (MigrationBackup.Invalid error) {
            return page(Response.Status.BAD_REQUEST, "<h1>无法生成完整备份</h1><p>"
                    + escape(error.getMessage()) + "</p><a href=\"" + path + "\">返回菜价</a>");
        } catch (IOException error) {
            Log.w("MarketBoardBackup", "Backup export failed", error);
            return page(Response.Status.INTERNAL_ERROR, "<h1>无法生成完整备份</h1><p>请稍后重新下载。</p>");
        }
    }

    private Response restoreMigration(IHTTPSession request) {
        String length = request.getHeaders().get("content-length");
        if (!sameOrigin(request) || !"1".equals(request.getHeaders().get("x-market-migration"))
                || !"application/zip".equals(request.getHeaders().get("content-type"))
                || length == null || !length.matches("[0-9]{1,10}")) {
            return migrationResult(Response.Status.BAD_REQUEST, "请从手机编辑页选择完整备份 ZIP。");
        }
        uploadsInFlight.incrementAndGet();
        try {
            String version = request.getHeaders().get("x-market-restore-version");
            if (version == null) throw new MenuStore.Conflict();
            MigrationBackup.importBackup(request.getInputStream(), Long.parseLong(length), store, videos,
                    () -> !closed, version);
        } catch (MenuStore.Conflict error) {
            return migrationResult(Response.Status.CONFLICT, "菜价、菜谱或播放内容已变更，请刷新页面核对后再恢复。");
        } catch (MigrationBackup.Invalid | VideoStore.Rejected error) {
            return migrationResult(Response.Status.BAD_REQUEST, error.getMessage());
        } catch (IOException error) {
            Log.w("MarketBoardBackup", "Backup restore failed", error);
            return migrationResult(Response.Status.BAD_REQUEST, "恢复失败。请检查备份、网络与电视存储后重试。");
        } finally {
            uploadsInFlight.decrementAndGet();
        }
        onSave.onSaved("完整备份已恢复");
        return migrationResult(Response.Status.OK, "完整备份已恢复，电视已更新。");
    }

    private static Response migrationResult(Response.Status status, String message) {
        Response response = newFixedLengthResponse(status, "text/plain; charset=UTF-8", message);
        response.closeConnection(true);
        response.addHeader("Cache-Control", "no-store");
        response.addHeader("X-Content-Type-Options", "nosniff");
        return response;
    }

    private static Response attachment(Response response, String filename) {
        response.addHeader("Content-Disposition", "attachment; filename=" + filename);
        response.addHeader("Cache-Control", "no-store");
        response.addHeader("X-Content-Type-Options", "nosniff");
        return response;
    }

    private Response script(String name) {
        try {
            Response script = newChunkedResponse(Response.Status.OK,
                    "text/javascript; charset=UTF-8", assets.open("editor/" + name));
            script.addHeader("Cache-Control", "no-store");
            script.addHeader("X-Content-Type-Options", "nosniff");
            return script;
        } catch (IOException error) {
            return unavailable();
        }
    }

    private Response uploadVideo(IHTTPSession request) {
        String length = request.getHeaders().get("content-length");
        if (!sameOrigin(request) || !"1".equals(request.getHeaders().get("x-market-video"))
                || !"application/octet-stream".equals(request.getHeaders().get("content-type"))
                || !request.getParameters().isEmpty() || length == null || !length.matches("[0-9]{1,19}")) {
            return uploadResponse(Response.Status.BAD_REQUEST, "请从电视的扫码页面重新选择文件。");
        }
        long bytes;
        try {
            bytes = Long.parseLong(length);
        } catch (NumberFormatException error) {
            return uploadResponse(Response.Status.BAD_REQUEST, "无法读取文件大小，请重新选择文件。");
        }
        uploadsInFlight.incrementAndGet();
        try {
            String encoded = request.getHeaders().get("x-video-name");
            String name = "";
            if (encoded != null && encoded.length() <= 1024) {
                try {
                    name = URLDecoder.decode(encoded, "UTF-8");
                } catch (IllegalArgumentException ignored) {
                    // 文件名异常时仍可保存视频，使用默认名称。
                }
            }
            String id = request.getHeaders().get("x-market-upload-id");
            boolean smooth = "smooth".equals(request.getHeaders().get("x-market-video-quality"));
            if (videos.receive(request.getInputStream(), bytes, name, id, () -> !closed, smooth)) {
                onVideoChange.run();
            }
            return uploadStateResponse(VideoStore.UploadState.SAVED);
        } catch (VideoStore.UploadCancelled error) {
            return uploadStateResponse(VideoStore.UploadState.CANCELLED);
        } catch (VideoStore.Rejected error) {
            return uploadResponse(Response.Status.BAD_REQUEST, error.getMessage());
        } catch (VideoStore.UploadBusy error) {
            return uploadResponse(Response.Status.SERVICE_UNAVAILABLE, error.getMessage());
        } catch (IOException error) {
            Log.w("MarketBoardVideo", "Video upload failed", error);
            return uploadResponse(Response.Status.INTERNAL_ERROR, "上传中断，或电视存储无法写入。已有文件已保留。");
        } finally {
            // Allow the phone to start the next file in the same batch.
            keepOpenUntil = SystemClock.elapsedRealtime() + 30_000;
            uploadsInFlight.decrementAndGet();
        }
    }

    private Response videoUploadStatus(IHTTPSession request) {
        String id = request.getHeaders().get("x-market-upload-id");
        if (!sameOrigin(request) || !"1".equals(request.getHeaders().get("x-market-video"))
                || !request.getParameters().isEmpty() || !VideoStore.validUploadId(id)) {
            return uploadResponse(Response.Status.BAD_REQUEST, "请从电视的扫码页面重新选择文件。");
        }
        synchronized (videos) {
            VideoStore.UploadState state = request.getMethod() == Method.DELETE
                    ? videos.cancelUpload(id) : videos.uploadState(id);
            if (state == VideoStore.UploadState.PROCESSING) {
                VideoStore.Progress progress = videos.uploadProgress(id);
                if (progress != null) {
                    Response response = uploadResponse(Response.Status.ACCEPTED, progress.message);
                    response.addHeader("X-Market-Upload-State", state.name());
                    if (progress.percent >= 0) {
                        response.addHeader("X-Market-Conversion-Percent", Integer.toString(progress.percent));
                    }
                    return response;
                }
            }
            if (state != VideoStore.UploadState.FAILED) return uploadStateResponse(state);
            Response response = uploadResponse(Response.Status.BAD_REQUEST, videos.uploadFailure(id));
            response.addHeader("X-Market-Upload-State", state.name());
            return response;
        }
    }

    private static Response uploadStateResponse(VideoStore.UploadState state) {
        Response response;
        switch (state) {
            case SENDING:
                response = uploadResponse(Response.Status.ACCEPTED, "电视正在接收文件。");
                break;
            case PROCESSING:
                response = uploadResponse(Response.Status.ACCEPTED, "电视正在处理文件。");
                break;
            case CANCELLING:
                response = uploadResponse(Response.Status.ACCEPTED, "电视正在停止并清理临时文件。");
                break;
            case CANCELLED:
                response = uploadResponse(Response.Status.CONFLICT, "已取消上传，未保存这个文件。");
                break;
            case SAVED:
                response = uploadResponse(Response.Status.OK, "文件已保存到电视。");
                break;
            default:
                response = uploadResponse(Response.Status.NOT_FOUND, "这个文件还没有保存。");
                break;
        }
        response.addHeader("X-Market-Upload-State", state.name());
        return response;
    }

    private static Response uploadResponse(Response.Status status, String message) {
        Response response = newFixedLengthResponse(status, "text/plain; charset=UTF-8", message);
        // 超限或格式不符时也关闭连接，避免把剩余文件字节当作下一条请求。
        response.closeConnection(true);
        response.addHeader("Cache-Control", "no-store");
        response.addHeader("X-Content-Type-Options", "nosniff");
        return response;
    }

    private Response saveVideoSettings(IHTTPSession request) {
        if (!validForm(request)) {
            return videoPage(Response.Status.BAD_REQUEST, "请重新打开播放设置。");
        }
        try {
            request.parseBody(new HashMap<>());
            Map<String, List<String>> fields = request.getParameters();
            String mode = field(fields, "mode");
            if ("recipes".equals(mode)) {
                return redirect(path + "/video/recipes");
            }
            synchronized (this) {
                if (closed) {
                    return editorClosed();
                }
                if ("audio".equals(mode)) {
                    String volume = field(fields, "volume");
                    String muted = field(fields, "muted");
                    if (!volume.matches("[0-9]{1,3}") || (!muted.isEmpty() && !"1".equals(muted))) {
                        return videoPage(Response.Status.BAD_REQUEST, "请输入 0% 到 100% 的视频音量。");
                    }
                    videos.setAudio("1".equals(muted), Integer.parseInt(volume));
                } else if ("layout".equals(mode)) {
                    String layout = field(fields, "layout");
                    if (!"split".equals(layout) && !"fullscreen".equals(layout)) {
                        return videoPage(Response.Status.BAD_REQUEST, "请选择一种播放布局。");
                    }
                    videos.setFullscreen("fullscreen".equals(layout));
                } else if ("frame".equals(mode)) {
                    String frame = field(fields, "frame");
                    if (!"fit".equals(frame) && !"fill".equals(frame)) {
                        return videoPage(Response.Status.BAD_REQUEST, "请选择一种画面显示方式。");
                    }
                    videos.setFill("fill".equals(frame));
                } else if ("playlist".equals(mode)) {
                    String revision = field(fields, "revision");
                    if (!revision.matches("[0-9]{1,18}")) {
                        throw new VideoStore.Rejected("请刷新视频库后再操作。");
                    }
                    long expected = Long.parseLong(revision);
                    String remove = field(fields, "remove");
                    if (remove.isEmpty()) {
                        List<String> ids = fields.get("clip");
                        videos.saveSelection(expected, ids == null ? Collections.emptyList() : ids);
                    } else {
                        videos.remove(expected, remove);
                    }
                } else if ("video".equals(mode)) {
                    videos.setVideoMode(true);
                } else {
                    return videoPage(Response.Status.BAD_REQUEST, "请从播放设置页面选择操作。");
                }
            }
            onVideoChange.run();
            return redirect(path + "/video");
        } catch (VideoStore.Rejected | IllegalArgumentException error) {
            return videoPage(Response.Status.BAD_REQUEST, error.getMessage());
        } catch (IOException | ResponseException error) {
            return videoPage(Response.Status.INTERNAL_ERROR, "电视暂时无法保存播放设置。");
        }
    }

    private Response saveRecipePlayback(IHTTPSession request) {
        if (!validForm(request)) {
            return recipePlaybackPage(Response.Status.BAD_REQUEST, "请重新打开菜谱选择页。");
        }
        try {
            request.parseBody(new HashMap<>());
            Map<String, List<String>> fields = request.getParameters();
            long revision = Long.parseLong(field(fields, "revision"));
            List<String> recipes = readRecipes(fields);
            synchronized (this) {
                if (closed) return editorClosed();
                store.saveRecipes(revision, recipes);
                try {
                    videos.setVideoMode(false);
                } catch (IOException error) {
                    return recipePlaybackPage(Response.Status.INTERNAL_ERROR,
                            "菜谱已保存，但电视暂未切换。请重新打开本页，再点「保存并播放菜谱」。");
                }
            }
            onVideoChange.run();
            return redirect(path + "/video?recipes=1");
        } catch (MenuStore.Conflict error) {
            return recipePlaybackPage(Response.Status.CONFLICT, "价目或菜谱刚被更新，请重新核对后再保存。");
        } catch (IllegalArgumentException error) {
            return recipePlaybackPage(Response.Status.BAD_REQUEST, "没有读到有效的菜谱选择，请重新选择。");
        } catch (IOException | ResponseException error) {
            return recipePlaybackPage(Response.Status.INTERNAL_ERROR, "电视暂时无法保存菜谱，请重试。");
        }
    }

    private static Response redirect(String target) {
        Response response = newFixedLengthResponse(Response.Status.REDIRECT_SEE_OTHER,
                "text/plain; charset=UTF-8", "");
        response.addHeader("Location", target);
        response.addHeader("Cache-Control", "no-store");
        return response;
    }

    private Response save(IHTTPSession request) {
        if (!validForm(request)) {
            return page(Response.Status.BAD_REQUEST, "<h1>保存失败</h1><p>请重新扫码编辑。</p>");
        }

        try {
            request.parseBody(new HashMap<>());
        } catch (IOException | ResponseException error) {
            return page(Response.Status.BAD_REQUEST, "<h1>保存失败</h1><p>请检查 Wi-Fi，再试一次。</p>");
        }
        Map<String, List<String>> parameters = request.getParameters();
        List<MenuStore.Item> items = new ArrayList<>();
        List<String> recipes;
        long revision;
        String action;
        String draftId;
        try {
            revision = Long.parseLong(field(parameters, "revision"));
            action = field(parameters, "action");
            draftId = field(parameters, "draftId");
            if (!action.isEmpty() && !"save".equals(action) && !"publish".equals(action)
                    && !"import".equals(action)
                    && !"restore".equals(action) && !"undo-import".equals(action)) {
                throw new IllegalArgumentException();
            }
            if ("restore".equals(action) || "import".equals(action) || "undo-import".equals(action)) {
                return saveMenuAction(action, revision, parameters);
            }
            List<String> previouslySoldOut = MenuStore.soldOutNames(store.snapshot().items);
            for (int index = 0; index < MenuStore.MAX_ITEMS; index++) {
                String name = field(parameters, "name" + index).trim();
                String price = field(parameters, "price" + index).trim();
                boolean featured = "1".equals(field(parameters, "featured" + index));
                if (name.isEmpty() && price.isEmpty() && !featured) {
                    continue;
                }
                String stock = field(parameters, "stock" + index);
                if (!stock.isEmpty() && !"available".equals(stock) && !"sold-out".equals(stock)) {
                    throw new IllegalArgumentException();
                }
                // A form opened before this version has no stock controls.
                boolean soldOut = stock.isEmpty() ? previouslySoldOut.contains(name) : "sold-out".equals(stock);
                items.add(new MenuStore.Item(name, price, field(parameters, "unit" + index),
                        soldOut, featured));
            }
            recipes = readRecipes(parameters);
        } catch (IllegalArgumentException error) {
            return page(Response.Status.BAD_REQUEST, "<h1>表单无法读取</h1><p>请重新扫码编辑。</p>");
        }

        try {
            synchronized (this) {
                if (closed) {
                    return editorClosed();
                }
                store.save(revision, items, recipes, true);
            }
        } catch (MenuStore.Conflict error) {
            return conflict();
        } catch (IllegalArgumentException error) {
            return editError(Response.Status.BAD_REQUEST, revision, items, recipes, error.getMessage());
        } catch (IOException error) {
            return editError(Response.Status.INTERNAL_ERROR, revision, items, recipes, "电视暂时无法保存，请重试。");
        }
        onSave.onSaved(null);
        return redirect(path + "/saved" + (draftId.matches("[a-z0-9-]{1,64}") ? "?draft=" + draftId : ""));
    }

    private Response saveReceipt(Map<String, List<String>> fields) {
        List<String> drafts = fields.get("draft");
        String draftId = drafts != null && drafts.size() == 1 ? drafts.get(0) : "";
        List<String> actions = fields.get("action");
        String action = actions != null && actions.size() == 1 ? actions.get(0) : "";
        String title = "电视已更新";
        String detail = "菜价和菜谱选择已保存。";
        if ("restore".equals(action) || "import".equals(action) || "undo-import".equals(action)) {
            MenuStore.Menu menu = store.snapshot();
            title = "restore".equals(action) ? "已恢复到上次发布的价格"
                    : "undo-import".equals(action) ? "已撤销本次导入" : "备份已恢复";
            detail = menu.isPublished() ? "菜价已显示在电视上。"
                    : "已恢复草稿。核对后点「保存到电视」即可上屏。";
            if (menu.beforeImport != null) detail += " 如需恢复导入前的状态，请在继续改动前撤销本次导入。";
        }
        String receipt = draftId.matches("[a-z0-9-]{1,64}")
                ? "<div id=\"saved-draft\" data-id=\"" + draftId + "\" hidden></div>"
                    + "<script src=\"" + path + "/form.js\" defer></script>"
                : "";
        return page(Response.Status.OK, "<h1>" + title + "</h1><p>" + detail + "</p>"
                + "<a class=\"large-link\" href=\"" + path + "\">返回菜价</a>" + receipt);
    }

    private static List<String> readRecipes(Map<String, List<String>> fields) {
        List<String> selected = new ArrayList<>();
        for (int index = 0; index < Recipe.BUILT_IN.size(); index++) {
            if ("1".equals(field(fields, "recipe" + index))) {
                selected.add(Recipe.BUILT_IN.get(index).name);
            }
        }
        return selected;
    }

    private boolean sameOrigin(IHTTPSession request) {
        String origin = request.getHeaders().get("origin");
        return origin == null || origin.equals("http://" + address);
    }

    private boolean validForm(IHTTPSession request) {
        String contentType = request.getHeaders().get("content-type");
        String length = request.getHeaders().get("content-length");
        // 读正文之前，参数表只包含来自 URL 的参数。
        return sameOrigin(request) && request.getParameters().isEmpty()
                && contentType != null && contentType.startsWith("application/x-www-form-urlencoded")
                && length != null && length.matches("[0-9]{1,5}")
                && Integer.parseInt(length) <= MAX_FORM_BYTES;
    }

    private Response saveMenuAction(String action, long revision,
                                    Map<String, List<String>> parameters) {
        String title;
        try {
            synchronized (this) {
                if (closed) {
                    return editorClosed();
                }
                switch (action) {
                    case "restore":
                        store.restorePrevious(revision);
                        title = "已恢复到上次发布的价格";
                        break;
                    case "undo-import":
                        store.undoImport(revision);
                        title = "已撤销本次导入";
                        break;
                    default:
                        store.restore(revision, field(parameters, "backup"));
                        title = "备份已恢复";
                }
            }
        } catch (MenuStore.Conflict error) {
            return conflict();
        } catch (IllegalStateException | IllegalArgumentException error) {
            return page(Response.Status.CONFLICT, "<h1>暂时无法完成</h1><p>"
                    + escape(error.getMessage()) + "</p><a href=\"" + path + "\">返回菜价</a>");
        } catch (IOException error) {
            return page(Response.Status.BAD_REQUEST, "<h1>操作失败</h1><p>请检查备份内容或电视存储空间后重试。</p>"
                    + "<a href=\"" + path + "\">返回菜价</a>");
        }
        onSave.onSaved(title);
        return redirect(path + "/saved?action=" + action);
    }

    private static Response editorClosed() {
        return page(Response.Status.FORBIDDEN,
                "<h1>编辑已结束</h1><p>请回到电视菜牌页再试。</p>");
    }

    private Response editError(Response.Status status, long revision, List<MenuStore.Item> items,
                               List<String> recipes, String error) {
        MenuStore.Menu menu = store.snapshot();
        if (menu.revision != revision) {
            return conflict();
        }
        return form(status, menu, items, recipes, error);
    }

    private Response conflict() {
        return page(Response.Status.CONFLICT, "<h1>菜价已被更新</h1><p>请<a href=\"" + path
                + "\">重新载入</a>最新价表，再查看手机上的旧草稿。</p>");
    }

    private String editorScript() {
        return "<p id=\"editor-compatibility\" class=\"notice\">编辑工具未加载时，请用新版手机浏览器打开此页，并启用 JavaScript。</p>"
                + "<script src=\"" + path + "/form.js\" defer></script>";
    }

    private static String field(Map<String, List<String>> parameters, String name) {
        List<String> values = parameters.get(name);
        if (values == null) {
            return "";
        }
        if (values.size() != 1) {
            throw new IllegalArgumentException();
        }
        return values.get(0);
    }

    private Response form(Response.Status status, MenuStore.Menu menu, List<MenuStore.Item> items,
                          List<String> recipes, String error) {
        boolean firstSave = MenuStore.lastPublished(menu) == null;
        StringBuilder html = new StringBuilder("<h1>今日菜价</h1>");
        if (firstSave) {
            html.append("<p class=\"board-state pending\">核对价格后，点「保存到电视」上屏。</p>");
            if (menu.needsReview) {
                html.append("<p class=\"notice\">异常恢复的菜价可能有缺项，请逐项核对。</p>");
            } else if (menu.updatedAt.isEmpty() && !store.recoveredFromCorruption()) {
                html.append("<p class=\"notice\">当前为示例菜价，请填入实际价格。</p>");
            }
        } else if (!menu.isPublished()) {
            html.append("<p class=\"board-state pending\">这份草稿保存后才会上屏。电视正在显示上次的菜价。</p>");
        } else {
            html.append("<p class=\"board-state\">菜价已在电视显示</p>");
        }
        if (!menu.isPublished() && store.recoveredFromCorruption()) {
            html.append("<p class=\"notice\">").append(escape(store.recoveryMessage())).append("</p>");
        }
        html.append("<p><a class=\"large-link secondary\" href=\"").append(path)
                .append("/video\">播放与上传</a></p>");
        if (!error.isEmpty()) {
            html.append("<p role=\"alert\" class=\"error\">").append(escape(error)).append("</p>");
        }
        html.append("<p id=\"connection-notice\" class=\"notice\" role=\"status\" hidden></p>"
                + "<div id=\"draft-notice\" class=\"notice\" hidden>"
                + "<button id=\"restore-draft\" type=\"button\" class=\"secondary\">恢复手机上的未保存改动</button>"
                + "</div><details id=\"stale-draft\" class=\"notice\" hidden>"
                + "<summary>有旧草稿，点击查看</summary>"
                + "<p>请对照最新菜价，将需要的改动逐项填回。</p>"
                + "<textarea id=\"stale-draft-text\" aria-label=\"旧草稿内容\" rows=\"6\" readonly></textarea>"
                + "<button id=\"select-stale\" type=\"button\" class=\"secondary\">选中文字以复制</button> "
                + "<button id=\"discard-stale\" type=\"button\" class=\"secondary\">清除旧草稿</button>"
                + "</details>");
        MenuStore.Published previous = menu.previous;
        if (MenuStore.canRestorePrevious(menu)) {
            html.append("<details class=\"tools\"><summary>恢复上次发布的菜价</summary><p>把价格恢复成 ")
                    .append(escape(friendlyDay(previous.date))).append(" 发布的那份。")
                    .append("恢复后会立即更新电视。")
                    .append("</p><form method=\"post\" action=\"").append(path)
                    .append("\" accept-charset=\"UTF-8\" data-confirm=\"把价格恢复成上次发布的内容？\">")
                    .append("<input type=\"hidden\" name=\"revision\" value=\"").append(menu.revision)
                    .append("\"><input type=\"hidden\" name=\"action\" value=\"restore\">")
                    .append("<button type=\"submit\" class=\"secondary\">恢复到上次发布</button>")
                    .append("</form></details>");
        }
        html.append("<form id=\"editor\" method=\"post\" action=\"").append(path)
                .append("\" accept-charset=\"UTF-8\" data-max-items=\"").append(MenuStore.MAX_ITEMS)
                .append("\" data-max-featured=\"").append(MenuStore.MAX_FEATURED)
                .append("\" data-first-save=\"").append(!menu.isPublished())
                .append("\"><input type=\"hidden\" name=\"revision\" value=\"").append(menu.revision)
                .append("\"><input type=\"hidden\" name=\"draftId\" value=\"\">");
        appendRecipes(html, recipes);
        html.append("<div class=\"row-heading\"><p id=\"item-count\">").append(items.size())
                .append(" 样菜</p><div class=\"row-buttons\">"
                        + "<button id=\"restock-all\" class=\"secondary\" type=\"button\" hidden>恢复全部在售</button>"
                        + "<button id=\"find-row\" class=\"secondary\" type=\"button\" hidden>找菜改价</button></div></div>"
                        + "<p id=\"featured-warning\" class=\"error\" role=\"status\" hidden></p><div id=\"rows\">");
        for (int index = 0; index < items.size(); index++) {
            appendRow(html, Integer.toString(index), items.get(index));
        }
        html.append("</div>");
        html.append("<div class=\"toolbar\"><p id=\"save-state\" role=\"status\" hidden></p>"
                + "<button id=\"add-row\" class=\"secondary\" type=\"button\" hidden>＋ 新增菜品</button>");
        html.append("<button type=\"submit\" name=\"action\" value=\"save\">保存到电视</button>");
        html.append("</div></form>");
        appendShare(html, recipes);
        appendBackup(html, menu);
        html.append("<div id=\"name-picker\" class=\"picker-overlay\" hidden>"
                + "<div class=\"picker-panel\" role=\"dialog\" aria-modal=\"true\" aria-labelledby=\"picker-title\">"
                + "<div class=\"picker-header\"><h2 id=\"picker-title\" tabindex=\"-1\">选菜名</h2>"
                + "<button id=\"picker-close\" type=\"button\" class=\"secondary\">取消</button></div>"
                + "<label for=\"picker-search\">搜索菜名</label>"
                + "<input id=\"picker-search\" type=\"search\" placeholder=\"例如：番茄\" autocomplete=\"off\">"
                + "<div id=\"picker-results\" class=\"picker-results\"></div>"
                + "<button id=\"picker-manual\" type=\"button\" class=\"secondary\">自己输入菜名</button></div></div>"
                + "<template id=\"new-row\">");
        appendRow(html, "", new MenuStore.Item("", "", "斤", false));
        html.append("</template><template id=\"name-options\">");
        List<String> history = menu.nameHistory;
        if (!history.isEmpty()) {
            appendNameOptions(html, "历史菜名", history);
        }
        appendNameOptions(html, "常见菜名", MenuStore.COMMON_NAMES);
        html.append("</template>").append(editorScript());
        return page(status, html.toString());
    }

    private Response recipePlaybackPage(Response.Status status, String error) {
        MenuStore.Menu menu = store.snapshot();
        StringBuilder html = new StringBuilder("<h1>选择播放的菜谱</h1>");
        if (!error.isEmpty()) {
            html.append("<p class=\"error\" role=\"alert\">").append(escape(error)).append("</p>");
        }
        html.append("<p>选好再点「保存并播放菜谱」，电视才会切换。</p>")
                .append("<form id=\"recipe-playback\" class=\"recipe-form\" method=\"post\" action=\"")
                .append(path).append("/video/recipes\">")
                .append("<input type=\"hidden\" name=\"revision\" value=\"").append(menu.revision).append("\">");
        appendRecipeChoices(html, menu.recipes);
        html.append("<div class=\"video-actions\"><button type=\"submit\">保存并播放菜谱</button>")
                .append("<a class=\"large-link secondary\" href=\"").append(path)
                .append("/video\">取消</a></div></form>").append(editorScript());
        return page(status, html.toString());
    }

    private Response videoPage(Response.Status status, String error) {
        return videoPage(status, error, false);
    }

    private Response videoPage(Response.Status status, String error, boolean recipesSaved) {
        VideoStore.State state = videos.snapshot();
        String url = path + "/video";
        StringBuilder html = new StringBuilder("<h1>播放与上传</h1>");
        if (recipesSaved && !state.showVideo) {
            html.append("<p id=\"recipe-playback-result\" class=\"notice\" role=\"status\">已切换到菜谱。</p>");
        }
        if (!error.isEmpty()) {
            html.append("<p class=\"error\" role=\"alert\">").append(escape(error)).append("</p>");
        }
        html
                .append("<section class=\"video-upload\" id=\"video-upload\" data-url=\"").append(url).append("/upload\"")
                .append(" data-page=\"").append(url).append("\"")
                .append(" data-image-limit=\"").append(UploadedImage.MAX_BYTES).append("\"")
                .append(" data-max-files=\"").append(VideoStore.MAX_VIDEOS)
                .append("\"><h2>上传图片或视频</h2><p id=\"video-file-info\">已保存 ")
                .append(state.clips.size()).append(" / ").append(VideoStore.MAX_VIDEOS).append(" 条")
                .append("</p><label for=\"video-file\">从相册或文件选择图片、视频</label>"
                        + "<input id=\"video-file\" type=\"file\" accept=\"image/jpeg,image/png,image/webp,.jpg,.jpeg,.png,.webp,video/*,.mp4,.mov,.m4v,.3gp,.webm,.mkv\" multiple hidden>"
                        + "<p>图片支持 JPG、PNG、WebP，每张最多 ").append(UploadedImage.MAX_MIB)
                .append(" MB，轮播时每张显示 ").append(UploadedImage.DISPLAY_MS / 1000)
                .append(" 秒。</p>")
                .append("<label for=\"video-quality\">本次视频画质</label>"
                        + "<select id=\"video-quality\"><option value=\"hd\">高清优先 · 最高 1080p</option>"
                        + "<option value=\"smooth\">流畅优先 · 最高 720p</option></select>"
                        + "<p>旧电视播放卡顿时可选流畅优先。图片不受影响。手机发送原片，电视负责转换，请预留原片、成片和临时音频的空间。</p>")
                .append("<p id=\"video-storage-info\">轮播库已用 ")
                .append(formatSpace(state.usedBytes)).append(" · 成片还可占用 ")
                .append(formatSpace(state.libraryAvailableBytes)).append(" · 电视可用暂存空间 ")
                .append(formatSpace(state.diskAvailableBytes)).append("</p>"
                        + "<div class=\"video-actions\"><button id=\"send-video\" type=\"button\" hidden disabled>上传到电视</button>"
                        + "<button id=\"cancel-video\" type=\"button\" class=\"secondary\" hidden>取消本次上传</button>"
                        + "<button id=\"refresh-video-list\" type=\"button\" class=\"secondary\" hidden>刷新轮播列表</button></div>"
                        + "<progress id=\"video-progress\" max=\"100\" aria-label=\"上传进度\" hidden></progress>"
                        + "<p id=\"video-status\" role=\"status\" hidden></p>"
                        + "<ul id=\"video-results\" hidden></ul>"
                        + "<p id=\"editor-compatibility\" class=\"notice\">上传工具未加载时，请用新版手机浏览器打开此页，并启用 JavaScript。</p>"
                        + "<details><summary>旧电视播不了怎么办？</summary><p>")
                .append(VideoStore.COMPATIBLE_EXPORT)
                .append("用 iPhone 拍摄时，可到「设置 → 相机 → 格式」选「兼容性最佳」。录制时选 720p、30 帧，关闭 HDR。</p></details></section>");
        html.append("<section id=\"video-playback\" class=\"video-playback\"><h2>播放设置</h2>")
                .append("<p class=\"board-state\">当前播放：")
                .append(state.fullscreen ? "全屏" : "")
                .append(state.showVideo ? state.playbackKind() : "菜谱")
                .append("</p>");
        if (state.failed) {
            html.append("<p class=\"notice\">所选内容无法播放，电视已回到菜谱。请查看轮播列表里的原因。</p>");
        } else if (state.showVideo && state.playableCount < state.playlist.size()) {
            html.append("<p class=\"notice\">已跳过播放出错的文件，其余内容继续轮播。</p>");
        }
        html.append("<form class=\"video-actions\" method=\"post\" action=\"").append(url).append("\">")
                .append("<a id=\"choose-playback-recipes\" class=\"large-link secondary\" href=\"").append(url)
                .append("/recipes\">播放菜谱</a>")
                .append("<button id=\"play-video\" type=\"submit\" name=\"mode\" value=\"video\"")
                .append(state.playlist.isEmpty() ? " disabled" : "")
                .append(">").append(state.playableCount == state.playlist.size() ? state.playAction() : "重试播放")
                .append("</button></form></section>");
        appendPlaylist(html, state, url);
        html
                .append("<section class=\"video-frame-settings\"><h2>播放布局</h2>")
                .append("<form method=\"post\" action=\"").append(url).append("\">")
                .append("<input type=\"hidden\" name=\"mode\" value=\"layout\">")
                .append("<label class=\"check-label\"><input type=\"radio\" name=\"layout\" value=\"split\"")
                .append(state.fullscreen ? "" : " checked").append(">分栏播放 · 左侧显示菜价</label>")
                .append("<label class=\"check-label\"><input type=\"radio\" name=\"layout\" value=\"fullscreen\"")
                .append(state.fullscreen ? " checked" : "").append(">全屏播放 · 底部轮播菜价</label>")
                .append("<button type=\"submit\">保存播放布局</button></form></section>")
                .append("<section class=\"video-frame-settings\"><h2>轮播画面</h2>")
                .append("<form id=\"video-frame-settings\" method=\"post\" action=\"").append(url).append("\">")
                .append("<input type=\"hidden\" name=\"mode\" value=\"frame\">")
                .append("<label class=\"check-label\"><input type=\"radio\" name=\"frame\" value=\"fit\"")
                .append(state.fill ? "" : " checked").append(">完整显示 · 保留整幅画面</label>")
                .append("<label class=\"check-label\"><input type=\"radio\" name=\"frame\" value=\"fill\"")
                .append(state.fill ? " checked" : "").append(">铺满画面 · 自动裁边</label>")
                .append("<button type=\"submit\">保存画面设置</button></form></section>")
                .append("<section class=\"video-audio\"><h2>视频声音</h2>")
                .append("<form id=\"video-audio\" method=\"post\" action=\"").append(url).append("\">")
                .append("<input type=\"hidden\" name=\"mode\" value=\"audio\">")
                .append("<label class=\"check-label\"><input type=\"checkbox\" name=\"muted\" value=\"1\"")
                .append(state.muted ? " checked" : "").append(">静音</label>")
                .append("<label for=\"video-volume\">视频音量 <output id=\"video-volume-value\" for=\"video-volume\">")
                .append(state.volume).append("%</output></label>")
                .append("<input id=\"video-volume\" name=\"volume\" type=\"range\" min=\"0\" max=\"100\" value=\"")
                .append(state.volume).append("\">")
                .append("<button type=\"submit\">保存声音</button></form></section>")
                .append("<a class=\"large-link secondary\" href=\"").append(path).append("\">返回菜价</a>")
                .append("<script src=\"").append(path).append("/video.js\" defer></script>");
        return page(status, html.toString());
    }

    private static String formatSpace(long bytes) {
        if (bytes == 0) return "0 MB";
        if (bytes < 1024L * 1024) return "不足 1 MB";
        return String.format(Locale.ROOT, "%.0f MB", bytes / (1024.0 * 1024));
    }

    private static void appendPlaylist(StringBuilder html, VideoStore.State state, String url) {
        html.append("<section id=\"video-library\" class=\"video-library\"><h2>轮播列表</h2>");
        if (state.recovered) {
            html.append("<p class=\"notice\">已恢复可用的轮播文件，请核对轮播选择。</p>");
        }
        if (state.clips.isEmpty()) {
            html.append("<p>上传图片或视频后，可在这里选择轮播内容。</p></section>");
            return;
        }
        html.append("<p>新文件仅入库。请勾选并保存轮播列表，再选择播放。</p>")
                .append("<form id=\"video-playlist\" method=\"post\" action=\"").append(url)
                .append("\"><input type=\"hidden\" name=\"mode\" value=\"playlist\">")
                .append("<input type=\"hidden\" name=\"revision\" value=\"").append(state.revision)
                .append("\"><p id=\"video-selected\" role=\"status\">已选 ").append(state.playlist.size())
                .append(" 条</p><p id=\"video-selection-draft\" class=\"notice\" hidden>勾选尚未保存，请点「保存轮播列表」。</p>"
                        + "<div class=\"video-actions\">"
                        + "<button id=\"select-all-videos\" type=\"button\" class=\"secondary\" hidden>全选</button>"
                        + "<button id=\"clear-videos\" type=\"button\" class=\"secondary\" hidden>清空选择</button></div>");
        int number = 0;
        for (VideoStore.Clip clip : state.clips) {
            String playbackError = state.playbackErrors.get(clip.id);
            html.append("<div class=\"clip-row\"><label class=\"check-label\"><input type=\"checkbox\" name=\"clip\" value=\"")
                    .append(clip.id).append("\"").append(clip.selected ? " checked" : "")
                    .append("><span>").append(++number).append(" · ").append(clip.image ? "图片" : "视频")
                    .append(" · ").append(escape(clip.title));
            if (playbackError != null) {
                html.append("<br><small class=\"error\">").append(escape(playbackError)).append("</small>");
            }
            html.append("</span></label>"
                        + "<button class=\"remove\" type=\"submit\" form=\"remove-video\" name=\"remove\" value=\"")
                    .append(clip.id).append("\" data-remove-title=\"").append(escape(clip.title))
                    .append("\" hidden>删除</button></div>");
        }
        html.append("<button type=\"submit\">保存轮播列表</button></form>")
                .append("<form id=\"remove-video\" method=\"post\" action=\"").append(url)
                .append("\"><input type=\"hidden\" name=\"mode\" value=\"playlist\">")
                .append("<input type=\"hidden\" name=\"revision\" value=\"").append(state.revision)
                .append("\"></form></section>");
    }

    /** 手选今日菜谱：和左侧菜价互不影响，不选时电视自动推荐。折叠起来避免把表单拉太长。 */
    private static void appendRecipes(StringBuilder html, List<String> recipes) {
        String selection = recipes.isEmpty() ? "自动推荐" : "已选 " + recipes.size() + " 道";
        html.append("<details class=\"recipes\"><summary id=\"recipes-summary\">今日菜谱 · ").append(selection)
                .append("</summary>");
        appendRecipeChoices(html, recipes);
        html.append("</details>");
    }

    private static void appendRecipeChoices(StringBuilder html, List<String> recipes) {
        String selection = recipes.isEmpty() ? "自动推荐" : "已选 " + recipes.size() + " 道";
        html.append("<p class=\"recipe-help\">勾选想在电视轮播的菜谱。清空后由电视自动推荐。</p>"
                        + "<div class=\"recipe-controls\"><p id=\"recipe-selection\" role=\"status\">")
                .append(selection)
                .append("</p><button id=\"select-recipes\" type=\"button\" class=\"secondary\" hidden>全选</button>"
                        + "<button id=\"clear-recipes\" type=\"button\" class=\"secondary\" hidden>清空</button></div>"
                        + "<div class=\"recipe-list\" role=\"region\" aria-label=\"菜谱列表\" tabindex=\"0\">");
        for (int index = 0; index < Recipe.BUILT_IN.size(); index++) {
            Recipe recipe = Recipe.BUILT_IN.get(index);
            html.append("<label class=\"recipe\"><input type=\"checkbox\" name=\"recipe")
                    .append(index).append("\" value=\"1\" data-recipe data-recipe-name=\"")
                    .append(escape(recipe.name)).append("\"")
                    .append(recipes.contains(recipe.name) ? " checked" : "")
                    .append("><span>").append(escape(recipe.name))
                    .append("<small>").append(escape(recipe.cookingLabel())).append("</small></span></label>");
        }
        html.append("</div>");
    }

    private static void appendShare(StringBuilder html, List<String> recipes) {
        DailyMenu menu = DailyMenu.of(recipes, MenuStore.today());
        html.append("<details class=\"share\"><summary>今日菜谱文案</summary>"
                + "<p>复制后发到顾客群，配一句“接龙留菜”。</p>"
                + "<textarea id=\"menu-text\" aria-label=\"今日菜谱文案\" rows=\"3\" readonly>")
                .append(escape(menu.shareText()))
                .append("</textarea><button id=\"copy-menu\" type=\"button\" class=\"secondary\">"
                        + "复制文案</button></details>");
    }

    /** 备份与恢复：手机页直接下载 JSON，或把备份粘贴回来覆盖电视上的菜价。 */
    private void appendBackup(StringBuilder html, MenuStore.Menu menu) {
        html.append("<details class=\"share\"").append(menu.beforeImport != null ? " open" : "")
                .append("><summary>备份与恢复</summary>"
                + "<p>换电视或重装应用前，先下载一份备份。恢复时把备份内容粘贴到下面，"
                + "确认后写入电视。</p>"
                + "<p>此链接可修改电视，请只分享给负责改价的人。</p>"
                + "<p><a href=\"").append(path)
                .append("/backup\" download=\"menu-backup.json\">下载菜价备份（JSON 文件）</a></p>");
        if (store.lastDamagedBackup() != null) {
            html.append("<p><a href=\"").append(path)
                    .append("/damaged-backup\">下载上次受损的原始文件</a>，用于人工核对找回的菜价。</p>");
        }
        if (menu.beforeImport != null) {
            html.append("<form method=\"post\" action=\"").append(path)
                    .append("\" data-confirm=\"恢复到导入前的菜价、草稿和菜谱？\">")
                    .append("<input type=\"hidden\" name=\"revision\" value=\"").append(menu.revision)
                    .append("\"><button type=\"submit\" name=\"action\" value=\"undo-import\" class=\"secondary\">撤销本次导入</button></form>");
        }
        html.append("<form method=\"post\" action=\"").append(path)
                .append("\" accept-charset=\"UTF-8\" data-confirm=\"用这份备份覆盖电视上的菜价？\">"
                        + "<input type=\"hidden\" name=\"revision\" value=\"").append(menu.revision)
                .append("\"><input type=\"hidden\" name=\"action\" value=\"import\">"
                + "<textarea name=\"backup\" rows=\"6\" aria-label=\"备份内容\" "
                + "placeholder=\"把备份 JSON 粘贴到这里\"></textarea>"
                + "<button type=\"submit\" class=\"secondary\">恢复这份备份</button></form>");
        html.append("<h2>完整备份（ZIP）</h2><p>换电视时一起带走菜价、菜谱、图片、视频和轮播设置。"
                        + "恢复会替换当前内容，请先下载当前电视的备份。</p><p><a href=\"")
                .append(path).append("/migration.zip\" download=\"market-board-backup.zip\">下载完整备份</a></p>")
                .append("<section id=\"migration-restore\" hidden data-version=\"")
                .append(videos.restoreVersion(menu.revision)).append("\" data-limit=\"")
                .append(MigrationBackup.MAX_ARCHIVE_BYTES).append("\" data-url=\"").append(path)
                .append("/migration/restore\"><label for=\"migration-file\">选择完整备份 ZIP</label>"
                        + "<input id=\"migration-file\" type=\"file\" accept=\".zip,application/zip\">"
                        + "<button id=\"migration-send\" type=\"button\" class=\"secondary\" disabled>恢复完整备份</button>"
                        + "<progress id=\"migration-progress\" max=\"100\" hidden></progress>"
                        + "<p id=\"migration-status\" role=\"status\"></p><a id=\"migration-return\" hidden href=\"")
                .append(path).append("\">重新打开菜价</a></section><script src=\"")
                .append(path).append("/backup.js\" defer></script></details>");
    }

    private static void appendNameOptions(StringBuilder html, String group, List<String> names) {
        html.append("<optgroup label=\"").append(group).append("\">");
        for (String name : names) {
            String escaped = escape(name);
            html.append("<option value=\"").append(escaped).append("\">").append(escaped)
                    .append("</option>");
        }
        html.append("</optgroup>");
    }

    private static void appendRow(StringBuilder html, String index, MenuStore.Item item) {
        html.append("<section><div class=\"name-field\"><label>菜名<input data-field=\"name\" name=\"name")
                .append(index)
                .append("\" maxlength=\"12\" placeholder=\"如 番茄\" value=\"")
                .append(escape(item.name)).append("\"></label>")
                .append("<p class=\"error row-error name-error\" role=\"status\" hidden></p>")
                .append("</div><div class=\"price-field\">")
                .append("<label>价格（元）<input data-field=\"price\" name=\"price").append(index)
                .append("\" inputmode=\"decimal\" maxlength=\"6\" value=\"")
                .append(escape(item.price)).append("\"></label>")
                .append("<div class=\"error row-error price-error\" role=\"status\" hidden></div></div>")
                .append("<label>怎么卖<select data-field=\"unit\" name=\"unit").append(index).append("\">");
        for (String unit : MenuStore.UNITS) {
            html.append("<option value=\"").append(unit).append("\"")
                    .append(unit.equals(item.unit) ? " selected" : "").append(">每").append(unit).append("</option>");
        }
        html.append("</select></label><div class=\"row-actions\">"
                        + "<select class=\"stock-select\" aria-label=\"售卖状态\" data-field=\"stock\" name=\"stock")
                .append(index).append("\"><option value=\"available\"").append(item.soldOut ? "" : " selected")
                .append(">在售</option><option value=\"sold-out\"").append(item.soldOut ? " selected" : "")
                .append(">售罄</option></select>"
                        + "<details class=\"row-more\"><summary>更多</summary><div class=\"row-more-actions\">"
                        + "<button class=\"choose-name secondary\" type=\"button\" hidden>重新选菜名</button>"
                        + "<label class=\"check-label\"><input type=\"checkbox\" data-field=\"featured\" name=\"featured")
                .append(index).append("\" value=\"1\"").append(item.featured ? " checked" : "")
                .append(">在电视置顶</label><button class=\"remove\" type=\"button\" hidden>移除这道菜</button>"
                        + "</div></details></div></section>");
    }

    private static Response unavailable() {
        return page(Response.Status.NOT_FOUND,
                "<h1>请重新扫码</h1><p>请在电视上打开「手机改价」。</p>");
    }

    private static Response page(Response.Status status, String body) {
        Response response = newFixedLengthResponse(status, "text/html; charset=UTF-8",
                "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                        + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                        + "<title>菜摊菜牌</title><style>"
                        + "*,*::before,*::after{box-sizing:border-box}"
                        + "[hidden]{display:none!important}"
                        + "body{max-width:36rem;margin:auto;padding:1rem .85rem;background:#f8f3e8;"
                        + "color:#17382b;font:17px/1.45 system-ui,sans-serif}h1{margin:0 0 .4rem;font-size:1.8rem}"
                        + ".board-state{margin:0 0 1rem;color:#225239;font-weight:700}.board-state.pending{color:#784611}"
                        + "p{margin:.25rem 0 1.2rem}section{background:white;border:1px solid #dedbce;"
                        + "border-radius:12px;margin:.65rem 0;padding:.75rem;display:grid;scroll-margin-block:1rem 7rem;"
                        + "grid-template-columns:minmax(0,3fr) minmax(0,2fr);gap:.65rem}"
                        + "label{display:block;font-weight:600;font-size:1rem}input,select,button{font:inherit}"
                        + "input:not([type=checkbox]):not([type=radio]),select{width:100%;min-height:48px;font-size:1.16rem;"
                        + "border:1px solid #8f9b8b;background:#fff;color:#17382b;border-radius:8px;padding:.35rem .6rem}"
                        + ".name-field{grid-column:1/-1}.name-field input{font-weight:750}"
                        + "section>label,section>.price-field{min-width:0}"
                        + ".row-heading,.picker-header{display:flex;align-items:center;justify-content:space-between;gap:.5rem}"
                        + ".row-heading p{margin:0;font-weight:700;flex-shrink:0}"
                        + ".row-buttons{display:flex;justify-content:flex-end;flex-wrap:wrap;gap:.4rem}"
                        + ".row-error{font-size:.9rem;margin:.35rem 0 0}"
                        + "input[aria-invalid=true]{border-color:#941d16}"
                        + ".row-actions{grid-column:1/-1;display:flex;align-items:flex-start;gap:.75rem}"
                        + ".row-actions select{width:auto;min-width:6.2rem}"
                        + ".stock-select.is-sold-out{color:#941d16;border-color:#941d16}"
                        + ".row-more{min-width:0;flex:1}"
                        + ".check-label,.row-more summary,.tools summary{min-height:48px;display:flex;align-items:center;gap:.5rem}"
                        + ".row-more summary,.tools summary{color:#284d38;cursor:pointer;font-weight:700}"
                        + ".row-more summary::before,.tools summary::before{content:'▸'}.row-more[open] summary::before,.tools[open] summary::before{content:'▾'}"
                        + ".row-more-actions{display:flex;align-items:center;flex-wrap:wrap;gap:.5rem}"
                        + "input[type=checkbox],input[type=radio]{width:22px;height:22px;accent-color:#286145}"
                        + ".toolbar{position:sticky;bottom:0;z-index:1;display:grid;grid-template-columns:1fr 1fr;gap:.45rem;"
                        + "background:#f8f3e8;padding:.5rem 0;padding-bottom:max(.5rem,env(safe-area-inset-bottom));border-top:1px solid #dad3c5}"
                        + ".toolbar p{grid-column:1/-1;margin:0;font-size:.92rem;font-weight:650}"
                        + "button,.large-link{min-height:48px;border:0;border-radius:9px;padding:.5rem .68rem;"
                        + "background:#286145;color:#fff;font-weight:700}.large-link{display:inline-flex;align-items:center;text-decoration:none}"
                        + ".toolbar button{font-size:1.04rem}.toolbar button[type=submit]:only-of-type{grid-column:1/-1}"
                        + ".secondary,.remove{background:#e6ecdf;color:#17382b}.secondary:disabled{opacity:.55}"
                        + ".remove,.error{color:#941d16}.tools{margin:.35rem 0;border-bottom:1px solid #dedbce}.tools p{margin:.35rem 0 .7rem}"
                        + ".tools[open]{padding-bottom:.7rem}.tools form button{margin:.2rem 0}"
                        + ".notice{padding:.75rem;background:#fff4da;border:1px solid #ded0ae;border-radius:8px;margin:.65rem 0}"
                        + ".notice p{margin:.4rem 0}"
                        + "body.picker-open{overflow:hidden}.picker-overlay{position:fixed;left:0;right:0;z-index:2;display:flex;"
                        + "top:var(--picker-top,0px);height:var(--picker-height,100%);"
                        + "align-items:flex-end;justify-content:center;background:#17382b85;padding:.5rem}"
                        + ".picker-panel{display:flex;flex-direction:column;width:min(100%,36rem);gap:.5rem;"
                        + "max-height:100%;overflow:auto;padding:1rem;background:#fff;border-radius:16px;color:#17382b}"
                        + ".picker-header h2{margin:0;font-size:1.45rem}.picker-results{min-height:0;overflow:auto;overscroll-behavior:contain}"
                        + ".picker-results p{margin:.4rem 0 .5rem}.picker-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:.45rem}"
                        + ".picker-choice{background:#e6ecdf;color:#17382b;overflow-wrap:anywhere;min-height:50px}"
                        + ".picker-choice small{display:block;font-size:.78rem;font-weight:500}"
                        + ".picker-used{margin:.65rem 0}.picker-used summary{min-height:44px;padding:.45rem 0;cursor:pointer}"
                        + ".picker-used .picker-choice{background:#f6f3ea}"
                        + ".notice textarea{width:100%;box-sizing:border-box;resize:vertical;"
                        + "color:#17382b;background:white;border:1px solid #a1a99d;padding:.4rem;font:inherit}"
                        + ".share{margin:1.1rem 0 .2rem;border-top:1px solid #dedbce;padding-top:.6rem}"
                        + ".share summary{cursor:pointer;font-weight:700;padding:.3rem 0}"
                        + ".share p{font-size:.85rem;margin:.3rem 0 .5rem}"
                        + ".share textarea{width:100%;box-sizing:border-box;min-height:4.5rem;font:inherit;"
                        + "font-size:.9rem;color:#17382b;background:white;border:1px solid #a1a99d;"
                        + "border-radius:8px;padding:.5rem;margin:.2rem 0 .5rem}"
                        + "fieldset,details.recipes{border:1px solid #dedbce;border-radius:12px;"
                        + "margin:.75rem 0;padding:.6rem .75rem;background:#fff}"
                        + ".recipes summary{font-weight:700;padding:.2rem 0;cursor:pointer}"
                        + ".recipes[open] summary{margin-bottom:.3rem}"
                        + ".recipe-help{font-size:.85rem;margin:.2rem 0 .5rem}"
                        + ".recipe-controls{display:flex;align-items:center;flex-wrap:wrap;gap:.4rem;margin:.45rem 0 .55rem}"
                        + ".recipe-controls p{margin:0 auto 0 0;font-weight:700}"
                        + ".recipe-list{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:.35rem;"
                        + "max-height:48vh;overflow:auto;overscroll-behavior:contain}"
                        + ".recipe{display:flex;align-items:center;gap:.3rem;min-height:50px;font-weight:600;padding:.25rem;"
                        + "border:1px solid #dedbce;border-radius:8px}.recipe.selected{background:#e6ecdf;border-color:#789580}"
                        + ".recipe input{flex-shrink:0}.recipe small{display:block}"
                        + ".recipe small{color:#5b6b60;margin-left:.25rem}"
                        + ".video-actions{display:flex;gap:.5rem;flex-wrap:wrap}.video-actions button,.video-actions .large-link{flex:1}"
                        + ".video-actions .large-link{justify-content:center}.video-actions [aria-disabled=true]{opacity:.55}"
                        + ".video-playback{display:block}.video-playback h2{margin:0 0 .25rem}"
                        + ".recipe-form .video-actions{margin-top:.75rem}"
                        + ".video-actions button:disabled{opacity:.55}.video-upload{display:block}"
                        + ".video-upload h2{margin:0 0 .25rem}.video-upload p{margin:.5rem 0}"
                        + ".video-upload progress{display:block;width:100%;margin-top:.65rem;accent-color:#286145}"
                        + "#video-results{margin:.5rem 0 1rem;padding-left:1.4rem;overflow-wrap:anywhere}"
                        + ".video-frame-settings,.video-audio{display:block}"
                        + ".video-frame-settings h2,.video-audio h2{margin:0 0 .25rem}"
                        + ".video-audio input[type=range]{accent-color:#286145;border:0;padding:0}"
                        + ".video-library{display:block}.video-library h2{margin:0 0 .25rem}.video-library p{margin:.5rem 0}"
                        + ".clip-row{display:flex;align-items:center;justify-content:space-between;gap:.5rem;"
                        + "border-bottom:1px solid #dedbce;margin:.3rem 0}.clip-row label{min-width:0;overflow-wrap:anywhere}"
                        + ".clip-row input,.clip-row button{flex-shrink:0}"
                        + "</style></head><body><main>" + body + "</main></body></html>");
        response.addHeader("Cache-Control", "no-store");
        // Same-origin form submissions must retain their Origin header for validation.
        response.addHeader("Referrer-Policy", "same-origin");
        response.addHeader("X-Content-Type-Options", "nosniff");
        response.addHeader("X-Frame-Options", "DENY");
        response.addHeader("Content-Security-Policy",
                "default-src 'none'; script-src 'self'; connect-src 'self'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'");
        return response;
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String friendlyDay(String day) {
        try {
            Date date = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).parse(day);
            return date == null ? day
                    : new SimpleDateFormat("M月d日", Locale.SIMPLIFIED_CHINESE).format(date);
        } catch (ParseException error) {
            return day;
        }
    }
}
