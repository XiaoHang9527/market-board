package cn.marketboard.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;

import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class BoardActivity extends Activity {
    private static final int BACKGROUND = Color.rgb(12, 36, 26);
    private static final int INK = Color.rgb(24, 51, 38);
    private static final int PAPER = Color.rgb(250, 245, 230);
    private static final int AMBER = Color.rgb(255, 206, 119);
    private static final int ORANGE = Color.rgb(164, 58, 26);
    private static final int SEPARATOR = Color.rgb(226, 222, 205);
    private static final int MUTED = Color.rgb(159, 183, 168);
    private static final long RECIPE_INTERVAL_MS = 12_000;
    private static final long PRICE_INTERVAL_MS = 10_000;
    private static final long TICKER_INTERVAL_MS = 6_000;
    private static final long BACK_EXIT_INTERVAL_MS = 2_000;
    private static final int TICKER_ITEMS_PER_PAGE = 3;
    private static final int TICKER_HEIGHT = 96;
    private static final int HEADER_HEIGHT = 74;
    private static final int SPLIT_HEADER_TOP = 54;
    private static final int FULLSCREEN_HEADER_TOP = 12;
    private static final int BOARD_SIDE_INSET = 72;
    private static final int RECIPE_CARD = Color.rgb(56, 79, 58);
    private static final int VIDEO_CARD = Color.rgb(26, 56, 41);
    private static final int REMOTE_GROUP_SIZE = 8;
    private static final String BOOKMARK_KEY = "phone_bookmark_key";
    private static final String LAST_UPDATE_CHECK_DAY = "last_update_check_day";
    private static final int REQUEST_STORAGE_FOR_INSTALL = 1001;
    /** 顶部状态条：已就绪用柔和的绿，未连线用待机灰。 */
    private static final int ONLINE = Color.rgb(126, 201, 148);
    private static final int IDLE = Color.rgb(120, 146, 130);

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> recipeImages = new LruCache<>(6);
    private final Runnable advancePrices = this::advancePricePage;
    private final ExecutorService imageLoader = Executors.newSingleThreadExecutor();
    private final Runnable advanceImage = this::advanceImage;
    private final Runnable advanceRecipe = new Runnable() {
        @Override
        public void run() {
            if (!boardVisible || playingClip != null || dailyMenu == null || dailyMenu.size() < 2) {
                return;
            }
            selectDish(recipeIndex + 1);
            handler.postDelayed(this, RECIPE_INTERVAL_MS);
        }
    };
    private final Runnable checkBoard = new Runnable() {
        @Override
        public void run() {
            if (!MenuStore.today().equals(displayedDay)) {
                showPrices();
            } else {
                showClock();
            }
            if (bookmarkKey != null) {
                refreshPhoneEditor(localAddress());
            }
            updateLinkStatus();
            handler.postDelayed(this, 5000);
        }
    };

    private MenuStore store;
    private VideoStore videos;
    private LinearLayout featuredBar;
    private LinearLayout priceRows;
    private TextView priceStatus;
    private TextView boardClock;
    private FrameLayout recipePhotoFrame;
    private FrameLayout boardShell;
    private LinearLayout boardHeader;
    private LinearLayout regularBoard;
    private View mediaAnchor;
    private FrameLayout mediaStage;
    private FrameLayout videoFrame;
    private LinearLayout fullscreenBottom;
    private LinearLayout priceTicker;
    private TextView fullscreenPriceTime;
    private Button playbackButton;
    private Button fullscreenPlaybackButton;
    private Button fullscreenManageButton;
    private Button leaveFullscreenButton;
    private Button enterFullscreenButton;
    private boolean fullscreenLayout;
    private int tickerPage;
    private BoardVideoPlayer videoPlayer;
    private ImageView uploadedPhoto;
    private Future<?> imageLoad;
    private boolean imageReady;
    private TextView rightTitle;
    private String playingClip;
    private long videoToken;
    private int playingNumber;
    private int playlistSize;
    private boolean loopVideo;
    private boolean retryingVideo;
    private final Runnable videoStartupTimeout = () -> finishClip(videoToken, "等候轮播画面超时。");
    private ImageView recipePhoto;
    private TextView dishName;
    private TextView dishIngredients;
    private TextView dishMethod;
    private TextView roleChip;
    private TextView timeChip;
    private TextView recipeMode;
    private TextView nextHint;
    private LinearLayout recipeDots;
    private Button manageButton;
    private DailyMenu dailyMenu;
    private int recipeIndex;
    private int pricePage;
    private PricePages pricePages;
    private MenuStore.Published displayedPrices;
    private boolean boardVisible;
    private long backExitDeadline;
    private float scale;
    private String displayedDay;
    private String bookmarkKey;
    private String editorIp;
    private PhoneEditor phoneEditor;
    private AlertDialog phoneDialog;
    private boolean phoneDialogForVideo;
    private LinearLayout linkChip;
    private TextView linkText;
    private View linkDot;
    private TextView syncBanner;
    private long linkSyncedUntil;
    private boolean checkingUpdate;
    private AlertDialog updateCheckDialog;
    private UpdateManager.DownloadControl updateDownload;
    private boolean downloadReadyWhilePaused;
    private boolean awaitingInstallPermission;
    private boolean resumeDownloadAfterPermission;
    private UpdateManager.Manifest pendingUpdate;
    private File pendingApk;
    private File pendingInstallApk;
    private AlertDialog updateProgressDialog;
    private final Runnable hideSyncBanner = () -> {
        if (syncBanner == null) {
            return;
        }
        syncBanner.animate().cancel();
        syncBanner.animate().alpha(0f).setDuration(250)
                .withEndAction(() -> syncBanner.setVisibility(View.GONE)).start();
    };
    private final Runnable clearLinkFeedback = () -> {
        linkSyncedUntil = 0;
        hideSyncBanner.run();
        updateLinkStatus();
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        enterFullScreen();
        try {
            VideoStore.recoverMigration(this);
            store = new MenuStore(getFilesDir());
            if (store.recoveredFromCorruption()) {
                toast(store.recoveryMessage());
            }
        } catch (IOException error) {
            new AlertDialog.Builder(this).setTitle("菜价无法读取")
                    .setMessage("请重开应用。如仍无法读取，请联系维护人员。")
                    .setPositiveButton("关闭", (dialog, button) -> finish())
                    .setOnCancelListener(dialog -> finish()).show();
            return;
        }
        bookmarkKey = getPreferences(MODE_PRIVATE).getString(BOOKMARK_KEY, null);
        videos = VideoStore.open(this);
        UpdateManager.loadExtraRoots(this);
        DisplayMetrics display = getResources().getDisplayMetrics();
        scale = Math.min(display.widthPixels / 1920f, display.heightPixels / 1080f);
        buildBoard();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(closeIdlePhoneEditor);
        if (store != null) {
            boardVisible = true;
            showPrices();
            if (bookmarkKey != null) {
                refreshPhoneEditor(localAddress());
            }
            updateLinkStatus();
            if (awaitingInstallPermission) {
                awaitingInstallPermission = false;
                if (hasInstallPermission()) {
                    if (pendingApk != null) {
                        showReadyToInstall(pendingApk);
                    } else if (resumeDownloadAfterPermission && pendingUpdate != null) {
                        resumeDownloadAfterPermission = false;
                        startDownload(pendingUpdate);
                    }
                } else {
                    resumeDownloadAfterPermission = false;
                    toast("还没允许「安装未知应用」，允许后才能继续更新。");
                }
            }
            if (downloadReadyWhilePaused) {
                downloadReadyWhilePaused = false;
                showReadyToInstall(pendingApk);
            }
            maybeCheckForUpdate();
            handler.postDelayed(checkBoard, 5000);
        }
    }

    @Override
    protected void onPause() {
        boardVisible = false;
        dismissUpdateCheckDialog();
        stopBoardVideo();
        handler.removeCallbacks(advanceRecipe);
        handler.removeCallbacks(advancePrices);
        handler.removeCallbacks(checkBoard);
        dismissPhoneDialog();
        if (phoneEditor != null && phoneEditor.hasRecentUpload()) {
            handler.postDelayed(closeIdlePhoneEditor, 5000);
        } else {
            closePhoneEditor();
        }
        super.onPause();
    }

    private final Runnable closeIdlePhoneEditor = new Runnable() {
        @Override public void run() {
            if (boardVisible || phoneEditor == null) return;
            if (phoneEditor.hasRecentUpload()) {
                handler.postDelayed(this, 5000);
            } else {
                closePhoneEditor();
            }
        }
    };

    @Override
    protected void onDestroy() {
        if (updateDownload != null) cancelDownload(updateDownload);
        handler.removeCallbacks(closeIdlePhoneEditor);
        imageLoader.shutdownNow();
        closePhoneEditor();
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            enterFullScreen();
            resumeRotation();
        } else {
            backExitDeadline = 0;
            pauseRotation();
        }
    }

    /** 弹窗或系统界面盖上来时暂停轮播，回到菜牌后继续，避免边看边跳。 */
    private void pauseRotation() {
        handler.removeCallbacks(advanceRecipe);
        handler.removeCallbacks(advanceImage);
        handler.removeCallbacks(advancePrices);
    }

    private void resumeRotation() {
        if (!boardVisible) {
            return;
        }
        handler.removeCallbacks(advanceRecipe);
        if (playingClip == null && dailyMenu != null && dailyMenu.size() > 1) {
            handler.postDelayed(advanceRecipe, RECIPE_INTERVAL_MS);
        }
        schedulePricePage();
        if (imageReady) scheduleImageRotation(videos.snapshot());
    }

    /** 两种布局都在连按两次返回时退出，单按只提示。 */
    @Override
    public void onBackPressed() {
        long now = SystemClock.uptimeMillis();
        if (now < backExitDeadline) {
            backExitDeadline = 0;
            super.onBackPressed();
            return;
        }
        backExitDeadline = now + BACK_EXIT_INTERVAL_MS;
        toast("再按一次返回退出菜牌");
    }

    @SuppressWarnings("deprecation")
    private void enterFullScreen() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private void buildBoard() {
        LinearLayout root = column();
        regularBoard = root;
        root.setBackgroundColor(BACKGROUND);
        root.setPadding(px(BOARD_SIDE_INSET), px(SPLIT_HEADER_TOP), px(BOARD_SIDE_INSET), px(44));

        LinearLayout top = row();
        boardHeader = top;
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(text("菜摊菜牌", 34, AMBER, true));
        TextView tagline = text("今日鲜价 · 现摘现卖", 24, MUTED, false);
        tagline.setPadding(px(18), 0, 0, 0);
        top.addView(tagline);
        fullscreenPriceTime = text("", 22, PAPER, false);
        fullscreenPriceTime.setPadding(px(22), 0, 0, 0);
        fullscreenPriceTime.setSingleLine();
        fullscreenPriceTime.setVisibility(View.GONE);
        top.addView(fullscreenPriceTime);
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        linkChip = row();
        linkChip.setGravity(Gravity.CENTER_VERTICAL);
        linkChip.setBackground(card(Color.rgb(22, 56, 43), 999));
        linkChip.setPadding(px(16), px(5), px(18), px(5));
        linkDot = new View(this);
        linkDot.setBackground(card(IDLE, 999));
        LinearLayout.LayoutParams dotArea = new LinearLayout.LayoutParams(px(10), px(10));
        dotArea.rightMargin = px(9);
        linkChip.addView(linkDot, dotArea);
        linkText = text("", 20, MUTED, false);
        linkChip.addView(linkText);
        LinearLayout.LayoutParams chipArea = new LinearLayout.LayoutParams(-2, -2);
        chipArea.rightMargin = px(22);
        top.addView(linkChip, chipArea);
        boardClock = text("", 26, PAPER, false);
        top.addView(boardClock);
        root.addView(new View(this), new LinearLayout.LayoutParams(-1, px(HEADER_HEIGHT)));

        featuredBar = row();
        featuredBar.setGravity(Gravity.CENTER_VERTICAL);
        featuredBar.setBackground(card(Color.rgb(22, 56, 43), 20));
        featuredBar.setPadding(px(26), 0, px(26), 0);
        featuredBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams featuredArea = new LinearLayout.LayoutParams(-1, px(86));
        featuredArea.topMargin = px(18);
        featuredArea.bottomMargin = px(16);
        root.addView(featuredBar, featuredArea);

        LinearLayout columns = row();
        root.addView(columns, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout prices = column();
        prices.setBackground(card(PAPER, 26));
        prices.setPadding(px(40), px(28), px(40), px(20));
        LinearLayout.LayoutParams priceArea = new LinearLayout.LayoutParams(0, -1, 0.92f);
        priceArea.rightMargin = px(28);
        columns.addView(prices, priceArea);

        LinearLayout heading = row();
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.addView(text("今日菜价", 54, INK, true), new LinearLayout.LayoutParams(0, -2, 1f));
        priceStatus = text("", 23, INK, false);
        heading.addView(priceStatus);
        prices.addView(heading, new LinearLayout.LayoutParams(-1, -2));

        priceRows = column();
        LinearLayout.LayoutParams rowsArea = new LinearLayout.LayoutParams(-1, 0, 1f);
        rowsArea.topMargin = px(8);
        prices.addView(priceRows, rowsArea);

        prices.addView(text("价格随行就市 · 以摊位实际标价为准", 21,
                Color.rgb(106, 124, 110), false), new LinearLayout.LayoutParams(-1, -2));

        LinearLayout recipe = column();
        columns.addView(recipe, new LinearLayout.LayoutParams(0, -1, 1.08f));

        LinearLayout recipeHead = row();
        recipeHead.setGravity(Gravity.CENTER_VERTICAL);
        rightTitle = text("今晚这样吃", 31, AMBER, true);
        recipeHead.addView(rightTitle);
        roleChip = chip("", Color.rgb(30, 69, 54), Color.rgb(207, 224, 210));
        timeChip = chip("", Color.rgb(58, 46, 23), AMBER);
        recipeHead.addView(roleChip);
        recipeHead.addView(timeChip);
        recipeHead.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        recipeMode = text("", 21, MUTED, false);
        recipeHead.addView(recipeMode);
        recipe.addView(recipeHead, new LinearLayout.LayoutParams(-1, px(54)));

        mediaAnchor = new View(this);
        LinearLayout.LayoutParams photoArea = new LinearLayout.LayoutParams(-1, 0, 1f);
        photoArea.topMargin = px(10);
        recipe.addView(mediaAnchor, photoArea);

        mediaStage = new FrameLayout(this);
        recipePhotoFrame = new FrameLayout(this);
        recipePhotoFrame.setBackground(card(RECIPE_CARD, 22));
        recipePhotoFrame.setClipToOutline(true);
        mediaStage.addView(recipePhotoFrame, new FrameLayout.LayoutParams(-1, -1));

        videoFrame = new FrameLayout(this);
        videoFrame.setBackground(card(VIDEO_CARD, 22));
        videoFrame.setClipToOutline(true);
        videoFrame.setVisibility(View.GONE);
        videoPlayer = new BoardVideoPlayer(this);
        videoPlayer.setContentDescription("摊位视频");
        videoFrame.addView(videoPlayer, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        uploadedPhoto = new ImageView(this);
        uploadedPhoto.setVisibility(View.GONE);
        videoFrame.addView(uploadedPhoto, new FrameLayout.LayoutParams(-1, -1));
        mediaStage.addView(videoFrame, new FrameLayout.LayoutParams(-1, -1));

        recipePhoto = new ImageView(this);
        recipePhoto.setScaleType(ImageView.ScaleType.CENTER_CROP);
        recipePhotoFrame.addView(recipePhoto, new FrameLayout.LayoutParams(-1, -1));

        // 只在底部压一条窄渐变：菜品始终是画面主角，文字区照旧压暗保证可读。
        recipePhotoFrame.addView(new PhotoScrim(this), new FrameLayout.LayoutParams(-1, -1));

        LinearLayout overlay = column();
        FrameLayout.LayoutParams overlayArea = new FrameLayout.LayoutParams(-1, -2);
        overlayArea.gravity = Gravity.BOTTOM | Gravity.START;
        overlayArea.leftMargin = px(34);
        overlayArea.rightMargin = px(150);
        overlayArea.bottomMargin = px(22);
        recipePhotoFrame.addView(overlay, overlayArea);

        dishName = text("", 48, PAPER, true);
        dishName.setSingleLine();
        dishName.setEllipsize(TextUtils.TruncateAt.END);
        dishName.setShadowLayer(px(8), 0, px(2), Color.argb(0xCC, 0, 0, 0));
        overlay.addView(dishName);

        dishIngredients = text("", 27, Color.rgb(255, 217, 143), false);
        dishIngredients.setSingleLine();
        dishIngredients.setEllipsize(TextUtils.TruncateAt.END);
        dishIngredients.setShadowLayer(px(6), 0, px(2), Color.argb(0xCC, 0, 0, 0));
        overlay.addView(dishIngredients);

        dishMethod = text("", 27, Color.rgb(234, 242, 231), false);
        dishMethod.setMaxLines(2);
        dishMethod.setEllipsize(TextUtils.TruncateAt.END);
        dishMethod.setShadowLayer(px(6), 0, px(2), Color.argb(0xCC, 0, 0, 0));
        overlay.addView(dishMethod);

        nextHint = text("12 秒后下一道", 19, Color.rgb(207, 224, 210), false);
        FrameLayout.LayoutParams nextArea = new FrameLayout.LayoutParams(-2, -2);
        nextArea.gravity = Gravity.BOTTOM | Gravity.END;
        nextArea.rightMargin = px(30);
        nextArea.bottomMargin = px(52);
        recipePhotoFrame.addView(nextHint, nextArea);

        recipeDots = row();
        recipeDots.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout.LayoutParams dotsArea = new FrameLayout.LayoutParams(-2, -2);
        dotsArea.gravity = Gravity.BOTTOM | Gravity.END;
        dotsArea.rightMargin = px(30);
        dotsArea.bottomMargin = px(28);
        recipePhotoFrame.addView(recipeDots, dotsArea);

        LinearLayout bottom = row();
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams bottomArea = new LinearLayout.LayoutParams(-1, px(64));
        bottomArea.topMargin = px(16);
        root.addView(bottom, bottomArea);
        bottom.addView(text("新鲜看得见 · 价格公道", 26, MUTED, false),
                new LinearLayout.LayoutParams(0, -2, 1f));
        playbackButton = ghostAction("播放视频", this::switchPlaybackFromHome, false);
        bottom.addView(playbackButton, new LinearLayout.LayoutParams(px(144), px(54)));
        enterFullscreenButton = ghostAction("全屏", () -> saveBoardLayout(true), false);
        LinearLayout.LayoutParams fullscreenArea = new LinearLayout.LayoutParams(px(120), px(54));
        fullscreenArea.leftMargin = px(16);
        bottom.addView(enterFullscreenButton, fullscreenArea);
        manageButton = ghostAction("管理", this::openManagement, false);
        LinearLayout.LayoutParams manageArea = new LinearLayout.LayoutParams(px(120), px(54));
        manageArea.leftMargin = px(16);
        bottom.addView(manageButton, manageArea);

        syncBanner = text("", 28, INK, true);
        syncBanner.setBackground(card(AMBER, 999));
        syncBanner.setPadding(px(34), px(13), px(34), px(13));
        syncBanner.setVisibility(View.GONE);
        boardShell = new FrameLayout(this);
        boardShell.setBackgroundColor(BACKGROUND);
        boardShell.addView(root, new FrameLayout.LayoutParams(-1, -1));
        // The media and header stay attached while the layout switches.
        boardShell.addView(mediaStage, new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.LEFT));
        FrameLayout.LayoutParams headerArea = new FrameLayout.LayoutParams(-1, px(HEADER_HEIGHT), Gravity.TOP);
        headerArea.setMargins(px(BOARD_SIDE_INSET), px(SPLIT_HEADER_TOP), px(BOARD_SIDE_INSET), 0);
        boardShell.addView(boardHeader, headerArea);
        buildFullscreenBottom();
        boardShell.getViewTreeObserver().addOnGlobalLayoutListener(this::updateMediaBounds);
        FrameLayout.LayoutParams bannerArea = new FrameLayout.LayoutParams(-2, -2);
        bannerArea.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        bannerArea.topMargin = px(16);
        boardShell.addView(syncBanner, bannerArea);
        setContentView(boardShell);
        manageButton.requestFocus();
        updateLinkStatus();
    }

    private void buildFullscreenBottom() {
        fullscreenBottom = row();
        fullscreenBottom.setBackgroundColor(Color.WHITE);
        fullscreenBottom.setGravity(Gravity.CENTER_VERTICAL);
        fullscreenBottom.setPadding(px(BOARD_SIDE_INSET), 0, px(BOARD_SIDE_INSET), px(12));
        fullscreenBottom.setVisibility(View.GONE);
        boardShell.addView(fullscreenBottom, new FrameLayout.LayoutParams(-1, px(TICKER_HEIGHT), Gravity.BOTTOM));

        priceTicker = row();
        priceTicker.setGravity(Gravity.CENTER_VERTICAL);
        fullscreenBottom.addView(priceTicker, new LinearLayout.LayoutParams(0, -1, 1f));
        fullscreenPlaybackButton = ghostAction("播放视频", this::switchPlaybackFromHome, true);
        LinearLayout.LayoutParams playbackArea = new LinearLayout.LayoutParams(px(144), px(60));
        playbackArea.leftMargin = px(20);
        fullscreenBottom.addView(fullscreenPlaybackButton, playbackArea);
        leaveFullscreenButton = ghostAction("退出全屏", () -> saveBoardLayout(false), true);
        LinearLayout.LayoutParams exitArea = new LinearLayout.LayoutParams(px(132), px(60));
        exitArea.leftMargin = px(16);
        fullscreenBottom.addView(leaveFullscreenButton, exitArea);
        fullscreenManageButton = ghostAction("管理", this::openManagement, true);
        LinearLayout.LayoutParams manageArea = new LinearLayout.LayoutParams(px(120), px(60));
        manageArea.leftMargin = px(16);
        fullscreenBottom.addView(fullscreenManageButton, manageArea);
    }

    private void updateMediaBounds() {
        int left = 0;
        int top = px(FULLSCREEN_HEADER_TOP) + px(HEADER_HEIGHT);
        int width = FrameLayout.LayoutParams.MATCH_PARENT;
        int height = FrameLayout.LayoutParams.MATCH_PARENT;
        int bottom = px(TICKER_HEIGHT);
        if (!fullscreenLayout) {
            width = mediaAnchor.getWidth();
            height = mediaAnchor.getHeight();
            if (width == 0 || height == 0) return;
            Rect bounds = new Rect(0, 0, width, height);
            boardShell.offsetDescendantRectToMyCoords(mediaAnchor, bounds);
            left = bounds.left;
            top = bounds.top;
            bottom = 0;
        }

        FrameLayout.LayoutParams area = (FrameLayout.LayoutParams) mediaStage.getLayoutParams();
        if (area.width == width && area.height == height && area.leftMargin == left
                && area.topMargin == top && area.bottomMargin == bottom) return;
        area.width = width;
        area.height = height;
        area.leftMargin = left;
        area.topMargin = top;
        area.bottomMargin = bottom;
        mediaStage.setLayoutParams(area);
    }

    private void showBoardLayout(boolean fullscreen) {
        if (fullscreenLayout == fullscreen) return;
        boolean layoutButtonFocused = (fullscreen ? enterFullscreenButton : leaveFullscreenButton).isFocused();
        fullscreenLayout = fullscreen;
        backExitDeadline = 0;
        regularBoard.setVisibility(fullscreen ? View.GONE : View.VISIBLE);
        fullscreenBottom.setVisibility(fullscreen ? View.VISIBLE : View.GONE);
        FrameLayout.LayoutParams headerArea = (FrameLayout.LayoutParams) boardHeader.getLayoutParams();
        headerArea.topMargin = px(fullscreen ? FULLSCREEN_HEADER_TOP : SPLIT_HEADER_TOP);
        boardHeader.setLayoutParams(headerArea);

        if (fullscreen) {
            videoFrame.setBackgroundColor(Color.BLACK);
            recipePhotoFrame.setBackgroundColor(RECIPE_CARD);
        } else {
            videoFrame.setBackground(card(VIDEO_CARD, 22));
            recipePhotoFrame.setBackground(card(RECIPE_CARD, 22));
        }
        videoFrame.setClipToOutline(!fullscreen);
        recipePhotoFrame.setClipToOutline(!fullscreen);
        dishName.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(fullscreen ? 64 : 48));
        dishIngredients.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(fullscreen ? 34 : 27));
        dishMethod.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(fullscreen ? 34 : 27));
        dishMethod.setMaxLines(fullscreen ? 3 : 2);
        if (dailyMenu != null && !dailyMenu.isEmpty()) {
            showRecipeIngredients(dailyMenu.at(recipeIndex));
        }

        updateMediaBounds();
        if (fullscreen) {
            tickerPage = 0;
            renderPriceTicker();
            (layoutButtonFocused ? leaveFullscreenButton : fullscreenManageButton).requestFocus();
            syncBanner.setVisibility(View.GONE);
        } else {
            fullscreenPriceTime.setVisibility(View.GONE);
            (layoutButtonFocused ? enterFullscreenButton : manageButton).requestFocus();
        }
        schedulePricePage();
    }

    private TextView chip(String value, int background, int textColor) {
        TextView chip = text(value, 21, textColor, false);
        chip.setPadding(px(15), px(5), px(15), px(5));
        chip.setBackground(card(background, 999));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        params.leftMargin = px(14);
        chip.setLayoutParams(params);
        return chip;
    }

    private void showPrices() {
        MenuStore.Menu menu = store.snapshot();
        String day = MenuStore.today();
        if (!day.equals(displayedDay)) {
            pricePage = 0;
            tickerPage = 0;
        }
        displayedDay = day;
        showClock();
        displayedPrices = MenuStore.lastPublished(menu);
        pricePages = displayedPrices == null ? null : new PricePages(displayedPrices.items);
        if (pricePages != null && pricePage >= pricePages.count()) {
            pricePage = 0;
        }
        renderFeatured();
        renderPricePage();
        if (fullscreenLayout) {
            tickerPage = Math.min(tickerPage, tickerPageCount() - 1);
            renderPriceTicker();
        }
        schedulePricePage();
        refreshRightPanel();
    }

    private void showClock() {
        boardClock.setText(new SimpleDateFormat("M月d日 EEEE HH:mm", Locale.SIMPLIFIED_CHINESE)
                .format(new Date()));
    }

    /** 顶部状态：手机改价是否已开启、局域网是否连通、本地服务是否就绪。 */
    private void updateLinkStatus() {
        if (linkText == null || System.currentTimeMillis() < linkSyncedUntil) {
            return;
        }
        if (bookmarkKey == null) {
            setLinkStatus("手机连接未开启", IDLE, MUTED, Color.rgb(22, 56, 43));
        } else if (localAddress() == null) {
            setLinkStatus("局域网未连接", AMBER, AMBER, Color.rgb(46, 38, 22));
        } else if (phoneEditor == null) {
            setLinkStatus("手机连接未就绪", AMBER, AMBER, Color.rgb(46, 38, 22));
        } else {
            setLinkStatus("手机连接已就绪", ONLINE, Color.rgb(207, 224, 210), Color.rgb(22, 56, 43));
        }
    }

    private void setLinkStatus(String label, int dotColor, int textColor, int background) {
        linkText.setText(label);
        linkText.setTextColor(textColor);
        linkChip.setBackground(card(background, 999));
        linkDot.setBackground(card(dotColor, 999));
        linkChip.setContentDescription("手机连接状态：" + label);
    }

    /** 手机保存成功后，顶部状态条和屏幕上方的横幅各给一次明确回执。 */
    private void showLinkSynced(String label, String time) {
        String detail = time.isEmpty() ? label : label + " · " + time;
        linkSyncedUntil = System.currentTimeMillis() + 6000;
        setLinkStatus("√ " + detail, INK, INK, AMBER);
        linkChip.animate().cancel();
        linkChip.setScaleX(0.9f);
        linkChip.setScaleY(0.9f);
        linkChip.animate().scaleX(1f).scaleY(1f).setDuration(180).start();
        if (syncBanner != null && !fullscreenLayout) {
            handler.removeCallbacks(hideSyncBanner);
            syncBanner.setText("√ " + detail);
            syncBanner.setVisibility(View.VISIBLE);
            syncBanner.setAlpha(0f);
            syncBanner.setTranslationY(-px(12));
            syncBanner.animate().alpha(1f).translationY(0f).setDuration(180).start();
            handler.postDelayed(hideSyncBanner, 2800);
        }
        handler.removeCallbacks(clearLinkFeedback);
        handler.postDelayed(clearLinkFeedback, 6000);
    }

    private void advancePricePage() {
        if (!MenuStore.today().equals(displayedDay)) {
            showPrices();
            return;
        }
        if (fullscreenLayout) {
            tickerPage = (tickerPage + 1) % tickerPageCount();
            renderPriceTicker();
        } else if (pricePages != null) {
            pricePage = (pricePage + 1) % pricePages.count();
            renderPricePage();
        }
        schedulePricePage();
    }

    private void schedulePricePage() {
        handler.removeCallbacks(advancePrices);
        if (!boardVisible || !hasWindowFocus()) return;
        if (fullscreenLayout) {
            if (tickerPageCount() > 1) handler.postDelayed(advancePrices, TICKER_INTERVAL_MS);
        } else if (pricePages != null && pricePages.count() > 1) {
            handler.postDelayed(advancePrices, PRICE_INTERVAL_MS);
        }
    }

    private int tickerPageCount() {
        int count = displayedPrices == null ? 0 : displayedPrices.items.size();
        return Math.max(1, (count + TICKER_ITEMS_PER_PAGE - 1) / TICKER_ITEMS_PER_PAGE);
    }

    private void renderPriceTicker() {
        priceTicker.removeAllViews();
        if (displayedPrices == null || displayedPrices.items.isEmpty()) {
            fullscreenPriceTime.setVisibility(View.GONE);
            priceTicker.addView(text("今日菜价待更新 · 请向摊主询价", 30, INK, false));
            return;
        }

        String time = displayedPrices.updatedAt;
        fullscreenPriceTime.setText("菜价更新 · " + displayedPrices.date
                + (time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]") ? " " + time : ""));
        fullscreenPriceTime.setVisibility(View.VISIBLE);

        List<MenuStore.Item> items = displayedPrices.items;
        int pages = tickerPageCount();
        int first = tickerPage * items.size() / pages;
        int end = (tickerPage + 1) * items.size() / pages;
        for (int index = first; index < end; index++) {
            if (index > first) {
                View separator = new View(this);
                separator.setBackgroundColor(SEPARATOR);
                priceTicker.addView(separator, new LinearLayout.LayoutParams(px(2), px(36)));
            }
            MenuStore.Item item = items.get(index);
            LinearLayout cell = row();
            cell.setGravity(Gravity.CENTER_VERTICAL);
            cell.setPadding(px(12), 0, px(12), 0);
            TextView name = text(item.name, 30, INK, false);
            name.setSingleLine();
            name.setEllipsize(TextUtils.TruncateAt.END);
            cell.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));

            TextView price = text(item.soldOut ? "售罄" : item.price,
                    item.soldOut ? 30 : 38, item.soldOut ? ORANGE : INK, true);
            price.setSingleLine();
            LinearLayout.LayoutParams priceArea = new LinearLayout.LayoutParams(-2, -2);
            priceArea.setMarginStart(px(10));
            cell.addView(price, priceArea);
            if (!item.soldOut) {
                TextView unit = text("元/" + item.unit, 24, INK, false);
                unit.setSingleLine();
                LinearLayout.LayoutParams unitArea = new LinearLayout.LayoutParams(-2, -2);
                unitArea.setMarginStart(px(6));
                cell.addView(unit, unitArea);
            }
            priceTicker.addView(cell, new LinearLayout.LayoutParams(0, -1, 1f));
        }
        fadeIn(priceTicker);
    }

    private void renderPricePage() {
        priceRows.removeAllViews();
        if (pricePages == null) {
            priceStatus.setText("");
            LinearLayout notice = column();
            notice.setGravity(Gravity.CENTER);
            priceRows.addView(notice, new LinearLayout.LayoutParams(-1, -1));
            notice.addView(text("今日菜价待更新", 55, ORANGE, true));
            TextView inquiry = text("请向摊主询价", 33, INK, false);
            inquiry.setPadding(0, px(6), 0, 0);
            notice.addView(inquiry);
            TextView staffHint = text("摊主：点右下角「管理」设置菜价", 22,
                    Color.rgb(106, 124, 110), false);
            staffHint.setPadding(0, px(18), 0, 0);
            notice.addView(staffHint);
            fadeIn(priceRows);
            return;
        }
        int pages = pricePages.count();
        StringBuilder meta = new StringBuilder();
        if (pages > 1) {
            meta.append("第 ").append(pricePage + 1).append(" / ").append(pages).append(" 页 · ");
        }
        meta.append("共 ").append(pricePages.total()).append(" 样");
        if (!displayedPrices.updatedAt.isEmpty()) {
            meta.append(" · ");
            if (!displayedDay.equals(displayedPrices.date)) {
                meta.append(friendlyDay(displayedPrices.date)).append(' ');
            }
            meta.append(displayedPrices.updatedAt).append(" 更新");
        }
        priceStatus.setText(meta.toString());
        List<MenuStore.Item> visibleItems = pricePages.at(pricePage);
        for (int index = 0; index < visibleItems.size(); index++) {
            MenuStore.Item item = visibleItems.get(index);
            LinearLayout line = row();
            line.setGravity(Gravity.CENTER_VERTICAL);
            priceRows.addView(line, new LinearLayout.LayoutParams(-1, 0, 1f));
            if (item.featured && !item.soldOut) {
                TextView featured = text("主推", 20, ORANGE, true);
                featured.setPadding(0, 0, px(12), 0);
                line.addView(featured);
            }
            TextView name = text(item.name, 42, INK, true);
            name.setSingleLine();
            name.setEllipsize(TextUtils.TruncateAt.END);
            line.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));
            if (item.soldOut) {
                line.addView(text("售罄", 38, ORANGE, true));
            } else {
                line.addView(text(item.price, 58, INK, true));
                TextView unit = text("元/" + item.unit, 26, INK, false);
                unit.setGravity(Gravity.END);
                line.addView(unit, new LinearLayout.LayoutParams(px(110), -2));
            }
            if (index < visibleItems.size() - 1) {
                View divider = new View(this);
                divider.setBackgroundColor(SEPARATOR);
                priceRows.addView(divider, new LinearLayout.LayoutParams(-1, px(1)));
            }
        }
        fadeIn(priceRows);
    }

    private void fadeIn(View view) {
        view.animate().cancel();
        view.setAlpha(0f);
        view.animate().alpha(1f).setDuration(200).start();
    }

    private void renderFeatured() {
        featuredBar.removeAllViews();
        if (pricePages == null || pricePages.featured().isEmpty()) {
            featuredBar.setVisibility(View.GONE);
            return;
        }
        featuredBar.setVisibility(View.VISIBLE);
        featuredBar.addView(text("今日主推", 26, AMBER, true));
        for (MenuStore.Item item : pricePages.featured()) {
            LinearLayout cell = row();
            cell.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams cellArea = new LinearLayout.LayoutParams(0, -1, 1f);
            cellArea.leftMargin = px(30);
            featuredBar.addView(cell, cellArea);
            TextView name = text(item.name, 30, PAPER, true);
            name.setSingleLine();
            name.setEllipsize(TextUtils.TruncateAt.END);
            cell.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));
            cell.addView(text(item.price, 30, AMBER, true));
            cell.addView(text(" 元/" + item.unit, 21, MUTED, false));
        }
    }

    private void refreshRightPanel() {
        if (!boardVisible) return;
        VideoStore.State state = videos.snapshot();
        updatePlaybackButtons(state);
        showBoardLayout(state.fullscreen);
        if (!state.showVideo) {
            stopBoardVideo();
            videoFrame.setVisibility(View.GONE);
            recipePhotoFrame.setVisibility(View.VISIBLE);
            rightTitle.setText("今晚这样吃");
            roleChip.setVisibility(View.VISIBLE);
            timeChip.setVisibility(View.VISIBLE);
            refreshRecipes();
            return;
        }
        int index = state.playlistIndex(playingClip);
        if (index >= 0 && !state.playbackErrors.containsKey(playingClip)) {
            if (state.playlist.get(index).image) {
                configurePlayingImage(state, index);
            } else {
                configurePlayingVideo(state, index);
            }
        } else {
            playNextClip(state, -1);
        }
    }

    private void playNextClip(VideoStore.State state, int after) {
        int size = state.playlist.size();
        for (int offset = 1; offset <= size; offset++) {
            int index = (after + offset) % size;
            VideoStore.Clip clip = state.playlist.get(index);
            if (!state.playbackErrors.containsKey(clip.id)) {
                if (!clip.isIntact()) {
                    videos.recordPlaybackError(state.generation, clip.id, "电视上的文件不完整。");
                    continue;
                }
                startClip(clip, false);
                return;
            }
        }
        refreshAfterVideoErrors(videos.snapshot());
    }

    private void startClip(VideoStore.Clip clip, boolean retry) {
        stopBoardVideo();
        retryingVideo = retry;
        handler.removeCallbacks(advanceRecipe);
        recipePhotoFrame.setVisibility(View.GONE);
        videoFrame.setVisibility(View.VISIBLE);
        rightTitle.setText(clip.image ? "摊位图片" : "摊位视频");
        roleChip.setVisibility(View.GONE);
        timeChip.setVisibility(View.GONE);
        recipeMode.setText("正在加载");
        playingClip = clip.id;
        long token = videoToken;
        if (clip.image) {
            videoPlayer.setVisibility(View.INVISIBLE);
            loadImage(clip, token);
            return;
        }
        videoPlayer.setVisibility(View.VISIBLE);
        handler.postDelayed(videoStartupTimeout, 20_000);
        videoPlayer.play(clip.file, new BoardVideoPlayer.Listener() {
            @Override public void onReady() {
                if (videoToken != token || !boardVisible) return;
                VideoStore.State state = videos.snapshot();
                int index = state.playlistIndex(clip.id);
                if (!state.showVideo || index < 0) {
                    refreshRightPanel();
                    return;
                }
                handler.removeCallbacks(videoStartupTimeout);
                handler.postDelayed(videoStartupTimeout, 12_000);
                configurePlayingVideo(state, index);
                videoPlayer.start();
            }

            @Override public void onFirstFrame() {
                if (videoToken == token) handler.removeCallbacks(videoStartupTimeout);
            }

            @Override public void onFinished() {
                finishClip(token, null);
            }

            @Override public void onError(String reason) {
                finishClip(token, reason);
            }
        });
    }

    private void loadImage(VideoStore.Clip clip, long token) {
        imageLoad = imageLoader.submit(() -> {
            Bitmap loaded = null;
            try {
                loaded = UploadedImage.load(clip.file, UploadedImage.bounds(clip.file));
            } catch (IOException | RuntimeException error) {
                Log.w("MarketBoardVideo", "Could not load uploaded image", error);
            }
            Bitmap photo = loaded;
            if (Thread.currentThread().isInterrupted()) {
                if (photo != null) photo.recycle();
                return;
            }
            handler.post(() -> {
                if (token != videoToken || !boardVisible) {
                    if (photo != null) photo.recycle();
                    return;
                }
                imageLoad = null;
                if (photo == null) {
                    finishClip(token, "电视无法显示这张图片，请重新上传。");
                    return;
                }
                VideoStore.State state = videos.snapshot();
                int index = state.playlistIndex(clip.id);
                if (!state.showVideo || index < 0 || state.playbackErrors.containsKey(clip.id)) {
                    photo.recycle();
                    refreshRightPanel();
                    return;
                }
                imageReady = true;
                uploadedPhoto.setImageBitmap(photo);
                uploadedPhoto.setContentDescription("摊位图片 · " + clip.title);
                uploadedPhoto.setVisibility(View.VISIBLE);
                configurePlayingImage(state, index);
            });
        });
    }

    private void configurePlayingImage(VideoStore.State state, int index) {
        uploadedPhoto.setScaleType(state.fill ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        if (imageReady) {
            recipeMode.setText(state.playableCount > 1 ? (index + 1) + " / " + state.playlist.size() : "图片");
            scheduleImageRotation(state);
        }
    }

    private void scheduleImageRotation(VideoStore.State state) {
        handler.removeCallbacks(advanceImage);
        if (imageReady && boardVisible && hasWindowFocus() && state.playableCount > 1) {
            handler.postDelayed(advanceImage, UploadedImage.DISPLAY_MS);
        }
    }

    private void advanceImage() {
        if (imageReady) finishClip(videoToken, null);
    }

    private void configurePlayingVideo(VideoStore.State state, int index) {
        playingNumber = index + 1;
        playlistSize = state.playlist.size();
        videoPlayer.setFill(state.fill);
        loopVideo = state.playableCount == 1;
        applyVideoAudio(state.muted, state.volume);
    }

    private void finishClip(long token, String reason) {
        if (!boardVisible || videoToken != token || playingClip == null) return;
        VideoStore.State state = videos.snapshot();
        int index = state.playlistIndex(playingClip);
        if (!state.showVideo || index < 0) {
            refreshRightPanel();
            return;
        }
        if (reason != null) {
            VideoStore.Clip clip = state.playlist.get(index);
            if (!retryingVideo && !clip.image && clip.isIntact()) {
                Log.w("MarketBoardVideo", "Retrying video after playback failure: " + reason);
                startClip(clip, true);
                return;
            }
            videos.recordPlaybackError(state.generation, playingClip, reason);
            state = videos.snapshot();
            index = state.playlistIndex(playingClip);
            if (!state.showVideo || index < 0) {
                refreshAfterVideoErrors(state);
                return;
            }
        }
        playNextClip(state, index);
    }

    private void refreshAfterVideoErrors(VideoStore.State state) {
        refreshRightPanel();
        if (state.failed) toast("所选内容无法播放，已切回菜谱。可在手机上传页查看原因。");
    }

    private void stopBoardVideo() {
        handler.removeCallbacks(videoStartupTimeout);
        handler.removeCallbacks(advanceImage);
        videoToken++;
        if (imageLoad != null) {
            imageLoad.cancel(true);
            imageLoad = null;
        }
        if (imageReady) {
            imageReady = false;
            uploadedPhoto.setVisibility(View.GONE);
            uploadedPhoto.setImageDrawable(null);
            uploadedPhoto.setContentDescription(null);
        }
        if (playingClip != null) {
            playingClip = null;
            videoPlayer.stopPlayback();
        }
    }

    private void applyVideoAudio(boolean muted, int volume) {
        float level = muted ? 0f : volume / 100f;
        if (!videoPlayer.setPlaybackOptions(loopVideo, level)) return;
        if (playlistSize > 1) {
            recipeMode.setText(playingNumber + " / " + playlistSize + (level == 0f ? " · 静音" : " · " + volume + "%"));
        } else {
            recipeMode.setText(level == 0f ? "静音循环" : "音量 " + volume + "% · 循环");
        }
    }

    private void refreshRecipes() {
        String keep = null;
        if (dailyMenu != null && !dailyMenu.isEmpty()) {
            keep = dailyMenu.at(Math.min(recipeIndex, dailyMenu.size() - 1)).recipe.name;
        }
        dailyMenu = DailyMenu.of(store.snapshot().recipes, MenuStore.today());
        handler.removeCallbacks(advanceRecipe);
        if (dailyMenu.isEmpty()) {
            recipeMode.setText("");
            roleChip.setText("");
            timeChip.setText("");
            nextHint.setVisibility(View.GONE);
            recipeDots.removeAllViews();
            recipePhoto.setImageBitmap(null);
            recipePhoto.setContentDescription(null);
            dishName.setText("菜谱更新中");
            dishIngredients.setText("先看看今天的菜价");
            dishMethod.setText("");
            return;
        }
        int selected = 0;
        if (keep != null) {
            for (int index = 0; index < dailyMenu.size(); index++) {
                if (dailyMenu.at(index).recipe.name.equals(keep)) {
                    selected = index;
                    break;
                }
            }
        }
        selectDish(selected);
        if (dailyMenu.size() > 1) {
            handler.postDelayed(advanceRecipe, RECIPE_INTERVAL_MS);
        }
    }

    private void selectDish(int index) {
        if (dailyMenu == null || dailyMenu.isEmpty()) {
            return;
        }
        recipeIndex = index % dailyMenu.size();
        DailyMenu.Entry entry = dailyMenu.at(recipeIndex);
        Bitmap photo = recipeImages.get(entry.recipe.imageFile);
        if (photo == null) {
            try (InputStream image = getAssets().open("recipes/" + entry.recipe.imageFile)) {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inPreferredConfig = Bitmap.Config.RGB_565;
                photo = BitmapFactory.decodeStream(image, null, options);
                if (photo != null) {
                    recipeImages.put(entry.recipe.imageFile, photo);
                }
            } catch (IOException error) {
                android.util.Log.e("MarketBoard", "Cannot load recipe image", error);
            }
        }
        recipePhoto.setImageBitmap(photo);
        recipePhoto.setContentDescription(entry.recipe.name + "成品示意图");
        dishName.setText(entry.recipe.name);
        showRecipeIngredients(entry);
        dishMethod.setText(entry.recipe.method);
        roleChip.setText(roleName(entry.recipe.role));
        timeChip.setText(entry.recipe.cookingLabel());
        recipeMode.setText(dailyMenu.isChosen() ? "今日菜谱" : "推荐菜谱");
        nextHint.setVisibility(dailyMenu.size() > 1 ? View.VISIBLE : View.GONE);
        updateDots();
        fadeIn(recipePhotoFrame);
    }

    private void showRecipeIngredients(DailyMenu.Entry entry) {
        String ingredients = "主料：" + dailyMenu.ingredientLine(entry);
        dishIngredients.setText(fullscreenLayout ? ingredients + " · " + entry.recipe.cookingLabel() : ingredients);
    }

    private void updateDots() {
        recipeDots.removeAllViews();
        int count = dailyMenu == null ? 0 : dailyMenu.size();
        if (count > 6) {
            recipeDots.addView(text((recipeIndex + 1) + " / " + count, 19, PAPER, true));
            return;
        }
        for (int index = 0; index < count; index++) {
            boolean active = index == recipeIndex;
            View dot = new View(this);
            dot.setBackground(card(active ? AMBER : Color.argb(0x59, 250, 245, 230), 5));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    px(active ? 26 : 10), px(10));
            if (index > 0) {
                params.leftMargin = px(8);
            }
            recipeDots.addView(dot, params);
        }
    }

    /** 改价、选菜谱、检查更新和开摊核价都收在管理菜单。 */
    private void openManagement() {
        MenuStore.Menu menu = store.snapshot();
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (!menu.isPublished()) {
            labels.add(menu.previous == null ? "首次核价" : "核对原有草稿");
            actions.add(this::confirmStoredPrices);
        }
        labels.add("手机改价");
        actions.add(this::openPhoneEditor);
        labels.add("遥控器改价");
        actions.add(this::openRemoteEditor);
        labels.add("选择菜谱");
        actions.add(this::openRecipePicker);
        labels.add("播放与上传");
        actions.add(this::openVideoOptions);
        if (!videos.snapshot().clips.isEmpty()) {

            labels.add("轮播列表");
            actions.add(() -> openVideoPlaylist(false));
            labels.add("视频声音");
            actions.add(this::openVideoAudioOptions);
            labels.add("轮播画面");
            actions.add(this::openVideoFrameOptions);
        }
        labels.add(pendingUpdate == null ? "检查更新"
                : "检查更新（新版 " + pendingUpdate.versionName + "）");
        actions.add(() -> checkForUpdate(false));
        labels.add("备份与恢复");
        actions.add(this::openBackupHelp);
        if (menu.beforeImport != null) {
            labels.add("撤销本次导入");
            actions.add(this::confirmUndoImport);
        }
        if (MenuStore.canRestorePrevious(menu)) {
            labels.add("恢复到上次发布");
            actions.add(this::confirmRestorePrevious);
        }
        final List<Runnable> entries = actions;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("管理 · v" + BuildConfig.VERSION_NAME)
                .setItems(labels.toArray(new String[0]),
                        (ignored, which) -> entries.get(which).run())
                .setNegativeButton("返回", null)
                .create();
        present(dialog);
    }


    private void saveBoardLayout(boolean fullscreen) {
        try {
            videos.setFullscreen(fullscreen);
            showBoardLayout(fullscreen);
        } catch (IOException error) {
            toast("无法保存播放布局，请重试。");
        }
    }

    private void openVideoFrameOptions() {
        boolean[] fill = {videos.snapshot().fill};
        String[] modes = {"完整显示 · 保留整幅画面", "铺满画面 · 自动裁边"};
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("轮播画面")
                .setSingleChoiceItems(modes, fill[0] ? 1 : 0, (ignored, which) -> fill[0] = which == 1)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (ignored, which) -> {
                    try {
                        videos.setFill(fill[0]);
                        refreshRightPanel();
                        toast(fill[0] ? "已设为铺满画面" : "已设为完整显示");
                    } catch (IOException error) {
                        toast("无法保存画面设置，请重试。");
                    }
                }).create();
        present(dialog);
    }

    private void openVideoOptions() {
        VideoStore.State state = videos.snapshot();
        String message = state.showVideo ? "正在轮播所选的 " + state.playlist.size() + " 项内容。"
                : state.failed ? "所选内容无法播放，当前显示菜谱。"
                : state.clips.isEmpty() ? "当前播放菜谱。手机扫码后可上传图片或视频。"
                : state.playlist.isEmpty() ? "请在「轮播列表」勾选想播放的图片或视频。"
                : "当前播放菜谱。已选 " + state.playlist.size() + " 项内容可轮播。";
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle("播放与上传")
                .setMessage(message)
                .setNegativeButton("播放菜谱", (ignored, which) -> switchVideoMode(false))
                .setNeutralButton("扫码上传图片或视频", (ignored, which) -> openPhoneEditor(true));
        if (!state.playlist.isEmpty()) {
            dialog.setPositiveButton(state.playAction(), (ignored, which) -> switchVideoMode(true));
        }
        present(dialog.create());
    }

    private void openVideoPlaylist(boolean playAfterSave) {
        VideoStore.State state = videos.snapshot();
        String[] titles = new String[state.clips.size()];
        boolean[] checked = new boolean[state.clips.size()];
        for (int index = 0; index < state.clips.size(); index++) {
            VideoStore.Clip clip = state.clips.get(index);
            titles[index] = (index + 1) + " · " + (clip.image ? "图片" : "视频") + " · " + clip.title;
            checked[index] = clip.selected;
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("选择轮播内容")
                .setMultiChoiceItems(titles, checked, (ignored, index, selected) -> checked[index] = selected)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (ignored, which) -> {
                    List<String> ids = new ArrayList<>();
                    for (int index = 0; index < checked.length; index++) {
                        if (checked[index]) ids.add(state.clips.get(index).id);
                    }
                    try {
                        videos.saveSelection(state.revision, ids);
                        if (playAfterSave && !ids.isEmpty()) {
                            switchVideoMode(true);
                        } else {
                            refreshRightPanel();
                        }
                        toast(ids.isEmpty() ? "已清空轮播选择，当前显示菜谱。" : "已保存 " + ids.size() + " 项轮播内容。");
                    } catch (VideoStore.Rejected error) {
                        toast(error.getMessage());
                    } catch (IOException error) {
                        toast("无法保存轮播列表，请重试。");
                    }
                }).create();
        present(dialog);
    }

    private void openVideoAudioOptions() {
        VideoStore.State state = videos.snapshot();
        LinearLayout content = column();
        content.setPadding(px(36), px(10), px(36), 0);
        CheckBox mute = new CheckBox(this);
        mute.setId(View.generateViewId());
        mute.setText("静音");
        mute.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(26));
        mute.setChecked(state.muted);
        content.addView(mute, new LinearLayout.LayoutParams(-1, px(56)));
        TextView level = text("视频音量 " + state.volume + "%", 25, PAPER, true);
        content.addView(level);
        SeekBar slider = new SeekBar(this);
        slider.setId(View.generateViewId());
        slider.setFocusable(true);
        mute.setNextFocusDownId(slider.getId());
        slider.setNextFocusUpId(mute.getId());
        slider.setMax(100);
        slider.setKeyProgressIncrement(5);
        slider.setProgress(state.volume);
        slider.setContentDescription("视频音量");
        slider.setProgressTintList(ColorStateList.valueOf(AMBER));
        slider.setThumbTintList(ColorStateList.valueOf(AMBER));
        content.addView(slider, new LinearLayout.LayoutParams(-1, px(60)));

        mute.setOnCheckedChangeListener((button, checked) -> applyVideoAudio(checked, slider.getProgress()));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                level.setText("视频音量 " + progress + "%");
                if (fromUser) {
                    applyVideoAudio(mute.isChecked(), progress);
                }
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("视频声音")
                .setView(content)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (ignored, which) -> {
                    try {
                        videos.setAudio(mute.isChecked(), slider.getProgress());
                    } catch (IOException error) {
                        toast("无法保存声音设置，请重试。");
                    }
                })
                .setOnDismissListener(ignored -> {
                    VideoStore.State saved = videos.snapshot();
                    applyVideoAudio(saved.muted, saved.volume);
                }).create();
        present(dialog);
        mute.requestFocus();
    }

    private void updatePlaybackButtons(VideoStore.State state) {
        String label = state.showVideo ? "播放菜谱"
                : state.clips.isEmpty() ? "扫码上传"
                : state.playlist.isEmpty() ? "选择轮播" : state.playAction();
        playbackButton.setText(label);
        fullscreenPlaybackButton.setText(label);
    }

    private void switchPlaybackFromHome() {
        VideoStore.State state = videos.snapshot();
        if (state.clips.isEmpty()) {
            openPhoneEditor(true);
        } else if (state.playlist.isEmpty()) {
            openVideoPlaylist(true);
        } else {
            switchVideoMode(!state.showVideo);
        }
    }

    private void switchVideoMode(boolean enabled) {
        try {
            videos.setVideoMode(enabled);
            refreshRightPanel();
        } catch (VideoStore.Rejected error) {
            toast(error.getMessage());
        } catch (IOException error) {
            toast("无法保存播放设置，请重试。");
        }
    }

    /** 误改恢复：把价格改回上一次发布时的内容。 */
    private void confirmRestorePrevious() {
        MenuStore.Menu menu = store.snapshot();
        MenuStore.Published previous = menu.previous;
        if (!MenuStore.canRestorePrevious(menu)) {
            toast("还没有可恢复的上次发布。");
            return;
        }
        String when = friendlyDay(previous.date);
        StringBuilder message = new StringBuilder();
        message.append("把价格恢复成 ").append(when).append(" 发布的那份（共 ")
                .append(previous.items.size()).append(" 样）。\n\n")
                .append("恢复后立即更新电视。")
                .append("\n\n").append(pricePreview(previous.items));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("恢复到 " + when + " 的价格？")
                .setMessage(message.toString())
                .setNegativeButton("取消", null)
                .setPositiveButton("确认恢复", (ignored, which) -> {
                    try {
                        MenuStore.Menu restored = store.restorePrevious(menu.revision);
                        showPrices();
                        showLinkSynced("已恢复到上次发布", restored.updatedAt);
                        toast("已恢复并重新上屏");
                    } catch (MenuStore.Conflict error) {
                        toast("菜价已变化，请重新打开确认。");
                    } catch (IllegalStateException | IllegalArgumentException error) {
                        toast(error.getMessage());
                    } catch (IOException error) {
                        toast("无法保存菜价，请重试。");
                    }
                })
                .create();
        present(dialog);
    }

    private void confirmUndoImport() {
        MenuStore.Menu menu = store.snapshot();
        if (menu.beforeImport == null) {
            toast("没有可撤销的导入，或导入后已保存过改动。");
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("撤销本次导入？")
                .setMessage("恢复导入前的菜价、草稿和菜谱。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认撤销", (ignored, which) -> {
                    try {
                        store.undoImport(menu.revision);
                        showPrices();
                        toast("已撤销本次导入");
                    } catch (MenuStore.Conflict error) {
                        toast("菜价已变化，请重新打开确认。");
                    } catch (IllegalStateException error) {
                        toast(error.getMessage());
                    } catch (IOException error) {
                        toast("无法撤销导入，请重试。");
                    }
                }).create();
        present(dialog);
    }

    /** 确认框里最多列 6 样，避免弹窗太长。 */
    private static String pricePreview(List<MenuStore.Item> items) {
        StringBuilder preview = new StringBuilder();
        int shown = 0;
        for (MenuStore.Item item : items) {
            if (shown == 6) {
                preview.append("…\n");
                break;
            }
            if (shown > 0) {
                preview.append("、");
            }
            preview.append(item.name).append(' ').append(item.price).append(" 元/").append(item.unit);
            shown++;
        }
        return preview.toString();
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

    /** 弹窗统一成深绿圆角，和主屏一套视觉。 */
    private void styleDialog(AlertDialog dialog) {
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(card(Color.rgb(18, 44, 33), 24));
        }
    }

    /** 统一弹窗出场：深绿底 + 遥控器焦点高亮，避免「不知道当前停在哪」。 */
    private void present(AlertDialog dialog) {
        styleDialog(dialog);
        dialog.show();
        styleDialogButtons(dialog);
        styleListFocus(dialog);
    }

    /** 遥控器操作的按钮：聚焦时变成琥珀色整块，暗屏也看得清。 */
    private void styleDialogButtons(AlertDialog dialog) {
        styleDialogButton(dialog.getButton(AlertDialog.BUTTON_POSITIVE), AMBER);
        styleDialogButton(dialog.getButton(AlertDialog.BUTTON_NEGATIVE), Color.rgb(207, 224, 210));
        styleDialogButton(dialog.getButton(AlertDialog.BUTTON_NEUTRAL), Color.rgb(207, 224, 210));
    }

    private void styleDialogButton(Button button, int normalColor) {
        if (button == null) {
            return;
        }
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_focused}, card(AMBER, 10));
        background.addState(new int[]{}, card(Color.TRANSPARENT, 10));
        button.setBackground(background);
        button.setTextColor(new ColorStateList(new int[][]{
                {android.R.attr.state_focused}, {}}, new int[]{INK, normalColor}));
        button.setPadding(px(26), px(10), px(26), px(10));
    }

    /** 列表式弹窗（管理菜单、选菜品范围、选菜品）当前行加琥珀色描边高亮。 */
    private void styleListFocus(AlertDialog dialog) {
        ListView list = dialog.getListView();
        if (list == null) {
            return;
        }
        GradientDrawable selector = new GradientDrawable();
        selector.setColor(Color.argb(0x3D, 255, 206, 119));
        selector.setCornerRadius(px(10));
        selector.setStroke(px(3), AMBER);
        list.setSelector(selector);
        list.setDrawSelectorOnTop(false);
        // 打开时就把第一项选中：点开（而不是按确认键打开）时也能立刻看到当前停在哪。
        if (list.getSelectedItemPosition() < 0) {
            list.setSelection(0);
        }
    }

    private void openBackupHelp() {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("备份与恢复")
                .setMessage("手机连上同一局域网后，打开「手机改价」，滑到最下方的「备份与恢复」。\n\n"
                        + "· 菜价备份用 JSON，包含菜价、菜谱和更新时间。恢复时粘贴备份内容。"
                        + "导入后还没保存其他改动时，可以撤销。\n"
                        + "· 完整备份用 ZIP，也包含上传的图片、视频和轮播设置。"
                        + "恢复时选择 ZIP 确认，成功后会替换当前内容。\n\n"
                        + "重装或换电视之前，先做一次备份。")
                .setNegativeButton("返回", null)
                .setPositiveButton("打开手机改价", (dialogInterface, which) -> openPhoneEditor())
                .create();
        present(dialog);
    }

    private void maybeCheckForUpdate() {
        String today = MenuStore.today();
        if (today.equals(getPreferences(MODE_PRIVATE).getString(LAST_UPDATE_CHECK_DAY, ""))) {
            return;
        }
        // 先不记“今天已查过”：检查成功（无论有没有新版）才记，失败的话下次启动会再试一次。
        checkForUpdate(true);
    }

    /** 静默检查成功后记下当天，避免一天反复请求。 */
    private void markUpdateCheckedToday() {
        getPreferences(MODE_PRIVATE).edit()
                .putString(LAST_UPDATE_CHECK_DAY, MenuStore.today()).apply();
    }

    /** 检查更新。静默模式只在发现新版本时轻提示，不打断顾客屏。 */
    private void checkForUpdate(boolean silent) {
        if (!silent && (updateCheckDialog == null || !updateCheckDialog.isShowing())) {
            updateCheckDialog = new AlertDialog.Builder(this)
                    .setTitle("检查更新")
                    .setMessage("正在检查更新，请稍等…\n\n网络较慢时，可以先返回菜牌。")
                    .setNegativeButton("返回菜牌", null)
                    .create();
            present(updateCheckDialog);
        }
        // 手动点进来时，接续已经在跑的请求，并在请求完成后显示结果。
        if (checkingUpdate) {
            return;
        }
        checkingUpdate = true;
        new Thread(() -> {
            try {
                UpdateManager.Manifest manifest = UpdateManager.fetch(BuildConfig.UPDATE_MANIFEST_URL);
                handler.post(() -> finishUpdateCheck(manifest, null));
            } catch (Exception error) {
                Log.w("MarketBoardUpdate", "Check update failed", error);
                handler.post(() -> finishUpdateCheck(null, error));
            }
        }, "update-check").start();
    }

    private void finishUpdateCheck(UpdateManager.Manifest manifest, Exception error) {
        checkingUpdate = false;
        boolean showResult = boardVisible && updateCheckDialog != null && updateCheckDialog.isShowing();
        dismissUpdateCheckDialog();
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (error == null) {
            onUpdateManifest(manifest, !showResult);
        } else if (showResult) {
            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setTitle("检查更新失败")
                    .setMessage(updateFailureMessage(error))
                    .setNegativeButton("返回", null)
                    .setPositiveButton("重试", (ignored, which) -> checkForUpdate(false))
                    .create();
            present(dialog);
        }
    }

    private void dismissUpdateCheckDialog() {
        dismissDialog(updateCheckDialog);
        updateCheckDialog = null;
    }

    /** 检查更新失败时按原因给不同提示，家人照着说就能定位问题。 */
    private static String updateFailureMessage(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String name = cause.getClass().getSimpleName();
            String text = cause.getMessage() == null ? "" : cause.getMessage();
            if (name.contains("SSLHandshake") || name.contains("CertPathValidator")) {
                return "电视系统不认更新服务器的证书（多见于 Android 7 以下的旧电视）。\n\n"
                        + "临时办法：用 U 盘装一次最新版，装好后就能正常在线更新。\n"
                        + "菜牌照常显示，不影响营业。";
            }
            if (text.contains("Trust anchor") || text.contains("Trust anchor for certification path")) {
                return "电视系统不认更新服务器的证书，请用 U 盘装一次最新版。\n"
                        + "菜牌照常显示，不影响营业。";
            }
            if (name.contains("SocketTimeout") || name.contains("ConnectException")
                    || name.contains("UnknownHost")) {
                return "连不上更新服务器（网络超时）。请确认电视能上网后重试；"
                        + "菜牌照常显示，不影响营业。";
            }
        }
        return "请检查电视网络后重试；菜牌照常显示，不影响营业。";
    }

    private void onUpdateManifest(UpdateManager.Manifest manifest, boolean silent) {
        markUpdateCheckedToday();
        Log.i("MarketBoardUpdate", "Manifest version " + manifest.versionName
                + " (" + manifest.versionCode + "), current " + BuildConfig.VERSION_CODE);
        if (manifest.versionCode <= BuildConfig.VERSION_CODE) {
            pendingUpdate = null;
            if (!silent) {
                showMessageDialog("已是最新版本", "当前版本 v" + BuildConfig.VERSION_NAME + "。");
            }
            return;
        }
        pendingUpdate = manifest;
        if (silent) {
            if (boardVisible) {
                toast("发现新版本 " + manifest.versionName + "，在「管理 → 检查更新」里更新");
            }
            return;
        }
        StringBuilder message = new StringBuilder();
        message.append("当前版本：v").append(BuildConfig.VERSION_NAME)
                .append("\n新版本：v").append(manifest.versionName)
                .append("（").append(formatSize(manifest.size)).append("）");
        if (!manifest.notes.isEmpty()) {
            message.append("\n\n").append(manifest.notes);
        }
        message.append("\n\n下载后需要你在电视上用遥控器点「安装」。");
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("发现新版本")
                .setMessage(message.toString())
                .setNegativeButton("稍后再说", null)
                .setPositiveButton("下载并安装", (dialogInterface, which) -> startDownload(manifest))
                .create();
        present(dialog);
    }

    private void startDownload(UpdateManager.Manifest manifest) {
        if (updateDownload != null) {
            toast(updateDownload.isCancelled() ? "正在停止上次下载，请稍候。" : "正在下载更新。");
            return;
        }
        resumeDownloadAfterPermission = false;
        if (!hasInstallPermission()) {
            pendingUpdate = manifest;
            resumeDownloadAfterPermission = true;
            askInstallPermission(manifest);
            return;
        }
        cleanUpdateCache();
        UpdateManager.DownloadControl task = new UpdateManager.DownloadControl();
        updateDownload = task;
        LinearLayout content = column();
        content.setPadding(px(46), px(18), px(46), px(4));
        TextView progressText = text("正在下载 v" + manifest.versionName + "…", 24, PAPER, false);
        content.addView(progressText, new LinearLayout.LayoutParams(-1, -2));
        ProgressBar progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        LinearLayout.LayoutParams barArea = new LinearLayout.LayoutParams(-1, px(40));
        barArea.topMargin = px(14);
        content.addView(progressBar, barArea);
        updateProgressDialog = new AlertDialog.Builder(this)
                .setTitle("下载更新")
                .setView(content)
                .setNegativeButton("取消", (dialogInterface, which) -> cancelDownload(task))
                .create();
        updateProgressDialog.setOnCancelListener(dialogInterface -> cancelDownload(task));
        present(updateProgressDialog);
        new Thread(() -> {
            try {
                File apk = UpdateManager.download(manifest, new File(getCacheDir(), "updates"),
                        percent -> handler.post(() -> {
                            if (updateDownload != task || task.isCancelled()) return;
                            progressBar.setProgress(percent);
                            progressText.setText("正在下载 v" + manifest.versionName + "… " + percent + "%");
                        }), task);
                handler.post(() -> finishDownload(task, manifest, apk));
            } catch (UpdateManager.CancelledException cancelled) {
                handler.post(() -> finishDownload(task, manifest, null));
            } catch (Exception error) {
                Log.w("MarketBoardUpdate", "Download failed", error);
                handler.post(() -> finishDownload(task, manifest, null));
            }
        }, "update-download").start();
    }

    private void cancelDownload(UpdateManager.DownloadControl task) {
        if (updateDownload == task) {
            task.cancel();
            dismissDownloadDialog();
        }
    }

    private void finishDownload(UpdateManager.DownloadControl task, UpdateManager.Manifest manifest, File apk) {
        if (updateDownload != task || isFinishing() || isDestroyed()) {
            if (apk != null) apk.delete();
            return;
        }
        updateDownload = null;
        dismissDownloadDialog();
        if (task.isCancelled()) {
            if (apk != null) apk.delete();
            if (boardVisible) toast("已取消下载");
        } else if (apk != null) {
            onApkDownloaded(apk, manifest);
        } else if (boardVisible) {
            toast("下载失败，请检查电视网络后重试。");
        }
    }

    /** 下载前清掉缓存和旧版安装器传递目录里的旧安装包。 */
    private void cleanUpdateCache() {
        cleanUpdateDirectory(new File(getCacheDir(), "updates"), pendingApk);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            cleanUpdateDirectory(getExternalFilesDir("updates"), null);
        }
    }

    private void cleanUpdateDirectory(File dir, File keep) {
        if (dir == null) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file.equals(keep) || !file.isFile()
                    || !(file.getName().endsWith(".apk") || file.getName().endsWith(".apk.part"))) {
                continue;
            }
            if (!file.delete()) {
                Log.w("MarketBoardUpdate", "Cannot delete " + file.getName());
            }
        }
    }

    private void onApkDownloaded(File apk, UpdateManager.Manifest manifest) {
        if (!UpdateManager.verifyApk(this, apk, manifest)) {
            apk.delete();
            toast("安装包校验失败，已删除，请重新下载。");
            return;
        }
        pendingApk = apk;
        if (!hasInstallPermission()) {
            askInstallPermission(manifest);
            return;
        }
        if (boardVisible) {
            showReadyToInstall(apk);
        } else {
            downloadReadyWhilePaused = true;
        }
    }

    private void showReadyToInstall(File apk) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("可以安装了")
                .setMessage("请在系统安装界面选择「安装」或「继续更新」。如果装好后仍停在系统界面，请选择「打开」，或从电视应用列表打开菜摊菜牌。")
                .setNegativeButton("稍后", null)
                .setPositiveButton("开始安装", (dialogInterface, which) -> launchInstaller(apk))
                .create();
        present(dialog);
    }

    private void launchInstaller(File apk) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            launchLegacyInstaller(apk);
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(UpdateFileProvider.uriFor(this, apk),
                "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(intent);
        } catch (Exception error) {
            Log.w("MarketBoardUpdate", "Cannot open system installer", error);
            toast("无法打开系统安装界面，请用 U 盘安装。");
            return;
        }
    }

    /**
     * Android 6 的系统安装器只认 file://，而应用私有目录里的安装包它读不到，
     * 所以先把包复制到外部存储（需要存储权限），再把文件路径交给安装器。
     */
    private void launchLegacyInstaller(File apk) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingInstallApk = apk;
            requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQUEST_STORAGE_FOR_INSTALL);
            return;
        }
        File shared = copyForLegacyInstaller(apk);
        if (shared == null) {
            toast("这台电视无法应用内安装，请用 U 盘装最新版。");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(Uri.fromFile(shared), "application/vnd.android.package-archive");
        try {
            startActivity(intent);
        } catch (Exception error) {
            Log.w("MarketBoardUpdate", "Cannot open legacy installer", error);
            toast("无法打开系统安装界面，请用 U 盘安装。");
            return;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQUEST_STORAGE_FOR_INSTALL) {
            return;
        }
        File apk = pendingInstallApk;
        pendingInstallApk = null;
        if (results.length > 0
                && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
                && apk != null) {
            launchLegacyInstaller(apk);
        } else {
            toast("没有存储权限，无法应用内安装，请用 U 盘装最新版。");
        }
    }

    /** 旧系统靠文件路径读取安装包，复制到外部目录并放开读权限。 */
    private File copyForLegacyInstaller(File apk) {
        File directory = getExternalFilesDir("updates");
        if (directory == null) {
            return null;
        }
        if (!directory.exists() && !directory.mkdirs()) {
            return null;
        }
        File target = new File(directory, apk.getName());
        try (InputStream input = new java.io.FileInputStream(apk);
             java.io.FileOutputStream output = new java.io.FileOutputStream(target)) {
            byte[] buffer = new byte[32 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
        } catch (IOException error) {
            Log.w("MarketBoardUpdate", "Cannot copy apk for installer", error);
            target.delete();
            return null;
        }
        target.setReadable(true, false);
        return target;
    }

    private boolean hasInstallPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || getPackageManager().canRequestPackageInstalls();
    }

    private void askInstallPermission(UpdateManager.Manifest manifest) {
        pendingUpdate = manifest;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("先允许安装应用")
                .setMessage("请打开「设置 → 应用 → 菜摊菜牌 → 允许安装未知应用」，"
                        + "开启后回到菜牌，会继续安装。")
                .setNegativeButton("取消", null)
                .setPositiveButton("去设置", (dialogInterface, which) -> {
                    awaitingInstallPermission = true;
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception error) {
                        toast("请手动到系统设置里打开“允许安装未知应用”。");
                    }
                })
                .create();
        present(dialog);
    }

    private void showMessageDialog(String title, String message) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("返回", null)
                .create();
        present(dialog);
    }

    private void dismissDownloadDialog() {
        dismissDialog(updateProgressDialog);
        updateProgressDialog = null;
    }

    private void dismissDialog(AlertDialog dialog) {
        if (dialog == null) {
            return;
        }
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (RuntimeException ignored) {
            // 对话框所在窗口已经销毁时忽略。
        }
    }

    private static String formatSize(long bytes) {
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
    }

    private void openPhoneEditor() {
        openPhoneEditor(false);
    }

    private void openPhoneEditor(boolean forVideo) {
        dismissPhoneDialog();
        String ip = localAddress();
        if (ip == null) {
            AlertDialog.Builder noNetwork = new AlertDialog.Builder(this).setTitle("电视未连接局域网")
                    .setMessage(forVideo ? "请先把手机和电视连到同一个 Wi-Fi。"
                            : "请连接 Wi-Fi，或用遥控器直接改价。")
                    .setNegativeButton("返回", null);
            if (!forVideo) {
                noNetwork.setPositiveButton("遥控器改价", (dialog, button) -> openRemoteEditor());
            }
            present(noNetwork.create());
            return;
        }
        if (bookmarkKey == null && !saveNewBookmarkKey()) {
            return;
        }
        refreshPhoneEditor(ip);
        if (phoneEditor == null) {
            toast(forVideo ? "上传页面暂时无法打开，请检查局域网。" : "手机改价暂时无法打开，请使用遥控器。");
            return;
        }
        try {
            String url = phoneEditor.url() + (forVideo ? "/video" : "");
            ImageView code = new ImageView(this);
            code.setImageBitmap(qrCode(url));
            code.setContentDescription(forVideo ? "上传图片或视频二维码" : "手机改价二维码");
            code.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LinearLayout content = column();
            content.setPadding(px(32), px(12), px(32), px(10));
            TextView help = text(forVideo ? "手机接入同一 Wi-Fi，扫码选择图片或视频上传。"
                    : "手机接入同一局域网。扫码后收藏网页，下次直接打开书签。", 29, PAPER, false);
            content.addView(help, new LinearLayout.LayoutParams(-1, -2));
            content.addView(code, new LinearLayout.LayoutParams(-1, px(310)));
            TextView address = text(url, 20, PAPER, false);
            address.setGravity(Gravity.CENTER);
            content.addView(address, new LinearLayout.LayoutParams(-1, -2));
            phoneDialogForVideo = forVideo;
            phoneDialog = new AlertDialog.Builder(this)
                    .setTitle(forVideo ? "扫码上传图片或视频" : "手机改价").setView(content)
                    .setNegativeButton("更换链接", (dialog, button) -> confirmBookmarkReset(forVideo))
                    .setPositiveButton("返回菜牌", null).create();
            phoneDialog.setOnDismissListener(dialog -> {
                if (phoneDialog == dialog) {
                    phoneDialog = null;
                }
            });
            present(phoneDialog);
        } catch (WriterException error) {
            toast("二维码暂时无法生成，请重试。");
        }
    }

    private void confirmBookmarkReset(boolean forVideo) {
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("更换扫码链接？")
                .setMessage("更换后，原有书签会失效。家人需要重新扫码收藏。")
                .setNegativeButton("取消", null)
                .setPositiveButton("更换", (changed, button) -> {
                    if (saveNewBookmarkKey()) {
                        closePhoneEditor();
                        openPhoneEditor(forVideo);
                    }
                }).create();
        present(dialog);
    }

    private boolean saveNewBookmarkKey() {
        String key = PhoneEditor.newBookmarkKey();
        if (!getPreferences(MODE_PRIVATE).edit().putString(BOOKMARK_KEY, key).commit()) {
            toast("无法保存手机改价链接，请重试。");
            return false;
        }
        bookmarkKey = key;
        return true;
    }

    private void refreshPhoneEditor(String ip) {
        if (phoneEditor != null && editorIp.equals(ip)) {
            return;
        }
        closePhoneEditor();
        if (ip == null) {
            return;
        }
        try {
            phoneEditor = new PhoneEditor(ip, bookmarkKey, store, videos, getAssets(), label -> handler.post(() -> {
                if (!boardVisible) {
                    return;
                }
                MenuStore.Menu saved = store.snapshot();
                showPrices();
                showLinkSynced(label != null ? label
                        : saved.isPublished() ? "手机改价已同步" : "草稿已保存", saved.updatedAt);
                if (phoneDialog != null && !phoneDialogForVideo) {
                    phoneDialog.setTitle("菜价已保存");
                }
            }), () -> handler.post(this::refreshRightPanel));
            editorIp = ip;
        } catch (IOException error) {
            // Retry at the next network check if the interface or port is temporarily unavailable.
        }
        updateLinkStatus();
    }

    private void dismissPhoneDialog() {
        if (phoneDialog != null) {
            AlertDialog dialog = phoneDialog;
            phoneDialog = null;
            dialog.setOnDismissListener(null);
            dialog.dismiss();
        }
    }

    private void closePhoneEditor() {
        dismissPhoneDialog();
        if (phoneEditor != null) {
            phoneEditor.close();
            phoneEditor = null;
            editorIp = null;
        }
    }

    private String localAddress() {
        ConnectivityManager manager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        String ethernet = null;
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
            LinkProperties links = manager.getLinkProperties(network);
            if (capabilities == null || links == null) {
                continue;
            }
            for (LinkAddress address : links.getLinkAddresses()) {
                if (!(address.getAddress() instanceof Inet4Address)
                        || address.getAddress().isLoopbackAddress()
                        || address.getAddress().isLinkLocalAddress()) {
                    continue;
                }
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return address.getAddress().getHostAddress();
                }
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    ethernet = address.getAddress().getHostAddress();
                }
            }
        }
        return ethernet;
    }

    private Bitmap qrCode(String url) throws WriterException {
        int size = 352;
        BitMatrix matrix = new MultiFormatWriter().encode(url, BarcodeFormat.QR_CODE, size, size);
        int[] pixels = new int[size * size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                pixels[y * size + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888);
    }

    private void confirmStoredPrices() {
        MenuStore.Menu menu = store.snapshot();
        confirmPricePage(menu, menu.items, 0);
    }

    /** 正在显示的开摊核价弹窗；翻组或发布时先关掉它，避免新旧弹窗叠在一起。 */
    private AlertDialog priceDialog;

    private void dismissPriceDialog() {
        if (priceDialog == null) {
            return;
        }
        AlertDialog dialog = priceDialog;
        priceDialog = null;
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (RuntimeException ignored) {
            // 窗口已经销毁时忽略。
        }
    }

    private void confirmPricePage(MenuStore.Menu menu, List<MenuStore.Item> items,
                                  int page) {
        dismissPriceDialog();
        PricePages priceGroups = new PricePages(items);
        int pages = priceGroups.count();
        int soldOutCount = MenuStore.soldOutNames(items).size();
        StringBuilder message = new StringBuilder();
        if (page == 0) {
            if (menu.updatedAt.isEmpty() && !store.recoveredFromCorruption()) {
                message.append("当前为示例价，请先改成实际价格。\n\n");
            }
            if (soldOutCount > 0) {
                message.append("当前有 ").append(soldOutCount).append(" 项标为售罄，请核对是否补货。\n\n");
            }
        }
        List<MenuStore.Item> group = new ArrayList<>();
        if (page == 0) group.addAll(priceGroups.featured());
        group.addAll(priceGroups.at(page));
        for (MenuStore.Item item : group) {
            message.append(item.name).append("  ")
                    .append(item.price).append(" 元/").append(item.unit)
                    .append(item.soldOut ? "  ·  售罄" : "").append('\n');
        }

        LinearLayout content = column();
        content.setPadding(px(40), px(18), px(40), px(6));
        TextView body = text(message.toString().trim(), 27, PAPER, false);
        body.setLineSpacing(px(8), 1f);
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        scroll.addView(body);
        // 按实际行数给高度，菜少时不要留一大片空白。
        int lines = 0;
        for (int index = 0; index < message.length(); index++) {
            if (message.charAt(index) == '\n') {
                lines++;
            }
        }
        int bodyHeight = Math.min(px(520), px(52 + 46 * (lines + 1)));
        content.addView(scroll, new LinearLayout.LayoutParams(-1, bodyHeight));

        LinearLayout actions = row();
        actions.setGravity(Gravity.END);
        Button primary;
        if (page + 1 < pages) {
            primary = action("下一组", () -> confirmPricePage(menu, items, page + 1));
        } else {
            // 自绘按钮不会像系统按钮那样自动关弹窗，发布成功后要手动关。
            primary = action("确认并发布", () -> {
                if (saveFromRemote(menu.revision, items, menu.recipes, true, "菜价已上屏")) {
                    dismissPriceDialog();
                }
            });
        }
        if (soldOutCount > 0) {
            actions.addView(action("恢复售罄", () -> {
                dismissPriceDialog();
                confirmRestock(menu, items, soldOutCount);
            }), actionArea());
        }
        if (page > 0) {
            actions.addView(action("上一组", () -> confirmPricePage(menu, items, page - 1)),
                    actionArea());
        }
        actions.addView(action("取消", this::dismissPriceDialog), actionArea());
        actions.addView(primary, actionArea());
        content.addView(actions, new LinearLayout.LayoutParams(-1, -2));

        TextView title = text("核对菜价 · 第 " + (page + 1) + " 组，共 " + pages + " 组", 30, AMBER, true);
        title.setPadding(px(40), px(20), px(40), 0);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setCustomTitle(title)
                .setView(content)
                .create();
        dialog.setOnShowListener(ignored -> primary.requestFocus());
        dialog.setOnDismissListener(ignored -> {
            if (priceDialog == dialog) {
                priceDialog = null;
            }
        });
        priceDialog = dialog;
        present(dialog);
    }

    private LinearLayout.LayoutParams actionArea() {
        LinearLayout.LayoutParams area = new LinearLayout.LayoutParams(px(190), px(56));
        area.leftMargin = px(14);
        return area;
    }

    private void confirmRestock(MenuStore.Menu menu, List<MenuStore.Item> items,
                                int count) {
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("将 " + count + " 样售罄菜恢复在售？")
                .setMessage("请确认这些菜今天都已到货。恢复后请继续核价，最后确认发布。")
                .setNegativeButton("返回核价", (ignored, button) -> confirmPricePage(menu, items, 0))
                .setOnCancelListener(ignored -> confirmPricePage(menu, items, 0))
                .setPositiveButton("确认恢复", (ignored, button) ->
                        confirmPricePage(menu, MenuStore.restocked(items), 0)).create();
        present(dialog);
    }

    /** 遥控器选菜谱：勾选后保存，右侧只播这几道；不勾选时回到自动推荐。 */
    private void openRecipePicker() {
        MenuStore.Menu menu = store.snapshot();

        LinearLayout content = column();
        content.setPadding(px(28), px(10), px(28), px(8));
        TextView selection = text(recipeSelectionLabel(menu.recipes.size()), 23, MUTED, true);
        content.addView(selection, new LinearLayout.LayoutParams(-1, -2));

        final List<CheckBox> boxes = new ArrayList<>();
        final int[] checkedCount = {menu.recipes.size()};
        LinearLayout list = column();
        list.setPadding(0, px(6), 0, px(6));
        for (Recipe.Role role : Recipe.Role.values()) {
            TextView header = text(roleName(role), 25, AMBER, true);
            header.setPadding(px(4), px(14), 0, px(2));
            list.addView(header);
            List<Recipe> pool = new ArrayList<>();
            for (Recipe recipe : Recipe.BUILT_IN) {
                if (recipe.role == role) {
                    pool.add(recipe);
                }
            }
            for (int index = 0; index < pool.size(); index += 2) {
                LinearLayout line = row();
                for (int column = 0; column < 2 && index + column < pool.size(); column++) {
                    Recipe recipe = pool.get(index + column);
                    CheckBox box = recipeBox(recipe);
                    box.setChecked(menu.recipes.contains(recipe.name));
                    box.setOnCheckedChangeListener((button, checked) -> {
                        checkedCount[0] += checked ? 1 : -1;
                        selection.setText(recipeSelectionLabel(checkedCount[0]));
                    });
                    line.addView(box, new LinearLayout.LayoutParams(0, px(58), 1f));
                    boxes.add(box);
                }
                list.addView(line);
            }
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        scroll.addView(list);
        content.addView(scroll, new LinearLayout.LayoutParams(-1, px(540)));

        LinearLayout choices = row();
        choices.setPadding(0, px(8), 0, 0);
        choices.addView(action("全选", () -> {
                    for (CheckBox box : boxes) box.setChecked(true);
                }),
                new LinearLayout.LayoutParams(0, px(54), 1f));
        choices.addView(action("清空，改用自动推荐", () -> {
                    for (CheckBox box : boxes) box.setChecked(false);
                }),
                new LinearLayout.LayoutParams(0, px(54), 1f));
        content.addView(choices, new LinearLayout.LayoutParams(-1, -2));

        TextView title = text("今日菜谱", 30, AMBER, true);
        title.setPadding(px(30), px(18), px(30), 0);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setCustomTitle(title)
                .setView(content)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null)
                .create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
                List<String> picked = new ArrayList<>();
                for (CheckBox box : boxes) {
                    if (box.isChecked()) {
                        picked.add((String) box.getTag());
                    }
                }
                try {
                    store.saveRecipes(menu.recipes, picked);
                    showPrices();
                    toast("今日菜谱已更新");
                    dialog.dismiss();
                } catch (MenuStore.Conflict error) {
                    toast("菜谱已变化，请重新打开选择。");
                    dialog.dismiss();
                } catch (IllegalArgumentException error) {
                    toast(error.getMessage());
                } catch (IOException error) {
                    toast("无法保存菜谱，请重试。");
                }
            });
            if (!boxes.isEmpty()) {
                boxes.get(0).requestFocus();
            }
        });
        present(dialog);
    }

    private static String recipeSelectionLabel(int count) {
        return count == 0 ? "自动推荐 · 可勾选想轮播的菜谱" : "已选 " + count + " 道 · 保存后开始轮播";
    }

    /** 遥控器选菜谱的勾选项：聚焦时整格变琥珀色、字变深色，离远了也能一眼看到停在哪。 */
    private CheckBox recipeBox(Recipe recipe) {
        CheckBox box = new CheckBox(this);
        box.setText(recipe.name + " · " + recipe.cookingLabel());
        box.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(23));
        box.setTag(recipe.name);
        box.setPadding(px(10), 0, px(8), 0);
        StateListDrawable background = new StateListDrawable();
        GradientDrawable focused = card(AMBER, 10);
        focused.setStroke(px(2), Color.rgb(255, 236, 190));
        background.addState(new int[]{android.R.attr.state_focused}, focused);
        background.addState(new int[]{}, card(Color.TRANSPARENT, 10));
        box.setBackground(background);
        box.setTextColor(new ColorStateList(new int[][]{
                {android.R.attr.state_focused}, {}}, new int[]{INK, PAPER}));
        box.setButtonTintList(new ColorStateList(new int[][]{
                {android.R.attr.state_focused}, {}}, new int[]{INK, Color.rgb(207, 224, 210)}));
        return box;
    }

    private static String roleName(Recipe.Role role) {
        if (role == Recipe.Role.COLD) {
            return "凉菜";
        }
        if (role == Recipe.Role.STIR) {
            return "炒菜";
        }
        return "炖菜";
    }

    private void openRemoteEditor() {
        openRemoteGroups(store.snapshot());
    }

    private void openRemoteGroups(MenuStore.Menu menu) {
        int count = menu.items.size();
        if (count <= REMOTE_GROUP_SIZE) {
            openRemoteItems(menu, 0, count);
            return;
        }
        String[] groups = new String[(count + REMOTE_GROUP_SIZE - 1) / REMOTE_GROUP_SIZE];
        for (int index = 0; index < groups.length; index++) {
            int start = index * REMOTE_GROUP_SIZE;
            int end = Math.min(start + REMOTE_GROUP_SIZE, count);
            groups[index] = (start + 1) + "–" + end + "  "
                    + menu.items.get(start).name + " 至 " + menu.items.get(end - 1).name;
        }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("选择菜品范围")
                .setItems(groups, (picked, group) -> openRemoteItems(menu,
                        group * REMOTE_GROUP_SIZE, Math.min((group + 1) * REMOTE_GROUP_SIZE, count)))
                .setNegativeButton("返回", null).create();
        present(dialog);
    }

    private void openRemoteItems(MenuStore.Menu menu, int start, int end) {
        String[] labels = new String[end - start];
        for (int index = 0; index < labels.length; index++) {
            MenuStore.Item item = menu.items.get(start + index);
            labels[index] = item.name + "  " + item.price + " 元/" + item.unit
                    + (item.soldOut ? "  ·  售罄" : "");
        }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("选择要改价的菜")
                .setItems(labels, (picked, index) -> editRemoteRow(menu, start + index))
                .setNegativeButton("返回", (picked, button) -> {
                    if (menu.items.size() > REMOTE_GROUP_SIZE) openRemoteGroups(menu);
                }).create();
        present(dialog);
    }

    private void editRemoteRow(MenuStore.Menu menu, int index) {
        MenuStore.Item item = menu.items.get(index);
        LinearLayout content = column();
        content.setPadding(px(42), px(10), px(42), px(10));
        EditText price = new EditText(this);
        price.setSingleLine();
        price.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        price.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        price.setText(item.price);
        price.setSelectAllOnFocus(true);
        price.setContentDescription("价格，元每" + item.unit);
        price.setId(View.generateViewId());
        content.addView(price, new LinearLayout.LayoutParams(-1, -2));
        CheckBox sold = new CheckBox(this);
        sold.setText("售罄");
        sold.setChecked(item.soldOut);
        sold.setId(View.generateViewId());
        sold.setFocusable(true);
        sold.setNextFocusUpId(price.getId());
        content.addView(sold);
        price.setOnKeyListener((view, key, event) -> {
            if (key == KeyEvent.KEYCODE_DPAD_DOWN && event.getAction() == KeyEvent.ACTION_DOWN) {
                return sold.requestFocus();
            }
            return false;
        });
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(item.name + " · 元/" + item.unit).setView(content)
                .setNegativeButton("取消", null)
                .setPositiveButton(menu.isPublished() ? "保存" : "保存草稿", null).create();
        dialog.setOnShowListener(ignored -> {
            Button save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            save.setNextFocusUpId(sold.getId());
            sold.setNextFocusDownId(save.getId());
            save.setOnClickListener(view -> {
                List<MenuStore.Item> items = new ArrayList<>(menu.items);
                items.set(index, new MenuStore.Item(item.name, price.getText().toString(),
                        item.unit, sold.isChecked(), item.featured));
                if (saveFromRemote(menu.revision, items, menu.recipes, false, null)) {
                    dialog.dismiss();
                    offerPublish(store.snapshot());
                }
            });
        });
        present(dialog);
    }

    private void offerPublish(MenuStore.Menu saved) {
        if (saved.isPublished()) {
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("草稿已保存")
                .setMessage("可以继续核对实际价格，再发布到顾客屏。")
                .setNegativeButton("稍后", null)
                .setPositiveButton("继续核价", (ignored, which) -> confirmPricePage(saved, saved.items, 0))
                .create();
        present(dialog);
    }

    private boolean saveFromRemote(long revision, List<MenuStore.Item> items,
                                   List<String> recipes, boolean publish, String successMessage) {
        try {
            MenuStore.Menu saved = store.save(revision, items, recipes, publish);
            showPrices();
            toast(successMessage != null ? successMessage
                    : saved.isPublished() ? "菜价已上屏" : "草稿已保存，请核对后发布");
            return true;
        } catch (MenuStore.Conflict error) {
            toast("菜价已经变更，请返回重试。");
        } catch (IllegalArgumentException error) {
            toast(error.getMessage());
        } catch (IOException error) {
            toast("无法保存菜价，请重试。");
        }
        return false;
    }

    private int px(float size) {
        return Math.max(1, Math.round(size * scale));
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        return new LinearLayout(this);
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(size));
        view.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        return view;
    }

    private GradientDrawable card(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(px(radius));
        return shape;
    }

    /** 页脚按钮沿用原配色，聚焦时用描边区分当前选项。 */
    private Button ghostAction(String title, Runnable run, boolean onWhite) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(22));
        button.setPadding(0, 0, 0, 0);
        int surface = onWhite ? Color.rgb(236, 243, 239) : Color.rgb(30, 69, 54);
        GradientDrawable normal = card(surface, 12);
        GradientDrawable focused = card(onWhite ? Color.rgb(255, 239, 209) : surface, 12);
        focused.setStroke(px(2), onWhite ? ORANGE : AMBER);
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_focused}, focused);
        background.addState(new int[]{}, normal);
        button.setBackground(background);
        button.setTextColor(new ColorStateList(new int[][]{
                {android.R.attr.state_focused}, {}},
                new int[]{onWhite ? INK : AMBER, onWhite ? INK : MUTED}));
        button.setOnClickListener(view -> run.run());
        return button;
    }

    private Button action(String title, Runnable run) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(26));
        button.setPadding(0, 0, 0, 0);
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_focused}, card(AMBER, 12));
        background.addState(new int[]{}, card(Color.rgb(47, 75, 57), 12));
        button.setBackground(background);
        button.setTextColor(new ColorStateList(new int[][]{
                {android.R.attr.state_focused}, {}}, new int[]{INK, PAPER}));
        button.setOnClickListener(view -> run.run());
        return button;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
