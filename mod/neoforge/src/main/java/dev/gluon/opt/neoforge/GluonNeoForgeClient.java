package dev.gluon.opt.neoforge;

import dev.gluon.opt.GluonRuntime;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Client-only NeoForge event hooks, isolated from {@link GluonNeoForgeMod}
 * so dedicated servers never load client classes.
 */
final class GluonNeoForgeClient {
    private static int clientSweepTickCounter = 0;

    private GluonNeoForgeClient() {}

    static void register() {
        NeoForge.EVENT_BUS.addListener(GluonNeoForgeClient::onClientTick);
        NeoForge.EVENT_BUS.addListener(GluonNeoForgeClient::onLoggingOut);
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.getSingleplayerServer() != null) {
            return;
        }
        GluonRuntime runtime = GluonRuntime.get();
        var cfg = runtime.config();
        if (++clientSweepTickCounter >= cfg.sectionSweepIntervalTicks) {
            clientSweepTickCounter = 0;
            runtime.sweeper().sweepInactive(0L, cfg.sectionIdleMs, cfg.sectionSweepBatch);
        }
    }

    private static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getSingleplayerServer() == null) {
            clientSweepTickCounter = 0;
            GluonRuntime.get().onWorldUnload(0L);
        }
    }
}
