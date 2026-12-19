package cn.lccmtr.mtr;

import org.mtr.core.data.PathData;
import org.mtr.core.data.TransportMode;
import org.mtr.core.data.Vehicle;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.core.tool.Utilities;
import org.mtr.core.tool.Vector;

import java.util.List;

/** Longitudinal force balance for manual trains. Units: metres, seconds, tonnes and kN. */
public final class ManualTrainPhysics {
    private static final double BASE_SPEED = 40 / 3.6;
    private static final double GRAVITY = 9.80665;
    // Generic metro calibration, not manufacturer data. Per equivalent powered car / per braked car.
    private static final double[] TRACTION_KN = {0, 4, 8, 13, 18, 24, 30, 36, 42, 48};
    private static final double[] BRAKE_KN = {0, 5, 10, 16, 22, 28, 34, 40};

    private ManualTrainPhysics() { }

    record Track(double grade, double curveResistancePerTonne) { }
    record Forces(double tonnes, double traction, double brake, double running, double curve, double slope) {
        double acceleration() { return (traction - brake - running - curve - slope) / tonnes; }
    }
    record Sample(float permille, float effort, float tonnes, float force, float curve, float acceleration) { }

    // Snapshot on the simulator thread. Native safety braking is not a service-brake demand.
    static Sample sample(Object train) {
        if (!(train instanceof Vehicle vehicle) || vehicle.getTransportMode() != TransportMode.TRAIN) return null;
        var extra = vehicle.vehicleExtraData;
        if (!extra.getIsCurrentlyManual()) return null;
        double speed = MtrAccess.speed(vehicle);
        Track track = track(extra, MtrAccess.progress(vehicle));
        Forces f = forces(extra, speed * 1000, track);
        boolean nativeControl = extra.getPowerLevel() < -7 || extra.getSpeedTarget() < 0 || speed > extra.getMaxManualSpeed();
        double acceleration = speed == 0 ? 0 : f.acceleration();
        if (speed >= extra.getMaxManualSpeed()) acceleration = Math.min(0, acceleration);
        return new Sample((float) (track.grade() * 1000), (float) (f.traction() / f.tonnes()), (float) f.tonnes(),
                nativeControl ? Float.NaN : (float) (f.traction() - f.brake()), (float) f.curve(),
                nativeControl ? Float.NaN : (float) acceleration);
    }

    // The depot setting is relative to 1 m/s². Soften unusually high arcade settings above nominal.
    private static double coefficient(double rated) {
        return rated <= 1 ? Math.max(0, rated) : 1 + .4 * (rated - 1) / (.4 + rated - 1);
    }

    static Forces forces(VehicleExtraData extra, double speed, Track track) {
        int cars = Math.max(1, extra.immutableVehicleCars.size());
        // Fixed bogie/equipment mass plus the loaded body. Power equipment does not scale with body length.
        double tonnes = 10 * cars + 1.5 * extra.getTotalVehicleLength();
        int notch = extra.getPowerLevel();
        double traction = 0, brake = 0;
        if (notch > 0) {
            double poweredCars = 1 + .8 * (cars - 1);
            double units = poweredCars * coefficient(extra.getAcceleration() * 1e6);
            // Limit full effort by adhesion for very short cars, then apply notch and constant-power falloff.
            traction = TRACTION_KN[Math.min(notch, 9)] * Math.min(units, 1.7 * tonnes / TRACTION_KN[9])
                    * BASE_SPEED / Math.max(BASE_SPEED, speed);
        } else if (notch >= -7 && notch < 0) {
            double units = cars * coefficient(extra.getDeceleration() * 1e6);
            brake = BRAKE_KN[-notch] * Math.min(units, 1.6 * tonnes / BRAKE_KN[7]);
        }
        // Davis-style resistance: rolling and bearing losses, nose drag and distributed surface drag.
        double running = tonnes * (.018 + .00025 * speed) + (.003 + .0007 * cars) * speed * speed;
        double curve = speed > 0 ? tonnes * track.curveResistancePerTonne() : 0;
        double slope = tonnes * GRAVITY * track.grade() / Math.hypot(1, track.grade());
        return new Forces(tonnes, traction, brake, running, curve, slope);
    }

    /** MTR uses metres per millisecond and metres per millisecond squared. */
    public static double nextSpeed(VehicleExtraData extra, double head, double speed, long millis) {
        double a = forces(extra, speed * 1000, track(extra, head)).acceleration();
        return Math.max(0, Math.min(extra.getMaxManualSpeed(), speed + a * millis / 1e6));
    }

    /** Sample the occupied path in travel order. A client may have only a suffix of the path. */
    static Track track(VehicleExtraData extra, double head) {
        List<PathData> path = extra.immutablePath;
        if (path.isEmpty()) return new Track(0, 0);
        double rear = Math.max(path.get(0).getStartDistance(), head - extra.getTotalVehicleLength());
        double front = Math.min(path.get(path.size() - 1).getEndDistance(), head);
        double span = front - rear;
        if (span < 1e-4) return new Track(0, 0);
        int steps = Math.max(2, Math.min(24, (int) Math.ceil(span / 8)));
        Vector first = position(path, rear), prev = first, last = position(path, rear + span / steps);
        double curve = 0;
        for (int i = 2; i <= steps; i++) {
            Vector next = position(path, i == steps ? front : rear + span * i / steps);
            curve += curveResistance(prev, last, next);
            prev = last;
            last = next;
        }
        double grade = first == null || last == null ? 0 : (last.y - first.y) / span;
        return new Track(Double.isFinite(grade) ? grade : 0, curve / (steps - 1));
    }

    // Three-point horizontal curvature (1/R). Average magnitudes so opposite bends do not cancel.
    private static double curveResistance(Vector a, Vector b, Vector c) {
        if (a == null || b == null || c == null) return 0;
        double dx = b.x - a.x, dz = b.z - a.z, ex = c.x - b.x, ez = c.z - b.z;
        double product = Math.hypot(dx, dz) * Math.hypot(ex, ez) * Math.hypot(dx + ex, dz + ez);
        if (product < 1e-9) return 0;
        double curvature = 2 * Math.abs(dx * ez - dz * ex) / product;
        return Double.isFinite(curvature) ? Math.min(.012, 1.2 * curvature) : 0;
    }

    private static Vector position(List<PathData> path, double distance) {
        int index = Utilities.getIndexFromConditionalList(path, distance);
        if (index < 0 || index >= path.size()) return null;
        PathData segment = path.get(index);
        return segment.getPosition(distance - segment.getStartDistance());
    }
}
