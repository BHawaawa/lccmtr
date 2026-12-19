package cn.lccmtr.client.mtr;

import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;

import java.util.ArrayDeque;
import java.util.Locale;

/** Rolling cab recorder. Times come from received samples, never the render frame rate. */
final class ManualDrivingGraph {
    private static final int WINDOW = 30_000, WIDTH = 204, HEIGHT = 107;
    private static final int SPEED = 0xff62d9ff, FORCE = 0xffffb35a, GRID = 0xff354457, TEXT = 0xffccd5df;
    private static final int LEFT = 26, RIGHT = 169, TOP = 36, BOTTOM = 88, ZERO = (TOP + BOTTOM) / 2;
    private record Point(long time, double speed, float effort) { }
    private final ArrayDeque<Point> samples = new ArrayDeque<>();
    private boolean enabled, visible;
    private int low, high, peak;
    private boolean absolute;
    private String velocity, traction, gradient, mass, bend, net;

    void clear() { samples.clear(); }
    void setEnabled(boolean enabled) {
        this.enabled = enabled;
        visible = enabled;
        if (!enabled) clear();
    }

    void toggle() { if (enabled) visible = !visible; }

    void add(long now, double speed, float grade, float effort, float tonnes, float curve, float acceleration) {
        if (!enabled) return;
        if (!Double.isFinite(speed) || !Float.isFinite(grade) || !Float.isFinite(tonnes) || !Float.isFinite(curve)) {
            clear();
            return;
        }
        if (absolute != (tonnes > 0) || !samples.isEmpty() && now - samples.getLast().time() > 1500) clear();
        absolute = tonnes > 0;
        samples.addLast(new Point(now, speed, effort));
        while (samples.size() > 160 || now - samples.getFirst().time() > WINDOW) samples.removeFirst();
        // Zoom the left axis so gentle coasting is visible even at high speed.
        double min = speed, max = speed;
        float maxForce = 0;
        for (Point point : samples) {
            min = Math.min(min, point.speed());
            max = Math.max(max, point.speed());
            if (Float.isFinite(point.effort())) maxForce = Math.max(maxForce, Math.abs(point.effort()));
        }
        low = Math.max(0, (int) Math.floor((min - 1) / 5) * 5);
        high = Math.max(low + 10, (int) Math.ceil((max + 1) / 5) * 5);
        velocity = String.format(Locale.ROOT, "%.1f km/h", speed);
        int step = !absolute ? 1 : maxForce <= 50 ? 10 : maxForce <= 250 ? 50 : 100;
        peak = step * Math.max(1, (int) Math.ceil(maxForce / step));
        traction = !Float.isFinite(effort) ? "-- kN" : String.format(Locale.ROOT, absolute ? "%+.1f kN" : "%.3f kN/t", effort);
        mass = String.format(Locale.ROOT, "%.1f t", tonnes);
        bend = String.format(Locale.ROOT, "弯阻 %.2f kN", curve);
        net = Float.isFinite(acceleration) ? String.format(Locale.ROOT, "%+.3f m/s²", acceleration) : "-- m/s²";
        gradient = String.format(Locale.ROOT, "%+.1f‰", grade);
    }

    void draw(DrawContext ctx, TextRenderer font, long now, boolean shunting) {
        if (!visible || samples.isEmpty() || now - samples.getLast().time() > 1500) return;
        int width = ctx.getScaledWindowWidth();
        float scale = Math.min(1, (width - 184) / (float) WIDTH);
        if (scale < .6f) return;
        int top = shunting ? 82 : width >= 610 ? 8 : 38;
        var matrices = ctx.getMatrices();
        matrices.push();
        matrices.translate(width - 8 - WIDTH * scale, top, 0);
        matrices.scale(scale, scale, 1);
        ctx.fill(0, 0, WIDTH, HEIGHT, 0xe0111b29);
        ctx.drawText(font, velocity, 6, 6, SPEED, false);
        ctx.drawCenteredTextWithShadow(font, traction, WIDTH / 2, 6, FORCE);
        if (absolute) {
            ctx.drawText(font, mass, 6, 19, TEXT, false);
            ctx.drawCenteredTextWithShadow(font, bend, WIDTH / 2 - 9, 19, TEXT);
            ctx.drawText(font, net, WIDTH - 6 - font.getWidth(net), 19, TEXT, false);
        }
        ctx.drawText(font, gradient, WIDTH - 6 - font.getWidth(gradient), 6, TEXT, false);
        for (int i = 0; i <= 3; i++) {
            int x = LEFT + i * (RIGHT - LEFT) / 3;
            ctx.fill(x, TOP, x + 1, BOTTOM + 1, GRID);
            ctx.drawCenteredTextWithShadow(font, (i * 10 - 30) + "s", x, BOTTOM + 6, TEXT);
        }
        for (int y = TOP; y <= BOTTOM; y += (BOTTOM - TOP) / 2) ctx.fill(LEFT, y, RIGHT + 1, y + 1, GRID);
        ctx.drawText(font, Integer.toString(high), 4, TOP - 3, SPEED, false);
        ctx.drawText(font, Integer.toString(low), 4, BOTTOM - 4, SPEED, false);
        ctx.drawText(font, Integer.toString(peak), RIGHT + 4, TOP - 3, FORCE, false);
        ctx.drawText(font, "0", RIGHT + 4, ZERO - 4, FORCE, false);
        ctx.drawText(font, Integer.toString(-peak), RIGHT + 4, BOTTOM - 4, FORCE, false);
        // Batch the one-pixel line segments in a single GUI draw.
        ctx.draw(() -> plot(ctx));
        matrices.pop();
    }

    private void plot(DrawContext ctx) {
        long end = samples.getLast().time();
        int lastX = -1, lastSpeed = 0, lastEffort = 0;
        for (Point point : samples) {
            int x = RIGHT - (int) ((end - point.time()) * (RIGHT - LEFT) / WINDOW);
            int y = BOTTOM - (int) Math.round((point.speed() - low) * (BOTTOM - TOP) / (high - low));
            // Leave gaps during EB and native protection rather than plotting fictitious braking forces.
            int f = Float.isFinite(point.effort()) ? ZERO - Math.round(point.effort() * (BOTTOM - ZERO) / peak) : -1;
            if (lastX >= 0) {
                if (lastEffort >= 0 && f >= 0) line(ctx, lastX, lastEffort, x, f, FORCE);
                line(ctx, lastX, lastSpeed, x, y, SPEED);
            }
            lastX = x;
            lastSpeed = y;
            lastEffort = f;
        }
        ctx.fill(RIGHT - 1, lastSpeed - 1, RIGHT + 2, lastSpeed + 2, SPEED);
        if (lastEffort >= 0) ctx.fill(RIGHT - 1, lastEffort - 1, RIGHT + 2, lastEffort + 2, FORCE);
    }

    private static void line(DrawContext ctx, int x, int y, int x2, int y2, int color) {
        if (y == y2) {
            ctx.fill(x, y, x2 + 1, y + 1, color);
            return;
        }
        for (int i = x; i <= x2; i++) {
            int next = i == x2 ? y2 : y + (y2 - y) / (x2 - i);
            ctx.fill(i, Math.min(y, next), i + 1, Math.max(y, next) + 1, color);
            y = next;
        }
    }
}
