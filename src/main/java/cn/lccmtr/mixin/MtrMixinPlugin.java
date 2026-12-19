package cn.lccmtr.mixin;

import cn.lccmtr.mtr.MtrOperations;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class MtrMixinPlugin implements IMixinConfigPlugin {
    @Override public List<String> getMixins() {
        List<String> mixins = new ArrayList<>();
        if (MtrOperations.supported()) {
            mixins.addAll(List.of("MtrServiceMixin", "MtrTimetableMixin", "MtrArrivalsMixin", "MtrArrivalNumberAccessor", "MtrDepotMixin", "MtrVehicleSaveMixin", "MtrLiftMixin", "MtrRailSchemaPoseMixin", "MtrRailPoseMixin", "MtrRailMathAccessorMixin"));
            if (FabricLoader.getInstance().isModLoaded("yunbeiuc")) {
                mixins.addAll(List.of("YunbeiRailSignalMixin", "YunbeiSimulatorMixin", "YunbeiPhaseMixin"));
            }
            if (FabricLoader.getInstance().getEnvironmentType() == net.fabricmc.api.EnvType.CLIENT) {
                mixins.addAll(List.of("MtrConsistMixin", "MtrRiderAccessor", "MtrLiftDisplayMixin", "MtrLiftMaterialMixin", "MtrSidingScreenMixin"));
            }
        }
        return mixins;
    }

    @Override public void onLoad(String mixinPackage) { }
    @Override public String getRefMapperConfig() { return null; }
    @Override public boolean shouldApplyMixin(String targetClassName, String mixinClassName) { return true; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) { }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) { }
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) { }
}
