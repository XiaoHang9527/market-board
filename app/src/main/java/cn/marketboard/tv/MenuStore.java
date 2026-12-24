package cn.marketboard.tv;

import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class MenuStore {
    private static final String TAG = "MarketBoardStore";
    /** 合法数据实测上限约 14.3KB，这里留足余量，避免正常数据被误判成“文件过大”。 */
    private static final int MAX_FILE_BYTES = 65536;
    private static final int SCHEMA_VERSION = 1;
    static final int MAX_ITEMS = 48;
    static final int MAX_FEATURED = 3;
    private static final int MAX_NAME_HISTORY = 100;
    static final String[] UNITS = {"斤", "公斤", "把", "袋", "个", "份"};
    static final List<String> COMMON_NAMES = Collections.unmodifiableList(Arrays.asList(
            "大白菜", "小白菜", "上海青", "生菜", "油麦菜", "菠菜", "空心菜", "苋菜",
            "茼蒿", "韭菜", "芹菜", "香菜", "娃娃菜", "包菜", "紫甘蓝", "菜心", "芥蓝",
            "西兰花", "花菜", "莴笋", "油菜", "芥菜", "蒜薹", "韭黄",
            "番茄", "西红柿", "青椒", "尖椒", "小米椒", "彩椒", "茄子", "黄瓜", "丝瓜",
            "苦瓜", "西葫芦", "冬瓜", "南瓜", "佛手瓜", "秋葵", "玉米",
            "四季豆", "豇豆", "扁豆", "荷兰豆", "豌豆", "毛豆", "蚕豆", "绿豆芽", "黄豆芽",
            "土豆", "红薯", "山药", "芋头", "莲藕", "白萝卜", "胡萝卜", "水萝卜", "竹笋",
            "洋葱", "大葱", "小葱", "大蒜", "生姜", "蒜苗", "香菇", "平菇", "金针菇",
            "杏鲍菇", "口蘑", "蟹味菇", "海鲜菇"));

    static final class Item {
        final String name;
        final String price;
        final String unit;
        final boolean soldOut;
        final boolean featured;

        Item(String name, String price, String unit, boolean soldOut) {
            this(name, price, unit, soldOut, false);
        }

        Item(String name, String price, String unit, boolean soldOut, boolean featured) {
            this.name = name.trim();
            this.price = price.trim();
            this.unit = unit;
            this.soldOut = soldOut;
            this.featured = featured;
        }
    }

    /** 上一份已发布菜单的快照，支撑「沿用上次价格」和「恢复到上次发布」。 */
    static final class Published {
        final String date;
        final List<Item> items;
        final String updatedAt;

        Published(String date, List<Item> items, String updatedAt) {
            this.date = date;
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.updatedAt = updatedAt == null ? "" : updatedAt;
        }
    }

    static final class Menu {
        final long revision;
        final String confirmedDate;
        final List<Item> items;
        final List<String> nameHistory;
        /** 店主选好的菜谱名，和左侧菜价无关；为空表示自动推荐。 */
        final List<String> recipes;
        /** 最近一次保存的时间（HH:mm），用于屏幕上的“几点更新”。 */
        final String updatedAt;
        /** 上一份已发布菜单；还没发布过时为 null。 */
        final Published previous;
        /** 只有最近一次操作是导入时，才可撤销到这份完整状态。 */
        final Menu beforeImport;
        final boolean needsReview;

        Menu(long revision, String confirmedDate, List<Item> items, List<String> nameHistory,
             List<String> recipes, String updatedAt) {
            this(revision, confirmedDate, items, nameHistory, recipes, updatedAt, null);
        }

        Menu(long revision, String confirmedDate, List<Item> items, List<String> nameHistory,
             List<String> recipes, String updatedAt, Published previous) {
            this(revision, confirmedDate, items, nameHistory, recipes, updatedAt, previous, null);
        }

        Menu(long revision, String confirmedDate, List<Item> items, List<String> nameHistory,
             List<String> recipes, String updatedAt, Published previous, Menu beforeImport) {
            this(revision, confirmedDate, items, nameHistory, recipes, updatedAt, previous, beforeImport, false);
        }

        Menu(long revision, String confirmedDate, List<Item> items, List<String> nameHistory,
             List<String> recipes, String updatedAt, Published previous, Menu beforeImport, boolean needsReview) {
            this.needsReview = needsReview;
            this.revision = revision;
            this.confirmedDate = confirmedDate;
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.nameHistory = Collections.unmodifiableList(new ArrayList<>(nameHistory));
            this.recipes = Collections.unmodifiableList(new ArrayList<>(recipes));
            this.updatedAt = updatedAt;
            this.previous = previous;
            this.beforeImport = beforeImport;
        }

        boolean isPublished() {
            return !needsReview && !confirmedDate.isEmpty();
        }
    }

    static final class Conflict extends Exception {}

    private final AtomicFile file;
    private Menu menu;
    private boolean recoveredFromCorruption;
    private int recoveredRows;
    private int skippedRows;

    MenuStore(File directory) throws IOException {
        file = new AtomicFile(new File(directory, "menu.json"));
        try {
            menu = load();
            if (recoveredFromCorruption) saveRecovery();
        } catch (IOException error) {
            // 文件损坏时先留下现场，再用示例价继续开：宁可显示“待更新”，也不能让菜牌打不开。
            Log.w(TAG, "menu.json unreadable, reset to sample menu", error);
            menu = sampleMenu();
            recoveredFromCorruption = true;
            saveRecovery();
        }
    }

    /** 是否因文件损坏被重置为示例菜单；界面据此提示摊主重新核价。 */
    boolean recoveredFromCorruption() {
        return recoveredFromCorruption;
    }

    String recoveryMessage() {
        if (!recoveredFromCorruption) return "";
        if (recoveredRows == 0) return "未能读取原菜价，已载入待核对的示例价。";
        return "已找回 " + recoveredRows + " 样菜"
                + (skippedRows == 0 ? "。" : "，跳过 " + skippedRows + " 条无法使用的记录。")
                + "请核对后发布。";
    }

    synchronized Menu snapshot() {
        return menu;
    }

    synchronized Menu save(long revision, List<Item> items, List<String> recipes,
                           boolean publish) throws IOException, Conflict {
        checkRevision(revision);
        validate(items);
        validateRecipes(recipes);
        boolean onBoard = publish || menu.isPublished();
        boolean pricesChanged = (onBoard && !menu.isPublished()) || !sameItems(items, menu.items);
        if (!pricesChanged && menu.recipes.equals(recipes)) return menu;
        String confirmed = onBoard && pricesChanged ? today() : menu.confirmedDate;
        return commit(new Menu(menu.revision + 1, confirmed, items,
                rememberNames(items, menu.nameHistory), recipes, pricesChanged ? now() : menu.updatedAt,
                pricesChanged ? nextPrevious(menu) : menu.previous, null, menu.needsReview && !publish));
    }

    synchronized Menu saveRecipes(List<String> expected, List<String> recipes) throws IOException, Conflict {
        if (!menu.recipes.equals(expected)) {
            throw new Conflict();
        }
        validateRecipes(recipes);
        if (menu.recipes.equals(recipes)) {
            return menu;
        }
        return commit(new Menu(menu.revision + 1, menu.confirmedDate, menu.items,
                menu.nameHistory, recipes, menu.updatedAt, menu.previous, null, menu.needsReview));
    }

    synchronized void saveRecipes(long revision, List<String> recipes) throws IOException, Conflict {
        checkRevision(revision);
        saveRecipes(menu.recipes, recipes);
    }

    private void checkRevision(long revision) throws Conflict {
        if (menu.revision != revision) {
            throw new Conflict();
        }
    }

    private Menu commit(Menu next) throws IOException {
        write(next);
        menu = next;
        return next;
    }

    static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
    }

    /** 导出当前菜价，供手机页下载备份。 */
    synchronized String backupJson() throws IOException {
        try {
            return encodeMenu(menu).toString();
        } catch (JSONException error) {
            throw new IOException("无法生成菜价备份", error);
        }
    }

    static Menu readMigrationMenu(JSONObject document, Menu target) throws JSONException, IOException {
        if (document.getInt("schemaVersion") != SCHEMA_VERSION) {
            throw new IOException("备份中的菜价版本不兼容。");
        }
        String date = document.getString("confirmedDate");
        if (!date.isEmpty() && !date.equals(storedDate(date))) {
            throw new IOException("备份中的菜价日期无效。");
        }
        return decodeMenu(document, target.revision + 1, date, null);
    }

    synchronized JSONObject migrationJournal() throws IOException {
        try {
            return encodeFullMenu(menu);
        } catch (JSONException error) {
            throw new IOException("无法保留恢复前的菜价。", error);
        }
    }

    synchronized void writeMigrationMenu(Menu expected, Menu imported) throws IOException, Conflict {
        checkRevision(expected.revision);
        write(imported);
    }

    synchronized void finishMigrationMenu(Menu imported) {
        menu = imported;
        recoveredFromCorruption = false;
    }

    /** 用备份覆盖当前菜价；版本号继续递增，避免和手机页旧草稿冲突。 */
    synchronized Menu restore(long revision, String json) throws IOException, Conflict {
        checkRevision(revision);
        Menu restored;
        try {
            JSONObject data = new JSONObject(json);
            String confirmed = storedDate(data.optString("confirmedDate", ""));
            Menu imported = decodeMenu(data, menu.revision + 1, confirmed, null);
            Published preImport = nextPrevious(menu);
            Menu undo = new Menu(menu.revision, menu.confirmedDate, menu.items, menu.nameHistory,
                    menu.recipes, menu.updatedAt, menu.previous, null, menu.needsReview);
            restored = new Menu(imported.revision, confirmed, imported.items, imported.nameHistory,
                    imported.recipes, imported.updatedAt, preImport != null ? preImport : imported.previous, undo, imported.needsReview);
        } catch (JSONException error) {
            throw new IOException("备份内容无法读取", error);
        }
        return commit(restored);
    }

    synchronized Menu undoImport(long revision) throws IOException, Conflict {
        checkRevision(revision);
        Menu before = menu.beforeImport;
        if (before == null) {
            throw new IllegalStateException("没有可撤销的导入，或导入后已保存过改动。");
        }
        return commit(new Menu(menu.revision + 1, before.confirmedDate, before.items,
                before.nameHistory, before.recipes, before.updatedAt, before.previous, null, before.needsReview));
    }

    /** 跨日继续展示已发布的价格。旧版草稿保存前，沿用最近发布的快照。 */
    static Published lastPublished(Menu menu) {
        if (menu.needsReview) return null;
        if (menu.isPublished()) {
            return new Published(menu.confirmedDate, menu.items, menu.updatedAt);
        }
        return menu.previous;
    }

    static boolean canRestorePrevious(Menu menu) {
        return menu.previous != null && !sameItems(menu.previous.items, menu.items);
    }

    /** 把价格改回上一份已发布的内容。 */
    synchronized Menu restorePrevious(long revision) throws IOException, Conflict {
        checkRevision(revision);
        Published previous = menu.previous;
        if (!canRestorePrevious(menu)) {
            throw new IllegalStateException("还没有可恢复的上次发布。");
        }
        validate(previous.items);
        return commit(new Menu(menu.revision + 1, today(), previous.items,
                rememberNames(previous.items, menu.nameHistory), menu.recipes, now(), previous));
    }

    static List<String> soldOutNames(List<Item> items) {
        List<String> names = new ArrayList<>();
        for (Item item : items) {
            if (item.soldOut) {
                names.add(item.name);
            }
        }
        return names;
    }

    static List<Item> restocked(List<Item> items) {
        List<Item> updated = new ArrayList<>();
        for (Item item : items) {
            updated.add(item.soldOut
                    ? new Item(item.name, item.price, item.unit, false, item.featured) : item);
        }
        return updated;
    }

    /** 两份价目表是否完全一致（菜名、价格、单位、售罄、主推）。 */
    static boolean sameItems(List<Item> left, List<Item> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (int index = 0; index < left.size(); index++) {
            Item first = left.get(index);
            Item second = right.get(index);
            if (!first.name.equals(second.name) || !first.price.equals(second.price)
                    || !first.unit.equals(second.unit) || first.soldOut != second.soldOut
                    || first.featured != second.featured) {
                return false;
            }
        }
        return true;
    }

    static void validate(List<Item> items) {
        if (items.isEmpty() || items.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("请填写 1 到 " + MAX_ITEMS + " 样菜。");
        }
        List<String> names = new ArrayList<>();
        int featuredCount = 0;
        for (Item item : items) {
            validateItem(item);
            if (names.contains(item.name)) {
                throw new IllegalArgumentException("菜名重复，请检查「" + item.name + "」。");
            }
            names.add(item.name);
            if (item.featured && ++featuredCount > MAX_FEATURED) {
                throw new IllegalArgumentException("最多可设置 " + MAX_FEATURED + " 项主推菜。");
            }
        }
    }

    private static final String PRICE_PATTERN = "(?:0|[1-9][0-9]{0,2})(?:\\.[0-9]{1,2})?";

    static String adjustedPrice(String price, int cents) {
        if (!price.matches(PRICE_PATTERN)) throw new IllegalArgumentException("请先填好价格，最多两位小数。");
        java.math.BigDecimal result = new java.math.BigDecimal(price).add(java.math.BigDecimal.valueOf(cents, 2));
        if (result.signum() < 0 || result.compareTo(java.math.BigDecimal.valueOf(1000)) >= 0) {
            throw new IllegalArgumentException("价格范围为 0 到 999.99 元。");
        }
        return result.stripTrailingZeros().toPlainString();
    }

    private static void validateItem(Item item) {
        if (!isValidName(item.name)) {
            throw new IllegalArgumentException("菜名请填 1 到 12 个字。");
        }
        if (!item.price.matches(PRICE_PATTERN)) {
            throw new IllegalArgumentException("请检查「" + item.name + "」的价格，最多两位小数。");
        }
        if (!Arrays.asList(UNITS).contains(item.unit)) {
            throw new IllegalArgumentException("请选择「" + item.name + "」的计价单位。");
        }
    }

    /** 手选可以包含任意内置菜谱，每道只选一次。 */
    static void validateRecipes(List<String> recipes) {
        List<String> names = new ArrayList<>();
        for (String name : recipes) {
            if (Recipe.byName(name) == null) {
                throw new IllegalArgumentException("没有找到菜谱「" + name + "」。");
            }
            if (names.contains(name)) {
                throw new IllegalArgumentException("菜谱重复，请检查「" + name + "」。");
            }
            names.add(name);
        }
    }

    private static boolean isValidName(String name) {
        return !name.isEmpty() && name.length() <= 12 && !name.matches("(?s).*\\p{Cntrl}.*");
    }

    private static List<String> rememberNames(List<Item> items, List<String> previous) {
        Set<String> names = new LinkedHashSet<>();
        for (Item item : items) {
            if (!COMMON_NAMES.contains(item.name)) {
                names.add(item.name);
            }
        }
        for (String name : previous) {
            if (names.size() >= MAX_NAME_HISTORY) {
                break;
            }
            if (isValidName(name) && !COMMON_NAMES.contains(name)) {
                names.add(name);
            }
        }
        return new ArrayList<>(names);
    }

    private Menu load() throws IOException {
        try (InputStream input = file.openRead()) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                bytes.write(buffer, 0, count);
                if (bytes.size() > MAX_FILE_BYTES) {
                    throw new IOException("菜价文件过大");
                }
            }
            JSONObject data = new JSONObject(bytes.toString("UTF-8"));
            long revision = data.optLong("revision", -1);
            String rawDate = data.optString("confirmedDate", "");
            String date = storedDate(rawDate);
            JSONArray array = data.optJSONArray("items");
            if (rawDate.equals(date) && revision >= 0 && revision < Long.MAX_VALUE - 1) {
                try {
                    return decodeMenu(data, revision, date,
                            decodeBeforeImport(data.optJSONObject("beforeImport"), revision));
                } catch (JSONException | IllegalArgumentException invalid) {
                    // Read rows individually if the stored menu no longer passes current rules.
                }
            }
            List<Item> items = readUsableItems(array);
            int dropped = array == null ? 0 : array.length() - items.size();
            JSONObject previous = data.optJSONObject("previous");
            if (items.isEmpty() && previous != null) {
                items = readUsableItems(previous.optJSONArray("items"));
            }
            if (items.isEmpty()) throw new IOException("没有可读取的菜价");
            long next = Math.max(System.currentTimeMillis(), revision >= Long.MAX_VALUE - 1 ? 0 : revision + 1);
            data.put("needsReview", true);
            Menu recovered = decodeMenu(data, next, "", null, items);
            recoveredFromCorruption = true;
            recoveredRows = items.size();
            skippedRows = dropped;
            return recovered;
        } catch (FileNotFoundException missing) {
            return sampleMenu();
        } catch (JSONException | IllegalArgumentException invalid) {
            throw new IOException("菜价文件无法读取", invalid);
        }
    }

    private static Menu decodeBeforeImport(JSONObject data, long revision) {
        if (data == null || data.optLong("revision", -1) != revision - 1) {
            return null;
        }
        try {
            return decodeMenu(data, revision - 1, data.getString("confirmedDate"), null);
        } catch (JSONException | IllegalArgumentException error) {
            Log.w(TAG, "Cannot read the pre-import menu", error);
            return null;
        }
    }

    private static Menu decodeMenu(JSONObject data, long revision, String confirmedDate, Menu before)
            throws JSONException {
        return decodeMenu(data, revision, confirmedDate, before, decodeItems(data.getJSONArray("items")));
    }

    private static Menu decodeMenu(JSONObject data, long revision, String confirmedDate, Menu before,
                                   List<Item> items) {
        List<String> names = new ArrayList<>();
        JSONArray history = data.optJSONArray("nameHistory");
        if (history != null) {
            for (int index = 0; index < history.length(); index++) {
                names.add(history.optString(index, ""));
            }
        }
        List<String> recipes = new ArrayList<>();
        JSONArray storedRecipes = data.optJSONArray("recipes");
        if (storedRecipes != null) {
            for (int index = 0; index < storedRecipes.length(); index++) {
                String name = storedRecipes.optString(index, "");
                if (Recipe.byName(name) != null && !recipes.contains(name)) {
                    recipes.add(name);
                }
            }
        }
        return new Menu(revision, confirmedDate, items, rememberNames(items, names), recipes,
                data.optString("updatedAt", ""), parsePublished(data.optJSONObject("previous")), before,
                data.optBoolean("needsReview", false));
    }

    private static List<Item> decodeItems(JSONArray array) throws JSONException {
        List<Item> items = new ArrayList<>();
        for (int index = 0; index < array.length(); index++) {
            JSONObject row = array.getJSONObject(index);
            items.add(decodeItem(row));
        }
        validate(items);
        return items;
    }

    private static Item decodeItem(JSONObject row) throws JSONException {
        return new Item(row.getString("name"), row.getString("price"), row.getString("unit"),
                row.optBoolean("soldOut"), row.optBoolean("featured"));
    }

    private static List<Item> readUsableItems(JSONArray array) {
        List<Item> items = new ArrayList<>();
        if (array == null) return items;
        Set<String> names = new LinkedHashSet<>();
        int featured = 0;
        for (int index = 0; index < array.length() && items.size() < MAX_ITEMS; index++) {
            try {
                Item item = decodeItem(array.getJSONObject(index));
                validateItem(item);
                if (!names.add(item.name)) continue;
                if (item.featured && featured == MAX_FEATURED) {
                    item = new Item(item.name, item.price, item.unit, item.soldOut, false);
                }
                if (item.featured) featured++;
                items.add(item);
            } catch (JSONException | IllegalArgumentException ignored) {
                // Keep the other rows available for price review.
            }
        }
        return items;
    }

    private static String storedDate(String value) {
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return "";
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        format.setLenient(false);
        try {
            format.parse(value);
            return value;
        } catch (ParseException error) {
            return "";
        }
    }

    /** 首次安装或文件损坏后使用的示例价：屏幕显示“待更新”，摊主核价后才会亮价。 */
    private static Menu sampleMenu() {
        return new Menu(0, "", Arrays.asList(
                new Item("番茄", "3.5", "斤", false),
                new Item("青椒", "4", "斤", false),
                new Item("土豆", "2.5", "斤", false)), Collections.emptyList(),
                Collections.emptyList(), "");
    }

    File lastDamagedBackup() {
        File[] copies = file.getBaseFile().getParentFile().listFiles((dir, name) ->
                name.startsWith("menu.json.bad-"));
        File latest = null;
        if (copies != null) {
            for (File copy : copies) {
                if (copy.isFile() && (latest == null || copy.lastModified() > latest.lastModified()
                        || (copy.lastModified() == latest.lastModified()
                        && copy.getName().compareTo(latest.getName()) > 0))) {
                    latest = copy;
                }
            }
        }
        return latest;
    }

    private void saveRecovery() {
        File base = file.getBaseFile();
        if (!base.isFile()) return;
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        File broken = null;
        try (InputStream input = file.openRead()) {
            broken = File.createTempFile("menu.json.bad-" + stamp + "-", ".json", base.getParentFile());
            try (FileOutputStream output = new FileOutputStream(broken)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                output.getFD().sync();
            }
        } catch (IOException error) {
            if (broken != null) broken.delete();
            Log.w(TAG, "Cannot keep damaged menu.json", error);
            return;
        }
        try {
            write(menu);
        } catch (IOException error) {
            Log.w(TAG, "Cannot save recovered menu", error);
        }
    }

    /**
     * 保存后要保留的「上一份发布」：保存前只要是已发布状态，它就代表最近一次发布，
     * 无论这次是发布还是存草稿，都记下来——否则跨日先存草稿再沿用，会取到前天的价格。
     */
    private static Published nextPrevious(Menu before) {
        if (!before.isPublished()) {
            return before.previous;
        }
        return new Published(before.confirmedDate, before.items, before.updatedAt);
    }

    /** 从 JSON 读上一份发布快照；格式不对就当没有，不影响菜牌打开。 */
    private static Published parsePublished(JSONObject data) {
        if (data == null) {
            return null;
        }
        try {
            String date = storedDate(data.optString("date", ""));
            JSONArray array = data.optJSONArray("items");
            if (date.isEmpty() || array == null) {
                return null;
            }
            return new Published(date, decodeItems(array), data.optString("updatedAt", ""));
        } catch (JSONException | IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String now() {
        return new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date());
    }

    private void write(Menu value) throws IOException {
        byte[] encoded;
        try {
            encoded = encodeFullMenu(value).toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException error) {
            throw new IOException("菜价无法保存", error);
        }
        if (encoded.length > MAX_FILE_BYTES) {
            throw new IOException("菜价文件过大");
        }
        FileOutputStream stream = file.startWrite();
        try {
            stream.write(encoded);
            stream.getFD().sync();
            file.finishWrite(stream);
        } catch (IOException | RuntimeException error) {
            file.failWrite(stream);
            throw error;
        }
    }

    private static JSONArray encodeItems(List<Item> items) throws JSONException {
        JSONArray array = new JSONArray();
        for (Item item : items) {
            JSONObject row = new JSONObject();
            row.put("name", item.name);
            row.put("price", item.price);
            row.put("unit", item.unit);
            row.put("soldOut", item.soldOut);
            row.put("featured", item.featured);
            array.put(row);
        }
        return array;
    }

    private static JSONObject encodeFullMenu(Menu value) throws JSONException {
        JSONObject data = encodeMenu(value);
        if (value.beforeImport != null) {
            data.put("beforeImport", encodeMenu(value.beforeImport));
        }
        return data;
    }

    private static JSONObject encodeMenu(Menu value) throws JSONException {
        JSONObject data = new JSONObject();
        data.put("schemaVersion", SCHEMA_VERSION);
        data.put("revision", value.revision);
        data.put("confirmedDate", value.confirmedDate);
        if (value.needsReview) data.put("needsReview", true);
        data.put("items", encodeItems(value.items));
        data.put("nameHistory", new JSONArray(value.nameHistory));
        data.put("recipes", new JSONArray(value.recipes));
        data.put("updatedAt", value.updatedAt);
        if (value.previous != null) {
            JSONObject previous = new JSONObject();
            previous.put("date", value.previous.date);
            previous.put("updatedAt", value.previous.updatedAt);
            previous.put("items", encodeItems(value.previous.items));
            data.put("previous", previous);
        }
        return data;
    }
}
