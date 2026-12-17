package com.mmocreative.client;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;

import io.netty.buffer.Unpooled;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import net.minecraft.client.Minecraft;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.CustomModelData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.TooltipDisplay;

/**
 * Assembles the split {@code mmocreative:catalog} chunks and turns each entry
 * into a display {@link ItemStack}. See {@code docs/protocol.md} for the exact
 * byte order, which {@link #decodeChunk} mirrors field-for-field.
 */
public final class Catalog {
	private Catalog() {
	}

	private record Entry(String type, String id, String material, String displayName,
			Integer customModelData, String itemModel, List<String> lore,
			String typeName, String typeIcon) {
	}

	/** One MMOItems type = one creative tab. Stacks keep the server-side (tier-sorted) order. */
	public record TypeGroup(String type, String name, String icon, List<ItemStack> stacks) {
	}

	private static final int SCHEMA = 2;

	// Chunk reassembly state (touched only on the client/render thread).
	private static int expectedChunks = -1;
	private static final TreeMap<Integer, List<Entry>> pending = new TreeMap<>();

	// Built display stacks that the creative tab's generator reads from.
	private static volatile List<ItemStack> displayStacks = List.of();
	private static volatile List<TypeGroup> typeGroups = List.of();

	/** Snapshot the creative-tab generator hands to the output (copies made there). */
	public static List<ItemStack> currentStacks() {
		return displayStacks;
	}

	/** Stacks for the i-th type tab (empty when fewer types than pool tabs). */
	public static List<ItemStack> typeStacks(int index) {
		List<TypeGroup> groups = typeGroups;
		return index < groups.size() ? groups.get(index).stacks() : List.of();
	}

	/** Drop everything; called on world (re)join before we say hello. */
	public static synchronized void reset() {
		expectedChunks = -1;
		pending.clear();
		displayStacks = List.of();
		typeGroups = List.of();
		MmoCreativeClient.applyTypeTabs(List.of());
	}

	/**
	 * Handle one received catalog chunk. Runs on the render thread (Fabric play
	 * payload handlers are invoked there), so it is safe to touch client state and
	 * to rebuild the creative tabs directly.
	 */
	public static synchronized void handleChunk(byte[] data, Minecraft client) {
		FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
		int schema = buf.readVarInt();
		if (schema != SCHEMA) {
			// Unknown schema: ignore rather than guess. Keep whatever tab we had.
			return;
		}
		int chunkIndex = buf.readVarInt();
		int chunkCount = buf.readVarInt();
		int entryCount = buf.readVarInt();

		// A fresh chunkCount (or the first chunk) starts a new catalog.
		if (expectedChunks != chunkCount) {
			expectedChunks = chunkCount;
			pending.clear();
		}

		List<Entry> entries = new ArrayList<>(entryCount);
		for (int i = 0; i < entryCount; i++) {
			entries.add(decodeChunk(buf));
		}
		pending.put(chunkIndex, entries);

		if (expectedChunks > 0 && pending.size() >= expectedChunks) {
			assembleAndPublish(client);
		}
	}

	/** Reads one catalog entry from the buffer in the protocol's field order. */
	private static Entry decodeChunk(FriendlyByteBuf buf) {
		String type = buf.readUtf();
		String id = buf.readUtf();
		String material = buf.readUtf();
		String displayName = buf.readUtf();
		int flags = buf.readVarInt();
		Integer customModelData = (flags & 0x1) != 0 ? buf.readVarInt() : null;
		String itemModel = (flags & 0x2) != 0 ? buf.readUtf() : null;
		int loreCount = buf.readVarInt();
		List<String> lore = new ArrayList<>(loreCount);
		for (int i = 0; i < loreCount; i++) {
			lore.add(buf.readUtf());
		}
		String typeName = buf.readUtf();
		String typeIcon = buf.readUtf();
		return new Entry(type, id, material, displayName, customModelData, itemModel, lore,
				typeName, typeIcon);
	}

	private static void assembleAndPublish(Minecraft client) {
		HolderLookup.Provider provider =
				client.getConnection() != null ? client.getConnection().registryAccess() : null;

		List<Entry> all = new ArrayList<>();
		for (List<Entry> chunk : pending.values()) {
			all.addAll(chunk);
		}

		List<ItemStack> stacks = new ArrayList<>(all.size());
		// Group by type in order of first appearance (server sends type-major, tier-sorted).
		Map<String, List<ItemStack>> byType = new LinkedHashMap<>();
		Map<String, Entry> firstOfType = new LinkedHashMap<>();
		for (Entry e : all) {
			ItemStack stack = buildStack(e, provider);
			stacks.add(stack);
			byType.computeIfAbsent(e.type(), t -> new ArrayList<>()).add(stack);
			firstOfType.putIfAbsent(e.type(), e);
		}
		List<TypeGroup> groups = new ArrayList<>(byType.size());
		for (Map.Entry<String, List<ItemStack>> g : byType.entrySet()) {
			Entry first = firstOfType.get(g.getKey());
			groups.add(new TypeGroup(g.getKey(), first.typeName(), first.typeIcon(), List.copyOf(g.getValue())));
		}
		displayStacks = List.copyOf(stacks);
		typeGroups = List.copyOf(groups);
		MmoCreativeClient.applyTypeTabs(groups);

		// Reset reassembly state so a later refresh starts clean.
		expectedChunks = -1;
		pending.clear();

		rebuildCreativeTabs(client);
	}

