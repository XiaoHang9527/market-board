package cn.marketboard.tv;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

final class Recipe {
    /** 一餐的搭配：一凉、一炒、一炖。 */
    enum Role {
        COLD, STIR, STEW
    }

    /** 主料和一道菜的参考用量。 */
    static final class Main {
        final String name;
        final int grams;

        Main(String name, int grams) {
            this.name = name;
            this.grams = grams;
        }
    }

    /**
     * 内置菜谱库。主料只写菜摊常卖的菜，鸡蛋、葱姜蒜和调料都算配料。
     * 店主可以勾选任意数量的内置菜谱；不选时电视按日期自动推荐一凉、一炒、一炖。
     */
    static final List<Recipe> BUILT_IN = Collections.unmodifiableList(Arrays.asList(
            // 凉菜
            new Recipe("凉拌拍黄瓜", Role.COLD, 5, "黄瓜拍裂切段，加蒜末、生抽和醋拌匀。",
                    "smashed-cucumber.jpg",
                    new Main[]{new Main("黄瓜", 350)},
                    new String[]{"大蒜 3 瓣"}),
            new Recipe("糖拌西红柿", Role.COLD, 3, "西红柿切片摆盘，撒上白糖腌出汁。",
                    "sugared-tomato.jpg",
                    new Main[]{new Main("番茄", 400)},
                    new String[]{"白糖 2 勺"}),
            new Recipe("凉拌菠菜", Role.COLD, 6, "菠菜焯水过凉挤干，加蒜末和生抽拌匀。",
                    "spinach-salad.jpg",
                    new Main[]{new Main("菠菜", 350)},
                    new String[]{"大蒜 3 瓣"}),
            new Recipe("凉拌金针菇", Role.COLD, 8, "金针菇焯熟过凉，加蒜末、生抽和醋拌匀。",
                    "enoki-salad.jpg",
                    new Main[]{new Main("金针菇", 300)},
                    new String[]{"大蒜 2 瓣", "香菜 1 棵"}),
            new Recipe("凉拌莴笋丝", Role.COLD, 8, "莴笋切细丝，加盐刹水后拌蒜末和香油。",
                    "celtuce-salad.jpg",
                    new Main[]{new Main("莴笋", 350)},
                    new String[]{"大蒜 2 瓣"}),
            new Recipe("白灼秋葵", Role.COLD, 8, "秋葵整根焯熟过凉，蘸生抽蒜末汁。",
                    "boiled-okra.jpg",
                    new Main[]{new Main("秋葵", 300)},
                    new String[]{"大蒜 2 瓣"}),
            new Recipe("凉拌绿豆芽", Role.COLD, 6, "豆芽焯水过凉，加蒜末、醋和香油拌匀。",
                    "sprout-salad.jpg",
                    new Main[]{new Main("绿豆芽", 300)},
                    new String[]{"大蒜 2 瓣"}),
            new Recipe("凉拌紫甘蓝", Role.COLD, 8, "紫甘蓝切细丝，加盐、醋和香油拌匀。",
                    "purple-cabbage-salad.jpg",
                    new Main[]{new Main("紫甘蓝", 400)},
                    new String[]{"白醋 1 勺"}),
            new Recipe("糖醋白萝卜丝", Role.COLD, 10, "萝卜切丝加盐刹水，挤干后拌糖和醋。",
                    "radish-salad.jpg",
                    new Main[]{new Main("白萝卜", 400)},
                    new String[]{"白糖 1 勺", "白醋 1 勺"}),

            // 炒菜
            new Recipe("番茄炒蛋", Role.STIR, 8, "鸡蛋炒熟盛出，番茄炒出汁后倒回。",
                    "tomato-eggs.jpg",
                    new Main[]{new Main("番茄", 400)},
                    new String[]{"鸡蛋 2 个", "小葱 1 根"}),
            new Recipe("青椒土豆丝", Role.STIR, 10, "土豆丝冲洗后先下锅，再加青椒炒熟。",
                    "pepper-potato.jpg",
                    new Main[]{new Main("土豆", 350), new Main("青椒", 100)},
                    new String[]{"大蒜 3 瓣"}),
            new Recipe("蒜蓉上海青", Role.STIR, 6, "蒜末炒香，下上海青翻炒至菜梗熟透。",
                    "garlic-shanghai-bok-choy.jpg",
                    new Main[]{new Main("上海青", 400)},
                    new String[]{"大蒜 4 瓣"}),
            new Recipe("蒜蓉西兰花", Role.STIR, 8, "西兰花焯水，和蒜末一起翻炒至熟。",
                    "garlic-broccoli.jpg",
                    new Main[]{new Main("西兰花", 400)},
                    new String[]{"大蒜 4 瓣"}),
            new Recipe("手撕包菜", Role.STIR, 8, "包菜撕片，蒜和干辣椒炒香后大火炒熟。",
                    "hand-torn-cabbage.jpg",
                    new Main[]{new Main("包菜", 400)},
                    new String[]{"大蒜 3 瓣", "干辣椒 2 个"}),
            new Recipe("香菇炒青椒", Role.STIR, 10, "香菇切片炒熟，再下青椒丝和生抽。",
                    "shiitake-green-pepper.jpg",
                    new Main[]{new Main("香菇", 250), new Main("青椒", 100)},
                    new String[]{"大蒜 3 瓣"}),
            new Recipe("清炒胡萝卜丝", Role.STIR, 8, "胡萝卜切细丝炒软，加盐和葱花调味。",
                    "shredded-carrot.jpg",
                    new Main[]{new Main("胡萝卜", 300)},
                    new String[]{"小葱 1 根"}),
            new Recipe("醋溜土豆丝", Role.STIR, 8, "土豆丝冲洗淀粉，大火快炒后沿锅边淋醋。",
                    "vinegar-potato.jpg",
                    new Main[]{new Main("土豆", 400)},
                    new String[]{"干辣椒 2 个", "大蒜 2 瓣"}),
            new Recipe("虎皮青椒", Role.STIR, 10, "青椒下锅煎出虎皮，加生抽和蒜末烧入味。",
                    "tiger-pepper.jpg",
                    new Main[]{new Main("青椒", 350)},
                    new String[]{"大蒜 3 瓣"}),
            new Recipe("番茄炒菜花", Role.STIR, 10, "菜花掰小朵焯水，和番茄一起炒软。",
                    "tomato-cauliflower.jpg",
                    new Main[]{new Main("菜花", 400), new Main("番茄", 150)},
                    new String[]{"大蒜 2 瓣"}),
            new Recipe("蒜蓉生菜", Role.STIR, 5, "蒜末爆香，生菜大火快炒至变软。",
                    "garlic-lettuce.jpg",
                    new Main[]{new Main("生菜", 400)},
                    new String[]{"大蒜 4 瓣"}),
            new Recipe("蒜蓉空心菜", Role.STIR, 6, "蒜末炒香，下空心菜梗叶快炒断生。",
                    "water-spinach.jpg",
                    new Main[]{new Main("空心菜", 400)},
                    new String[]{"大蒜 4 瓣"}),
            new Recipe("干煸四季豆", Role.STIR, 12, "四季豆先煮熟煮透，沥水后加干辣椒和蒜末煸香。",
                    "dry-fried-beans.jpg",
                    new Main[]{new Main("四季豆", 400)},
                    new String[]{"干辣椒 3 个", "大蒜 3 瓣"}),
            new Recipe("地三鲜", Role.STIR, 15, "土豆、茄子先煎，再和青椒一起烧入味。",
                    "three-veg.jpg",
                    new Main[]{new Main("土豆", 200), new Main("茄子", 250), new Main("青椒", 100)},
                    new String[]{"大蒜 4 瓣"}),
            new Recipe("清炒山药", Role.STIR, 10, "山药去皮切片，大火快炒后加盐和葱花。",
                    "stir-fried-yam.jpg",
                    new Main[]{new Main("山药", 300)},
                    new String[]{"小葱 1 根"}),
            new Recipe("蒜蓉丝瓜", Role.STIR, 8, "丝瓜去皮切滚刀块，蒜末炒香后下锅炒软。",
                    "garlic-loofah.jpg",
                    new Main[]{new Main("丝瓜", 400)},
                    new String[]{"大蒜 4 瓣"}),

            // 炖菜
            new Recipe("家常烧茄子", Role.STEW, 12, "茄子切条炒软，加蒜末和生抽焖熟。",
                    "braised-eggplant.jpg",
                    new Main[]{new Main("茄子", 450)},
                    new String[]{"大蒜 4 瓣", "小葱 1 根"}),
            new Recipe("红烧冬瓜", Role.STEW, 15, "冬瓜切块，加生抽和少量水焖软，撒葱花。",
                    "braised-winter-melon.jpg",
                    new Main[]{new Main("冬瓜", 500)},
                    new String[]{"小葱 1 根"}),
            new Recipe("茄子炖土豆", Role.STEW, 18, "茄子和土豆切块，加生抽和少量水焖软。",
                    "eggplant-potato-stew.jpg",
                    new Main[]{new Main("茄子", 300), new Main("土豆", 250)},
                    new String[]{"大蒜 3 瓣"}),
            new Recipe("土豆炖豆角", Role.STEW, 18, "豆角、土豆加生抽炖至软烂，豆角务必煮熟煮透。",
                    "potato-bean-stew.jpg",
                    new Main[]{new Main("土豆", 250), new Main("四季豆", 300)},
                    new String[]{"大蒜 3 瓣"}),
            new Recipe("红烧萝卜", Role.STEW, 15, "萝卜切滚刀块，加生抽和糖焖至透明。",
                    "braised-radish.jpg",
                    new Main[]{new Main("白萝卜", 500)},
                    new String[]{"小葱 1 根"}),
            new Recipe("香菇烧冬瓜", Role.STEW, 15, "冬瓜切块煎面，和香菇一起加生抽焖软。",
                    "mushroom-wintermelon.jpg",
                    new Main[]{new Main("冬瓜", 400), new Main("香菇", 150)},
                    new String[]{"小葱 1 根"}),
            new Recipe("酱焖茄子", Role.STEW, 16, "茄子撕条煎软，加豆瓣酱和生抽焖入味。",
                    "paste-eggplant.jpg",
                    new Main[]{new Main("茄子", 500)},
                    new String[]{"大蒜 4 瓣"}),
            new Recipe("红烧南瓜", Role.STEW, 15, "南瓜切块，加生抽和少量水焖至软糯。",
                    "braised-pumpkin.jpg",
                    new Main[]{new Main("南瓜", 500)},
                    new String[]{"小葱 1 根"}),
            new Recipe("香菇炖土豆", Role.STEW, 18, "土豆切块和香菇一起加生抽焖软收汁。",
                    "mushroom-potato-stew.jpg",
                    new Main[]{new Main("土豆", 350), new Main("香菇", 150)},
                    new String[]{"小葱 1 根"})));

    String cookingLabel() {
        for (Main ingredient : main) {
            if ("四季豆".equals(ingredient.name)) {
                return "需煮熟煮透";
            }
        }
        return "约 " + minutes + " 分钟";
    }

    /** 按菜名找内置菜谱，找不到返回 null。 */
    static Recipe byName(String name) {
        for (Recipe recipe : BUILT_IN) {
            if (recipe.name.equals(name)) {
                return recipe;
            }
        }
        return null;
    }

    final String name;
    final Role role;
    final int minutes;
    final String method;
    final String imageFile;
    /** 主料，必须全部在售才会被选中；grams 是一道菜的参考用量。 */
    final Main[] main;
    /** 配料及用量，只用于展示，不参与筛选。 */
    final String[] extra;

    private Recipe(String name, Role role, int minutes, String method, String imageFile,
                   Main[] main, String[] extra) {
        this.name = name;
        this.role = role;
        this.minutes = minutes;
        this.method = method;
        this.imageFile = imageFile;
        this.main = main;
        this.extra = extra;
    }
}
