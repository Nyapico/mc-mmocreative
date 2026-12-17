package com.mmocreative.client;

import com.mojang.blaze3d.platform.InputConstants;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The skill binding list: which physical key fires which skill, and how long it is
 * still on cooldown.
 *
 * <p><b>Why this exists.</b> Every one of the twelve skill keys is unbound by default
 * and the mapping from {@code MOD_n} to a skill lives on the server, so a player had
 * two halves of the answer in two places and no way to see them together. Pressing a
 * key that was bound to nothing looked identical to a broken mod.
 *
 * <p><b>It shows itself.</b> The HUD has a key of its own, but that key is unbound by
 * default like every other key this mod adds -- a HUD you can only reach through a
 * setting you have to know about is a HUD nobody sees. So it also appears for a few
 * seconds on its own whenever the table changes (login, {@code /mcrpg bind}, reload),
 * whenever a bound key is pressed, and whenever a cooldown starts. The key pins it on.
 *
 * <p><b>Nothing is drawn until a SYNC has arrived</b> ({@link SkillKeyClient#syncReceived}),
 * which is the same rule the accessory panel follows: on a server without the plugin
 * the screen has to look exactly as it does without the mod.
 *
 * <p>Drawn behind the chat ({@code attachElementBefore(CHAT, ...)}) and in the lower
 * left, above where chat sits, because that corner is the one vanilla leaves free
 * while playing -- the scoreboard owns the right edge and the status effects own the
 * top right. It is hidden while the debug screen is up, which owns the whole screen.
 *
 * <p>The cooldown numbers are an estimate: {@code 0x02 COOLDOWN} is sent once when a
 * skill is cast and is never refreshed, so the countdown runs on the client and the
 * next cast corrects it. That is the best the current protocol allows; a per-tick or
 * per-change cooldown packet would need a protocol bump.
 */
final class SkillHud {
	private SkillHud() {
	}

	private static final ResourceLocation ID =
			ResourceLocation.fromNamespaceAndPath(MmoCreativeClient.MOD_ID, "skill_bindings");

	private static final String CATEGORY = "key.categories.mmocreative.skills";

	/** How long the list stays up after showing itself. */
	private static final long FLASH_MILLIS = 5000;

	/** Distance from the screen edges, and the padding inside the box. */
	private static final int MARGIN = 4;
	private static final int PAD = 3;

	/** Space between the key column and the skill column. */
	private static final int COLUMN_GAP = 6;

	/** Bottom edge of the box, measured up from the bottom of the screen. */
	private static final int BOTTOM_OFFSET = 48;

	private static final int BACKING = 0xA0101014;
	private static final int BACKING_EDGE = 0xFF3C3C46;
	private static final int TITLE = 0xFFB0B0B8;
	private static final int KEY_TEXT = 0xFFFFD35A;
	private static final int KEY_TEXT_UNBOUND = 0xFF8A8A92;
	private static final int SKILL_TEXT = 0xFFFFFFFF;
	private static final int SKILL_TEXT_COOLING = 0xFF9A9AA2;
	private static final int COOLDOWN_TEXT = 0xFFFF8A6A;

	private static KeyMapping pinKey;

	/** True while the player has pinned the list on. */
	private static boolean pinned;

	/** {@link System#currentTimeMillis} until which the list shows itself. */
	private static long flashUntil;

	static void register() {
		pinKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.mmocreative.skill_hud",
				InputConstants.Type.KEYSYM,
				InputConstants.UNKNOWN.getValue(),
				CATEGORY));

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			boolean toggled = false;
			while (pinKey.consumeClick()) {
				toggled = !toggled;
			}
			if (toggled) {
				pinned = !pinned;
				if (pinned) {
					flashUntil = 0; // pinned beats the timer; do not fight over it
				}
			}
		});

		// Before the chat element, so a busy chat draws over the list rather than the
		// list hiding what is being said.
		HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT, ID,
				(graphics, tickDelta) -> render(graphics));
	}

	/** Show the list for a few seconds (the table changed, or a bound key was used). */
	static void flash() {
		if (!pinned) {
			flashUntil = System.currentTimeMillis() + FLASH_MILLIS;
		}
	}

	/** Join/disconnect: the pin survives, the timer does not. */
	static void reset() {
		flashUntil = 0;
	}

	private static boolean visible() {
		return pinned || System.currentTimeMillis() < flashUntil;
	}

	// ------------------------------------------------------------ drawing

	private record Row(Component key, Component skill, String cooldown, boolean bound, boolean cooling) {
	}

	private static void render(GuiGraphics graphics) {
		Minecraft client = Minecraft.getInstance();
		if (client.player == null || client.options.hideGui || client.getDebugOverlay().showDebugScreen()) {
			return;
		}
		// The same gate the accessory panel uses: without a packet there is nothing to
		// say, and a server that never sends one must look untouched.
		if (!SkillKeyClient.syncReceived() || !visible()) {
			return;
		}
		List<Row> rows = rows();
		if (rows.isEmpty()) {
			return;
		}

		Font font = client.font;
		Component title = Component.translatable("gui.mmocreative.hud.title");
		int keyWidth = 0;
		int skillWidth = 0;
		for (Row row : rows) {
			keyWidth = Math.max(keyWidth, font.width(row.key()));
			skillWidth = Math.max(skillWidth, font.width(row.skill())
					+ (row.cooldown().isEmpty() ? 0 : font.width(" " + row.cooldown())));
		}
		int inner = Math.max(font.width(title), keyWidth + COLUMN_GAP + skillWidth);
		int width = inner + PAD * 2;
		int line = font.lineHeight + 1;
		int height = (rows.size() + 1) * line + PAD * 2;

		int x = MARGIN;
		int y = graphics.guiHeight() - BOTTOM_OFFSET - height;
		// Small windows and a large GUI scale can leave less room than the box needs.
		// Slide it up rather than letting it run off the top; give up only when even
		// that is not enough, because a clipped list is worse than none.
		if (y < MARGIN) {
			y = MARGIN;
		}
		if (y + height > graphics.guiHeight() || width + MARGIN * 2 > graphics.guiWidth()) {
			return;
		}

		graphics.fill(x, y, x + width, y + height, BACKING);
		graphics.fill(x, y, x + width, y + 1, BACKING_EDGE);
		graphics.fill(x, y + height - 1, x + width, y + height, BACKING_EDGE);
		graphics.fill(x, y, x + 1, y + height, BACKING_EDGE);
		graphics.fill(x + width - 1, y, x + width, y + height, BACKING_EDGE);

		int textY = y + PAD;
		graphics.drawString(font, title, x + PAD, textY, TITLE);
		textY += line;
		for (Row row : rows) {
			graphics.drawString(font, row.key(), x + PAD, textY,
					row.bound() ? KEY_TEXT : KEY_TEXT_UNBOUND);
			int skillX = x + PAD + keyWidth + COLUMN_GAP;
			graphics.drawString(font, row.skill(), skillX, textY,
					row.cooling() ? SKILL_TEXT_COOLING : SKILL_TEXT);
			if (!row.cooldown().isEmpty()) {
				graphics.drawString(font, row.cooldown(),
						skillX + font.width(row.skill()) + font.width(" "), textY, COOLDOWN_TEXT);
			}
			textY += line;
		}
	}

	/**
	 * One row per slot the server has something bound to. <b>Slots with no binding are
	 * left out</b>: twelve rows of nothing would push the useful ones off the screen,
	 * and pressing an unbound key already says so on the action bar.
	 */
	private static List<Row> rows() {
		List<Row> rows = new ArrayList<>(SkillKeyClient.MOD_KEYS);
		for (int i = 1; i <= SkillKeyClient.MOD_KEYS; i++) {
			SkillKeyClient.Binding binding = SkillKeyClient.bindings().get("MOD_" + i);
			if (binding == null) {
				continue;
			}
			KeyMapping mapping = SkillKeyClient.keyMapping(i);
			InputConstants.Key bound = mapping == null ? null : KeyBindingHelper.getBoundKeyOf(mapping);
			boolean hasKey = bound != null && bound.getValue() != InputConstants.UNKNOWN.getValue();
			// The physical key is the half the server cannot know, so it leads the row;
			// an unbound slot says so, because that is why nothing happens.
			Component key = hasKey
					? bound.getDisplayName()
					: Component.translatable("gui.mmocreative.hud.unbound");
			double left = SkillKeyClient.cooldownLeft(binding.skill());
			rows.add(new Row(key, Component.literal(binding.skill()),
					left > 0 ? String.format(Locale.ROOT, "%.1fs", left) : "",
					hasKey, left > 0));
		}
		return rows;
	}
}
