package cn.lccmtr.mtr;

import java.util.List;

import static cn.lccmtr.mtr.MtrAccess.*;

public final class MtrLiftPhysics {
    private MtrLiftPhysics() { }

    public static double limit(Object lift, double requested, double speedLimit) {
        List<?> instructions = (List<?>) get(lift, "instructions");
        if (instructions.isEmpty()) return 0;
        int floor = ((Number) call(instructions.get(0), "getFloor")).intValue();
        double target = ((Number) call(lift, "getProgress", new Class<?>[]{int.class}, floor)).doubleValue();
        double remaining = Math.abs(target - progress(lift));
        double acceleration = MtrLiftSettings.state(lift).acceleration() / 1_000_000;
        double envelope = Math.max(acceleration, Math.sqrt(2 * acceleration * remaining));
        double cap = Math.min(speedLimit, envelope);
        return Math.max(-cap, Math.min(cap, requested));
    }
}
