package cn.lccmtr.client;

import cn.lccmtr.client.mtr.MtrDriverHud;
import cn.lccmtr.client.mtr.RailSpeedLimitScreen;
import cn.lccmtr.client.mtr.RailSuperelevationScreen;
import cn.lccmtr.client.yunbei.YunbeiSignalClient;
import net.fabricmc.api.ClientModInitializer;

public final class LccmtrClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        YunbeiSignalClient.register();
        MtrDriverHud.register();
        RailSpeedLimitScreen.register();
        RailSuperelevationScreen.register();
    }
}
