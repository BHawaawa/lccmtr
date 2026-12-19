package cn.lccmtr.mtr;

/** Piecewise linear traction/braking model used by dispatch telemetry and ATO helpers. */
public record TrainPhysicsProfile(double massTons, double maxTractionKn, double maxBrakeKn,
                                  double rollingResistance, double[] speedKmh, double[] tractionKn,
                                  double[] brakeKn) {
    public TrainPhysicsProfile {
        if (!(massTons > 0) || speedKmh == null || tractionKn == null || brakeKn == null
                || speedKmh.length == 0 || speedKmh.length != tractionKn.length || speedKmh.length != brakeKn.length)
            throw new IllegalArgumentException("牵引制动曲线无效");
        for (int i = 0; i < speedKmh.length; i++) {
            if (speedKmh[i] < 0 || (i > 0 && speedKmh[i] <= speedKmh[i - 1]) || tractionKn[i] < 0 || brakeKn[i] < 0)
                throw new IllegalArgumentException("牵引制动曲线必须按速度递增且数值非负");
        }
    }

    public double acceleration(double speedKmh, double throttle, double brake) {
        double traction = interpolate(speedKmh, this.speedKmh, tractionKn) * clamp(throttle, 0, 1);
        double braking = interpolate(speedKmh, this.speedKmh, brakeKn) * clamp(brake, 0, 1);
        double netKn = traction - braking - rollingResistance;
        return netKn * 1000 / (massTons * 1000);
    }

    public double tractionAt(double speed) { return interpolate(speed, speedKmh, tractionKn); }
    public double brakeAt(double speed) { return interpolate(speed, speedKmh, brakeKn); }

    private static double interpolate(double x, double[] xs, double[] ys) {
        if (x <= xs[0]) return ys[0];
        for (int i = 1; i < xs.length; i++) if (x <= xs[i]) {
            double t = (x - xs[i - 1]) / (xs[i] - xs[i - 1]);
            return ys[i - 1] + (ys[i] - ys[i - 1]) * t;
        }
        return ys[ys.length - 1];
    }
    private static double clamp(double v, double min, double max) { return Math.max(min, Math.min(max, v)); }
}
