package cn.marketboard.tv;

import java.util.ArrayList;
import java.util.List;

/**
 * 主推菜在顶部单独展示，不占轮播位；其余菜品按录入顺序每页最多 ROWS 行。
 * 一页放得下时不再拆页，避免出现“4 行 + 半屏空白”的页面。
 */
final class PricePages {
    static final int ROWS = 8;
    private final List<MenuStore.Item> featured = new ArrayList<>();
    private final List<MenuStore.Item> rotating = new ArrayList<>();
    private final int total;

    PricePages(List<MenuStore.Item> items) {
        total = items.size();
        // 一页能放下时不做拆分：主推仍在原行显示标记，避免多出一条横条。
        boolean split = items.size() > ROWS;
        for (MenuStore.Item item : items) {
            if (split && item.featured && !item.soldOut) {
                featured.add(item);
            } else {
                rotating.add(item);
            }
        }
        // 全部菜品都是主推时列表会为空，价格卡将没有任何内容，此时退回完整列表。
        if (rotating.isEmpty()) {
            rotating.addAll(items);
            featured.clear();
        }
    }

    List<MenuStore.Item> featured() {
        return featured;
    }

    int total() {
        return total;
    }

    int count() {
        return Math.max(1, (rotating.size() + ROWS - 1) / ROWS);
    }

    List<MenuStore.Item> at(int page) {
        // 每页行数均匀分配，避免末页只剩一两样、大半屏空白。
        int pages = count();
        int perPage = (rotating.size() + pages - 1) / pages;
        int start = Math.min(Math.max(0, page) * perPage, rotating.size());
        int end = Math.min(start + perPage, rotating.size());
        return rotating.subList(start, end);
    }
}
