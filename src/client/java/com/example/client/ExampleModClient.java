package com.example.client;

import dev.thermite.client.sodium.SodiumBridge;
import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ExampleModClient implements ClientModInitializer {
	private static final Logger LOG = LoggerFactory.getLogger("thermite");

	@Override
	public void onInitializeClient() {
		// Client entrypoint. Only safe, Sodium-free classes may be touched here:
		// this runs before the render thread exists, and on an install without
		// Sodium any class naming a Sodium type would fail to link.
		LOG.info("thermite: {}", SodiumBridge.summary());
	}
}
