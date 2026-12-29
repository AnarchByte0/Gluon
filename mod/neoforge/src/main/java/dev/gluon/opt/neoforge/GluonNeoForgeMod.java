package dev.gluon.opt.neoforge;

import dev.gluon.opt.GluonRuntime;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * Thin NeoForge adapter for Gluon (Minecraft 26.4.1+).
 */
@Mod(GluonNeoForgeMod.MOD_ID)
public final class GluonNeoForgeMod {
    public static final String MOD_ID = "gluon";
    private int sweepTickCounter = 0;

    public GluonNeoForgeMod(IEventBus modEventBus) {
        GluonRuntime runtime = GluonRuntime.get();
        runtime.init(FMLPaths.GAMEDIR.get(), id -> ModList.get() != null && ModList.get().isLoaded(id));

        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent e) -> runtime.onWorldUnload(0L));
        NeoForge.EVENT_BUS.addListener(this::onServerTick);
        NeoForge.EVENT_BUS.addListener(this::onRegisterCommands);
        if (FMLEnvironment.getDist().isClient()) {
            GluonNeoForgeClient.register();
        }
    }

    private void onServerTick(ServerTickEvent.Post event) {
        GluonRuntime runtime = GluonRuntime.get();
        var cfg = runtime.config();
        if (++sweepTickCounter >= cfg.sectionSweepIntervalTicks) {
            sweepTickCounter = 0;
            runtime.sweeper().sweepInactive(0L, cfg.sectionIdleMs, cfg.sectionSweepBatch, event.getServer().getAverageTickTimeNanos());
        }
    }

    private void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(
                Commands.literal("gluonstats")
                        .executes(ctx -> {
                            String report = GluonRuntime.get().statsReport();
                            ctx.getSource().sendSuccess(() -> Component.literal(report), false);
                            return 1;
                        })
        );
    }
}
