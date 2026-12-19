package cn.lccmtr.client.mixin;

import cn.lccmtr.client.mtr.RailSpeedLimitScreen;
import cn.lccmtr.mtr.RailSpeedLimit;
import org.mtr.core.data.Rail;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.mapping.holder.ActionResult;
import org.mtr.mapping.holder.ItemUsageContext;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.item.ItemBrush;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(value = ItemBrush.class, remap = false)
public abstract class MtrBrushMixin {
    @Inject(method = "useOnBlock2", at = @At("RETURN"))
    private void lccmtr$openSpeedEditor(ItemUsageContext context, CallbackInfoReturnable<ActionResult> callback) {
        if (callback.getReturnValue() != ActionResult.SUCCESS && callback.getReturnValue() != ActionResult.CONSUME) return;
        try {
            ObjectObjectImmutablePair<?, ?> pair = MinecraftClientData.getInstance().getFacingRailAndBlockPos(false);
            if (pair != null && pair.left() instanceof Rail rail) {
                // MTR 4.0.5 rails do not have getId(). The stable identifier used by
                // the server-side rail map is the FNV-1a hash of getHexId().
                long id = RailSpeedLimit.railId(rail.getHexId());
                RailSpeedLimitScreen.open(id);
            }
        } catch (RuntimeException ignored) {
            // The brush still keeps its native MTR editing behavior if the client cache is unavailable.
        }
    }
}
