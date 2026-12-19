package cn.lccmtr.client.mtr;

import cn.lccmtr.mtr.DepotPlan;
import cn.lccmtr.mtr.DepotPlan.*;
import cn.lccmtr.mtr.MtrCommands;
import cn.lccmtr.mtr.TimetableService;
import com.google.gson.Gson;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ConfirmScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;
import org.mtr.core.data.Depot;
import org.mtr.mapping.mapper.ScreenExtension;
import org.mtr.mod.screen.EditDepotScreen;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;

/** Replaces the native editor only for grouped service. Never close/save a stale native editor. */
final class DepotPlanScreen extends Screen {
    private static final Gson JSON = new Gson();
    private static long nonce, requestedAt;
    private static Consumer<String> receive;
    private static Consumer<String> fail;
    private final Depot depot;
    private final Screen parent;
    private View view;
    private final List<Group> groups = new ArrayList<>();
    private final Map<String,String> routes = new HashMap<>();
    private final Map<String,Status> tasks = new HashMap<>();
    private Group selected, editing;
    private String zone, name, color, search="", line="", message="", filter="";
    private int first, offset, choiceOffset, ticks, picking=-2;
    private boolean dirty, busy, leaving, conflict;

    private DepotPlanScreen(Screen parent, Depot depot, View view) {
        super(Text.literal("车厂 · 按车次运行"));
        this.parent=parent; this.depot=depot;
        load(view);
    }
    static void register() {
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (receive!=null && System.nanoTime()-requestedAt>15_000_000_000L) {
                var error=fail;
                receive=fail=null;
                error.accept("车厂请求超时，请重新读取确认是否生效");
            }
        });
        ClientPlayNetworking.registerGlobalReceiver(MtrCommands.DEPOT_PLAN,(client,handler,buf,sender) -> {
            long token=buf.readLong(); boolean ok=buf.readBoolean();
            String value=new String(buf.readByteArray(1000000),StandardCharsets.UTF_8);
            client.execute(() -> {
                if (nonce!=token || receive==null) return;
                var callback=ok ? receive : fail;
                receive=fail=null;
                callback.accept(value);
            });
        });
    }
    private static void request(Depot depot, Map<String,?> body, Consumer<View> success, Consumer<String> error) {
        byte[] bytes=JSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        if (bytes.length>DepotPlan.MAX_BYTES) { error.accept("计划过大，请使用调度网站"); return; }
        long token=++nonce;
        requestedAt=System.nanoTime();
        receive=data -> success.accept(JSON.fromJson(data,View.class)); fail=error;
        for (int pos=0;pos<bytes.length;pos+=30000) {
            var buf=PacketByteBufs.create();
            int end=Math.min(pos+30000,bytes.length);
            buf.writeLong(depot.getId()).writeLong(token);
            buf.writeVarInt(pos); buf.writeBoolean(end==bytes.length); buf.writeByteArray(Arrays.copyOfRange(bytes,pos,end));
            ClientPlayNetworking.send(MtrCommands.DEPOT_PLAN,buf);
        }
    }
    static void attach(Screen nativeEditor,Screen parent,Depot depot,int x,int y,int w) {
        var mc=MinecraftClient.getInstance();
        View[] current = new View[1];
        var mode=ButtonWidget.builder(Text.literal("读取模式…"),b -> {
            mc.setScreen(new ConfirmScreen(ok -> {
                if (!ok) { mc.setScreen(nativeEditor); return; }
                var screen=new DepotPlanScreen(parent,depot,current[0]);
                mc.setScreen(screen);
                screen.switchMode("TIMETABLED");
            },Text.literal("切换到按车次运行？"),Text.literal(DepotPlan.WARNING)));
        }).dimensions(x,y,w,20).build();
        mode.active=false;
        Screens.getButtons(nativeEditor).add(mode);
        request(depot,Map.of(),v -> {
            if (mc.currentScreen!=nativeEditor) return;
            if (v.currentMode().equals("TIMETABLED")) {
                mc.setScreen(new DepotPlanScreen(parent,depot,v));
                return;
            }
            current[0]=v;
            mode.setMessage(Text.literal(w<70 ? "按班次 ⇄" : "按班次运行 ⇄"));
            mode.setTooltip(Tooltip.of(Text.literal("运行模式：按班次运行。点击切换到按车次运行")));
            mode.active=true;
        },error -> { mode.setMessage(Text.literal("读取失败")); mode.setTooltip(Tooltip.of(Text.literal(error))); });
    }
    private void load(View v) {
        view=v; zone=v.timezone(); name=v.name(); color=v.color();
        groups.clear(); groups.addAll(v.groups());
        updateStatus(v);
        selected=groups.stream().filter(g -> selected!=null && g.id.equals(selected.id)).findFirst().orElse(groups.isEmpty()?null:groups.get(0));
        dirty=conflict=false; editing=null; line=""; offset=0; picking=-2;
        message=v.legacy()?"旧计划仍按固定侧线执行，保存后改为自动分配":"";
    }
    private void updateStatus(View v) {
        tasks.clear(); routes.clear();
        for (var r:v.choices()) routes.put(r.id(),r.name());
        for (var t:v.tasks()) if (!tasks.containsKey(t.id()) || t.state().equals("RUNNING")) tasks.put(t.id(),t);
    }
    private void switchMode(String mode) { submit("switch",Map.of("mode",mode,"confirmed",true),false); }
    private void submit(String action,Map<String,?> values,boolean exit) {
        if (busy) return;
        var body=new HashMap<String,Object>(values);
        body.put("action",action); body.put("expectedRevision",view.revision());
        busy=true; message="正在提交…"; clearAndInit();
        request(depot,body,v -> {
            if (client.currentScreen!=this) return;
            busy=false;
            if (action.equals("switch")) TimetableService.clearNative(depot);
            depot.setName(v.name()); depot.setColor(Integer.parseInt(v.color(),16));
            if (v.currentMode().equals("ORDINARY")) {
                client.setScreen(new EditDepotScreen(depot,depot.getTransportMode(),(ScreenExtension)parent));
            } else if (exit) client.setScreen(parent);
            else {
                load(v); message=action.equals("apply") ? "已保存并生效" : message;
                clearAndInit();
            }
        },error -> {
            busy=false;
            if (client.currentScreen!=this) return;
            if (view.currentMode().equals("ORDINARY")) {
                if (client.player!=null) client.player.sendMessage(Text.literal(error),false);
                client.setScreen(parent);
            } else { message=error; clearAndInit(); }
        });
    }
    private void save(boolean exit) {
        try {
            if (!line.isBlank() && !commitLine()) return;
            Set<String> numbers=new HashSet<>();
            for (Group g:groups) g.validate(numbers);
            submit("apply",Map.of("groups",groups,"timezone",zone,"name",name,"color",color),exit);
        } catch (IllegalArgumentException ex) { message=ex.getMessage(); }
    }
    private void confirm(String title,String warning,Runnable action) {
        client.setScreen(new ConfirmScreen(answer -> { client.setScreen(this); if (answer) action.run(); },Text.literal(title),Text.literal(warning)));
    }
    @Override public boolean shouldPause() { return false; }
    @Override public void tick() {
        if (busy || ++ticks%60!=0 || receive!=null) return;
        request(depot,Map.of(),v -> {
            if (client.currentScreen!=this) return;
            if (v.revision()!=view.revision()) {
                if (!dirty && line.isBlank() && !leaving) {
                    if (v.currentMode().equals("ORDINARY")) { TimetableService.clearNative(depot); client.setScreen(parent); return; }
                    load(v); clearAndInit();
                } else conflict=true;
            } else updateStatus(v);
        },error -> message=error);
    }
    private ButtonWidget button(int x,int y,int w,String label,Runnable action) {
        String visible=textRenderer.trimToWidth(label,Math.max(1,w-4));
        var b=addDrawableChild(ButtonWidget.builder(Text.literal(visible),unused -> action.run()).dimensions(x,y,w,18).build());
        if (!label.equals(visible)) b.setTooltip(Tooltip.of(Text.literal(label)));
        return b;
    }
    private void input(int x,int y,int w,String hint,String value,Consumer<String> update) {
        var field=addDrawableChild(new TextFieldWidget(textRenderer,x+1,y+1,w-2,16,Text.literal(hint)));
        field.setMaxLength(32767); field.setText(value); field.setPlaceholder(Text.literal(hint));
        field.setTooltip(Tooltip.of(Text.literal(hint))); field.setChangedListener(update);
    }
    private boolean commitLine() {
        try {
            Group g=editing==null ? new Group() : editing;
            g.edit(line);
            if (editing==null) groups.add(g);
            groups.sort(Comparator.comparing(a -> a.time));
            selected=g; editing=null; line=search=message=""; dirty=true;
            first=groups.indexOf(g); offset=0; clearAndInit(); return true;
        } catch (IllegalArgumentException e) { message=e.getMessage(); return false; }
    }
    private void choose(int index) { picking=index; filter=""; choiceOffset=0; clearAndInit(); }
    private void changeRoute(int i,int delta) {
        var list=selected.routeIds;
        if (delta==0) list.remove(i);
        else if (i+delta>=0 && i+delta<list.size()) Collections.swap(list,i,i+delta);
        dirty=true; clearAndInit();
    }
    private void picker() {
        int w=Math.min(360,width-12), x=(width-w)/2;
        input(x,22,w-47,"搜索线路",filter,v -> {filter=v; choiceOffset=0;});
        button(x+w-45,22,45,"搜索",this::clearAndInit);
        var list=view.choices().stream().filter(c -> c.name().toLowerCase(Locale.ROOT).contains(filter.toLowerCase(Locale.ROOT))).toList();
        int rows=Math.max(1,(height-90)/20);
        for (int i=0;i<rows && i+choiceOffset<list.size();i++) {
            var choice=list.get(i+choiceOffset);
            button(x,43+i*20,w,choice.name()+" · "+choice.id(),() -> {
                if (picking<0) selected.routeIds.add(choice.id()); else selected.routeIds.set(picking,choice.id());
                dirty=true; picking=-2; clearAndInit();
            });
        }
        button(x,height-41,60,"上一页",() -> {choiceOffset=Math.max(0,choiceOffset-rows);clearAndInit();});
        button(x+w-60,height-41,60,"下一页",() -> {if(choiceOffset+rows<list.size())choiceOffset+=rows;clearAndInit();});
        button(width/2-30,height-41,60,"取消",this::close);
    }
    private final List<Runnable> labels=new ArrayList<>();
    @Override protected void init() {
        labels.clear();
        if (busy) return;
        if (leaving) {
            int x=width/2-95, y=height/2-26;
            button(x,y,190,"保存并退出",() -> {leaving=false;clearAndInit();save(true);});
            button(x,y+21,190,"放弃修改",() -> client.setScreen(parent));
            button(x,y+42,190,"继续编辑",this::close); return;
        }
        if (picking!=-2) { picker(); return; }
        int m=width/2, w=m-9, x=m+4, h=height;
        button(5,5,w,"运行模式：按车次运行 ⇄",() -> confirm("切换到按班次运行？",DepotPlan.WARNING,() -> switchMode("ORDINARY")));
        input(40,26,w-35,"时区，如 Asia/Shanghai",zone,v -> {zone=v;dirty=true;});
        input(5,47,w-34,"时间或车次号",search,v -> search=v);
        button(5+w-33,47,33,"搜索",() -> { first=0;clearAndInit(); });
        var filtered=groups.stream().filter(g -> g.line().toLowerCase(Locale.ROOT).contains(search.toLowerCase(Locale.ROOT))).toList();
        int rows=Math.max(1,(h-133)/32);
        first=Math.max(0,Math.min(first,filtered.size()-rows));
        for (int i=0;i<rows && i+first<filtered.size();i++) {
            Group g=filtered.get(first+i); int y=68+32*i;
            var b=addDrawableChild(ButtonWidget.builder(Text.empty(),unused -> {selected=g;offset=0;clearAndInit();}).dimensions(5,y,w,30).build());
            b.setTooltip(Tooltip.of(Text.literal(g.line().replace("/","/ "))));
            labels.add(() -> {
                Status t=tasks.get(g.id);
                b.setMessage(Text.empty());
                draw((g==selected?"▶ ":"")+g.time+" "+(g.enabled?state(t):"停用"),9,y+4,w-8,g==selected?0xffdc77:0xffffff);
                draw(String.join("/",g.numbers),9,y+16,w-8,0xc6dff7);
            });
        }
        int y=h-63;
        button(5,y,17,"‹",() -> {first=Math.max(0,first-rows);clearAndInit();});
        button(23,y,17,"›",() -> {first+=rows;clearAndInit();});
        if (selected!=null) {
            Group g=selected;
            int a=(w-36)/3;
            button(41,y,a,"修改",() -> {
                if (!line.isBlank() && (editing==null || !editing.line().equals(line))) { message="请先确认下方输入";return; }
                editing=g;line=g.line();clearAndInit();
            });
            button(42+a,y,a,g.enabled?"停用":"启用",() -> {g.enabled=!g.enabled;dirty=true;clearAndInit();});
            button(43+2*a,y,a,"删除",() -> {groups.remove(g);if(editing==g){editing=null;line="";}selected=null;dirty=true;clearAndInit();});
        }
        input(5,h-42,w-22,"06:00:00+S1001/S1002",line,v -> line=v);
        button(w-15,h-42,20,editing==null?"+":"✓",this::commitLine);
        input(x,16,w-59,"车厂名称",name,v -> {name=v;dirty=true;});
        input(x+w-57,16,57,"颜色 RRGGBB",color,v -> {color=v;dirty=true;});
        int count=Math.max(1,(h-150)/20);
        if (selected!=null) {
            Group g=selected;
            offset=Math.max(0,Math.min(offset,g.routeIds.size()-count));
            for (int i=0;i<count && i+offset<g.routeIds.size();i++) {
                int k=i+offset, row=62+i*20;
                String number=k<g.numbers.size()?g.numbers.get(k):"?";
                String text=(k+1)+". "+number+"  "+routes.getOrDefault(g.routeIds.get(k),"线路已失效");
                var b=button(x,row,w-54,text,() -> choose(k));
                labels.add(() -> {var t=tasks.get(g.id); b.setMessage(Text.literal(textRenderer.trimToWidth(text,w-58)).styled(s -> s.withColor(t!=null && t.index()==k && "RUNNING".equals(t.state()) ? 0x88ff99 : 0xffffff)));});
                button(x+w-53,row,17,"↑",() -> changeRoute(k,-1));
                button(x+w-35,row,17,"↓",() -> changeRoute(k,1));
                button(x+w-17,row,17,"×",() -> changeRoute(k,0));
            }
            button(x,h-85,w-40,"+ 添加交路",() -> choose(-1));
            button(x+w-39,h-85,19,"‹",() -> {offset=Math.max(0,offset-count);clearAndInit();});
            button(x+w-19,h-85,19,"›",() -> {offset+=count;clearAndInit();});
        }
        int a=w/2;
        button(x,h-64,a-1,"刷新路线",() -> {if(dirty || !line.isBlank()) message="请先保存修改"; else submit("refresh",Map.of(),false);});
        button(x+a,h-64,a,"清除车辆",() -> {
            if (dirty || !line.isBlank()) message="请先保存修改";
            else confirm("清除车辆？","将同时中止在线任务。",() -> submit("clear",Map.of("confirmed",true),false));
        });
        button(x,h-42,w-68,"保存并生效",() -> save(false));
        button(x+w-67,h-42,33,"重读",() -> confirm("重新读取？","将丢弃本地修改。",() -> submit("snapshot",Map.of(),false)));
        button(x+w-33,h-42,33,"返回",this::close);
    }
    private static String state(Status t) {
        if (t==null) return "待保存";
        return switch(t.state()) {
            case "SCHEDULED" -> "待发"; case "WAITING_VEHICLE" -> "等待车底";
            case "BLOCKED" -> "异常"; case "SKIPPED" -> "未发"; case "COMPLETED" -> "已完成";
            case "RETURNING" -> "回库中"; default -> "运行中 "+t.number();
        };
    }
    private DrawContext canvas;
    private void draw(String text,int x,int y,int w,int color) {
        canvas.drawTextWithShadow(textRenderer,textRenderer.trimToWidth(text,w),x,y,color);
    }
    @Override public void render(DrawContext ctx,int mx,int my,float delta) {
        renderBackground(ctx); canvas=ctx;
        String note=conflict?"计划已被修改，请重读后再编辑":message;
        if (leaving || picking!=-2 || busy) ctx.drawCenteredTextWithShadow(textRenderer,leaving?"计划尚未保存":busy?"正在提交…":"选择交路线路",width/2,6,0xffffff);
        else {
            int m=width/2; ctx.fill(m-1,3,m,height-20,0x88999999);
            draw("时区",7,31,33,0xffffff);
            draw("车厂名称",m+5,5,m-68,0xffffff); draw("颜色",width-60,5,55,0xffffff);
            draw("编辑指令 · "+(selected==null?"请选择交路组":selected.time),m+5,38,m-9,0xffffff);
            if (selected!=null) {
                var t=tasks.get(selected.id);
                draw("车次 "+selected.numbers.size()+" / 任务 "+selected.routeIds.size()+" · "+state(t),m+5,50,m-9,0xffdc77);
                if (t!=null && t.message()!=null && !t.message().isBlank() && (note.isEmpty() || note.equals("已保存并生效"))) note=t.message();
            }
        }
        super.render(ctx,mx,my,delta);
        labels.forEach(Runnable::run);
        draw(note,6,height-16,width-12,0xffcc77);
        if (my>=height-19 && !note.isBlank()) ctx.drawOrderedTooltip(textRenderer,textRenderer.wrapLines(Text.literal(note),width-30),mx,my);
        canvas=null;
    }
    @Override public void close() {
        if (busy) return;
        if (picking!=-2) picking=-2;
        else if (leaving) leaving=false;
        else if (dirty || !line.isBlank()) leaving=true;
        else { client.setScreen(parent); return; }
        clearAndInit();
    }
}
