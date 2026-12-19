package cn.lccmtr.mixin;

import cn.lccmtr.Lccmtr;
import cn.lccmtr.mtr.TimetableService;
import org.mtr.core.simulation.Simulator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = Simulator.class, remap = false)
abstract class MtrTimetableMixin {
    // Once per live tick, not for every historical step MTR replays when loading a world.
    @Inject(method = "tick()V", at = @At("RETURN"))
    private void lccmtr$dispatch(CallbackInfo ci) {
        Simulator simulator = (Simulator) (Object) this;
        try {
            TimetableService.tick(simulator);
        } catch (RuntimeException error) {
            Lccmtr.LOGGER.error("车次运行调度器 tick 失败: {}", simulator.dimension, error);
        }
    }
}
