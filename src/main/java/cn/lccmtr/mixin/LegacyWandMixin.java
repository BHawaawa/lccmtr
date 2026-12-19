package cn.lccmtr.mixin;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Read pre-split inventories without registering an item in another mod's namespace. */
@Mixin(ItemStack.class)
abstract class LegacyWandMixin {
    @ModifyVariable(method = "fromNbt", at = @At("HEAD"), argsOnly = true)
    private static NbtCompound lccmtr$upgradeWand(NbtCompound nbt) {
        if (!"lccuc:yunbei_link_wand".equals(nbt.getString("id"))) return nbt;
        NbtCompound upgraded = nbt.copy();
        upgraded.putString("id", "lccmtr:yunbei_link_wand");
        return upgraded;
    }
}
