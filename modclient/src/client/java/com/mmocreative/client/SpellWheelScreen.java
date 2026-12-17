package com.mmocreative.client;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.ChatFormatting;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

import org.joml.Matrix3x2fStack;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The spell wheel itself: drawn while the key is held, confirmed on release.
 *
 * <h2>Input</h2>
 * There is no cursor to point with, so the selection comes from <b>integrated
 * mouse movement</b>. With a screen open, {@code MouseHandler} forwards motion
 * to {@link #mouseMoved} as an absolute (gui-scaled) position; we difference
 * successive positions and accumulate the result into a 2D vector. The angle of
 * that vector picks the sector. While its length is under {@link #DEADZONE} the
 * current selection is kept, so a twitch cannot change the choice.
 *
 * <p>The OS cursor is switched to {@code GLFW_CURSOR_DISABLED} while the wheel
 * is up. That both hides it and makes the reported position unbounded, so the
 * accumulation never dies against a window edge. It does <b>not</b> re-grab the
 * mouse as far as Minecraft is concerned ({@code MouseHandler#mouseGrabbed}
 * stays false), so the view still does not turn.
 *
 * <p>The key is polled from the OS rather than from its {@link KeyMapping}:
 * {@code Minecraft#setScreen} calls {@code KeyMapping#releaseAll}, and
 * {@code KeyboardHandler} only ever sets a mapping down while
 * {@code screen == null}, so {@code isDown()} is false for the whole time the
 * wheel is open. {@link #keyReleased} and {@link #mouseReleased} are a second
 * path for the same event.
 *
 * <h2>Drawing</h2>
 * {@code GuiGraphics} can only fill axis-aligned rectangles, but since 1.21.6
 * its transform is a {@link Matrix3x2fStack} that is copied into every render
 * state, so a rotated {@code fill} is a rotated quad (vanilla rotates map
 * decorations the same way). A sector is therefore drawn as concentric bands of
 * short tangential quads. {@code fill} takes ints, so the stack is pre-scaled by
 * {@link #SUB} and the coordinates are multiplied by it, which buys the
 * sub-pixel precision the bands need to not show seams.
 */
final class SpellWheelScreen extends Screen {
	/** Ring geometry, in gui-scaled pixels. */
	private static final float R_INNER = 46f;
	private static final float R_OUTER = 104f;
	private static final float R_SELECTED_BONUS = 7f;
	private static final float R_ICON = 62f;
	private static final float R_NAME = 84f;
	private static final float R_COST = 95f;

	/** Gap between neighbouring sectors, in radians. */
	private static final float SECTOR_GAP = (float) Math.toRadians(1.6);

	/** Angular size of one quad in a band. Smaller is smoother and costlier. */
	private static final float STEP = (float) Math.toRadians(3.0);

	/**
	 * Target radial thickness of one band. Neighbouring quads in a band overlap by
	 * {@code 2 * band * tan(STEP/2)}, which is why the wheel is drawn in opaque
	 * colours: a translucent overlap would show up as a radial seam every
	 * {@link #STEP}. Opaque means the bands can be thick and the whole wheel costs
	 * only a few hundred quads.
	 */
	private static final float BAND = 30f;

	/** Fixed-point denominator for {@code fill}'s integer coordinates. */
	private static final float SUB = 16f;

	/** Movement (gui-scaled px) needed before the selection may change. */
	private static final double DEADZONE = 16.0;

	/** Accumulator cap, so flicking back the other way responds at once. */
	private static final double ACCUM_MAX = 120.0;

	private static final int COLOR_BACKING = 0xFF16161C;
	private static final int COLOR_TEXT = 0xFFFFFFFF;
	private static final int COLOR_TEXT_DIM = 0xFFB0B0B8;

	/**
	 * The band marking the spell the <b>server</b> currently has selected, as opposed
	 * to the one being aimed at. Without it there is no way to tell what releasing
	 * without moving would leave you with, or whether a SELECT was accepted.
	 */
	private static final int COLOR_EQUIPPED = 0xFFFFC53D;

	/** Radial thickness and clearance of that band. */
	private static final float EQUIPPED_BAND = 3f;
	private static final float EQUIPPED_GAP = 1.5f;

	/** Room kept under the ring for the hint line, in the same units as the radii. */
	private static final float HINT_ROOM = 26f;

	private final InputConstants.Key boundKey;

	private double accumX;
	private double accumY;
	private boolean haveLastPos;
	private double lastX;
	private double lastY;

	private int selected;
	private boolean cursorHidden;
	private boolean finished;

	SpellWheelScreen(InputConstants.Key boundKey) {
		super(Component.translatable("key.mmocreative.spell_wheel"));
		this.boundKey = boundKey;
		this.selected = Math.max(0, SpellWheel.serverSelected());
	}

	@Override
	protected void init() {
		if (!cursorHidden) {
			cursorHidden = true;
			// setScreen already released the mouse (cursor NORMAL, centred). Take it
			// to DISABLED so there is no cursor and no window-edge clamping. This
			// does not set mouseGrabbed, so turnPlayer still never runs.
			setCursorMode(GLFW.GLFW_CURSOR_DISABLED);
			// setScreen also called KeyMapping.releaseAll(), which would drop the
			// player out of a run. Re-read the real keyboard, exactly as
			// MouseHandler#grabMouse does.
			KeyMapping.setAll();
		}
		haveLastPos = false;
		accumX = 0;
		accumY = 0;
	}

	@Override
	public void removed() {
		if (cursorHidden) {
			cursorHidden = false;
			// Hand back a normal cursor. If we are closing to the game,
			// MouseHandler#grabMouse re-disables it a moment later; if some other
			// screen is taking over, its releaseMouse() is a no-op (mouseGrabbed is
			// already false) and it would otherwise inherit a hidden cursor.
			setCursorMode(GLFW.GLFW_CURSOR_NORMAL);
		}
		super.removed();
	}

	private void setCursorMode(int mode) {
		Minecraft client = this.minecraft != null ? this.minecraft : Minecraft.getInstance();
		if (client == null || client.getWindow() == null) {
			return;
		}
		InputConstants.grabOrReleaseMouse(
				client.getWindow().getWindow(), mode,
				client.getWindow().getScreenWidth() / 2.0,
				client.getWindow().getScreenHeight() / 2.0);
		client.mouseHandler.setIgnoreFirstMove();
		haveLastPos = false;
	}

	// ------------------------------------------------------------ lifecycle

	/**
	 * WHEEL arrived while the wheel is up. A different wand rebuilds the highlight
	 * outright; the same wand still adopts the server's index, because WHEEL is
	 * also how a server-side selection change (sneak + scroll) reaches us -- but
	 * only while the player is not mid-aim, so it cannot yank a choice away from
	 * under a hand that is already moving.
	 */
	void onWheelChanged(boolean sameWand, int serverIndex) {
		if (!sameWand || Math.hypot(accumX, accumY) < DEADZONE) {
			selected = Math.max(0, serverIndex);
			accumX = 0;
			accumY = 0;
		}
		selected = clampIndex(selected);
	}

	/** SELECTED arrived (sneak + scroll wheel changes it server-side). */
	void onServerSelected(int index) {
		selected = clampIndex(index);
		// Hold the new selection until the player actually moves the mouse again.
		accumX = 0;
		accumY = 0;
	}

	/** Close without sending anything (escape, or the wand went away). */
	void cancel() {
		finish(false);
	}

	@Override
	public void onClose() {
		finish(false);
	}

	private void finish(boolean confirm) {
		if (finished) {
			return;
		}
		finished = true;
		if (confirm) {
			SpellWheel.commit(selected);
		}
		Minecraft client = this.minecraft != null ? this.minecraft : Minecraft.getInstance();
		if (client != null) {
			client.setScreen(null);
		}
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	public void renderBackground(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
		// Deliberately empty: the wheel is an overlay on a live game, not a menu.
		// The default would blur and dim the world.
	}

	// ------------------------------------------------------------ input

	@Override
	public void mouseMoved(double mouseX, double mouseY) {
		if (!haveLastPos) {
			haveLastPos = true;
			lastX = mouseX;
			lastY = mouseY;
			return;
		}
		double dx = mouseX - lastX;
		double dy = mouseY - lastY;
		lastX = mouseX;
		lastY = mouseY;
		// Switching cursor modes teleports the pointer; ignore implausible jumps
		// rather than letting one of them throw the selection across the wheel.
		if (Math.abs(dx) > 400 || Math.abs(dy) > 400) {
			return;
		}
		accumX += dx;
		accumY += dy;
		double len = Math.hypot(accumX, accumY);
		if (len > ACCUM_MAX) {
			accumX = accumX / len * ACCUM_MAX;
			accumY = accumY / len * ACCUM_MAX;
		}
		updateSelection();
	}

	private void updateSelection() {
		int count = SpellWheel.spells().size();
		if (count <= 0) {
			return;
		}
		if (Math.hypot(accumX, accumY) < DEADZONE) {
			return; // inside the deadzone: keep whatever is selected
		}
		// Screen y grows downwards, so "up" is -y. Angle 0 = up, growing clockwise.
		double angle = Math.atan2(accumX, -accumY);
		if (angle < 0) {
			angle += Math.PI * 2;
		}
		double sector = Math.PI * 2 / count;
		selected = (int) Math.round(angle / sector) % count;
	}

	@Override
	public boolean keyReleased(int keyCode, int scanCode, int modifiers) {
		if (boundKey.getType() == InputConstants.Type.KEYSYM && boundKey.getValue() == keyCode) {
			finish(true);
			return true;
		}
		if (boundKey.getType() == InputConstants.Type.SCANCODE && boundKey.getValue() == scanCode) {
			finish(true);
			return true;
		}
		return super.keyReleased(keyCode, scanCode, modifiers);
	}

	@Override
	public boolean mouseReleased(double mouseX, double mouseY, int button) {
		if (boundKey.getType() == InputConstants.Type.MOUSE && boundKey.getValue() == button) {
			finish(true);
			return true;
		}
		return super.mouseReleased(mouseX, mouseY, button);
	}

	/** True while the physical key is still held, read straight from the OS. */
	private boolean stillHeld() {
		Minecraft client = this.minecraft != null ? this.minecraft : Minecraft.getInstance();
		if (client == null || client.getWindow() == null) {
			return false;
		}
		long handle = client.getWindow().getWindow();
		return switch (boundKey.getType()) {
			case KEYSYM -> InputConstants.isKeyDown(handle, boundKey.getValue());
			case MOUSE -> GLFW.glfwGetMouseButton(handle, boundKey.getValue()) == GLFW.GLFW_PRESS;
			// A scancode cannot be polled; keyReleased is the only path for those.
			case SCANCODE -> true;
		};
	}

	// ------------------------------------------------------------ drawing

	@Override
	public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
		List<SpellWheel.Spell> spells = SpellWheel.spells();
		if (spells.isEmpty()) {
			finish(false); // the wand went away
			return;
		}
		if (!stillHeld()) {
			finish(true);
			return;
		}
		selected = clampIndex(selected);

		float cx = this.width / 2f;
		float cy = this.height / 2f;
		int count = spells.size();
		float sector = (float) (Math.PI * 2 / count);

		// The ring is a fixed number of gui pixels across, so at gui scale 4 or in a
		// small window it used to run off the edges and take the names with it. Shrink
		// the whole thing about the centre instead; everything below is unchanged.
		float fit = fitScale();
		Matrix3x2fStack pose = guiGraphics.pose();
		pose.pushMatrix();
		if (fit < 1f) {
			pose.translate(cx, cy);
			pose.scale(fit, fit);
			pose.translate(-cx, -cy);
		}

		// Dark backing so the icons and text read against any terrain.
		wedge(guiGraphics, cx, cy, 0f, (float) (Math.PI * 2), R_INNER, R_OUTER + 1f, COLOR_BACKING);

		for (int i = 0; i < count; i++) {
			boolean isSelected = i == selected;
			float centre = i * sector;
			float gap = count > 1 ? SECTOR_GAP : 0f;
			float outer = R_OUTER + (isSelected ? R_SELECTED_BONUS : 0f);
			// Mixed into the backing here instead of being blended by the GPU, so
			// that the quads making up a sector may overlap without showing seams.
			wedge(guiGraphics, cx, cy, centre - sector / 2 + gap, centre + sector / 2 - gap,
					R_INNER, outer, sectorColour(spells.get(i), isSelected));
		}

		drawEquippedBand(guiGraphics, cx, cy, sector, count);

		for (int i = 0; i < count; i++) {
			drawSpell(guiGraphics, spells.get(i), i, cx, cy, sector, count, i == selected);
		}

		drawCentre(guiGraphics, spells.get(selected), cx, cy);
		drawPointer(guiGraphics, cx, cy);
		drawHint(guiGraphics, cx, cy);
		pose.popMatrix();
	}

	/**
	 * How much the wheel has to shrink to fit the window, never above 1.
	 *
	 * <p>Both axes count: a wide, short window clips the top and bottom, which is where
	 * the hint line and the first sector's name are.
	 */
	private float fitScale() {
		float needed = 2 * (R_OUTER + R_SELECTED_BONUS + HINT_ROOM);
		float available = Math.min(this.width, this.height);
		return Math.min(1f, available / needed);
	}

	/**
	 * A band just outside the sector the <b>server</b> has selected.
	 *
	 * <p>The big sector shows what you are aiming at; this shows what you would still
	 * have if you let go without moving. They are different things whenever the aim has
	 * moved, and after a SELECT this is what confirms the server took it (only an
	 * accepted SELECT comes back, so the band moving is the acknowledgement).
	 */
	private void drawEquippedBand(GuiGraphics guiGraphics, float cx, float cy, float sector, int count) {
		int equipped = SpellWheel.serverSelected();
		if (equipped < 0 || equipped >= count) {
			return; // the server has told us nothing yet
		}
		float centre = equipped * sector;
		float gap = count > 1 ? SECTOR_GAP : 0f;
		float outer = R_OUTER + (equipped == selected ? R_SELECTED_BONUS : 0f) + EQUIPPED_GAP;
		wedge(guiGraphics, cx, cy, centre - sector / 2 + gap, centre + sector / 2 - gap,
				outer, outer + EQUIPPED_BAND, COLOR_EQUIPPED);
	}

	/**
	 * One line under the ring: what the band means, and how to get out.
	 *
	 * <p>The wheel is modal and confirms on release, which is not a thing anywhere else
	 * in the game; that the escape key cancels instead of confirming is worth a line of
	 * text the first time somebody opens it.
	 */
	private void drawHint(GuiGraphics guiGraphics, float cx, float cy) {
		Component hint = Component.literal("\u25CF ").withStyle(style -> style.withColor(COLOR_EQUIPPED & 0xFFFFFF))
				.append(Component.translatable("gui.mmocreative.wheel.current")
						.withStyle(ChatFormatting.GRAY))
				.append(Component.literal("   "))
				.append(Component.translatable("gui.mmocreative.wheel.hint")
						.withStyle(ChatFormatting.GRAY));
		int width = this.font.width(hint);
		int y = Math.round(cy + R_OUTER + R_SELECTED_BONUS + 6);
		int x = Math.round(cx);
		guiGraphics.fill(x - width / 2 - 3, y - 2, x + width / 2 + 3, y + this.font.lineHeight, 0xC0101014);
		guiGraphics.drawCenteredString(this.font, hint, x, y, COLOR_TEXT_DIM);
	}

	private void drawSpell(GuiGraphics guiGraphics, SpellWheel.Spell spell, int index,
			float cx, float cy, float sector, int count, boolean isSelected) {
		float angle = index * sector;
		float sin = (float) Math.sin(angle);
		float cos = (float) Math.cos(angle);

		int iconX = Math.round(cx + sin * R_ICON);
		int iconY = Math.round(cy - cos * R_ICON);
		ItemStack icon = SpellWheel.icon(index);
		if (icon != null) {
			guiGraphics.renderFakeItem(icon, iconX - 8, iconY - 8);
		} else {
			// Unknown material: a coloured disc, never an exception.
			int rgb = spell.argb() & 0x00FFFFFF;
			wedge(guiGraphics, iconX, iconY, 0f, (float) (Math.PI * 2), 0f, 7f, rgb | 0xFF000000);
			wedge(guiGraphics, iconX, iconY, 0f, (float) (Math.PI * 2), 7f, 8f, 0xFF000000);
		}

		// Arc width available to this sector, so long names get clipped instead of
		// running into their neighbours.
		int arc = Math.max(38, (int) (2 * Math.PI * R_NAME / count) - 4);

		// The server strips colour codes out of display, so argb is the only colour
		// we get and it can be anything -- including a pale one that white text
		// would vanish into. Pick the text colour from the sector we drew.
		int ink = inkFor(sectorColour(spell, isSelected));

		float nameScale = isSelected ? 0.85f : 0.75f;
		String name = clip(spell.display(), (int) (arc / nameScale));
		label(guiGraphics, name, cx + sin * R_NAME, cy - cos * R_NAME, nameScale, ink);

		String cost = costLine(spell, false);
		if (!cost.isEmpty()) {
			label(guiGraphics, clip(cost, (int) (arc / 0.6f)),
					cx + sin * R_COST, cy - cos * R_COST, 0.6f, ink);
		}
	}

	private void drawCentre(GuiGraphics guiGraphics, SpellWheel.Spell spell, float cx, float cy) {
		int maxWidth = (int) (R_INNER * 2 - 6);
		String name = clip(spell.display(), maxWidth);
		String cost = costLine(spell, true);

		// The middle of the wheel is a hole onto the running game, so this text
		// needs its own backdrop or it is unreadable over bright terrain.
		int boxHalf = Math.max(this.font.width(name), (int) (this.font.width(cost) * 0.75f)) / 2 + 4;
		int top = Math.round(cy) - 17;
		int bottom = Math.round(cy) + (cost.isEmpty() ? -3 : 8);
		guiGraphics.fill(Math.round(cx) - boxHalf, top, Math.round(cx) + boxHalf, bottom, 0xC0101014);

		guiGraphics.drawCenteredString(this.font, name, Math.round(cx), Math.round(cy) - 14, COLOR_TEXT);
		if (!cost.isEmpty()) {
			label(guiGraphics, cost, cx, cy + 1, 0.75f, COLOR_TEXT_DIM);
		}
	}

	/** The opaque colour a sector is filled with. */
	private static int sectorColour(SpellWheel.Spell spell, boolean isSelected) {
		return blend(COLOR_BACKING, spell.argb(), isSelected ? 0.90f : 0.38f);
	}

	/** Black or white, whichever stays readable on {@code background}. */
	private static int inkFor(int background) {
		int luma = (((background >> 16) & 0xFF) * 299
				+ ((background >> 8) & 0xFF) * 587
				+ (background & 0xFF) * 114) / 1000;
		return luma > 140 ? 0xFF0C0C10 : COLOR_TEXT;
	}

	/** A dot showing where the accumulated movement currently points. */
	private void drawPointer(GuiGraphics guiGraphics, float cx, float cy) {
		double len = Math.hypot(accumX, accumY);
		if (len < 0.5) {
			return;
		}
		double reach = Math.min(len / ACCUM_MAX, 1.0) * (R_INNER - 10);
		int px = (int) Math.round(cx + accumX / len * reach);
		int py = (int) Math.round(cy + accumY / len * reach);
		int colour = len < DEADZONE ? 0x80FFFFFF : 0xFFFFFFFF;
		guiGraphics.fill(px - 2, py - 2, px + 2, py + 2, colour);
	}

	/**
	 * Fill the ring segment between two angles. Angles are radians, 0 = up,
	 * growing clockwise (which is what a positive {@code Matrix3x2f#rotate} looks
	 * like once y points down).
	 */
	private void wedge(GuiGraphics guiGraphics, float cx, float cy,
			float from, float to, float rInner, float rOuter, int colour) {
		float span = to - from;
		if (span <= 0 || rOuter <= rInner) {
			return;
		}
		int steps = Math.max(2, (int) Math.ceil(span / STEP));
		float stepAngle = span / steps;
		int bands = Math.max(1, Math.round((rOuter - rInner) / BAND));
		float bandHeight = (rOuter - rInner) / bands;
		float halfTan = (float) Math.tan(stepAngle / 2);

		Matrix3x2fStack pose = guiGraphics.pose();
		for (int b = 0; b < bands; b++) {
			float r0 = rInner + b * bandHeight;
			float r1 = r0 + bandHeight;
			// Width taken at the band's outer edge: neighbours then always meet,
			// and the overlap at the inner edge is (r1 - r0) * tan(step/2), which
			// is well under a pixel for these numbers.
			float halfWidth = r1 * halfTan + 0.25f;
			int x0 = Math.round(-halfWidth * SUB);
			int x1 = Math.round(halfWidth * SUB);
			int y0 = Math.round(-r1 * SUB);
			int y1 = Math.round(-r0 * SUB);
			for (int s = 0; s < steps; s++) {
				pose.pushMatrix();
				pose.translate(cx, cy);
				pose.rotate(from + (s + 0.5f) * stepAngle);
				pose.scale(1f / SUB, 1f / SUB);
				guiGraphics.fill(x0, y0, x1, y1, colour);
				pose.popMatrix();
			}
		}
	}

	/** Centred text at an arbitrary scale (the font itself only draws at 1:1). */
	private void label(GuiGraphics guiGraphics, String text, float x, float y, float scale, int colour) {
		if (text.isEmpty()) {
			return;
		}
		Matrix3x2fStack pose = guiGraphics.pose();
		pose.pushMatrix();
		pose.translate(x, y);
		pose.scale(scale, scale);
		guiGraphics.drawCenteredString(this.font, text, 0, -4, colour);
		pose.popMatrix();
	}

	private String clip(String text, int maxWidth) {
		if (text == null || text.isEmpty()) {
			return "";
		}
		if (this.font.width(text) <= maxWidth) {
			return text;
		}
		return this.font.plainSubstrByWidth(text, Math.max(6, maxWidth - 6)) + "..";
	}

	private int clampIndex(int index) {
		int count = SpellWheel.spells().size();
		if (count <= 0) {
			return 0;
		}
		return Math.floorMod(index, count);
	}

	// ------------------------------------------------------------ formatting

	/**
	 * {@code full} is the labelled breakdown shown in the middle for the selected
	 * spell ({@code Cast 1.5s / CD 8s / MP 30}); otherwise the terse per-sector
	 * form ({@code 1.5s CD8s MP30}), which has to fit inside one sector's arc.
	 */
	private static String costLine(SpellWheel.Spell spell, boolean full) {
		List<String> parts = new ArrayList<>(3);
		String cast = number(spell.castSeconds());
		if (cast != null) {
			parts.add(full ? I18n.get("gui.mmocreative.wheel.cast") + " " + cast + "s" : cast + "s");
		}
		String cooldown = number(spell.cooldownSeconds());
		if (cooldown != null) {
			parts.add(I18n.get("gui.mmocreative.wheel.cooldown") + (full ? " " : "") + cooldown + "s");
		}
		String mana = number(spell.mana());
		if (mana != null) {
			parts.add(I18n.get("gui.mmocreative.wheel.mana") + (full ? " " : "") + mana);
		}
		return String.join(full ? " / " : " ", parts);
	}

	/** Opaque mix of two colours; alpha of either input is ignored. */
	private static int blend(int base, int over, float amount) {
		int result = 0xFF000000;
		for (int shift = 16; shift >= 0; shift -= 8) {
			int a = (base >> shift) & 0xFF;
			int b = (over >> shift) & 0xFF;
			int mixed = Math.round(a + (b - a) * amount);
			result |= Math.clamp(mixed, 0, 255) << shift;
		}
		return result;
	}

	/** One decimal, trailing {@code .0} dropped. Null for anything not positive. */
	private static String number(double value) {
		if (!(value > 0)) {
			return null;
		}
		String text = String.format(Locale.ROOT, "%.1f", value);
		return text.endsWith(".0") ? text.substring(0, text.length() - 2) : text;
	}
}
