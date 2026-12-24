package cn.marketboard.tv;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 主推菜在顶部单独展示，不占轮播位；其余菜品按录入顺序每页最多 ROWS 行。
 * 一页放得下时不再拆页，避免出现“4 行 + 半屏空白”的页面。
 */
final class PricePages {
    static final int ROWS = 8;
    private static final int MAX_TICKER_ITEMS = 4;

    /** Sort a display copy only. Keep the stored order within each category. */
    static List<MenuStore.Item> ordered(List<MenuStore.Item> items, boolean availableFirst) {
        if (!availableFirst) return items;
        List<MenuStore.Item> sorted = new ArrayList<>(items);
        Collections.sort(sorted, (a, b) -> Integer.compare(rank(a), rank(b)));
        return sorted;
    }

    private static int rank(MenuStore.Item item) {
        return item.soldOut ? 2 : item.featured ? 0 : 1;
    }

    /** Exclusive end indexes. Prefer fewer pages, then balance counts, keeping the first page fuller. */
    static List<Integer> tickerEnds(int[] widths, int budget) {
        int n = widths.length;
        int[] next = new int[n + 1];
        int[] cost = new int[n + 1];
        int pageCost = 1 + n * MAX_TICKER_ITEMS * MAX_TICKER_ITEMS;
        for (int i = n - 1; i >= 0; i--) {
            cost[i] = Integer.MAX_VALUE;
            int used = 0;
            for (int j = i; j < n && j < i + MAX_TICKER_ITEMS; j++) {
                used += widths[j];
                if (j > i && used > budget) break;
                int empty = MAX_TICKER_ITEMS - (j + 1 - i);
                int score = pageCost + empty * empty + cost[j + 1];
                if (score <= cost[i]) {
                    cost[i] = score;
                    next[i] = j + 1;
                }
            }
        }
        List<Integer> ends = new ArrayList<>();
        for (int i = 0; i < n; i = next[i]) ends.add(next[i]);
        return ends;
    }

    static int step(int page, int direction, int count) {
        return count <= 1 ? 0 : (page + direction + count) % count;
    }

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
        int base = rotating.size() / pages;
        int extra = rotating.size() % pages;
        int current = Math.max(0, Math.min(page, pages - 1));
        int start = current * base + Math.min(current, extra);
        int end = start + base + (current < extra ? 1 : 0);
        return rotating.subList(start, end);
    }
}
