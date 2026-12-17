package com.mmocreative.client;

import com.mmocreative.client.mixin.AbstractContainerScreenAccessor;
import com.mmocreative.client.mixin.AbstractRecipeBookScreenAccessor;

import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.AbstractRecipeBookScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.gui.screens.recipebook.RecipeBookComponent;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Accessory slots and the player's stats for the SRPG plugin (channel
 * {@code mcrpg:keys}, protocol 4), drawn beside the survival inventory screen:
 * a two-wide grid of slots at the top, the stats block right under it.
 *
 * <pre>
 * S -&gt; C   0x05 ACCESSORY  int slots, int usable, int count,
 *                          count * { int index, UTF material, int customModelData,
 *                                    UTF display, int amount, boolean active }
 *          0x06 STATS      int count, count * { UTF label, UTF value }
 * C -&gt; S   0x04 ACCESSORY_CLICK  int index, int button   (0 = left, 1 = right,
 *                                                         2 = shift + left)
 * </pre>
 *
 * <p><b>The server is the authority; this panel only reports clicks.</b> A click
 * sends ACCESSORY_CLICK and nothing else happens on this side -- no optimistic
 * update, no touching the carried stack. The plugin owns the cursor (it reads
 * {@code InventoryView#getCursor}), does the move, and <i>always</i> answers with a
 * fresh 0x05, including when it refuses. Painting the result here first would mean
 * a rejected click leaves a picture nothing can correct.
 *
 * <p>The plugin's own GUI is still reachable: <b>middle-click</b> the grid runs
 * {@code /mcrpg accessory}. It is the only path non-mod players have, so it stays,
 * but it is off the main buttons now that those move items.
 *
 * <p><b>Nothing is drawn until a packet arrives.</b> Servers where the feature is
 * off, where MMOItems is missing, or that run an older plugin never send one, and
 * there the screen has to look exactly like it does without the mod. The two halves
 * are independent: a server may send ACCESSORY and no STATS, or the other way
 * round, and whichever arrived is the only thing drawn.
 *
 * <h2>Field notes</h2>
 * <ul>
 * <li>{@code slots} is how many slots the <i>save</i> has; {@code usable} is how many
 *     are in effect right now. A slot that holds something it cannot use arrives with
 *     {@code active = false} -- that is drawn as a red wash, not hidden.</li>
 * <li><b>Empty slots are not sent.</b> {@code index} carries the position, so the
 *     entries are sparse and the gaps are filled in here.</li>
 * <li>{@code material} is a Bukkit {@code Material} name ({@code DIAMOND}), not an
 *     item id; {@link Catalog#lookupItem} is shared with the catalog and the wheel so
 *     the same resolution rules apply everywhere.</li>
 * <li>{@code display} still has its {@code &}-colour codes (unlike the wheel, which
 *     gets them stripped). Empty means "make a name from the material".</li>
 * <li>STATS {@code label} / {@code value} are <b>display strings with colour codes,
 *     and nothing is parsed out of them.</b> The mod does not decide what the rows
 *     are: whatever the plugin adds shows up here without a mod release. Two columns,
 *     label left, value right.</li>
 * </ul>
 *
 * <h2>Why the panel is drawn in {@code afterBackground} and not {@code afterRender}</h2>
 * Fabric's {@code afterRender} fires after {@code Screen#renderWithTooltip}, that is
 * after {@code GuiGraphics#renderDeferredTooltip}. Drawing there would put the panel
 * <i>over</i> vanilla item tooltips, and a tooltip set there would only appear on the
 * following frame. {@code afterBackground} runs between the container background and
 * the slot contents, so the panel lands in the background stratum where it belongs and
 * our tooltip goes through the same deferred path vanilla uses.
 */
public final class AccessoryPanel {
	private AccessoryPanel() {
	}

	private static final Logger LOGGER = LoggerFactory.getLogger("mmocreative/accessory");

	/** One occupied slot, exactly as it arrives in ACCESSORY. */
	public record Slot(int index, String material, int customModelData, String display,
			int amount, boolean active) {
	}

	/** One stats row, exactly as it arrives in STATS. Both sides are display strings. */
	public record Stat(String label, String value) {
	}

	/** A slot plus what it takes to draw it, resolved once per packet. */
	private record Entry(Slot slot, ItemStack icon, Component name) {
	}

	/** A stats row with its colour codes already turned into components. */
	private record StatLine(Component label, Component value) {
	}

	/** The plugin's own accessory GUI, opened by middle-click. Sent without the leading slash. */
	private static final String COMMAND = "mcrpg accessory";

	// ACCESSORY_CLICK button codes. These are the wire values, not GLFW buttons:
	// GLFW's middle button is 2 as well and means something else entirely here.
	private static final int CLICK_LEFT = 0;
	private static final int CLICK_RIGHT = 1;
	private static final int CLICK_SHIFT_LEFT = 2;

	/** Vanilla slot pitch, and the panel's border. */
	private static final int SLOT = 18;
	private static final int PAD = 4;

	/** Distance between the inventory GUI and the panel, and between the two panels. */
	private static final int GAP = 4;

	/**
	 * Slots per row. <b>The grid is two wide and grows downwards</b>: the request was
	 * a 2x3 block, and the plugin sends nine slots, so the column count is what is
	 * fixed and the rows follow {@code slots}. Dropping the overflow would hide items
	 * players are actually wearing.
	 */
	private static final int PER_ROW = 2;

	/** Gap between the stats label column and the value column. */
	private static final int STATS_COLUMN_GAP = 8;

	/** Extra pixels between stats rows, on top of {@code font.lineHeight}. */
	private static final int STATS_LINE_GAP = 2;

	// Vanilla-ish flat colours. The inventory texture is not blitted because the sprite
	// has no piece the right shape, and a nine-slice of it would still need a mixin to
	// read the atlas at this size.
	private static final int PANEL_FACE = 0xFFC6C6C6;
	private static final int PANEL_LIGHT = 0xFFFFFFFF;
	private static final int PANEL_DARK = 0xFF555555;
	private static final int SLOT_FACE = 0xFF8B8B8B;
	private static final int SLOT_DARK = 0xFF373737;
	private static final int SLOT_LIGHT = 0xFFFFFFFF;
	private static final int HOVER = 0x80FFFFFF;

	// The stats block is dark on purpose. Its text arrives with the plugin's own
	// colour codes (&a, &6 ...), which are chosen to be read on chat's dark
	// background; on the grey GUI face they wash out. Same bevel, different face,
	// so it still reads as part of the same widget.
	private static final int STATS_FACE = 0xF0242424;
	private static final int STATS_LIGHT = 0xFF6E6E6E;
	private static final int STATS_DARK = 0xFF101010;

	/** Default colour for stats text that carries no colour code of its own. */
	private static final int STATS_TEXT = 0xFFFFFFFF;

	/** "Held but not in effect": a red wash over the item plus a red edge. */
	private static final int INACTIVE_WASH = 0x66C01818;
	private static final int INACTIVE_EDGE = 0xFFD83C3C;

	/** An empty slot past {@code usable}: darkened, so it reads as "not yours yet". */
	private static final int LOCKED_WASH = 0x70101010;

	// ------------------------------------------------------------ state

	/** True once a single ACCESSORY has arrived. Until then the grid does not exist. */
	private static boolean received;

	/** Slots in the save, and how many of them are in effect. */
	private static int slots;
	private static int usable;

	/** index -> occupied slot. Sparse: absent indices are empty. */
	private static final Map<Integer, Entry> ENTRIES = new HashMap<>();

	/** True once a single STATS has arrived. Until then the stats block does not exist. */
	private static boolean statsReceived;

	/** The rows of the stats block, in the order the plugin sent them. */
	private static final List<StatLine> STATS = new ArrayList<>();

	// ------------------------------------------------------------ wiring

	static void register() {
		ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
			// Survival inventory only. The creative screen is deliberately left alone:
			// see the note in README.
			if (!(screen instanceof InventoryScreen inventory)) {
				return;
			}
			ScreenEvents.afterBackground(screen).register(
					(rendered, graphics, mouseX, mouseY, tickDelta) -> render(inventory, graphics, mouseX, mouseY));
			// allowMouseClick wraps MouseHandler's call to Screen#mouseClicked, so
			// returning false drops the click before AbstractContainerScreen ever sees
			// it. That matters: the panel sits outside the GUI rectangle, and a click
			// out there is what vanilla reads as "throw the carried stack away".
			ScreenMouseEvents.allowMouseClick(screen).register(
					(clicked, mouseX, mouseY, button) -> !click(inventory, mouseX, mouseY, button));
			// Swallowing only the press is not enough. AbstractContainerScreen also
			// throws the carried stack away on *release* outside the container rect,
			// and the plugin has just put the item there, so the pick-up was being
			// thrown on the ground a few milliseconds later. Drag is swallowed for
			// the same reason: dragging out of the panel ends in the same drop.
			ScreenMouseEvents.allowMouseRelease(screen).register(
					(released, mouseX, mouseY, button) -> !over(inventory, mouseX, mouseY));
			ScreenMouseEvents.allowMouseDrag(screen).register(
					(dragged, mouseX, mouseY, button, deltaX, deltaY) -> !over(inventory, mouseX, mouseY));
		});
	}

	/** Called on join/disconnect: forget everything, so the panel goes away with the server. */
	static void reset() {
		received = false;
		slots = 0;
		usable = 0;
		ENTRIES.clear();
		statsReceived = false;
		STATS.clear();
	}

	/**
	 * Apply an ACCESSORY packet. The icons are resolved here rather than per frame,
	 * because the packet only arrives when something actually changed.
	 */
	static void apply(int slotCount, int usableCount, List<Slot> entries) {
		slots = slotCount;
		usable = Math.clamp(usableCount, 0, slotCount);
		ENTRIES.clear();
		for (Slot slot : entries) {
			if (slot.index() < 0 || slot.index() >= slotCount) {
				LOGGER.debug("accessory slot index {} is outside 0..{}; dropped", slot.index(), slotCount - 1);
				continue;
			}
			ENTRIES.put(slot.index(), resolve(slot));
		}
		received = true;
		LOGGER.debug("mcrpg:keys ACCESSORY slots={} usable={} filled={}", slots, usable, ENTRIES.size());
	}

	/**
	 * Apply a STATS packet. The colour codes are turned into components once here,
	 * for the same reason the icons are: the packet is not a per-frame thing.
	 *
	 * <p><b>An empty list is a valid packet</b> -- it is how the plugin says "no rows
	 * right now" -- and it makes the block disappear rather than leaving the last one
	 * on screen.
	 */
	static void applyStats(List<Stat> stats) {
		STATS.clear();
		for (Stat stat : stats) {
			STATS.add(new StatLine(legacy(stat.label()), legacy(stat.value())));
		}
		statsReceived = true;
		LOGGER.debug("mcrpg:keys STATS {} row(s)", STATS.size());
	}

	private static Entry resolve(Slot slot) {
		Item item = Catalog.lookupItem(slot.material());
		ItemStack icon = item == null ? ItemStack.EMPTY : new ItemStack(item);
		if (!icon.isEmpty()) {
			icon.setCount(Math.max(1, slot.amount()));
			if (slot.customModelData() != 0) {
				Catalog.setLegacyCustomModelData(icon, slot.customModelData());
			}
		}
		return new Entry(slot, icon, displayName(slot, icon));
	}

	/**
	 * The name for the tooltip. An empty {@code display} means the plugin had nothing
	 * better than the material, so fall back to the vanilla item's own name; if even
	 * the material was unknown to this client, show it verbatim rather than nothing.
	 */
	private static Component displayName(Slot slot, ItemStack icon) {
		if (!slot.display().isEmpty()) {
			return legacy(slot.display());
		}
		if (!icon.isEmpty()) {
			return icon.getHoverName();
		}
		return Component.literal(slot.material());
	}

	// ------------------------------------------------------------ layout

	/**
	 * Where a block goes, in gui-scaled pixels. {@code left} is which side of the
	 * inventory it ended up on, so the stats block can follow the grid instead of
	 * deciding again and landing on the other side.
	 */
	private record Layout(int x, int y, int width, int height, boolean left) {
	}

	/**
	 * Which side of the inventory a block of this width fits on.
	 *
	 * <p>Left by default; the right is the fallback. "The left is not available" is
	 * two things: there are not enough pixels, or the recipe book is out and the
	 * pixels are its. Overlapping the book would also make it unclickable, because
	 * the panel swallows every click in its rectangle.
	 *
	 * @return {@code TRUE} for the left, {@code FALSE} for the right, {@code null}
	 *         when neither side has the room (then nothing is drawn -- better than
	 *         drawing on top of the inventory)
	 */
	private static Boolean side(AbstractContainerScreen<?> screen, int width) {
		AbstractContainerScreenAccessor access = (AbstractContainerScreenAccessor) screen;
		if (!recipeBookVisible(screen) && access.getLeftPos() - GAP - width >= 0) {
			return Boolean.TRUE;
		}
		if (access.getLeftPos() + access.getImageWidth() + GAP + width <= screen.width) {
			return Boolean.FALSE;
		}
		return null;
	}

	/** The x a block of this width gets on the chosen side. */
	private static int anchorX(AbstractContainerScreenAccessor access, boolean left, int width) {
		return left
				? access.getLeftPos() - GAP - width
				: access.getLeftPos() + access.getImageWidth() + GAP;
	}

	/**
	 * The slot grid: two columns, as many rows as {@code slots} needs, aligned with
	 * the top of the inventory.
	 *
	 * <p><b>The grid grows downwards rather than dropping slots.</b> The plugin's save
	 * holds nine, which is 2x5 with one alone on the last row; hiding the overflow
	 * would mean an accessory a player is wearing has no square on screen and no way
	 * to be taken off except the command GUI.
	 */
	private static Layout gridLayout(AbstractContainerScreen<?> screen) {
		if (!received || slots <= 0) {
			return null;
		}
		AbstractContainerScreenAccessor access = (AbstractContainerScreenAccessor) screen;
		int columns = Math.min(slots, PER_ROW);
		int rows = (slots + PER_ROW - 1) / PER_ROW;
		int width = columns * SLOT + PAD * 2;
		int height = rows * SLOT + PAD * 2;

		Boolean left = side(screen, width);
		if (left == null) {
			return null;
		}
		// **下へはみ出すときは上へずらす。消さない。** 以前はここで null を返していたので、
		// 9 枠 (2x5 = 98px) が入らない窓ではグリッドごと消え、装備を外す手段が
		// コマンド GUI だけになっていた。ステータス側は 2026-09-12 に同じ直し方をしている
		int y = Math.max(0, access.getTopPos());
		if (height > screen.height) {
			return null; // 窓より背が高い: さすがに置けない
		}
		y = Math.min(y, screen.height - height);
		return new Layout(anchorX(access, left, width), y, width, height, left);
	}

	/**
	 * The stats block, under the grid (or where the grid would be, when the server
	 * sends stats and no accessories).
	 *
	 * <p><b>The width comes from the text</b>, not from the grid: the rows are the
	 * plugin's to choose and their length is not known here. It stays on the grid's
	 * side and keeps the same outer edge, so the two read as one column. If the text
	 * is wide enough to run off the screen, or the rows would run off the bottom,
	 * the block is not drawn -- as with the grid, nothing beats something on top of
	 * the inventory.
	 */
	private static Layout statsLayout(AbstractContainerScreen<?> screen, Layout grid) {
		if (!statsReceived || STATS.isEmpty()) {
			return null;
		}
		AbstractContainerScreenAccessor access = (AbstractContainerScreenAccessor) screen;
		Font font = Minecraft.getInstance().font;
		int text = 0;
		for (StatLine line : STATS) {
			text = Math.max(text, font.width(line.label()) + STATS_COLUMN_GAP + font.width(line.value()));
		}
		int step = font.lineHeight + STATS_LINE_GAP;
		int height = STATS.size() * step - STATS_LINE_GAP + PAD * 2;

		// 置く側と上端を先に決める。**高さの詰めが幅に響く**ので、幅はそのあと
		// (詰めたときだけ「ほか n 行」の 1 行が入り、それが一番長いことがある)
		boolean left;
		int y;
		if (grid != null) {
			left = grid.left();
			y = grid.y() + grid.height() + GAP;
		} else {
			Boolean side = side(screen, PAD * 2 + text);
			if (side == null) {
				return null;
			}
			left = side;
			y = Math.max(0, access.getTopPos());
		}
		// **入らないときは丸ごと消さず、入る行数まで詰める。** 14 行だと GUI スケール 2 の
		// 画面では下へはみ出し、以前はここで null を返してブロックごと消えていた
		// (2026-09-12 実機で発覚: サーバーは送っているのに何も出ない)
		if (y + height > screen.height) {
			int room = screen.height - y - PAD * 2 + STATS_LINE_GAP;
			int rows = room / step;
			if (rows <= 0) {
				return null;            // 1 行も置けない
			}
			height = rows * step - STATS_LINE_GAP + PAD * 2;
			// 詰めた最後の 1 行は「ほか n 行」に置き換わる。その幅も入れておかないと
			// 枠からはみ出す
			text = Math.max(text, font.width(truncationNotice(rows)));
		}
		int width = text + PAD * 2;
		int x = anchorX(access, left, width);
		if (x < 0 || x + width > screen.width) {
			return null;
		}
		return new Layout(x, y, width, height, left);
	}

	/** Whether the recipe book is showing, and with it owning the space on the left. */
	private static boolean recipeBookVisible(AbstractContainerScreen<?> screen) {
		if (!(screen instanceof AbstractRecipeBookScreen<?>)) {
			return false;
		}
		RecipeBookComponent<?> book = ((AbstractRecipeBookScreenAccessor) screen).getRecipeBookComponent();
		return book != null && book.isVisible();
	}

	private static int slotX(Layout layout, int index) {
		return layout.x() + PAD + (index % PER_ROW) * SLOT;
	}

	private static int slotY(Layout layout, int index) {
		return layout.y() + PAD + (index / PER_ROW) * SLOT;
	}

	/** Which slot the pointer is over, or -1 (the panel's padding counts as no slot). */
	private static int slotAt(Layout layout, double mouseX, double mouseY) {
		for (int i = 0; i < slots; i++) {
			int x = slotX(layout, i);
			int y = slotY(layout, i);
			if (mouseX >= x && mouseX < x + SLOT && mouseY >= y && mouseY < y + SLOT) {
				return i;
			}
		}
		return -1;
	}

	/** True when the point is inside a block (border included). Null blocks are misses. */
	private static boolean inside(Layout layout, double mouseX, double mouseY) {
		return layout != null
				&& mouseX >= layout.x() && mouseX < layout.x() + layout.width()
				&& mouseY >= layout.y() && mouseY < layout.y() + layout.height();
	}

	// ------------------------------------------------------------ drawing

	private static void render(AbstractContainerScreen<?> screen, GuiGraphics graphics, int mouseX, int mouseY) {
		Font font = Minecraft.getInstance().font;
		Layout grid = gridLayout(screen);
		if (grid != null) {
			renderGrid(graphics, grid, font, mouseX, mouseY);
		}
		Layout stats = statsLayout(screen, grid);
		if (stats != null) {
			renderStats(graphics, stats, font);
		}
	}

	private static void renderGrid(GuiGraphics graphics, Layout layout, Font font, int mouseX, int mouseY) {
		panelFrame(graphics, layout, PANEL_FACE, PANEL_LIGHT, PANEL_DARK);

		int hovered = slotAt(layout, mouseX, mouseY);
		for (int i = 0; i < slots; i++) {
			int x = slotX(layout, i);
			int y = slotY(layout, i);
			slotFrame(graphics, x, y);

			Entry entry = ENTRIES.get(i);
			if (entry != null && !entry.icon().isEmpty()) {
				graphics.renderFakeItem(entry.icon(), x + 1, y + 1);
				graphics.renderItemDecorations(font, entry.icon(), x + 1, y + 1);
			}
			if (entry != null && !entry.slot().active()) {
				// Held but not in effect (this is what the slots past `usable` look like).
				graphics.fill(x + 1, y + 1, x + SLOT - 1, y + SLOT - 1, INACTIVE_WASH);
				outline(graphics, x, y, INACTIVE_EDGE);
			} else if (entry == null && i >= usable) {
				graphics.fill(x + 1, y + 1, x + SLOT - 1, y + SLOT - 1, LOCKED_WASH);
			}
		}

		if (hovered >= 0) {
			graphics.fill(slotX(layout, hovered) + 1, slotY(layout, hovered) + 1,
					slotX(layout, hovered) + SLOT - 1, slotY(layout, hovered) + SLOT - 1, HOVER);
			// Deferred, exactly like a vanilla slot tooltip: the screen's own
			// renderTooltip runs later in this same frame but only sets one when a real
			// slot is hovered, and the mouse cannot be over both.
			graphics.setTooltipForNextFrame(font, tooltip(hovered), Optional.empty(), mouseX, mouseY);
		}
	}

	/**
	 * The stats rows: label flush left, value flush right, nothing interpreted.
	 * Shadowed text, because the strings bring their own colours and a shadow is what
	 * keeps the darker ones (blue, dark grey) legible.
	 */
	private static void renderStats(GuiGraphics graphics, Layout layout, Font font) {
		panelFrame(graphics, layout, STATS_FACE, STATS_LIGHT, STATS_DARK);
		int line = font.lineHeight + STATS_LINE_GAP;
		int y = layout.y() + PAD;
		// **枠の高さぶんだけ描く。** 入りきらないときは statsLayout が高さを詰めてくるので、
		// ここで同じ行数に合わせないと枠からはみ出す
		int rows = Math.min(STATS.size(), (layout.height() - PAD * 2 + STATS_LINE_GAP) / line);
		rows = Math.max(0, rows);
		// **切れたことを黙らせない。** 詰めた結果は「サーバーが送っていない」と
		// 見分けが付かないので、最後の 1 行を「ほか n 行」に置き換えて知らせる
		boolean truncated = rows < STATS.size();
		int shown = truncated ? rows - 1 : rows;
		for (StatLine stat : STATS.subList(0, Math.max(0, shown))) {
			graphics.drawString(font, stat.label(), layout.x() + PAD, y, STATS_TEXT);
			graphics.drawString(font, stat.value(),
					layout.x() + layout.width() - PAD - font.width(stat.value()), y, STATS_TEXT);
			y += line;
		}
		if (truncated && shown >= 0) {
			graphics.drawString(font, truncationNotice(rows), layout.x() + PAD, y, STATS_TEXT);
		}
	}

	/**
	 * The last line of a squeezed stats block: how many rows did not fit.
	 *
	 * <p>Shared with {@link #statsLayout} so the block is made wide enough for it --
	 * this line is often longer than any of the rows it replaces.
	 */
	private static Component truncationNotice(int rowsDrawn) {
		return Component.translatable("gui.mmocreative.stats.more",
				Math.max(1, STATS.size() - Math.max(0, rowsDrawn - 1)))
				.withStyle(ChatFormatting.GRAY);
	}

	/** A block's bevel: light on the top/left, dark on the bottom/right. */
	private static void panelFrame(GuiGraphics graphics, Layout layout, int face, int light, int dark) {
		int x0 = layout.x();
		int y0 = layout.y();
		int x1 = x0 + layout.width();
		int y1 = y0 + layout.height();
		graphics.fill(x0, y0, x1, y1, face);
		graphics.fill(x0, y0, x1, y0 + 1, light);
		graphics.fill(x0, y0, x0 + 1, y1, light);
		graphics.fill(x0, y1 - 1, x1, y1, dark);
		graphics.fill(x1 - 1, y0, x1, y1, dark);
	}

	/** One 18x18 slot, bevelled the way the inventory texture is (dark top/left). */
	private static void slotFrame(GuiGraphics graphics, int x, int y) {
		graphics.fill(x, y, x + SLOT, y + SLOT, SLOT_FACE);
		graphics.fill(x, y, x + SLOT, y + 1, SLOT_DARK);
		graphics.fill(x, y, x + 1, y + SLOT, SLOT_DARK);
		graphics.fill(x, y + SLOT - 1, x + SLOT, y + SLOT, SLOT_LIGHT);
		graphics.fill(x + SLOT - 1, y, x + SLOT, y + SLOT, SLOT_LIGHT);
	}

	private static void outline(GuiGraphics graphics, int x, int y, int colour) {
		graphics.fill(x, y, x + SLOT, y + 1, colour);
		graphics.fill(x, y + SLOT - 1, x + SLOT, y + SLOT, colour);
		graphics.fill(x, y + 1, x + 1, y + SLOT - 1, colour);
		graphics.fill(x + SLOT - 1, y + 1, x + SLOT, y + SLOT - 1, colour);
	}

	private static List<Component> tooltip(int index) {
		Entry entry = ENTRIES.get(index);
		List<Component> lines = new ArrayList<>(6);
		if (entry == null) {
			lines.add(Component.translatable("gui.mmocreative.accessory.empty")
					.withStyle(ChatFormatting.GRAY));
		} else {
			lines.add(entry.name());
		}
		if (entry != null && !entry.slot().active()) {
			lines.add(Component.translatable("gui.mmocreative.accessory.inactive")
					.withStyle(ChatFormatting.RED));
		} else if (entry != null) {
			lines.add(Component.translatable("gui.mmocreative.accessory.active")
					.withStyle(ChatFormatting.GREEN));
		} else if (index >= usable) {
			lines.add(Component.translatable("gui.mmocreative.accessory.locked")
					.withStyle(ChatFormatting.DARK_GRAY));
		}
		// 枠番号は「効いている枠: n / m」と並べて初めて意味が出る (何番目までが
		// 効くのかが分かる)。index は 0 始まりなので、人が読む側では 1 始まりにする
		lines.add(Component.translatable("gui.mmocreative.accessory.number", index + 1)
				.append(Component.literal("  "))
				.append(Component.translatable("gui.mmocreative.accessory.slots", usable, slots))
				.withStyle(ChatFormatting.GRAY));
		lines.add(Component.translatable("gui.mmocreative.accessory.hint.move")
				.withStyle(ChatFormatting.DARK_GRAY));
		lines.add(Component.translatable("gui.mmocreative.accessory.hint.gui")
				.withStyle(ChatFormatting.DARK_GRAY));
		return lines;
	}

	// ------------------------------------------------------------ input

	/**
	 * True when the cursor is anywhere on either block (borders included).
	 *
	 * <p><b>The stats block counts too, even though it does nothing.</b> It sits
	 * outside the container rectangle just like the grid, so a click that reaches
	 * vanilla through it is read as "clicked outside" and throws the carried stack
	 * on the ground.
	 */
	private static boolean over(AbstractContainerScreen<?> screen, double mouseX, double mouseY) {
		Layout grid = gridLayout(screen);
		if (inside(grid, mouseX, mouseY)) {
			return true;
		}
		return inside(statsLayout(screen, grid), mouseX, mouseY);
	}

	/** @return true when the click landed on a block and must not reach the screen */
	private static boolean click(AbstractContainerScreen<?> screen, double mouseX, double mouseY, int button) {
		Layout grid = gridLayout(screen);
		if (!inside(grid, mouseX, mouseY)) {
			// The stats block is display-only: swallowed (see over()), never reported.
			return inside(statsLayout(screen, grid), mouseX, mouseY);
		}
		int index = slotAt(grid, mouseX, mouseY);
		if (index < 0) {
			return true; // the panel's border: swallowed, but nothing to report
		}
		if (button == 2) {
			// Middle-click is the way to the plugin's own GUI now that the other
			// buttons move items.
			openAccessoryGui();
		} else if (button == 0 || button == 1) {
			// Only "which slot, which button" goes on the wire. Locked and inactive
			// slots are reported too: what is allowed is the plugin's call, and it
			// answers a refusal with a fresh 0x05 either way.
			int code = button == 1
					? CLICK_RIGHT
					: (Screen.hasShiftDown() ? CLICK_SHIFT_LEFT : CLICK_LEFT);
			SkillKeyClient.sendAccessoryClick(index, code);
			// **これは楽観更新ではない。** 絵は 0x05 が返るまで変えない。鳴らすのは
			// 「押したことは受け付けた」だけで、往復のあいだ無反応に見えるのを消すため
			// (バニラのスロットはカーソルのアイテムが即動くので、ここだけ無音だと固まって見える)
			Minecraft.getInstance().getSoundManager()
					.play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
		}
		// Every button is swallowed, not just the ones we use: a click here would
		// otherwise count as a click outside the container and drop the carried stack.
		return true;
	}

	/**
	 * Hand over to the plugin's own GUI. <b>Close first, then send.</b> Closing the
	 * inventory sends ServerboundContainerClose; doing it after the command would close
	 * the window the command had just opened.
	 */
	private static void openAccessoryGui() {
		Minecraft client = Minecraft.getInstance();
		ClientPacketListener connection = client.getConnection();
		if (connection == null) {
			return;
		}
		client.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
		client.setScreen(null);
		// ClientPacketListener#sendCommand(String) takes the command without the
		// leading slash and builds ServerboundChatCommandPacket itself.
		connection.sendCommand(COMMAND);
	}

	// ------------------------------------------------------------ formatting

	/**
	 * Legacy {@code &}-codes (and {@code §}-codes) to a styled component.
	 *
	 * <p>Unlike the spell wheel, ACCESSORY and STATS send their display text with the
	 * colour codes still in it, and MMOItems names lean on them heavily. Legacy
	 * semantics: a colour code clears the formats that came before it, {@code &r}
	 * clears everything, and a code that is not a code stays as literal text.
	 */
	static Component legacy(String text) {
		MutableComponent result = Component.empty();
		StringBuilder run = new StringBuilder();
		Style style = Style.EMPTY;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			ChatFormatting format = (c == '&' || c == ChatFormatting.PREFIX_CODE) && i + 1 < text.length()
					? ChatFormatting.getByCode(text.charAt(i + 1))
					: null;
			if (format == null) {
				run.append(c);
				continue;
			}
			if (!run.isEmpty()) {
				result.append(Component.literal(run.toString()).withStyle(style));
				run.setLength(0);
			}
			if (format == ChatFormatting.RESET) {
				style = Style.EMPTY;
			} else if (format.isFormat()) {
				style = style.applyFormat(format);
			} else {
				style = Style.EMPTY.withColor(format);
			}
			i++;
		}
		if (!run.isEmpty()) {
			result.append(Component.literal(run.toString()).withStyle(style));
		}
		return result;
	}
}
