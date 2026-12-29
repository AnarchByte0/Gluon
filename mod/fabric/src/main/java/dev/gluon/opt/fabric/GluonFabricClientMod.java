package dev.gluon.opt.fabric;

import dev.gluon.opt.GluonRuntime;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;

/**
 * Client-side Fabric entrypoint for multiplayer off-heap section sweeping and cleanup.
 */
public final class GluonFabricClientMod implements ClientModInitializer {
    private int clientSweepTickCounter = 0;

    @Override
    public void onInitializeClient() {
        GluonRuntime runtime = GluonRuntime.get();

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.level == null || client.getSingleplayerServer() != null) {
                return;
            }
            var cfg = runtime.config();
            if (++clientSweepTickCounter >= cfg.sectionSweepIntervalTicks) {
                clientSweepTickCounter = 0;
                runtime.sweeper().sweepInactive(0L, cfg.sectionIdleMs, cfg.sectionSweepBatch);
            }
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            if (client.getSingleplayerServer() == null) {
                clientSweepTickCounter = 0;
                runtime.onWorldUnload(0L);
            }
        });
    }
}
