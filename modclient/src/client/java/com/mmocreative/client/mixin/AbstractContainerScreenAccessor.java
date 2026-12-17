package com.mmocreative.client.mixin;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Read-only access to where a container screen decided to put itself.
 *
 * <p>{@code leftPos} / {@code topPos} / {@code imageWidth} / {@code imageHeight} are
 * {@code protected}, and there is no Fabric API equivalent, so the accessory panel
 * cannot place itself next to the inventory without this.
 *
 * <p><b>Recomputing the position instead ({@code (width - imageWidth) / 2}) is wrong.</b>
 * {@code AbstractRecipeBookScreen#init} shifts {@code leftPos} to the right while the
 * recipe book is open, so a panel placed from the centred formula would sit on top of
 * the inventory whenever the book is out.
 *
 * <p>Mixins in this mod are accessors only, this one and
 * {@link AbstractRecipeBookScreenAccessor}: everything else rides Fabric API events.
 */
@Mixin(AbstractContainerScreen.class)
public interface AbstractContainerScreenAccessor {
	@Accessor("leftPos")
	int getLeftPos();

	@Accessor("topPos")
	int getTopPos();

	@Accessor("imageWidth")
	int getImageWidth();

	@Accessor("imageHeight")
	int getImageHeight();
}
