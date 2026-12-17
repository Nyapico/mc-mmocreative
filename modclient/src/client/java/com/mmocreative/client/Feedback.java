package com.mmocreative.client;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * The one place that talks to the player.
 *
 * <p><b>Client side only.</b> Nothing here sends a packet, so it is safe on a vanilla
 * server -- but the callers still have to gate on "the plugin actually spoke to us"
 * before saying anything, otherwise a server without the SRPG plugin would start
 * explaining features it does not have.
 *
 * <p>The action bar is used for everything that answers a key press: it is the one
 * strip that does not scroll the chat away, and it disappears on its own. Chat is
 * kept for the rare thing the player has to act on (a mod that is too old).
 */
final class Feedback {
	private Feedback() {
	}

	/** Above the hotbar, gone in a couple of seconds. Silently dropped without a player. */
	static void actionBar(Component message) {
		Minecraft client = Minecraft.getInstance();
		if (client.player != null) {
			client.player.displayClientMessage(message, true);
		}
	}

	/** In the chat log, so it survives long enough to be read and acted on. */
	static void chat(Component message) {
		Minecraft client = Minecraft.getInstance();
		if (client.player != null) {
			client.player.displayClientMessage(message, false);
		}
	}
}
