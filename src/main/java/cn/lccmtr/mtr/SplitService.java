package cn.lccmtr.mtr;

import com.google.gson.Gson;
import org.mtr.core.data.*;
import org.mtr.core.serializer.JsonReader;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Utilities;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.*;
import static cn.lccmtr.mtr.MtrAccess.*;

/** Entry points run on the owning MTR simulator thread. */
public final class SplitService {
    static final Gson JSON = new Gson();
    static ServiceState state(Object object) { return (ServiceState)object; }
    static SplitPlan plan(Depot depot) {
        String value = state(depot).lccmtr$config();
        return value.isEmpty() ? SplitPlan.NORMAL : JSON.fromJson(value, SplitPlan.class);
    }
    static int cut(Siding siding) {
        String value = state(siding).lccmtr$config();
        int size = siding.getVehicleCars().size();
        if (value.isEmpty()) return 0;
        String[] parts = value.split("/");
        return parts.length == 2 && Integer.parseInt(parts[1]) == size ? Integer.parseInt(parts[0]) : 0;
    }
    static List<Long> stops(Simulator sim, Depot depot, long id) {
        Route route = sim.routeIdMap.get(id);
        if (route == null || !route.isTransportMode(depot) || route.getRoutePlatforms().size() < 2)
            throw new IllegalArgumentException("请选择有效的上行和下行线路");
        List<Long> stops = new ArrayList<>();
        for (RoutePlatformData entry : route.getRoutePlatforms()) {
            Platform p = entry.getPlatform();
            if (p == null) throw new IllegalArgumentException("线路中有失效站台");
            if (stops.isEmpty() || stops.get(stops.size()-1) != p.getId()) stops.add(p.getId());
        }
        return stops;
    }
    record Stops(long split, int index, long join) {}
    static Stops validate(Simulator sim, Depot depot, SplitPlan p) {
        List<Long> a = stops(sim,depot,p.frontUp()), b = stops(sim,depot,p.rearUp());
        int index = SplitPlan.common(a,b);
        Platform platform = sim.platformIdMap.get(a.get(index).longValue());
        List<Long> c = stops(sim,depot,p.frontDown()), d = stops(sim,depot,p.rearDown());
        if (p.join()) {
            for (long id : c) {
                Platform other = sim.platformIdMap.get(id);
                if (d.contains(id) && (id == platform.getId() || platform.area != null && other.area == platform.area)) {
                    if (!c.subList(c.indexOf(id), c.size()).equals(d.subList(d.indexOf(id), d.size())))
                        throw new IllegalArgumentException("重联后两条回程线路的停站须相同");
                    return new Stops(platform.getId(), index, id);
                }
            }
            throw new IllegalArgumentException("重联须在分离站共用同一下行站台");
        }
        return new Stops(platform.getId(),index,0);
    }
    static SplitPlan.View edit(Object data, long id, boolean siding, SplitPlan change, String front, String rear) {
        Simulator sim = (Simulator)data;
        Siding s = siding ? sim.sidingIdMap.get(id) : null;
        Depot depot = siding ? (s == null ? null : s.area) : sim.depotIdMap.get(id);
        if (depot == null) throw new IllegalArgumentException("找不到车厂，请先将侧线划入车厂");
        if (siding) {
            int size = s.getVehicleCars().size();
            if (front != null) {
                if (SplitRun.vehicles(s).stream().anyMatch(Vehicle::getIsOnRoute)) throw new IllegalArgumentException("请等待列车回库后再修改编组");
                state(s).lccmtr$config(SplitPlan.cut(front,rear,size) + "/" + size);
                state(s).lccmtr$runtime(null);
            }
            return new SplitPlan.View(plan(depot),List.of(),size,cut(s),"共 " + size + " 节，按编组顺序填写");
        }
        if (change != null && TimetableService.isTimetabled(sim.dimension,id)) throw new IllegalArgumentException("按车次运行不支持分离指令");
        if (change != null && !change.equals(plan(depot))) {
            if (change.multi()) validate(sim,depot,change);
            for (Siding track : depot.savedRails) {
                if (SplitRun.vehicles(track).stream().anyMatch(Vehicle::getIsOnRoute)) throw new IllegalArgumentException("请等待列车回库后再切换运行指令");
            }
            state(depot).lccmtr$config(JSON.toJson(change));
            if (change.multi()) depot.setRepeatInfinitely(false);
            sim.sync();
            ObjectArrayList<Depot> list = new ObjectArrayList<>();
            list.add(depot);
            Depot.generateDepots(sim,list);
        }
        SplitPlan current = plan(depot);
        String status = "使用车厂「编辑指令」";
        if (current.multi()) {
            try {
                Platform platform = sim.platformIdMap.get(validate(sim,depot,current).split());
                status = "分离站：" + (platform.area == null ? "" : platform.area.getName()) + " " + platform.getName();
                for (Siding track : depot.savedRails) {
                    if (cut(track) == 0) status += " · 有侧线未设置分离位置";
                    else if (state(track).lccmtr$runtime() instanceof SplitRun run && run.error != null) status += " · " + run.error;
                }
            } catch (IllegalArgumentException e) { status = e.getMessage(); }
        }
        var choices = sim.routes.stream().filter(r -> r.isTransportMode(depot)).map(r -> new SplitPlan.Choice(r.getId(),r.getName()))
                .sorted(Comparator.comparing(SplitPlan.Choice::name)).toList();
        return new SplitPlan.View(current,choices,0,0,status);
    }

