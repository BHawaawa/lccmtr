package cn.lccmtr.mtr;

import net.minecraft.test.TestContext;
import org.mtr.core.data.Depot;
import org.mtr.core.operation.ArrivalResponse;
import org.mtr.core.operation.ArrivalsRequest;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongImmutableList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static cn.lccmtr.mtr.SplitRun.vehicles;
import static cn.lccmtr.mtr.TimetableService.*;

final class TimetableDispatchTest {
    static void verify(TestContext ctx) throws Exception {
        var track = SplitTest.track("timetable");
        var sim = track.sim();
        var depot = track.depot();
        var siding = track.siding();
        var outbound = SplitTest.route(sim, track.platforms(), 0, 1, 2, 3);
        var inbound = SplitTest.route(sim, track.platforms(), 2, 1, 0);
        depot.getRouteIds().add(outbound.getId());
        depot.getRouteIds().add(inbound.getId());
        sim.sync();
        Depot.generateDepots(sim, new ObjectArrayList<>(List.of(depot)));
        for (int i = 0; i < 1000 && depot.getLastGeneratedStatus() != Depot.GeneratedStatus.SUCCESSFUL; i++) {
            depot.tick();
            siding.tick();
        }
        ctx.assertTrue(depot.getLastGeneratedStatus() == Depot.GeneratedStatus.SUCCESSFUL, "Generate timetable route: " + depot.getLastGeneratedStatus());
        String key = Long.toString(depot.getId());
        MtrOperations.refreshTimetableSidings(sim, sim.dimension, key);
        setTimezone(sim.dimension,key,"UTC");
        var plan = snapshot(sim.dimension, key);
        var time = LocalTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MINUTES);
        var slot = new Slot("slot", "G1", "G2", Long.toString(siding.getId()), Long.toString(outbound.getId()), Long.toString(inbound.getId()), time.toString());
        var draft = saveDraft(sim.dimension, key, plan.sidings, List.of(slot), plan.revision);
        long due = publish(sim.dimension, key, draft.revision, true).tasks.get(0).plannedDepartureAt;

        var legacy = handle(sim,key,null);
        ctx.assertTrue(legacy.legacy() && legacy.groups().get(0).numbers.equals(List.of("G1","G2"))
                && !snapshot(sim.dimension,key).grouped,"Reading legacy plan must not migrate or clear fixed siding");
        siding.simulateTrain(50, null);
        ctx.assertTrue(vehicles(siding).size() == 1, "Empty timetabled siding must create one consist");
        var train = vehicles(siding).iterator().next();
        train.startUp(0, due - 1);
        TimetableService.tick(sim, due - 1);
        ctx.assertTrue(!train.getIsOnRoute() && !train.isMoving(), "No native or early departure");
        sim.tick();
        var task = snapshot(sim.dimension, key).tasks.get(0);
        ctx.assertTrue(task.state == TaskState.RUNNING && train.getIsOnRoute(), "Scheduled train did not depart: " + task.state + " " + task.exception);
        var request = new ArrivalsRequest(LongImmutableList.of(track.platforms().get(0).getId()), 10, -1);
        var arrivals = request.getArrivals(sim).getArrivals();
        ctx.assertTrue(arrivals.stream().map(ArrivalResponse::getRouteNumber).toList().equals(List.of("G1", "G2"))
                && arrivals.get(0).getRouteId() == outbound.getId() && arrivals.get(1).getRouteId() == inbound.getId()
                && !"G1".equals(outbound.getRouteNumber()) && !"G2".equals(inbound.getRouteNumber()),
                "Fixed siding must report both visits without changing the routes: " + arrivals);
        boolean stopped = false, resumed = false;
        for (int i = 0; i < 15000 && train.getIsOnRoute(); i++) {
            siding.simulateTrain(50, null);
            ctx.assertTrue(vehicles(siding).size() == 1 && vehicles(siding).contains(train), "Lost or duplicated scheduled vehicle");
            if (train.getIsOnRoute() && !train.isMoving()) stopped = true;
            if (stopped && train.isMoving()) resumed = true;
        }
        ctx.assertTrue(resumed && !train.getIsOnRoute(), "Scheduled train must resume after stops and return");
        sim.tick();
        var completed = snapshot(sim.dimension, key);
        ctx.assertTrue(completed.tasks.get(0).state == TaskState.COMPLETED && completed.sidings.get(0).occupiedTaskId.isBlank(), "Return must release siding");
        ctx.assertTrue(request.getArrivals(sim).getArrivals().isEmpty(), "No arrivals after stabling");
        // Path regeneration discards idle vehicles. A stale ID must not stall future days.
        siding.clearVehicles();
        siding.simulateTrain(50, null);
        var replacement = vehicles(siding).iterator().next();
        long tomorrow = due + 86_400_000L;
        TimetableService.tick(sim, tomorrow + 50);
        var next = snapshot(sim.dimension, key);
        ctx.assertTrue(replacement != train && replacement.getIsOnRoute() && next.tasks.get(0).state == TaskState.RUNNING
                && next.sidings.get(0).vehicleKey.equals(Long.toString(replacement.getId())), "Rebind a regenerated consist on its first frame");
        siding.clearVehicles();
        TimetableService.tick(sim, tomorrow + 100);
        var lost = snapshot(sim.dimension, key);
        ctx.assertTrue(lost.tasks.get(0).state == TaskState.BLOCKED && lost.sidings.get(0).occupiedTaskId.isBlank(), "Missing train must release its claim");
        siding.simulateTrain(50, null);
        siding.simulateTrain(50, null);
        var idle = vehicles(siding).iterator().next();
        setMode(sim.dimension, key, Mode.ORDINARY);
        idle.startUp(0, tomorrow + 150);
        ctx.assertTrue(idle.getIsOnRoute(), "Native departure restored");
        var loop = new org.mtr.core.data.Vehicle(SplitRun.extra(siding,siding.getVehicleCars()),siding,siding.getTransportMode(),sim);
        MtrAccess.set(loop.vehicleExtraData,"repeatIndex2",1L);
        MtrAccess.set(loop,"railProgress",MtrAccess.call(loop.vehicleExtraData,"getDefaultPosition"));
        loop.startUp(1,tomorrow + 150);
        vehicles(siding).add(loop);
        ctx.assertTrue(loop.getIsOnRoute() && loop.repeatsDuty(),"Loop test fixture");
        handle(sim,key,"{action:'switch',mode:'TIMETABLED',confirmed:true,expectedRevision:"+snapshot(sim.dimension,key).revision+"}");
        ctx.assertTrue(!loop.getIsOnRoute() && !vehicles(siding).contains(loop),"Force infinite run home");
        ctx.assertTrue(idle.getIsOnRoute() && idle.dutyPath!=null && depot.getRouteIds().isEmpty(),"Protect finite native run");
        for (int i=0;i<20000 && idle.getIsOnRoute();i++) siding.simulateTrain(50,null);
        ctx.assertTrue(!idle.getIsOnRoute() && vehicles(siding).contains(idle),"Native train must finish after switch");
    }
}
