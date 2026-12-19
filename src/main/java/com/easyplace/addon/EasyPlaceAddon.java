package com.easyplace.addon;

import com.easyplace.addon.modules.EasyPlace;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.minecraft.item.Items;

public class EasyPlaceAddon extends MeteorAddon {
    public static final Category CATEGORY = new Category("EasyPlace", Items.GRASS_BLOCK.getDefaultStack());

    @Override
    public void onInitialize() {
        Modules.get().add(new EasyPlace());
    }

    @Override
    public void onRegisterCategories() {
        Modules.registerCategory(CATEGORY);
    }

    @Override
    public String getPackage() {
        return "com.easyplace.addon";
    }
}