    // Swap only while MTR builds the cache. Keep the original instruction list for the dashboard and disk.
    public static Object select(Object object) {
        Depot depot = (Depot)object;
        SplitPlan p = plan(depot);
        if (!p.multi()) return null;
        var original = depot.getRouteIds().clone();
        depot.setRepeatInfinitely(false);
        routes(depot,p.frontUp(),p.frontDown());
        return original;
    }
    static void routes(Depot depot,long up,long down) {
        depot.getRouteIds().clear();
        depot.getRouteIds().add(up);
        depot.getRouteIds().add(down);
    }
    public static void restore(Object object, Object original) {
        if (original == null) return;
        var ids = ((Depot)object).getRouteIds();
        ids.clear();
        ids.addAll((org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongArrayList)original);
    }
    public static void refresh(Object object) {
        for (Siding siding : ((Depot)object).savedRails) state(siding).lccmtr$runtime(null);
    }
    public static boolean isMulti(Object object) {
        return plan((Depot)object).multi();
    }
    /** Stable inputs for deciding whether two generation requests are duplicates. */
    public static String generationKey(Object object) {
        Depot depot = (Depot)object;
        return state(depot).lccmtr$config() + "|routes=" + depot.getRouteIds();
    }
    public static void completeGeneration(Object callback) {
        // MTR uses false for a normally completed generation and true only
        // when an active generation is superseded by a new one. Coalesced
        // callbacks were never active, so they must receive the success value.
        if (callback != null) call(callback, "accept", new Class[]{boolean.class}, false);
    }
    public static void generateMainRoute(Object object, Object callback) {
        call(object, "generateMainRoute", new Class[]{type("org.mtr.core.data.Depot$OnGenerationComplete")}, callback);
    }
    // A private timetable and path finder for branch B. It is never added to the world's depot list.
    static Siding branch(Simulator sim, Siding siding, SplitPlan p) {
        return branch(sim,siding,List.of(p.rearUp(),p.rearDown()));
    }
    static Siding branch(Simulator sim, Siding siding, List<Long> sequence) {
        Depot depot = new Depot(new JsonReader(Utilities.getJsonObjectFromData(siding.area)),sim);
        state(depot).lccmtr$config("");
        depot.setRepeatInfinitely(false);
        depot.updateGenerationStatus(0,Depot.GeneratedStatus.NONE,0,0);
        depot.getRouteIds().clear();
        sequence.forEach(id -> depot.getRouteIds().add(id.longValue()));
        depot.writeRouteCache(sim.routeIdMap);
        for (Route route : depot.routes) route.depots.removeIf(candidate -> candidate == depot);
        Siding track = new Siding(new JsonReader(Utilities.getJsonObjectFromData(siding)),sim);
        track.area = depot;
        depot.savedRails.add(track);
        call(depot,"generateMainRoute",new Class[]{type("org.mtr.core.data.Depot$OnGenerationComplete")},(Object)null);
        return track;
    }
}
