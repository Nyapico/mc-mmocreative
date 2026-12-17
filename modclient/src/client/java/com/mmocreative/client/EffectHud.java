package com.mmocreative.client;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.ResourceLocation;

import java.util.List;

/**
 * The status effects the plugin has put on you, drawn the way Terraria draws them:
 * a grid in the top left, filling left to right and wrapping down, with the time
 * left shown as a grey wedge that sweeps clockwise out of the icon.
 *
 * <p><b>Why the mod draws this at all.</b> The server can already show the same row
 * through BetterHud, and that path has to keep working for players without the mod
 * (and for Bedrock). But it is text: every icon is a font glyph, so a shrinking
 * wedge means either one baked image per step or a hand-patched core shader. Here
 * it is four lines of geometry. The plugin hides its own row for anyone who gets
 * {@code 0x07} so the two never draw at once.
 *
 * <p><b>The server still owns the state.</b> {@code 0x07} carries what is on you,
 * how long is left, and how long it ran for; this file decides only where the
 * pixels go. Nothing here may decide that an effect has ended in a way the server
 * disagrees with -- the countdown below is for drawing, and every packet replaces it.
 *
 * <p><b>The countdown runs locally</b> so the wedge moves at frame rate instead of
 * at 20 Hz, and so the plugin can stay quiet while nothing changes. It only ever
 * runs down; a packet is what makes a number go back up.
 *
 * <p>Icons come from the server's resource pack ({@code srpg:textures/item/icon/effect_&lt;id&gt;.png}),
 * the same files the BetterHud row uses. <b>No art ships with the mod</b>, so a new
 * effect needs no mod release.
 */
final class EffectHud {
	private EffectHud() {
	}

	private static final ResourceLocation ID =
			ResourceLocation.fromNamespaceAndPath(MmoCreativeClient.MOD_ID, "srpg_effects");

	/** Grid, matching the BetterHud row so the two paths look the same. */
	private static final int COLUMNS = 6;
	/** Drawn size. */
	private static final int ICON = 16;
	/**
	 * Size of the source art. <b>The icons are 32 px</b>; drawing them at {@link #ICON}
	 * needs the blit that takes the region and the texture size separately, or only the
	 * top left quarter comes out (which is exactly what happened first time).
	 */
	private static final int ICON_SOURCE = 32;
	private static final int STEP_X = ICON + 4;
	private static final int STEP_Y = ICON + 6;
	private static final int LEFT = 8;
	private static final int TOP = 8;

	/** The wedge. Dark enough to read as "used up", light enough to leave the art legible. */
	private static final int SHADE = 0xA5282830;

	/** One effect, as it arrived. */
	record Effect(String id, int level, long endsAt, long totalMillis, boolean beneficial) {

		/** How much of the duration is left, 1.0 right after it landed. */
		float remaining() {
			if (totalMillis <= 0) {
				return 0f;
			}
			float left = (endsAt - System.currentTimeMillis()) / (float) totalMillis;
			return Math.max(0f, Math.min(1f, left));
		}

		boolean over() {
			return System.currentTimeMillis() >= endsAt;
		}
	}

	/**
	 * What the server last said. <b>Replaced whole</b>, never edited in place: a list
	 * that drifts from the server is worse than a list that is a tick behind.
	 */
	private static volatile List<Effect> effects = List.of();

	static void register() {
		// Behind the chat, like the skill list, so a busy chat is never covered.
		HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT, ID,
				(graphics, tickDelta) -> render(graphics));
	}

	/** A fresh {@code 0x07}. An empty list is legal and means "nothing on you". */
	static void apply(List<Effect> next) {
		effects = List.copyOf(next);
	}

	/** Disconnect: the plugin on the next server may not send effects at all. */
	static void reset() {
		effects = List.of();
	}

	private static void render(GuiGraphics graphics) {
		Minecraft client = Minecraft.getInstance();
		if (client.player == null || client.options.hideGui
				|| client.getDebugOverlay().showDebugScreen()) {
			return;
		}
		List<Effect> now = effects;
		if (now.isEmpty()) {
			return;
		}
		int drawn = 0;
		for (Effect effect : now) {
			// **Drop the expired here rather than waiting for a packet.** The plugin
			// only speaks when the set changes, so without this an icon would sit at
			// zero until something else happened.
			if (effect.over()) {
				continue;
			}
			int x = LEFT + (drawn % COLUMNS) * STEP_X;
			int y = TOP + (drawn / COLUMNS) * STEP_Y;
			drawn++;

			graphics.blit(RenderPipelines.GUI_TEXTURED, texture(effect.id()),
					x, y, 0f, 0f, ICON, ICON, ICON_SOURCE, ICON_SOURCE,
					ICON_SOURCE, ICON_SOURCE, 0xFFFFFFFF);
			shade(graphics, x, y, 1f - effect.remaining());
		}
	}

	private static ResourceLocation texture(String id) {
		return ResourceLocation.fromNamespaceAndPath(
				"srpg", "textures/item/icon/effect_" + id.toLowerCase(java.util.Locale.ROOT) + ".png");
	}

	/**
	 * Darken the part that has already run, as a wedge sweeping clockwise from twelve.
	 *
	 * <p><b>Drawn as runs, one per pixel row.</b> There is no pie in {@code GuiGraphics},
	 * and a fill per pixel would be 256 draw calls an icon. A row of a wedge is at most
	 * two runs, so this is a handful of rectangles -- and it stays exact at 16 px, where
	 * an approximation with triangles would visibly stair-step.
	 */
	private static void shade(GuiGraphics graphics, int left, int top, float gone) {
		if (gone <= 0f) {
			return;
		}
		if (gone >= 1f) {
			graphics.fill(left, top, left + ICON, top + ICON, SHADE);
			return;
		}
		double limit = gone * Math.PI * 2.0;
		double centre = ICON / 2.0;
		for (int row = 0; row < ICON; row++) {
			int runStart = -1;
			for (int col = 0; col <= ICON; col++) {
				boolean inside = col < ICON && covered(col - centre + 0.5, row - centre + 0.5, limit);
				if (inside && runStart < 0) {
					runStart = col;
				} else if (!inside && runStart >= 0) {
					graphics.fill(left + runStart, top + row, left + col, top + row + 1, SHADE);
					runStart = -1;
				}
			}
		}
	}

	/** Is this point within {@code limit} radians clockwise of twelve o'clock? */
	private static boolean covered(double dx, double dy, double limit) {
		// atan2(x, -y) is zero straight up and grows clockwise, which is the direction
		// the wedge travels. Screen y grows downwards, hence the minus.
		double angle = Math.atan2(dx, -dy);
		if (angle < 0) {
			angle += Math.PI * 2.0;
		}
		return angle <= limit;
	}
}
