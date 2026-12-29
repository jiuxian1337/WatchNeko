package cc.watchneko.manager.init.start;

import cc.watchneko.WatchNekoAPI;
import cc.watchneko.utils.anticheat.LogUtil;

public class TickRunner implements StartableInitable {
    @Override
    public void start() {
        LogUtil.info("Registering tick schedulers...");

        WatchNekoAPI.INSTANCE.getScheduler().getGlobalRegionScheduler().runAtFixedRate(WatchNekoAPI.INSTANCE.getGrimPlugin(), () -> WatchNekoAPI.INSTANCE.getTickManager().tickSync(), 1, 1);
        WatchNekoAPI.INSTANCE.getScheduler().getAsyncScheduler().runAtFixedRate(WatchNekoAPI.INSTANCE.getGrimPlugin(), () -> WatchNekoAPI.INSTANCE.getTickManager().tickAsync(), 0, 1);
    }
}
