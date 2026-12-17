package com.mmocreative.client.mixin;

import net.minecraft.client.gui.screens.inventory.AbstractRecipeBookScreen;
import net.minecraft.client.gui.screens.recipebook.RecipeBookComponent;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Read-only access to the recipe book widget of an inventory-style screen.
 *
 * <p>The accessory panel sits on the <b>left</b> of the inventory, which is the side
 * the recipe book takes when it is open: {@code RecipeBookComponent#updateScreenPosition}
 * pushes {@code leftPos} right by 77px and fills the gap with its own 147px-wide page.
 * Placing the panel from {@code leftPos} alone would drop it on top of that page --
 * and because the panel eats every click in its rectangle, the recipes and the search
 * box underneath would go dead.
 *
 * <p><b>{@code isVisible()} is asked rather than derived from {@code leftPos}.</b>
 * Comparing {@code leftPos} against the centred position does detect the usual case,
 * but not the narrow-window one: below 379px the book renders as an overlay and
 * {@code leftPos} stays centred, so a derived test would say "closed" while the book
 * covers the screen.
 *
 * <p>{@code recipeBookComponent} is private in {@code AbstractRecipeBookScreen} and
 * there is no getter (the {@code RecipeUpdateListener} interface only carries
 * {@code recipesUpdated} / {@code fillGhostRecipe}), hence the accessor.
 */
@Mixin(AbstractRecipeBookScreen.class)
public interface AbstractRecipeBookScreenAccessor {
	@Accessor("recipeBookComponent")
	RecipeBookComponent<?> getRecipeBookComponent();
}
