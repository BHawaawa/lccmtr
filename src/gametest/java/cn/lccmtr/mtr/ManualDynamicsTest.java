package cn.lccmtr.mtr;

import net.minecraft.test.TestContext;
import org.mtr.core.data.*;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Angle;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;

import java.nio.file.Files;
import java.util.List;

import static cn.lccmtr.mtr.MtrAccess.*;
import static org.mtr.core.data.TransportMode.TRAIN;

final class ManualDynamicsTest {
    static void verify(TestContext ctx) throws Exception {
        var sim = new Simulator("physics", new String[]{"physics"}, Files.createTempDirectory("physics"), false);
        var a = new Position(0, 64, 0);
        var b = new Position(200, 64, 0);
        var c = new Position(400, 68, 0);
        var flat = track(a, b);
        var hill = track(b, c);
        var level = segment(flat, a, b, 0);
        var up = segment(hill, b, c, 200);
        var down = segment(hill, c, b, 400);
        var extra = consist(level, 1, 20, 4, 4);
        verifyForces(ctx, level);
        set(extra, "immutablePath", new ObjectImmutableList<>(List.of(level, up, down)));
        set(extra, "totalDistance", 600d);
        var train = new Vehicle(extra, new Siding(a, b, 64, TRAIN, sim), TRAIN, sim);
        set(train, "nextStoppingIndexManual", 2L);
        set(train, "nextStoppingIndexAto", 2L);
        set(train, "manualCooldown", 10000L);
        double coast = run(train, 110, .01, 0);
        ctx.assertTrue(coast < .01 && coast > .00999 && extra.getPowerLevel() == 0, "N loses speed gently without braking");
        ctx.assertTrue(Math.abs(progress(train) - 110 - coast * 50) < 1e-10, "New speed drives the actual position");
        var flatSample = ManualTrainPhysics.sample(train);
        ctx.assertTrue(flatSample != null && flatSample.effort() == 0 && flatSample.permille() == 0, "N reports zero traction");
        ctx.assertTrue(run(train, 110, .01, 1) > .01, "Low power accelerates on level track");
        ctx.assertTrue(run(train, 310, .01, 1) < .01 && extra.getPowerLevel() == 1, "Uphill can overcome P1");
        var climb = ManualTrainPhysics.sample(train);
        ctx.assertTrue(climb.permille() > 0 && climb.tonnes() == 40 && climb.force() > 0 && climb.acceleration() < 0, "HUD reports positive effort even when losing speed");
        ctx.assertTrue(run(train, 310, .01, 9) > .01, "Full power climbs the same grade");
        ctx.assertTrue(run(train, 510, .01, 0) > .01, "Reversing the slope accelerates N");
        var descent = ManualTrainPhysics.sample(train);
        ctx.assertTrue(descent.permille() < 0 && descent.effort() == 0, "Reversed grade and no power during downhill acceleration");
        ctx.assertTrue(Math.abs(ManualTrainPhysics.track(extra, 410).grade()) < 1e-6, "Front and rear balance across a crest");
        ctx.assertTrue(run(train, 510, .029999, 0) == extra.getMaxManualSpeed(), "Downhill respects the manual cap");
        ctx.assertTrue(ManualTrainPhysics.sample(train).acceleration() == 0, "Speed cap also limits the displayed acceleration");
        ctx.assertTrue(run(train, 110, 1e-7, 0) == 0, "Coasting stops without reversing");
        double braking = run(train, 110, .01, -1);
        var service = ManualTrainPhysics.sample(train);
        ctx.assertTrue(braking < coast && service.force() < 0 && service.effort() == 0, "Service brake is a negative wheel force");
        ctx.assertTrue(run(train, 510, .01, -1) > braking && run(train, 310, .01, -1) < braking, "Same brake, different grades");
        ctx.assertTrue(run(train, 110, .01, -7) < braking, "Stronger service brake");
        ctx.assertTrue(Math.abs(run(train, 510, .01, -8) - .008) < 1e-12, "Emergency brake remains native");
        ctx.assertTrue(Float.isNaN(ManualTrainPhysics.sample(train).force()), "No invented service effort during EB");
        ctx.assertTrue(Math.abs(run(train, 110, .031, 0) - .0308) < 1e-12 && extra.getPowerLevel() == -5, "Native overspeed correction takes priority");
        // Client prediction must ignore the stale native N target and integrate from its own speed.
        var client = new Vehicle(extra, null, TRAIN, null);
        set(extra, "isCurrentlyManual", true);
        set(extra, "speedTarget", .012);
        set(extra, "stoppingPoint", 550d);
        ctx.assertTrue(Math.abs(run(client, 110, .01, 0) - coast) < 1e-12, "Client/server N agreement");
        ctx.assertTrue(Math.abs(run(client, 110, .01, -1) - braking) < 1e-12, "Client/server brake agreement");
        set(extra, "speedTarget", -1d);
        set(extra, "stoppingPoint", 112d);
        ctx.assertTrue(run(client, 110, .01, 9) < .01, "Forced stop still wins over manual power");
        set(extra, "speedTarget", .012);
        set(extra, "isCurrentlyManual", false);
        ctx.assertTrue(run(client, 110, .01, 0) == .012, "ATO still uses native speed target");
        // A genuine quarter-circle, not a grade or a change in notch.
        var turnEnd = new Position(200, 64, 200);
        var turn = Rail.newRail(a, Angle.E, turnEnd, Angle.N, Rail.Shape.QUADRATIC, 0, new ObjectArrayList<>(),
                120, 120, false, false, true, false, true, TRAIN);
        var bend = new PathData(turn, 0, 0, 0, a, turnEnd);
        var arc = new PathData(bend, 0, bend.getRailLength());
        set(extra, "immutablePath", new ObjectImmutableList<>(List.of(arc)));
        set(extra, "isCurrentlyManual", true);
        set(extra, "stoppingPoint", arc.getEndDistance());
        double turning = run(client, 110, .01, 0);
        var onBend = ManualTrainPhysics.sample(client);
        ctx.assertTrue(onBend.curve() > 0 && onBend.curve() < .48 && onBend.permille() == 0,
                "Horizontal curvature produces small resistance: " + onBend);
        ctx.assertTrue(turning < coast && coast - turning <= .012 * 50 / 1e6, "Bend slightly reduces coasting speed");
    }

