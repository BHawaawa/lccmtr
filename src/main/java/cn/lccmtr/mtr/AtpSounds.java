package cn.lccmtr.mtr;

import cn.lccmtr.Lccmtr;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.sound.SoundEvent;
import net.minecraft.util.Identifier;

/** 独立的 ATP 提示音资源。音频片段来自用户提供的中国铁路 ATP 音效合集。 */
public final class AtpSounds {
    public static final SoundEvent CONTROL_SPEED = register("atp_control_speed");
    public static final SoundEvent OVERSPEED = register("atp_overspeed");
    public static final SoundEvent DECELERATE = register("atp_decelerate");
    public static final SoundEvent BRAKE_COMPLETE = register("atp_brake_complete");
    public static final SoundEvent RELEASE_ALLOWED = register("atp_release_allowed");
    public static final SoundEvent TARGET_SPEED_CHANGED = register("atp_target_speed_changed");
    public static final SoundEvent TEXT_INFO = register("atp_text_info");
    public static final SoundEvent LEVEL_CHANGE = register("atp_level_change");
    public static final SoundEvent LEFT_PLATFORM = register("atp_left_platform");
    public static final SoundEvent RIGHT_PLATFORM = register("atp_right_platform");
    public static final SoundEvent STOP_ATTENTION = register("atp_stop_attention");
    public static final SoundEvent GUIDANCE_CONFIRM = register("atp_guidance_confirm");
    public static final SoundEvent LKJ_GREEN = register("lkj_green");
    public static final SoundEvent LKJ_GREEN_YELLOW = register("lkj_green_yellow");
    public static final SoundEvent LKJ_YELLOW = register("lkj_yellow");
    public static final SoundEvent LKJ_YELLOW2 = register("lkj_yellow2");
    public static final SoundEvent LKJ_DOUBLE_YELLOW = register("lkj_double_yellow");
    public static final SoundEvent LKJ_RED_YELLOW = register("lkj_red_yellow");
    public static final SoundEvent LKJ_RED = register("lkj_red");
    public static final SoundEvent LKJ_WHITE = register("lkj_white");
    public static final SoundEvent LKJ_MONITOR = register("lkj_monitor");
    public static final SoundEvent LKJ_SLOW = register("lkj_slow");
    public static final SoundEvent LKJ_VIGILANCE = register("lkj_vigilance");
    public static final SoundEvent LKJ_SERVICE = register("lkj_service");
    public static final SoundEvent LKJ_EMERGENCY = register("lkj_emergency");

    private AtpSounds() { }

    public static void register() { }

    private static SoundEvent register(String path) {
        Identifier id = Lccmtr.id(path);
        return Registry.register(Registries.SOUND_EVENT, id, SoundEvent.of(id));
    }
}
