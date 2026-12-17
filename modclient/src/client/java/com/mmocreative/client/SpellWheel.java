package com.mmocreative.client;

import com.mojang.blaze3d.platform.InputConstants;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;

import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Spell wheel state for the SRPG plugin (channel {@code mcrpg:keys}, protocol 2).
 *
 * <p>This class holds what the server told us and owns the key binding; the
 * drawing and the mouse handling live in {@link SpellWheelScreen}.
 *
 * <pre>
 * S -&gt; C   0x03 WHEEL     UTF wheelId, int count, int selectedIndex,
 *                         count * { UTF spellId, UTF display, UTF iconMaterial,
 *                                   int argb, double castSeconds,
 *                                   double cooldownSeconds, double mana }
 * C -&gt; S   0x03 SELECT    UTF spellId
 * S -&gt; C   0x04 SELECTED  UTF spellId
 * </pre>
 *
 * <p>{@code count == 0} means "no wand in hand": the wheel closes and the key
 * stops opening it. {@code wheelId} identifies the wand; when it changes the
 * highlight is rebuilt from the server's {@code selectedIndex} instead of being
 * carried over from the previous wand.
 *
 * <p><b>Why the wheel is a {@link net.minecraft.client.gui.screens.Screen} and
 * not a HUD overlay.</b> Two of the requirements fall out of vanilla for free
 * once a screen is open, and are awkward and mixin-shaped otherwise:
 * <ul>
 * <li>the view must not turn. {@code Minecraft#setScreen} calls
 *     {@code MouseHandler#releaseMouse}, and {@code
 *     MouseHandler#handleAccumulatedMovement} only calls {@code turnPlayer}
 *     when {@code isMouseGrabbed()}. So the camera is frozen with no hook.</li>
 * <li>mouse movement has to arrive as movement, not as a cursor. With a screen
 *     open the same method forwards the motion to {@code Screen#mouseMoved},
 *     which is where {@link SpellWheelScreen} integrates it.</li>
 * </ul>
 *
 * <p>The cost is that {@code setScreen} also calls {@code KeyMapping#releaseAll},
 * which would drop the player out of a sprint the moment the wheel opens. We
 * undo that with {@code KeyMapping#setAll}, which re-reads the real keyboard
 * (that is exactly what {@code MouseHandler#grabMouse} does). Movement keeps
 * working because {@code LocalPlayer#aiStep} ticks {@code KeyboardInput}
 * unconditionally, while attacking and the keybind handlers stay off because
 * {@code Minecraft#tick} gates those on {@code screen == null}.
 */
public final class SpellWheel {
	private SpellWheel() {
	}

	private static final Logger LOGGER = LoggerFactory.getLogger("mmocreative/spellwheel");

	/** One entry of the wheel, exactly as it arrives in WHEEL. */
	public record Spell(String id, String display, String iconMaterial, int argb,
			double castSeconds, double cooldownSeconds, double mana) {
	}

	private static final String CATEGORY = "key.categories.mmocreative.skills";

	private static KeyMapping wheelKey;

	/** The wand's identity. Empty until the first WHEEL. */
	private static String wheelId = "";

	/** Current wheel contents. Empty means "no wand": the key does nothing. */
	private static List<Spell> spells = List.of();

	/** Index the <i>server</i> believes is selected; -1 when it told us nothing. */
	private static int serverSelected = -1;

	/** Icon stacks, one per spell, resolved once per WHEEL. Null where unresolvable. */
	private static List<ItemStack> icons = List.of();

	/**
	 * True once a WHEEL has arrived, whatever its count.
	 *
	 * <p>Separate from "the list is non-empty", because the empty list is the
	 * interesting case: {@code count = 0} means "no wand in hand", and that is exactly
	 * when the player presses the key and nothing happens. Knowing a WHEEL has come in
	 * at all is what lets us explain it without saying anything on a server that has no
	 * such feature.
	 */
	private static boolean received;

	static void register() {
		wheelKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.mmocreative.spell_wheel",
				InputConstants.Type.KEYSYM,
				InputConstants.UNKNOWN.getValue(),
				CATEGORY));

		ClientTickEvents.END_CLIENT_TICK.register(SpellWheel::tick);
	}

	private static void tick(Minecraft client) {
		// Drain the click queue whether or not we open, so presses made while the
		// wheel was unavailable do not pile up and fire later.
		boolean clicked = false;
		while (wheelKey.consumeClick()) {
			clicked = true;
		}
		// Opening on a fresh press rather than on isDown() matters: closing the
		// wheel puts us back in the game, which runs KeyMapping#setAll and would
		// see a still-held key. Escaping out of the wheel would then reopen it
		// every tick until the key was let go.
		if (!clicked) {
			return;
		}
		if (client.screen != null || client.player == null) {
			return; // another screen is up
		}
		if (spells.isEmpty()) {
			// No wand. The key silently doing nothing is the single most confusing
			// thing about the wheel, so say why -- but only on a server that has
			// actually sent us a wheel at some point.
			if (received) {
				Feedback.actionBar(Component.translatable("msg.mmocreative.wheel.nowand")
						.withStyle(ChatFormatting.GRAY));
			}
			return;
		}
		InputConstants.Key bound = KeyBindingHelper.getBoundKeyOf(wheelKey);
		if (bound == null || bound.getValue() == InputConstants.UNKNOWN.getValue()) {
			return; // unbound: nothing to hold
		}
		client.setScreen(new SpellWheelScreen(bound));
	}

	// ------------------------------------------------------------ state

	public static List<Spell> spells() {
		return spells;
	}

	/** Icon stack for spell {@code i}, or {@code null} when the material was unknown. */
	public static ItemStack icon(int index) {
		return index >= 0 && index < icons.size() ? icons.get(index) : null;
	}

	/** Index the server believes is selected, or -1. */
	public static int serverSelected() {
		return serverSelected;
	}

	/** Called on join/disconnect: forget everything and close any open wheel. */
	static void reset() {
		wheelId = "";
		spells = List.of();
		icons = List.of();
		serverSelected = -1;
		received = false;
		closeIfOpen();
	}

	/** Apply a WHEEL packet. */
	static void applyWheel(String id, int selectedIndex, List<Spell> list) {
		boolean sameWand = id.equals(wheelId) && !wheelId.isEmpty();
		received = true;
		wheelId = id;
		spells = List.copyOf(list);
		serverSelected = selectedIndex >= 0 && selectedIndex < spells.size() ? selectedIndex : -1;

		List<ItemStack> resolved = new ArrayList<>(spells.size());
		for (Spell spell : spells) {
			resolved.add(resolveIcon(spell.iconMaterial()));
		}
		icons = List.copyOf(resolved);

		if (spells.isEmpty()) {
			closeIfOpen(); // no wand in hand
			return;
		}
		// WHEEL is not only a content update: the server's built-in sneak + scroll
		// selection resends it with the same wheelId and a new selectedIndex, so
		// it has to move the highlight too. A different wand rebuilds the
		// highlight outright rather than carrying the old wand's over.
		SpellWheelScreen screen = openScreen();
		if (screen != null) {
			screen.onWheelChanged(sameWand, serverSelected);
		}
		LOGGER.debug("mcrpg:keys WHEEL id={} count={} selected={}", id, spells.size(), selectedIndex);
	}

	/**
	 * Apply a SELECTED packet. This is the acknowledgement of a SELECT that took
	 * effect (there is no reply at all for one that did not), so it is the only
	 * thing that may move {@link #serverSelected} on our own account.
	 */
	static void applySelected(String spellId) {
		for (int i = 0; i < spells.size(); i++) {
			if (spells.get(i).id().equals(spellId)) {
				serverSelected = i;
				SpellWheelScreen screen = openScreen();
				if (screen != null) {
					screen.onServerSelected(i);
				}
				LOGGER.debug("mcrpg:keys SELECTED {} (index {})", spellId, i);
				return;
			}
		}
		LOGGER.debug("mcrpg:keys SELECTED {} is not on the current wheel", spellId);
	}

	/**
	 * The wheel was released on {@code index}. Sends SELECT only when that is a
	 * different spell from the one the server already has selected.
	 */
	static void commit(int index) {
		if (index < 0 || index >= spells.size() || index == serverSelected) {
			return;
		}
		// Deliberately not optimistic. There is no NACK: a SELECT for a spell the
		// held wand does not have is dropped in silence, and only a SELECT that
		// took effect comes back as SELECTED. Moving serverSelected here would
		// both lie about the state and make the retry a no-op, because the next
		// release on the same spell would compare equal and send nothing.
		SkillKeyClient.sendSelect(spells.get(index).id());
	}

	// ------------------------------------------------------------ helpers

	private static SpellWheelScreen openScreen() {
		Minecraft client = Minecraft.getInstance();
		return client.screen instanceof SpellWheelScreen screen ? screen : null;
	}

	private static void closeIfOpen() {
		SpellWheelScreen screen = openScreen();
		if (screen != null) {
			screen.cancel();
		}
	}

	/**
	 * {@code iconMaterial} is a Bukkit {@code Material} name such as
	 * {@code BLAZE_POWDER}. Lower-cased it is the vanilla item id. Anything we
	 * cannot look up returns null and the wheel draws a coloured disc instead --
	 * never an exception, since the server may name a material that this client
	 * does not have (a modded or a newer one).
	 */
	private static ItemStack resolveIcon(String material) {
		// Same lookup the catalog and the accessory slots use; see Catalog#lookupItem.
		Item item = Catalog.lookupItem(material);
		if (item == null) {
			LOGGER.debug("unknown icon material {}; falling back to a coloured disc", material);
			return null;
		}
		ItemStack stack = new ItemStack(item);
		return stack.isEmpty() ? null : stack;
	}
}