    private static VehicleExtraData consist(PathData track, int count, double length, double acceleration, double deceleration) {
        var cars = new ObjectArrayList<VehicleCar>();
        for (int i = 0; i < count; i++) cars.add(new VehicleCar("test", length, 3, -7, 7, 0, 0));
        return VehicleExtraData.create(1, 2, 64, cars, new ObjectArrayList<>(), new ObjectArrayList<>(),
                new ObjectArrayList<>(), track, false, acceleration * 1e-6, deceleration * 1e-6, true, .03, 5000);
    }

    private static ManualTrainPhysics.Forces force(VehicleExtraData extra, int notch, double speed, double grade) {
        set(extra, "powerLevel", (long) notch);
        return ManualTrainPhysics.forces(extra, speed, new ManualTrainPhysics.Track(grade, 0));
    }

    private static void verifyForces(TestContext ctx, PathData level) {
        var six = consist(level, 6, 20, 1, 1);
        var longer = consist(level, 6, 24, 1, 1);
        var four = consist(level, 4, 20, 1, 1);
        var tuned = consist(level, 6, 20, .5, .75);
        var base = force(six, 9, 10, 0);
        var heavy = force(longer, 9, 10, 0);
        ctx.assertTrue(base.tonnes() == 240 && heavy.tonnes() == 276 && base.traction() == 240,
                "Consist mass and installed force: " + base + " / " + heavy);
        ctx.assertTrue(base.traction() == heavy.traction() && heavy.acceleration() < base.acceleration(), "Longer bodies with the same motors");
        ctx.assertTrue(force(six, 1, 10, .0055).acceleration() > 0 && force(longer, 1, 10, .0055).acceleration() < 0,
                "Changing only body length can reverse acceleration at the same speed, grade and notch");
        ctx.assertTrue(force(longer, -5, 10, 0).acceleration() > force(six, -5, 10, 0).acceleration(), "Same brakes on a heavier train");
        ctx.assertTrue(force(four, 9, 10, 0).acceleration() > base.acceleration(), "Fewer cars change the power to mass ratio");
        ctx.assertTrue(Math.abs(base.acceleration() - (240 - 4.92 - .72) / 240) < 1e-10, "Independent kN/t force balance");
        ctx.assertTrue(force(tuned, 9, 10, 0).traction() == 120 && force(tuned, -7, 10, 0).brake() == 180,
                "Independent depot traction and brake coefficients");
        for (int i = -7; i < 9; i++) {
            var f = force(six, i, 10, 0);
            ctx.assertTrue(f.traction() * f.brake() == 0 && f.acceleration() < force(six, i + 1, 10, 0).acceleration(), "Ordered notch " + i);
        }
        ctx.assertTrue(force(six, 9, 80 / 3.6, 0).traction() == 120, "Constant power above 40 km/h");
        var neutral = force(six, 0, 10, -.02);
        ctx.assertTrue(neutral.traction() == 0 && neutral.brake() == 0 && neutral.acceleration() > 0,
                "N accelerates downhill without wheel output");
        ctx.assertTrue(force(six, 0, 10, -.001).acceleration() < 0, "Shallow descent cannot overcome resistance");
        ctx.assertTrue(force(six, 1, 10, .005).acceleration() > 0 && force(six, 1, 25, .005).acceleration() < 0,
                "Same train, notch and hill can gain or lose speed");
        ctx.assertTrue(force(six, -1, 10, -.02).acceleration() > 0 && force(six, -2, 10, -.02).acceleration() < 0,
                "Gravity can exceed light braking");
    }

    private static Rail track(Position a, Position b) {
        return Rail.newRail(a, Angle.E, b, Angle.W, Rail.Shape.QUADRATIC, 0, new ObjectArrayList<>(),
                120, 120, false, false, true, false, true, TRAIN);
    }

    private static PathData segment(Rail rail, Position a, Position b, double start) {
        return new PathData(new PathData(rail, 0, 0, 0, a, b), start, start + 200);
    }

    private static double run(Vehicle train, double head, double initial, int notch) {
        set(train, "railProgress", head);
        set(train, "speed", initial);
        set(train.vehicleExtraData, "powerLevel", (long) notch);
        train.simulate(50, null, null);
        return speed(train);
    }
}