	private static ItemStack buildStack(Entry e, HolderLookup.Provider provider) {
		ItemStack stack = new ItemStack(resolveItem(e.material()));

		stack.set(DataComponents.CUSTOM_NAME, toComponent(e.displayName(), provider));

		if (!e.lore().isEmpty()) {
			List<Component> lines = new ArrayList<>(e.lore().size());
			for (String line : e.lore()) {
				lines.add(toComponent(line, provider));
			}
			stack.set(DataComponents.LORE, new ItemLore(lines));
		}

		if (e.customModelData() != null) {
			setLegacyCustomModelData(stack, e.customModelData());
		}

		if (e.itemModel() != null) {
			ResourceLocation model = ResourceLocation.tryParse(e.itemModel());
			if (model != null) {
				stack.set(DataComponents.ITEM_MODEL, model);
			}
		}

		// The preview is a plain vanilla item underneath; hide its base attribute
		// lines ("When in main hand: ...") so the tooltip matches the real MMOItem.
		stack.set(DataComponents.TOOLTIP_DISPLAY, new TooltipDisplay(false,
				new LinkedHashSet<>(List.of(DataComponents.ATTRIBUTE_MODIFIERS))));

		// Server-side replacement marker: custom_data -> { mmocreative: { type, id } }.
		CompoundTag marker = new CompoundTag();
		CompoundTag inner = new CompoundTag();
		inner.putString("type", e.type());
		inner.putString("id", e.id());
		marker.put("mmocreative", inner);
		stack.set(DataComponents.CUSTOM_DATA, CustomData.of(marker));

		return stack;
	}

	/** Vanilla item for the icon; unknown ids fall back to a barrier. */
	private static Item resolveItem(String material) {
		Item item = lookupItem(material);
		return item == null ? Items.BARRIER : item;
	}

	/**
	 * Vanilla item for a material name, or {@code null} when this client does not have
	 * one. <b>Shared by every channel that names an item</b>: the catalog sends item ids
	 * ({@code minecraft:diamond_sword}), while {@code mcrpg:keys} sends Bukkit
	 * {@code Material} names ({@code BLAZE_POWDER}) for both the spell wheel and the
	 * accessory slots. Lower-cased and given the default namespace, the two forms are
	 * the same thing, so one lookup covers all three callers.
	 *
	 * <p>Never throws: the server may perfectly well name an item that this client does
	 * not have (a modded one, or one from a newer version). Callers decide what to draw
	 * instead.
	 */
	public static Item lookupItem(String material) {
		if (material == null || material.isEmpty()) {
			return null;
		}
		String path = material.toLowerCase(Locale.ROOT);
		ResourceLocation id = ResourceLocation.tryParse(path.indexOf(':') >= 0 ? path : "minecraft:" + path);
		if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) {
			return null;
		}
		return BuiltInRegistries.ITEM.getValue(id);
	}

	/**
	 * Put a single legacy {@code CustomModelData} number on a stack. Since 1.21.4 the
	 * component is {@code (floats, flags, strings, colors)} and the old integer lives in
	 * the floats list; every caller has to agree on that, so there is one copy of it.
	 *
	 * <p>Always sets. "Absent" is spelled differently on each channel (the catalog has a
	 * flag bit, the accessory slots use {@code 0}), so that call is the caller's.
	 */
	public static void setLegacyCustomModelData(ItemStack stack, int value) {
		stack.set(DataComponents.CUSTOM_MODEL_DATA, new CustomModelData(
				List.of((float) value), List.of(), List.of(), List.of()));
	}

	/**
	 * The catalog carries display names/lore as JSON text or plain text. Try JSON
	 * when it looks like JSON; otherwise (and on any parse failure) treat it as a
	 * literal string.
	 */
	private static Component toComponent(String text, HolderLookup.Provider provider) {
		if (provider != null && text != null && !text.isEmpty()) {
			char c = text.charAt(0);
			if (c == '{' || c == '[' || c == '"') {
				try {
					RegistryOps<com.google.gson.JsonElement> ops =
							RegistryOps.create(JsonOps.INSTANCE, provider);
					Component parsed = ComponentSerialization.CODEC
							.parse(ops, JsonParser.parseString(text))
							.result()
							.orElse(null);
					if (parsed != null) {
						return parsed;
					}
				} catch (RuntimeException ignored) {
					// fall through to literal
				}
			}
		}
		return Component.literal(text == null ? "" : text);
	}

	/**
	 * Force the creative inventory to rebuild every tab's contents, which re-runs
	 * our display generator with the freshly built stacks. This is the Mojang-named
	 * equivalent of Yarn's {@code ItemGroups.updateDisplayContext}.
	 */
	private static void rebuildCreativeTabs(Minecraft client) {
		if (client.getConnection() == null) {
			return;
		}
		client.execute(() -> {
			if (client.getConnection() == null) {
				return;
			}
			CreativeModeTab.ItemDisplayParameters params = new CreativeModeTab.ItemDisplayParameters(
					client.getConnection().enabledFeatures(),
					client.options.operatorItemsTab().get(),
					client.getConnection().registryAccess());
			// tryRebuildTabContents はパラメータが前回と同じなら何もしない
			// (features / OP タブ / registryAccess の同一性で判定)。クリエイティブ画面を
			// 一度でも開いた後にカタログが届くと再構築されず、空のままタブが隠れる。
			// 自分のタブだけは無条件に組み直す。空のタブは shouldDisplay() が false に
			// なって表示されないので、中身が入って初めてタブが現れる。
			CreativeModeTabs.tryRebuildTabContents(
					params.enabledFeatures(), params.hasPermissions(), params.holders());
			for (ResourceKey<CreativeModeTab> key : MmoCreativeClient.allTabKeys()) {
				CreativeModeTab tab = BuiltInRegistries.CREATIVE_MODE_TAB.getValue(key);
				if (tab != null) {
					tab.buildContents(params);
				}
			}
			MmoCreativeClient.pinToFirstPage(client);
		});
	}
}
