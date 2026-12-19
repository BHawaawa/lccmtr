package cn.lccmtr.mtr;

import java.util.List;

public record SplitPlan(boolean multi, boolean join, long frontUp, long rearUp, long frontDown, long rearDown, boolean reverseAfterSplit) {
    public static final SplitPlan NORMAL = new SplitPlan(false, false, 0, 0, 0, 0, false);
    public record Choice(long id, String name) {}
    public record View(SplitPlan plan, List<Choice> routes, int count, int cut, String status) {}

    public static int direction(String name) {
        String key=name.toLowerCase(java.util.Locale.ROOT);
        return key.contains("forward") ? 1 : key.contains("backward") ? -1 : 0;
    }

    public static int cut(String front, String rear, int count) {
        for (int i = 1; i < count; i++) {
            if (front.trim().equals("1-" + i) && rear.trim().equals((i + 1) + "-" + count)) return i;
        }
        throw new IllegalArgumentException("范围须从 1 到 " + count + " 连续、不重叠，且前后车均不能为空");
    }

    public static int common(List<Long> a, List<Long> b) {
        int n = 0;
        while (n < Math.min(a.size(), b.size()) && a.get(n).equals(b.get(n))) n++;
        if (n == 0 || n == Math.min(a.size(), b.size())) throw new IllegalArgumentException("上行须从相同站台出发，并在共同区间后分支");
        return n - 1;
    }
}
