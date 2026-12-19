package cn.lccmtr.mtr;

import net.minecraft.test.TestContext;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Siding;
import org.mtr.core.data.Station;
import org.mtr.core.data.Vehicle;
import org.mtr.core.operation.ArrivalResponse;
import org.mtr.core.operation.ArrivalsRequest;
import org.mtr.core.operation.ArrivalsResponse;
import org.mtr.core.serializer.JsonReader;
import org.mtr.core.serializer.JsonWriter;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Utilities;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongImmutableList;
import java.time.*;
import java.util.*;
import static cn.lccmtr.mtr.TimetableService.*;
import static cn.lccmtr.mtr.SplitRun.vehicles;

final class GroupDispatchTest {
    private static MtrOperations.Train train(Simulator sim, long id) {
        return MtrOperations.snapshot(sim,false).trains().stream()
                .filter(t -> Long.toString(id).equals(t.id())).findFirst()
                .orElseThrow(() -> new AssertionError("Missing train " + id));
    }

    private static void checkStops(TestContext ctx, MtrOperations.Train train) {
        var duty = train.duty();
        ctx.assertTrue(duty != null && "06:00:00".equals(duty.departure()) && duty.nextStopIndex() == 0,
                "Expected first UTC duty at launch: " + duty);
        // Merge both shared boundaries at platform 1, but preserve the return visits.
        var order = List.of(0,1,2,3,2,1,0);
        ctx.assertTrue(duty.stops().size() == order.size(), "Unexpected duty stops: " + duty.stops());
        var boundary = duty.stops().get(1);
        ctx.assertTrue("S1001".equals(boundary.number()) && "S1002".equals(boundary.departureNumber())
                        && boundary.routeId().equals(duty.stops().get(0).routeId())
                        && boundary.departureRouteId().equals(duty.stops().get(2).routeId())
                        && boundary.platformId().equals(duty.stops().get(5).platformId()),
                "Shared platform must retain both trips: " + boundary);
        ctx.assertTrue("Line S1001".equals(train.info().route()) && "Station 0".equals(train.info().origin())
                        && "Station 1".equals(train.info().direction()), "Missing launch route: " + train.info());
        LocalTime previous = LocalTime.of(6,0);
        for (int i = 0; i < order.size(); i++) {
            var stop = duty.stops().get(i);
            ctx.assertTrue(("Station " + order.get(i)).equals(stop.station()) && ("P" + order.get(i)).equals(stop.platform()),
                    "Wrong duty stop at " + i + ": " + stop);
            var arrival = LocalTime.parse(stop.arrival());
            var departure = LocalTime.parse(stop.departure());
            ctx.assertTrue(arrival.isAfter(previous) && departure.equals(arrival.plusSeconds(10)),
                    "Expected travel and a single 10s dwell after " + previous + ": " + stop);
            previous = departure;
        }
    }

    private static List<ArrivalResponse> arrivals(Simulator sim, Platform platform) {
        var request = new ArrivalsRequest(LongImmutableList.of(platform.getId()), 16, 16);
        var response = request.getArrivals(sim);
        return new ArrivalsResponse(new JsonReader(Utilities.getJsonObjectFromData(response))).getArrivals();
    }

    private record Visit(int stopIndex, Platform platform, String number, String destination) {
        boolean atPlatform(Vehicle train) {
            double progress = MtrAccess.progress(train);
            return train.vehicleExtraData.immutablePath.stream().anyMatch(p -> p.getSavedRailBaseId() == platform.getId()
                    && Math.abs(p.getEndDistance() - progress) < 0.5);
        }

        void check(TestContext ctx, Simulator sim, boolean dwelling) {
            var rows = arrivals(sim, platform);
            String phase = dwelling ? "dwelling" : "approaching";
            ctx.assertTrue(rows.stream().filter(row -> number.equals(row.getRouteNumber())).count() == 1,
                    number + " " + phase + " at " + platform.getId() + ": " + rows);
            var next = rows.get(0);
            ctx.assertTrue(next.getPlatformId() == platform.getId() && number.equals(next.getRouteNumber())
                            && destination.equals(next.getDestination()) && next.getRealtime()
                            && next.getDeparture() >= next.getArrival() && next.getDeparture() >= sim.getCurrentMillis()
                            && (dwelling ? next.getArrival() <= sim.getCurrentMillis() : next.getArrival() > sim.getCurrentMillis()),
                    "Expected " + number + " to " + destination + " " + phase + ": " + next);
        }
    }

