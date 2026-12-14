package baritonesurvival;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class BaritoneSurvival implements ClientModInitializer {
	public static final Logger LOGGER = LoggerFactory.getLogger("baritone-survival");

	private SurvivalConfig config;
	private SurvivalProcess process;
	private volatile Hud hud;
	private boolean registered;
	private int deathTicks;

	@Override
	public void onInitializeClient() {
		config = SurvivalConfig.load();
		Trace.cfg = config;
		ClientTickEvents.END_CLIENT_TICK.register(this::tick);
		Hud.register(() -> hud);
	}

	private void tick(Minecraft mc) {
		if (!registered) {
			if (mc.player == null) return; // Baritone is fully up once a world is loaded
			registered = true;
			try {
				IBaritone baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
				process = new SurvivalProcess(baritone, config);
				baritone.getPathingControlManager().registerProcess(process);
				baritone.getCommandManager().getRegistry().register(new Commands.SurvivalCommand(baritone, config, process));
				baritone.getCommandManager().getRegistry().register(new Commands.HomeCommand(baritone, config, process));
				if (config.baritoneUseInventory) BaritoneAPI.getSettings().allowInventory.value = true;
				BlockProtection.apply(config);
				Humanizer.applyBaritoneSettings(config);
				hud = new Hud(baritone, config, process);
				LOGGER.info("Baritone Survival registered");
			} catch (Throwable t) {
				LOGGER.error("Failed to hook into Baritone", t);
				return;
			}
		}
		if (process == null) return;
		if (mc.player != null && mc.player.tickCount % 20 == 0) BlockProtection.tick(config, mc.player);

		boolean dead = config.autoRespawn && mc.player != null && mc.gui.screen() instanceof DeathScreen
				&& mc.level != null && !mc.level.getLevelData().isHardcore();
		if (!dead) {
			deathTicks = 0;
			return;
		}
		if (++deathTicks == 40) {
			mc.player.respawn();
			process.onRespawn();
			LOGGER.info("Auto-respawned");
		}
	}
}
