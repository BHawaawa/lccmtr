package cn.lccmtr.mtr;

/** Validated custom rail limit. Values are stored in km/h and converted at the MTR boundary. */
public record RailSpeedLimit(int kmh) {
    public RailSpeedLimit { if (kmh < 1 || kmh > 1000) throw new IllegalArgumentException("轨道限速必须在 1–1000 km/h"); }
    public double metersPerMillisecond() { return kmh / 3600d; }
    // MTR 4.0.5 identifies a rail by its ordered endpoints. The settings and packets use a long.
    public static long railId(String hexId) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < hexId.length(); i++) hash = (hash ^ hexId.charAt(i)) * 0x100000001b3L;
        return hash;
    }
    public static RailSpeedLimit of(int kmh) { return new RailSpeedLimit(kmh); }
}