    static void verify(TestContext ctx) throws Exception {
        var f = SplitTest.track("independent");
        var sim = f.sim(); var d = f.depot(); var home = f.siding();
        var platforms = f.platforms();
        for (int i = 0; i < platforms.size(); i++) {
            platforms.get(i).setName("P" + i);
            var station = new Station(sim);
            var center = platforms.get(i).getMidPosition();
            station.setCorners(center.offset(-36,-4,-4), center.offset(36,4,4));
            station.setName("Station " + i);
            sim.stations.add(station);
        }
        // Both platforms are visited twice. A departure removes that visit, not the return trip.
        var visits = List.of(new Visit(0, platforms.get(0), "S1001", "Station 1"),
                new Visit(2, platforms.get(2), "S1002", "Station 3"),
                new Visit(4, platforms.get(2), "S1003", "Station 1"),
                new Visit(6, platforms.get(0), "S1004", "Station 0"));
        var group = new DepotPlan.Group();
        group.edit("06:00:00+S1001/S1002/S1003/S1004");
        for (int[] order : List.of(new int[]{0,1},new int[]{1,2,3},new int[]{2,1},new int[]{1,0})) {
            var route = SplitTest.route(sim,platforms,order);
            route.setName("Line " + group.numbers.get(group.routeIds.size()));
            group.routeIds.add(Long.toString(route.getId()));
        }
        var shortGroup = new DepotPlan.Group();
        shortGroup.edit("06:00:30+S2001/S2002");
        shortGroup.routeIds.add(Long.toString(SplitTest.route(sim,f.platforms(),0,1,2,3).getId()));
        shortGroup.routeIds.add(Long.toString(SplitTest.route(sim,f.platforms(),2,1,0).getId()));
        sim.sync(); home.tick();
        String key = Long.toString(d.getId());
        d.setFrequency(6,20); d.getRealTimeDepartures().add(10L); d.getRouteIds().add(Long.parseLong(group.routeIds.get(0)));
        var change = "{action:'switch',mode:'TIMETABLED',expectedRevision:0,confirmed:true}";
        var view = handle(sim,key,change);
        ctx.assertTrue(d.getFrequency(6)==0 && d.getRouteIds().isEmpty() && d.getRealTimeDepartures().isEmpty(),"Native reset");
        try { handle(sim,key,change); throw new AssertionError("stale revision"); } catch (RevisionConflict ok) { }
        var payload = Map.of("action","apply","expectedRevision",view.revision(),"groups",List.of(group,shortGroup),"timezone","UTC");
        var last = group.routeIds.remove(3);
        try { handle(sim,key,SplitService.JSON.toJson(payload)); throw new AssertionError("mismatch"); } catch (IllegalArgumentException ok) { }
        group.routeIds.add(last);
        handle(sim,key,SplitService.JSON.toJson(payload));
        long due = Instant.ofEpochMilli(sim.getCurrentMillis()).atZone(ZoneOffset.UTC).toLocalDate().plusDays(1).atTime(6,0).toInstant(ZoneOffset.UTC).toEpochMilli();
        for(int i=300;i>0;i--) { home.simulateTrain(50,null); tick(sim,due-i); }
        var v = vehicles(home).iterator().next();
        ctx.assertTrue(!v.getIsOnRoute(),"No early launch");
        MtrAccess.set(sim,"currentMillis",due-1);
        ctx.assertTrue(arrivals(sim,platforms.get(0)).isEmpty(),"No arrivals for an unlaunched duty");
        MtrAccess.set(sim,"currentMillis",due);
        tick(sim);
        var state = snapshot(sim.dimension,key);
        ctx.assertTrue(v.getIsOnRoute(),"Launch failed: "+SplitService.JSON.toJson(state.tasks));
        long id = v.getId();
        var launched = train(sim,id);
        ctx.assertTrue("S1001".equals(launched.currentTrainNumber()) && launched.deviationMs() != null
                        && Math.abs(launched.deviationMs()) < 1000, "Expected on-time S1001: " + launched.deviationMs());
        checkStops(ctx,launched);
        // A downstream platform needs its own segment number even while S1001 is running.
        visits.get(1).check(ctx,sim,false);
        var seen = new ArrayList<String>();
        int departed = 0;
        boolean dwelling = false;
        for (int i=0; i<20000; i++) {
            String number = numberFor(v);
            if (number.equals("S2001")) break;
            if (!number.isEmpty() && (seen.isEmpty() || !number.equals(seen.get(seen.size()-1)))) {
                ctx.assertTrue(seen.size() < visits.size() && number.equals(visits.get(seen.size()).number()),
                        "Unexpected segment " + number + " after " + seen);
                visits.get(seen.size()).check(ctx,sim,false);
                seen.add(number);
            }
            // The last segment's number clears on arrival, before the terminal dwell ends.
            if (departed < visits.size()) {
                var visit = visits.get(departed);
                if (!dwelling && !v.isMoving() && v.vehicleExtraData.getDoorMultiplier() > 0 && visit.atPlatform(v)) {
                    visit.check(ctx,sim,true);
                    var current = train(sim,id);
                    var stop = current.duty().stops().get(visit.stopIndex());
                    ctx.assertTrue(number.equals(current.currentTrainNumber()) && current.duty().nextStopIndex() == visit.stopIndex()
                                    && visit.number().equals(stop.number()) && ("Line " + visit.number()).equals(stop.route()),
                            "Wrong dwelling stop for " + visit.number() + ": " + current.duty());
                    dwelling = true;
                } else if (dwelling && v.isMoving() && !visit.atPlatform(v)) {
                    var duty = train(sim,id).duty();
                    int next = departed + 1 == visits.size() ? duty.stops().size() : visit.stopIndex() + 1;
                    ctx.assertTrue(duty.nextStopIndex() == next, "Wrong next stop after " + visit.number() + ": " + duty);
                    var rows = arrivals(sim,visit.platform());
                    ctx.assertTrue(rows.stream().noneMatch(row -> visit.number().equals(row.getRouteNumber())),
                            "Departed " + visit.number() + " still displayed: " + rows);
                    dwelling = false;
                    departed++;
                }
            }
            ctx.assertTrue(v.getId()==id,"Consist changed");
            // Native requests read the simulator clock. Advance it with the train, including the queue boundary.
            long elapsed = (i + 1) * 50L;
            if (elapsed == 30000) {
                tick(sim,due+29999);
                ctx.assertTrue(snapshot(sim.dimension,key).tasks.get(1).state==TaskState.SCHEDULED,"second precision");
            }
            MtrAccess.set(sim,"currentMillis",due+elapsed);
            home.simulateTrain(50,null);
            tick(sim);
            if (elapsed == 30000) {
                ctx.assertTrue(snapshot(sim.dimension,key).tasks.get(1).state==TaskState.WAITING_VEHICLE,"queue");
                ctx.assertTrue(arrivals(sim,platforms.get(0)).stream().noneMatch(row -> "S2001".equals(row.getRouteNumber())),
                        "Queued duty must not publish an arrival");
            }
            if (elapsed == 55000) { // Restore with the second duty already queued.
                var before = train(sim,id);
                var json = new org.mtr.libraries.com.google.gson.JsonObject();
                home.serializeFullData(new JsonWriter(json));
                var loaded = new Siding(new JsonReader(json),sim);
                loaded.area = d; loaded.init();
                var restored = vehicles(loaded).iterator().next();
                ctx.assertTrue(restored.dutyPath!=null && restored.vehicleExtraData.immutablePath.size()==v.vehicleExtraData.immutablePath.size() && restored.getId()==id,"Recover frozen duty");
                vehicles(home).clear(); vehicles(home).add(restored); v = restored;
                handle(sim,key,"{action:'refresh',expectedRevision:2}");
                var after = train(sim,id);
                ctx.assertTrue(before.currentTrainNumber().equals(after.currentTrainNumber())
                                && before.duty().nextStopIndex() == after.duty().nextStopIndex()
                                && launched.duty().departure().equals(after.duty().departure())
                                && launched.duty().stops().equals(after.duty().stops()) && after.deviationMs() != null,
                        "Restoring the siding changed the active duty: " + after.duty());
            }
        }
        ctx.assertTrue(List.copyOf(seen).equals(group.numbers),"Actual sequence: "+seen+" progress="+MtrAccess.progress(v));
        ctx.assertTrue(departed == visits.size(),"Missing dwell or departure after " + departed + " visits");
        state = snapshot(sim.dimension,key);
        ctx.assertTrue(state.tasks.get(0).state==TaskState.COMPLETED && numberFor(v).equals("S2001"),"Failed to reuse train: "+SplitService.JSON.toJson(state.tasks));
        var reused = train(sim,id);
        long delay = sim.getCurrentMillis() - (due + 30000);
        ctx.assertTrue("S2001".equals(reused.currentTrainNumber()) && "06:00:30".equals(reused.duty().departure())
                        && reused.duty().nextStopIndex() == 0 && "S2001".equals(reused.duty().stops().get(0).number()),
                "Reused train must show the queued UTC duty: " + reused.duty());
        // Both duties reach the same first platform. Queueing must not shift its planned arrival.
        var firstArrival = LocalTime.parse(launched.duty().stops().get(0).arrival());
        ctx.assertTrue(firstArrival.plusSeconds(30).equals(LocalTime.parse(reused.duty().stops().get(0).arrival())),
                "Queued timetable shifted to actual departure: " + reused.duty());
        ctx.assertTrue(delay > 0 && reused.deviationMs() != null && Math.abs(reused.deviationMs() - delay) < 1000,
                "Expected queue delay " + delay + "ms, got " + reused.deviationMs());
        new Visit(0, platforms.get(0), "S2001", "Station 3").check(ctx,sim,false);
        handle(sim,key,"{action:'switch',mode:'ORDINARY',expectedRevision:3,confirmed:true}");
        ctx.assertTrue(v.getIsOnRoute() && snapshot(sim.dimension,key).groups.isEmpty(),"Finish finite run");
        for (int i=0;i<20000 && v.getIsOnRoute();i++) home.simulateTrain(50,null);
        ctx.assertTrue(!v.getIsOnRoute(),"Return to depot");
        parallel(ctx);
    }

