package com.mmocreative.client;

import com.mojang.blaze3d.platform.InputConstants;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.itemgroup.v1.FabricItemGroup;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.impl.itemgroup.FabricItemGroupImpl;
import net.fabricmc.fabric.mixin.itemgroup.ItemGroupAccessor;

import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MmoCreativeClient implements ClientModInitializer {
	public static final String MOD_ID = "mmocreative";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static final int PROTOCOL_VERSION = 1;

	public static final ResourceKey<CreativeModeTab> TAB_KEY = ResourceKey.create(
			Registries.CREATIVE_MODE_TAB,
			ResourceLocation.fromNamespaceAndPath(MOD_ID, "items"));

	/**
	 * Creative tabs must be registered before the registry freezes, but the set of
	 * MMOItems types only becomes known once the server sends the catalog. So we
	 * register a fixed pool of "type tabs" up front and assign types to them at
	 * runtime. Unassigned tabs stay empty and vanilla hides empty tabs.
	 * Fabric orders modded tabs by registry key, so "items" (all) comes first, then
	 * type_00, type_01, ... in the order the server lists the types.
	 */
	private static final int TYPE_TAB_POOL = 40;
	private static final List<ResourceKey<CreativeModeTab>> TYPE_TAB_KEYS = new ArrayList<>();
	private static final List<MutableComponent> TYPE_TAB_TITLES = new ArrayList<>();
	private static final List<ItemStack> TYPE_TAB_ICONS = new ArrayList<>();

	@Override
	public void onInitializeClient() {
		registerPayloads();
		registerCreativeTab();
		registerTypeTabs();
		registerReceivers();
		registerHelloOnJoin();
		registerRefreshKey();
		registerFirstPagePin();
		// SRPG skill keys (channel mcrpg:keys). Independent of the creative tab:
		// harmless when that plugin is not present.
		SkillKeyClient.register();

		LOGGER.info("mmocreative client initialised");
	}

	/**
	 * Fabric API puts every modded tab on page 2+ (ItemGroupsMixin.paginateGroups,
	 * injected at the tail of CreativeModeTabs.buildAllTabContents, re-run on every
	 * full rebuild). The only free slot on page 1 is the Operator Items tab slot
	 * (BOTTOM, column 5), which vanilla hides unless the option is on AND the player
	 * has permission. Borrow that slot whenever the OP tab is hidden.
	 *
	 * Uses Fabric internals (FabricItemGroupImpl / ItemGroupAccessor); a Fabric API
	 * update may break this, in which case the tab just falls back to page 2.
	 */
	public static void pinToFirstPage(Minecraft client) {
		CreativeModeTab tab = BuiltInRegistries.CREATIVE_MODE_TAB.getValue(TAB_KEY);
		CreativeModeTab op = BuiltInRegistries.CREATIVE_MODE_TAB.getValue(CreativeModeTabs.OP_BLOCKS);
		if (tab == null || op == null || op.shouldDisplay()) {
			return; // OP tab owns the slot; leave ours wherever Fabric put it
		}
		((FabricItemGroupImpl) tab).fabric_setPage(0);
		((ItemGroupAccessor) tab).setRow(op.row());
		((ItemGroupAccessor) tab).setColumn(op.column());
	}

	private void registerFirstPagePin() {
		// The creative screen's init() may trigger a full rebuild (e.g. the OP-tab
		// option flipped), which resets our page. Re-pin right after init, before
		// the first render reads row/column/page.
		ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
			if (screen instanceof CreativeModeInventoryScreen) {
				pinToFirstPage(client);
			}
		});
	}

	private void registerPayloads() {
		// Catalog is server -> client; hello/refresh are client -> server.
		// play{S2C,C2S} registries are over RegistryFriendlyByteBuf, and our
		// StreamCodec<FriendlyByteBuf, ...> is accepted via the "? super B" bound.
		PayloadTypeRegistry.playS2C().register(
				MmoCreativePayloads.Catalog.TYPE, MmoCreativePayloads.Catalog.CODEC);
		PayloadTypeRegistry.playC2S().register(
				MmoCreativePayloads.Hello.TYPE, MmoCreativePayloads.Hello.CODEC);
		PayloadTypeRegistry.playC2S().register(
				MmoCreativePayloads.Refresh.TYPE, MmoCreativePayloads.Refresh.CODEC);
	}

	private void registerCreativeTab() {
		CreativeModeTab tab = FabricItemGroup.builder()
				.title(Component.literal("MMOItems"))
				.icon(() -> new ItemStack(Items.DIAMOND_SWORD))
				.displayItems((params, output) -> {
					// Empty until a catalog arrives; refilled on rebuild.
					for (ItemStack stack : Catalog.currentStacks()) {
						output.accept(stack.copy());
					}
				})
				.build();
		Registry.register(BuiltInRegistries.CREATIVE_MODE_TAB, TAB_KEY, tab);
	}

	private void registerTypeTabs() {
		for (int i = 0; i < TYPE_TAB_POOL; i++) {
			final int index = i;
			// Title: a mutable empty component whose siblings we swap later
			// (CreativeModeTab.displayName is final, but the sibling list of a
			// MutableComponent is not). Icon: one ItemStack whose item_model we swap
			// later (CreativeModeTab caches the first icon the supplier returns).
			MutableComponent title = Component.empty();
			ItemStack icon = new ItemStack(Items.PAPER);
			ResourceKey<CreativeModeTab> key = ResourceKey.create(
					Registries.CREATIVE_MODE_TAB,
					ResourceLocation.fromNamespaceAndPath(MOD_ID, String.format("type_%02d", i)));
			CreativeModeTab tab = FabricItemGroup.builder()
					.title(title)
					.icon(() -> icon)
					.displayItems((params, output) -> {
						for (ItemStack stack : Catalog.typeStacks(index)) {
							output.accept(stack.copy());
						}
					})
					.build();
			Registry.register(BuiltInRegistries.CREATIVE_MODE_TAB, key, tab);
			TYPE_TAB_KEYS.add(key);
			TYPE_TAB_TITLES.add(title);
			TYPE_TAB_ICONS.add(icon);
		}
	}

	/** Every tab we own: the all-items tab followed by the type-tab pool. */
	public static List<ResourceKey<CreativeModeTab>> allTabKeys() {
		List<ResourceKey<CreativeModeTab>> keys = new ArrayList<>(TYPE_TAB_KEYS.size() + 1);
		keys.add(TAB_KEY);
		keys.addAll(TYPE_TAB_KEYS);
		return keys;
	}

	/** Assign the received types to the pool tabs (title + icon). Extra types are dropped. */
	public static void applyTypeTabs(List<Catalog.TypeGroup> groups) {
		for (int i = 0; i < TYPE_TAB_POOL; i++) {
			MutableComponent title = TYPE_TAB_TITLES.get(i);
			ItemStack icon = TYPE_TAB_ICONS.get(i);
			title.getSiblings().clear();
			if (i < groups.size()) {
				Catalog.TypeGroup group = groups.get(i);
				title.append(Component.literal(group.name()));
				ResourceLocation model = ResourceLocation.tryParse(group.icon());
				if (model != null && BuiltInRegistries.ITEM.containsKey(model)) {
					icon.set(DataComponents.ITEM_MODEL, model);
				} else {
					icon.remove(DataComponents.ITEM_MODEL);
				}
			} else {
				icon.remove(DataComponents.ITEM_MODEL);
			}
		}
		if (groups.size() > TYPE_TAB_POOL) {
			LOGGER.warn("{} item types but only {} type tabs; the rest are only in the all-items tab",
					groups.size(), TYPE_TAB_POOL);
		}
	}

	private void registerReceivers() {
		ClientPlayNetworking.registerGlobalReceiver(
				MmoCreativePayloads.Catalog.TYPE,
				(payload, context) -> Catalog.handleChunk(payload.data(), context.client()));
	}

	private void registerHelloOnJoin() {
		ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
			Catalog.reset();
			// Announce presence so the plugin knows to send the catalog.
			ClientPlayNetworking.send(new MmoCreativePayloads.Hello(PROTOCOL_VERSION));
		});
	}

	private void registerRefreshKey() {
		// Unbound by default; users may bind it in Controls. Also acts as the
		// "manual re-fetch" trigger required by the protocol.
		KeyMapping refreshKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.mmocreative.refresh",
				InputConstants.Type.KEYSYM,
				InputConstants.UNKNOWN.getValue(),
				"key.categories.mmocreative"));

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			boolean pressed = false;
			// Drain the queue whether or not we can send, so presses made on a server
			// without the plugin do not all fire on the next one that has it.
			while (refreshKey.consumeClick()) {
				pressed = true;
			}
			if (!pressed || client.player == null) {
				return;
			}
			// The refetch is silent and takes a moment, so a press used to look like a
			// dead key either way -- whether it worked or the server had no plugin.
			if (ClientPlayNetworking.canSend(MmoCreativePayloads.Refresh.TYPE)) {
				ClientPlayNetworking.send(new MmoCreativePayloads.Refresh());
				Feedback.actionBar(Component.translatable("msg.mmocreative.catalog.refresh")
						.withStyle(ChatFormatting.GRAY));
			} else {
				Feedback.actionBar(Component.translatable("msg.mmocreative.catalog.unavailable")
						.withStyle(ChatFormatting.GRAY));
			}
		});
	}
}
