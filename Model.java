package dev.sundtree;

import org.bukkit.NamespacedKey;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/** Кастомные модели из ресурспака (namespace "sundtree"). */
public enum Model {
    GRINCH("grinch", 1.9),
    SNOWMAN("snowman", 1.7),
    ANGRY("snowman_angry", 1.8),
    TREE("tree", 4.0);

    public final String key;
    /** Масштаб из display.head в модели - нужен, чтобы посчитать высоту подвеса ArmorStand. */
    public final double headScale;

    Model(String key, double headScale) {
        this.key = key;
        this.headScale = headScale;
    }

    /** Смещение ArmorStand по Y, чтобы низ модели стоял на земле (подстраивается командой /sundtree modely). */
    public double defaultOffset() {
        return 0.3125 * headScale - 1.75;
    }

    public ItemStack item() {
        ItemStack it = new ItemStack(Material.PAPER);
        ItemMeta meta = it.getItemMeta();
        meta.setItemModel(new NamespacedKey("sundtree", key));
        it.setItemMeta(meta);
        return it;
    }

    public static Model byName(String s) {
        if (s == null) return null;
        switch (s.toLowerCase()) {
            case "grinch": case "grinch1": return GRINCH;
            case "snowman": case "helper": return SNOWMAN;
            case "angry": case "snowman_angry": case "evil": return ANGRY;
            case "tree": case "elka": return TREE;
            default: return null;
        }
    }
}
