package baritonespeedrun;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class BaritoneSpeedrun implements ClientModInitializer {
	public static final Logger LOGGER = LoggerFactory.getLogger("baritone-speedrun");

	private SpeedrunConfig config;
	private volatile SpeedrunProcess process;
	private boolean registered;
	private boolean wasDead;
	static volatile AutoTest autotest;

	@Override
	public void onInitializeClient() {
		config = SpeedrunConfig.load();
		ClientTickEvents.END_CLIENT_TICK.register(this::tick);
		SpeedrunHud.register(() -> process);
		ProgressBar.register(() -> process);
		autotest = AutoTest.load();
	}

	private void tick(Minecraft mc) {
		if (autotest != null) {
			try {
				autotest.tick(mc, process);
			} catch (Throwable t) {
				LOGGER.error("autotest tick failed", t);
				AutoTest.log("autotest error: " + t);
				autotest = null;
			}
		}
		if (!registered) {
			if (mc.player == null) return;
			registered = true;
			try {
				IBaritone baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
				process = new SpeedrunProcess(baritone, config);
				baritone.getPathingControlManager().registerProcess(process);
				baritone.getCommandManager().getRegistry().register(new SpeedrunCommand(baritone, process));
				LOGGER.info("Baritone Speedrun registered");
			} catch (Throwable t) {
				LOGGER.error("Failed to hook into Baritone", t);
				return;
			}
		}
		if (process == null) return;
		if (mc.player == null) {
			if (process.running()) process.stop("left the world");
			return;
		}
		boolean dead = mc.player.isDeadOrDying();
		if (wasDead && !dead) process.onRespawned();
		wasDead = dead;
		process.update();
	}
}
