package cn.lccmtr;

import cn.lccmtr.mtr.AtpSounds;
import cn.lccmtr.mtr.MtrCommands;
import cn.lccmtr.yunbei.LinkWandItem;
import cn.lccmtr.yunbei.RailSignalService;
import cn.lccmtr.yunbei.YunbeiTrafficCompat;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.minecraft.item.ItemGroups;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Lccmtr implements ModInitializer {
    public static final String MOD_ID = "lccmtr";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    public static final LinkWandItem YUNBEI_LINK_WAND = new LinkWandItem();

    public static Identifier id(String path) {
        return new Identifier(MOD_ID, path);
    }

    @Override
    public void onInitialize() {
        // A top-level MTR of the same version takes precedence over the nested fork in Fabric.
        var loader = FabricLoader.getInstance();
        if (!loader.isDevelopmentEnvironment() && loader.getModContainer("mtr").flatMap(mod -> mod.getContainingMod())
                .filter(parent -> MOD_ID.equals(parent.getMetadata().getId())).isEmpty()) {
            throw new IllegalStateException("LCCMTR 已内置 MTR，请移除单独安装的 MTR。Remove the standalone MTR JAR from mods/.");
        }
        Registry.register(Registries.ITEM, id("yunbei_link_wand"), YUNBEI_LINK_WAND);
        if (YunbeiTrafficCompat.loaded()) {
            ItemGroupEvents.modifyEntriesEvent(ItemGroups.TOOLS).register(entries -> entries.add(YUNBEI_LINK_WAND));
        }
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (player.isSpectator() || !player.getStackInHand(hand).isOf(YUNBEI_LINK_WAND)) return ActionResult.PASS;
            return YUNBEI_LINK_WAND.useOnBlock(new ItemUsageContext(player, hand, hit));
        });
        AtpSounds.register();
        MtrCommands.register();
        RailSignalService.register();
        LOGGER.info("LCCMTR 初始化完成");
    }
}
