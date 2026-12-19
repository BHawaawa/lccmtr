package cn.lccmtr.client.mtr;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.registry.Registries;
import net.minecraft.sound.SoundEvent;
import net.minecraft.util.math.BlockPos;
import java.util.*;
import static cn.lccmtr.mtr.AtpSounds.*;

/** One local cab channel. Read matched HUD/track frames, drain on client ticks. */
final class CabAudio {
    record Track(double distance, int signal, long from, long to, int limit, int flags) {
        boolean platform() { return (flags & 1) != 0; }
        boolean junction() { return (flags & 2) != 0; }
        boolean stop() { return (flags & 4) != 0; }
    }
    private record Edge(long from, long to) { }
    private record Cue(SoundEvent sound, long expires) { }
    private final Deque<Cue> queue = new ArrayDeque<>();
    private final Set<Edge> limits = new HashSet<>(), approach = new HashSet<>(), sides = new HashSet<>(), stops = new HashSet<>();
    private String train = "", mode = "";
    private Edge head;
    private int power, doors, band, brake;
    private long repeat, idle, clock, started, closedAt;
    private boolean shunting;
    private PositionedSoundInstance playing;
    private SoundEvent active;

    private void silence(MinecraftClient client) {
        if (playing != null) client.getSoundManager().stop(playing);
        active = null;
        playing = null;
    }
    void reset(MinecraftClient client) {
        if (mode.isEmpty() && playing == null && queue.isEmpty()) return;
        silence(client);
        queue.clear(); limits.clear(); approach.clear(); sides.clear(); stops.clear();
        mode = train = ""; head = null;
        band = brake = doors = power = 0;
        idle = repeat = closedAt = 0;
        shunting = false;
    }
    private void say(SoundEvent sound) {
        if (queue.stream().noneMatch(c -> c.sound == sound)) queue.addLast(new Cue(sound, clock + 8000));
    }
    void confirm() { if (mode.equals("手动调车")) { idle = clock; say(GUIDANCE_CONFIRM); } }
    private static boolean shunt(String m) { return m.equals("手动调车") || m.equals("调车冻结"); }
    static int speedBand(double speed, int limit) {
        return limit <= 0 || speed <= limit ? 0 : speed > limit * 2.0 ? 3 : speed > limit * 1.2 ? 2 : 1;
    }
    void update(MinecraftClient client, String id, String next, double speed, int notch, int limit,
                int door, List<Track> tracks, long now) {
        clock = now;
        if (!train.equals(id)) reset(client);
        boolean emergency = next.equals("紧急停车") || notch <= -8;
        if (!shunt(next) && !next.equals("手动驾驶") && (mode.isEmpty() || !Set.of("紧急停车", "扣车", "调度制动").contains(next))) {
            reset(client); return;
        }
        train = id;
        // Dispatch holds mask the driving mode without switching levels.
        if (shunt(next) || next.equals("手动驾驶")) {
            if (shunt(next) != shunting) say(LEVEL_CHANGE);
            shunting = shunt(next);
        }
        if (door > 0) {
            closedAt = 0;
            queue.removeIf(c -> c.sound == RELEASE_ALLOWED);
        } else if (doors > 0) closedAt = now + MtrDriverHud.DOOR_TRAVEL_MS;
        if (mode.equals("调车冻结") && next.equals("手动调车")) say(RELEASE_ALLOWED);
        if (power < 0 && power > -8 && notch >= 0) say(BRAKE_COMPLETE);
        int nextBrake = emergency ? 2 : notch < 0 || next.equals("调度制动") || next.equals("扣车") ? 1 : 0;
        if (nextBrake != brake) {
            queue.removeIf(c -> c.sound == LKJ_SERVICE || c.sound == LKJ_EMERGENCY);
            if (nextBrake == 2) {
                silence(client);
                queue.addFirst(new Cue(LKJ_EMERGENCY, now + 3000));
            } else if (nextBrake == 1) say(LKJ_SERVICE);
        }
        int nextBand = speedBand(speed, limit);
        if (nextBand != band) {
            if (active == CONTROL_SPEED || active == DECELERATE) silence(client);
            if (nextBand > band) {
                if (active == OVERSPEED) silence(client);
                queue.removeIf(c -> c.sound == OVERSPEED);
                var alarm = new Cue(OVERSPEED, now + 4000);
                if (nextBrake == 2) queue.addLast(alarm); else queue.addFirst(alarm);
            }
            if (nextBand == 0) {
                queue.removeIf(c -> c.sound == OVERSPEED);
                if (active == OVERSPEED) silence(client);
            }
            repeat = now;
        }
        // This MTR version has no vigilance flag. Use a moving-driver inactivity timer.
        if (speed < 1 || power != notch || door != doors || !mode.equals(next) || idle == 0) idle = now;
        if (now - idle >= 60000) { say(LKJ_VIGILANCE); idle = now; }
        mode = next; power = notch; doors = door; brake = nextBrake; band = nextBand;
        route(client, tracks, speed, limit);
    }

