package io.github.bluenova.deathroad;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

import io.github.bluenova.deathroad.command.DeathRoadCommand;

public class DeathRoad implements ModInitializer {

    @Override
    public void onInitialize() {
        // Register commands
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> DeathRoadCommand.register(dispatcher));

        // Register a server tick handler that allows long-running scans to be processed incrementally
        ServerTickEvents.START_SERVER_TICK.register(server -> DeathRoadCommand.tick(server));
    }
}
