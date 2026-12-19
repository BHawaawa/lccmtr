package cn.lccmtr.mixin;

import cn.lccmtr.yunbei.YunbeiTrafficCompat;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.List;

@Pseudo
@Mixin(targets = "com.beigu.yunbeiuc.entity.TrafficLightsBlockEntity", remap = false)
abstract class YunbeiPhaseMixin implements YunbeiTrafficCompat.PhaseMemory {
    @Unique private List<Integer> lccmtr$previous;
    @Unique private long lccmtr$savedAt;
    @Shadow public abstract List<Integer> getPhaseIndices();
    @Shadow public abstract boolean setPhaseIndices(List<Integer> indices, PlayerEntity player);

    // Yunbei clears the assignments and may auto-assign new ones during a timing update.
    @Inject(method = {"setTimings(I[I[I)V", "setTimings(I[I)V"}, at = @At("HEAD"), require = 0)
    private void lccmtr$rememberPhases(CallbackInfo ci) {
        var world = ((BlockEntity)(Object)this).getWorld();
        if (world == null || world.isClient) return;
        lccmtr$previous = List.copyOf(getPhaseIndices());
        lccmtr$savedAt = world.getTime();
    }

    @Override public void lccmtr$restorePhases(int count) {
        var world = ((BlockEntity)(Object)this).getWorld();
        if (lccmtr$previous == null || world == null || world.getTime() - lccmtr$savedAt > 20) return;
        var valid = lccmtr$previous.stream().filter(i -> i >= 0 && i < count).toList();
        lccmtr$previous = null;
        if (!valid.isEmpty() && !valid.equals(getPhaseIndices())) setPhaseIndices(valid, null);
    }
}
