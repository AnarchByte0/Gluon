package dev.gluon.opt.fabric;

import dev.gluon.opt.GluonRuntime;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/**
 * Thin Fabric adapter for Gluon (Minecraft 26.4.1+).
 */
public final class GluonFabricMod implements ModInitializer {
    public static final String MOD_ID = "gluon";
    private int sweepTickCounter = 0;

    @Override
    public void onInitialize() {
        GluonRuntime runtime = GluonRuntime.get();
        FabricLoader loader = FabricLoader.getInstance();
        runtime.init(loader.getGameDir(), loader::isModLoaded);

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> runtime.onWorldUnload(0L));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> runtime.onWorldUnload(0L));
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var cfg = runtime.config();
            if (++sweepTickCounter >= cfg.sectionSweepIntervalTicks) {
                sweepTickCounter = 0;
                runtime.sweeper().sweepInactive(0L, cfg.sectionIdleMs, cfg.sectionSweepBatch, server.getAverageTickTimeNanos());
            }
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(Commands.literal("gluonstats")
                        .executes(ctx -> {
                            String report = runtime.statsReport();
                            ctx.getSource().sendSuccess(() -> Component.literal(report), false);
                            return 1;
                        }))
        );
    }
}
