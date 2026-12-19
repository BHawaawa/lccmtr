package cn.lccmtr.mtr;

import org.mtr.core.data.*;
import org.mtr.core.serializer.JsonReader;
import org.mtr.core.serializer.JsonWriter;
import org.mtr.core.serializer.WriterBase;
import org.mtr.core.simulation.Simulator;
import org.mtr.libraries.com.google.gson.JsonObject;
import org.mtr.libraries.com.google.gson.JsonParser;
import java.util.*;

/** Simulator-owned path jobs. A published path is never regenerated in place. */
public final class GroupPaths {
    private record Key(Siding home, List<String> routes) {}
    private final Map<Key, Job> jobs = new LinkedHashMap<>();
    private final ArrayDeque<Job> pending = new ArrayDeque<>();
    private final Simulator sim;
    GroupPaths(Simulator sim) { this.sim = sim; }

    final class Job {
        final Key key;
        Siding track;
        List<Double> ends;
        String error;
        List<List<Long>> stops;
        private List<List<Long>> currentStops() {
            return key.routes.stream().map(id -> SplitService.stops(sim,key.home.area,Long.parseLong(id))).toList();
        }
        boolean stillValid() {
            try {
                if (stops.equals(currentStops())) return true;
            } catch (IllegalArgumentException ignored) { }
            error = "线路或站台已变化，请刷新路线";
            return false;
        }
        Job(Key key) { this.key = key; }
        void step() {
            try {
                if (track == null) {
                    List<Long> ids = key.routes.stream().map(Long::parseLong).toList();
                    stops = currentStops();
                    track = SplitService.branch(sim,key.home,ids);
                }
                track.area.tick();
                track.tick();
                var status = track.area.getLastGeneratedStatus();
                if (status == Depot.GeneratedStatus.NONE) return;
                if (status != Depot.GeneratedStatus.SUCCESSFUL) throw new IllegalArgumentException("正线寻路失败：" + status);
                for (String field : List.of("pathSidingToMainRoute","pathMainRoute","pathMainRouteToSiding")) {
                    if (SplitRun.path(track,field).isEmpty()) throw new IllegalArgumentException("出库或回库路径不通");
                }
                // Match every scheduled platform in order, collapsing shared boundaries just as Depot does.
                var path = SplitRun.extra(track,track.getVehicleCars()).immutablePath;
                var boundaries = new ArrayList<Double>();
                int cursor = 0;
                long previous = 0;
                for (List<Long> route : stops) {
                    int start = cursor;
                    for (long stop : route) {
                        if (stop == previous) continue;
                        previous = stop;
                        while (cursor < path.size() && (path.get(cursor).getSavedRailBaseId() != stop || path.get(cursor).getDwellTime() <= 0)) cursor++;
                        if (cursor == path.size()) throw new IllegalArgumentException("第 " + (boundaries.size()+1) + " 条交路缺少停站路径");
                        cursor++;
                    }
                    if (cursor == start) throw new IllegalArgumentException("交路无有效区间");
                    boundaries.add(path.get(cursor-1).getEndDistance());
                }
                ends = List.copyOf(boundaries);
            } catch (RuntimeException e) { error = "侧线 " + key.home.getName() + "：" + e.getMessage(); }
        }
    }
    Job job(Siding home, List<String> routes) {
        return jobs.computeIfAbsent(new Key(home,routes), key -> {
            Job job = new Job(key);
            pending.add(job);
            return job;
        });
    }
    void advance() {
        for (int i = 0; i < 8 && !pending.isEmpty(); i++) {
            Job job = pending.removeFirst();
            job.step();
            if (job.ends == null && job.error == null) pending.addLast(job);
        }
    }

    // Full paths belong in the MTR world save, not in network VehicleUpdate packets.
    private static JsonObject encode(Siding path) {
        JsonObject depot = new JsonObject(), siding = new JsonObject(), result = new JsonObject();
        path.area.serializeFullData(new JsonWriter(depot));
        path.serializeFullData(new JsonWriter(siding));
        siding.remove("vehicles");
        siding.remove("lccmtrDuties");
        result.add("depot",depot);
        result.add("siding",siding);
        return result;
    }
    static Siding freeze(Simulator sim, Siding path) { return decode(sim,encode(path)); }
    private static Siding decode(Simulator sim, JsonObject data) {
        Depot depot = new Depot(new JsonReader(data.get("depot")),sim);
        var plan = SplitService.plan(depot);
        if (plan.multi()) SplitService.routes(depot,plan.frontUp(),plan.frontDown());
        SplitService.state(depot).lccmtr$config("");
        depot.writeRouteCache(sim.routeIdMap);
        for (Route route : depot.routes) route.depots.removeIf(d -> d == depot);
        Siding track = new Siding(new JsonReader(data.get("siding")),sim);
        track.area = depot;
        depot.savedRails.add(track);
        depot.writePathCache();
        track.init();
        return track;
    }
    public static void save(Collection<Vehicle> vehicles, WriterBase writer) {
        JsonObject data = new JsonObject();
        for (Vehicle v : vehicles) if (v.dutyPath != null && v.getIsOnRoute()) {
            JsonObject path = encode(v.dutyPath);
            var part = SplitRun.part(v);
            if (part != null && part.run != null) path.addProperty("pair",SplitService.JSON.toJson(part.run.frozen()));
            data.add(Long.toString(v.getId()),path);
        }
        if (data.size() > 0) writer.writeString("lccmtrDuties",data.toString());
    }
    public static void restore(Simulator sim, Collection<Vehicle> vehicles, String saved) {
        JsonObject data = new JsonParser().parse(saved).getAsJsonObject();
        for (Vehicle v : vehicles) {
            String id = Long.toString(v.getId());
            if (data.has(id)) {
                JsonObject path = data.getAsJsonObject(id);
                v.bindDuty(decode(sim,path));
                if (path.has("pair") && SplitRun.part(v)!=null)
                    SplitRun.restorePair(v,SplitService.JSON.fromJson(path.get("pair").getAsString(),SplitRun.Frozen.class));
            }
        }
    }
}
