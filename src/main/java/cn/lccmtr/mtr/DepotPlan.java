package cn.lccmtr.mtr;

import java.util.*;

/** Wire format shared with the dashboard. MTR's 64-bit IDs must always cross JSON as strings. */
public final class DepotPlan {
    public static final int MAX_BYTES = 512 * 1024;
    public record Choice(String id,String name) {}
    public record Status(String id,String state,String number,int index,String message,String vehicle,String day) {}
    public record View(String currentMode,long revision,String timezone,String name,String color,boolean legacy,
                       List<Group> groups,List<Choice> choices,List<Status> tasks) {}
    public static final String WARNING = "切换运行模式将清除本车厂的发车时间、交路指令及未发车计划。已在线的列车将完成原任务后回库，无限循环列车将强制回库。是否继续？";
    public static final class Group {
        public String id = UUID.randomUUID().toString();
        public String time;
        public boolean enabled = true;
        public List<String> numbers = new ArrayList<>(), routeIds = new ArrayList<>();
        public String line() { return time + "+" + String.join("/",numbers); }
        public void edit(String line) {
            int split = line.indexOf('+');
            if (split != 8) throw new IllegalArgumentException("请输入 HH:mm:ss+车次号/车次号");
            String clock = line.substring(0,8);
            var values = Arrays.stream(line.substring(9).split("/",-1)).map(String::strip).toList();
            check(clock,values);
            time = clock;
            numbers = new ArrayList<>(values);
        }
        private static void check(String clock,List<String> values) {
            if (clock == null || !clock.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]")) throw new IllegalArgumentException("时间必须为 HH:mm:ss");
            if (values == null || values.isEmpty() || values.stream().anyMatch(v -> v == null || v.isBlank() || !v.equals(v.strip()) || v.contains("/") || v.contains("+"))) throw new IllegalArgumentException("车次号不能为空或含有 +、/");
        }
        public void validate(Set<String> seen) {
            check(time,numbers);
            if (routeIds == null) throw new IllegalArgumentException("缺少交路指令");
            int gap = numbers.size()-routeIds.size();
            if (gap != 0) throw new IllegalArgumentException(time+" 缺少 "+Math.abs(gap)+(gap>0?" 条交路任务":" 个车次号"));
            for (String n : numbers) if (!seen.add(n)) throw new IllegalArgumentException("运营日内重复车次号："+n);
        }
    }
}
