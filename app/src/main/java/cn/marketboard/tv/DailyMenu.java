package cn.marketboard.tv;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 右侧今日菜谱：店主在手机编辑页勾选，和左侧菜价各自独立、互不关联。
 * 一道都没勾选时，按日期自动推荐三道（一凉、一炒、一炖）。
 */
final class DailyMenu {
    /** 自动推荐时每三天换一批，同一批的三天里保持不变。 */
    static final int BATCH_DAYS = 3;
    private static final String SEPARATOR = " · ";
    private static final long DAY_MILLIS = 86_400_000L;

    static final class Entry {
        final Recipe recipe;

        Entry(Recipe recipe) {
            this.recipe = recipe;
        }
    }

    private final List<Entry> entries;
    private final boolean chosen;

    private DailyMenu(List<Entry> entries, boolean chosen) {
        this.entries = Collections.unmodifiableList(entries);
        this.chosen = chosen;
    }

    /** selected 是店主勾选的菜名；为空时按日期自动推荐。 */
    static DailyMenu of(List<String> selected, String day) {
        List<Recipe> picked = new ArrayList<>();
        if (selected != null) {
            for (String name : selected) {
                Recipe recipe = Recipe.byName(name);
                if (recipe != null && !picked.contains(recipe)) {
                    picked.add(recipe);
                }
            }
        }
        boolean chosen = !picked.isEmpty();
        if (!chosen) {
            picked = autoPick(day);
        }
        List<Entry> entries = new ArrayList<>();
        for (Recipe recipe : picked) {
            entries.add(new Entry(recipe));
        }
        return new DailyMenu(entries, chosen);
    }

    /** 没勾选时自动推荐：按批次一轮换一道，尽量不重复主料。 */
    private static List<Recipe> autoPick(String day) {
        int batch = batch(day);
        List<Recipe> picked = new ArrayList<>();
        for (Recipe.Role role : Recipe.Role.values()) {
            List<Recipe> pool = new ArrayList<>();
            for (Recipe recipe : Recipe.BUILT_IN) {
                if (recipe.role == role) {
                    pool.add(recipe);
                }
            }
            Collections.sort(pool, (left, right) ->
                    Integer.compare(stableOrder(left.name), stableOrder(right.name)));
            if (pool.isEmpty()) continue;
            Recipe pick = pool.get(Math.floorMod(batch, pool.size()));
            if (sharesMain(pick, picked)) {
                for (int step = 1; step < pool.size(); step++) {
                    Recipe alternate = pool.get(Math.floorMod(batch + step, pool.size()));
                    if (!sharesMain(alternate, picked)) {
                        pick = alternate;
                        break;
                    }
                }
            }
            picked.add(pick);
        }
        Collections.sort(picked, (left, right) ->
                Integer.compare(left.role.ordinal(), right.role.ordinal()));
        return picked;
    }

    private static boolean sharesMain(Recipe recipe, List<Recipe> picked) {
        for (Recipe other : picked) {
            for (Recipe.Main left : recipe.main) {
                for (Recipe.Main right : other.main) {
                    if (left.name.equals(right.name)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 同一批次的日期得到同一个批次号；每 BATCH_DAYS 天进一批。 */
    static int batch(String day) {
        long index;
        try {
            if (day == null || !day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return 0;
            SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
            format.setLenient(false);
            // 转换的是日历日期。用 UTC 保证夏令时切换不影响批次号。
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            index = format.parse(day).getTime() / DAY_MILLIS;
        } catch (ParseException | RuntimeException error) {
            index = 0;
        }
        return (int) Math.floorDiv(index, BATCH_DAYS);
    }

    /** 与日期无关的稳定排序，保证同一批每次排出来的顺序一致。 */
    private static int stableOrder(String name) {
        return name.hashCode();
    }

    /** 店主是否手选过（false 表示这是自动推荐）。 */
    boolean isChosen() {
        return chosen;
    }

    boolean isEmpty() {
        return entries.isEmpty();
    }

    int size() {
        return entries.size();
    }

    Entry at(int index) {
        return entries.get(index);
    }

    /** 主料用量加配料用量，例如“黄瓜 350 克 · 大蒜 3 瓣”。 */
    String ingredientLine(Entry entry) {
        StringBuilder line = new StringBuilder();
        for (Recipe.Main main : entry.recipe.main) {
            if (line.length() > 0) {
                line.append(SEPARATOR);
            }
            line.append(main.name).append(' ').append(main.grams).append(" 克");
        }
        for (String extra : entry.recipe.extra) {
            if (line.length() > 0) {
                line.append(SEPARATOR);
            }
            line.append(extra);
        }
        return line.toString();
    }

    String shareText() {
        if (entries.isEmpty()) {
            return "今日菜谱准备中，欢迎到摊前看看。";
        }
        StringBuilder text = new StringBuilder("【今日菜谱】");
        for (int index = 0; index < entries.size(); index++) {
            if (index > 0) {
                text.append("、");
            }
            Entry entry = entries.get(index);
            text.append(entry.recipe.name).append("（").append(ingredients(entry))
                    .append("，").append(entry.recipe.cookingLabel()).append("）");
        }
        return text.append("。做法简单，欢迎来挑。").toString();
    }

    private static String ingredients(Entry entry) {
        StringBuilder line = new StringBuilder();
        for (Recipe.Main main : entry.recipe.main) {
            if (line.length() > 0) {
                line.append("、");
            }
            line.append(main.name).append(' ').append(main.grams).append(" 克");
        }
        for (String extra : entry.recipe.extra) {
            if (line.length() > 0) {
                line.append("、");
            }
            line.append(extra);
        }
        return line.toString();
    }
}