    private static void parallel(TestContext ctx) throws Exception {
        var f = SplitTest.track("parallel");
        var sim = f.sim(); var d = f.depot(); var home = f.siding();
        var second = new Siding(SplitTest.pos(0),SplitTest.pos(1),64,home.getTransportMode(),sim);
        second.setVehicleCars(home.getVehicleCars()); second.setMaxVehicles(1);
        second.setName("10"); home.setName("2"); sim.sidings.add(second);
        var groups = new ArrayList<DepotPlan.Group>();
        for (int i=0;i<3;i++) {
            var g = new DepotPlan.Group(); g.edit("23:59:59+T"+i+"1/T"+i+"2");
            g.routeIds.add(Long.toString(SplitTest.route(sim,f.platforms(),0,i%2+1,3).getId()));
            g.routeIds.add(Long.toString(SplitTest.route(sim,f.platforms(),2,1,0).getId()));
            groups.add(g);
        }
        sim.sync(); home.tick(); second.tick();
        String key=Long.toString(d.getId());
        handle(sim,key,"{action:'switch',mode:'TIMETABLED',expectedRevision:0,confirmed:true}");
        var payload=Map.of("action","apply","expectedRevision",1,"groups",groups,"timezone","UTC");
        handle(sim,key,SplitService.JSON.toJson(payload));
        long due=snapshot(sim.dimension,key).tasks.get(0).plannedDepartureAt;
        for (int i=500;i>0;i--) { home.simulateTrain(50,null); second.simulateTrain(50,null); tick(sim,due-i); }
        tick(sim,due);
        var a=vehicles(home).iterator().next(); var b=vehicles(second).iterator().next();
        var tasks=snapshot(sim.dimension,key).tasks;
        ctx.assertTrue(numberFor(a).equals("T01") && numberFor(b).equals("T11") && tasks.get(2).state==TaskState.WAITING_VEHICLE,
                "Same second allocation: "+SplitService.JSON.toJson(tasks));
        ctx.assertTrue(a.dutyPath.area.routes.get(0)!=b.dutyPath.area.routes.get(0) && d.getRouteIds().isEmpty(),"Independent routes");
        MtrAccess.set(sim,"currentMillis",due);
        var midnight = train(sim,a.getId());
        ctx.assertTrue("23:59:59".equals(midnight.duty().departure())
                        && midnight.duty().stops().stream().allMatch(stop -> stop.arrival().endsWith(" +1") && stop.departure().endsWith(" +1")),
                "Cross-midnight timetable lost day offsets: " + midnight.duty());
        // Reopen the persisted claims and queue; do not replay either departure.
        for (String field : List.of("STATES","LOADED","LAST_TICKS")) {
            var member = TimetableService.class.getDeclaredField(field); member.setAccessible(true);
            Object value = member.get(null);
            if (value instanceof Map<?,?> map) map.clear(); else ((Set<?>)value).clear();
        }
        tick(sim,due+500);
        tasks=snapshot(sim.dimension,key).tasks;
        ctx.assertTrue(tasks.size()==3 && numberFor(a).equals("T01") && numberFor(b).equals("T11") && tasks.get(2).state==TaskState.WAITING_VEHICLE,"Reload active jobs and waiting queue");
        MtrAccess.set(sim,"currentMillis",due+1000);
        tick(sim,due+1000);
        var resumed = train(sim,a.getId());
        ctx.assertTrue(midnight.duty().equals(resumed.duty()) && resumed.deviationMs() - midnight.deviationMs() == 1000,
                "Midnight or reload reset the held train's schedule");
        tasks=snapshot(sim.dimension,key).tasks;
        ctx.assertTrue(tasks.size()==5 && tasks.stream().filter(t->t.state==TaskState.SCHEDULED).count()==3 && numberFor(a).equals("T01") && numberFor(b).equals("T11"),"Midnight must cancel only the waiting job");
    }
}