    private static boolean signalCue(SoundEvent event) {
        return event == LKJ_GREEN || event == LKJ_YELLOW || event == LKJ_RED || event == LKJ_WHITE;
    }

    private void route(MinecraftClient client, List<Track> tracks, double speed, int limit) {
        if (tracks.isEmpty()) {
            head = null;
            limits.clear(); approach.clear(); sides.clear(); stops.clear();
            queue.removeIf(c -> signalCue(c.sound) || c.sound == STOP_ATTENTION);
            return;
        }
        Track current = tracks.get(0);
        Edge first = new Edge(current.from, current.to);
        boolean passed = head != null && !head.equals(first);
        head = first;
        if (passed || queue.stream().anyMatch(c -> signalCue(c.sound))) {
            int aspect = tracks.stream().filter(t -> t.signal != 3).mapToInt(Track::signal).findFirst().orElse(3);
            SoundEvent signal = switch (aspect) {
                case 0 -> LKJ_GREEN;
                case 1 -> LKJ_YELLOW;
                case 2 -> LKJ_RED;
                default -> LKJ_WHITE;
            };
            queue.removeIf(c -> signalCue(c.sound) && c.sound != signal);
            if (passed) say(signal);
        }
        double warning = Math.max(45, Math.min(180, speed / 3.6 * 7));
        Set<Edge> ahead = new HashSet<>();
        for (int i = 1; i < tracks.size(); i++) {
            Track t = tracks.get(i), previous = tracks.get(i-1);
            if (t.distance > 200) break;
            Edge edge = new Edge(t.from, t.to);
            ahead.add(edge);
            if (t.limit > 0 && limit > 0 && t.limit != limit && previous.limit != t.limit && limits.add(edge)) {
                say(TARGET_SPEED_CHANGED);
                if (t.limit < limit && speed > t.limit) say(LKJ_SLOW);
            }
            if (t.distance > warning) continue;
            if ((t.platform() || t.junction()) && approach.add(edge)) say(TEXT_INFO);
            if (t.platform() && !sides.contains(edge)) {
                int side = platformSide(client, t);
                if (side != 0) { sides.add(edge); say(side == 1 ? LEFT_PLATFORM : RIGHT_PLATFORM); }
            }
            if (t.signal == 2 || (t.platform() && t.stop())) {
                if (stops.add(edge)) {
                    say(STOP_ATTENTION);
                    if (t.signal == 2 && speed > 1 && power >= 0) say(LKJ_SLOW);
                }
            } else stops.remove(edge);
        }
        limits.retainAll(ahead); approach.retainAll(ahead); sides.retainAll(ahead); stops.retainAll(ahead);
        if (stops.isEmpty()) queue.removeIf(c -> c.sound == STOP_ATTENTION);
    }

    private static int platformSide(MinecraftClient client, Track track) {
        if (client.world == null) return 0;
        BlockPos a = BlockPos.fromLong(track.from), b = BlockPos.fromLong(track.to);
        double dx = b.getX()-a.getX(), dz = b.getZ()-a.getZ(), length = Math.hypot(dx, dz);
        if (length < 1) return 0;
        int score = 0;
        for (double along = 1; along < Math.min(24, length); along += 4) {
            for (int sign : new int[]{1,-1}) for (int offset = 1; offset <= 5; offset++) {
                BlockPos pos = BlockPos.ofFloored(a.getX()+0.5+(dx*along+sign*dz*offset)/length,
                        a.getY()+(b.getY()-a.getY())*along/length, a.getZ()+0.5+(dz*along-sign*dx*offset)/length);
                if (!client.world.isChunkLoaded(pos)) continue;
                for (int y = -1; y <= 2; y++) {
                    var id = Registries.BLOCK.getId(client.world.getBlockState(pos.up(y)).getBlock());
                    String name = id.getPath();
                    if (name.startsWith("psd_") || name.startsWith("apg_") || name.contains("platform_door")) score += sign*4;
                    else if (name.equals("platform") || name.startsWith("platform_")) score += sign;
                }
            }
        }
        return score > 0 ? 1 : score < 0 ? 2 : 0;
    }

    void tick(MinecraftClient client, long now) {
        clock = now;
        if (closedAt != 0 && now >= closedAt) {
            closedAt = 0;
            say(RELEASE_ALLOWED);
        }
        if (playing != null && (now-started < 150 || client.getSoundManager().isPlaying(playing))) return;
        playing = null; active = null;
        while (!queue.isEmpty() && queue.peekFirst().expires < now) queue.removeFirst();
        // Frequent rail nodes must not starve the repeating ATP voice.
        if (band > 0 && now >= repeat && (queue.isEmpty() || signalCue(queue.peekFirst().sound))) {
            active = band == 1 ? DECELERATE : CONTROL_SPEED;
            repeat = now + 2000;
        } else if (!queue.isEmpty()) active = queue.removeFirst().sound;
        if (active != null && client.getSoundManager().get(active.getId()) != null) {
            playing = PositionedSoundInstance.master(active, 1f, 0.85f);
            started = now;
            client.getSoundManager().play(playing);
        }
    }
}
