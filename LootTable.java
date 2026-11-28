package com.legacycraft.battle;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.potion.PotionType;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.logging.Logger;

/**
 * Loads loot.yml and fills chests the way Legacy Battle does: roll one kit from the first pool, then keep adding
 * stacks from the second pool until a cumulative "kpScore" budget is reached (20 outer/center, 18 special chests;
 * special chests must not exceed their budget).
 */
public final class LootTable {

    public enum Mode { NORMAL, NO_ARMOR, HIGH_POWER, DECAYED, FOOD_CENTRAL }

    public record Entry(ItemStack item, int score) { }

    private static final class Pools {
        final List<Entry> outerWeapons = new ArrayList<>();
        final List<Entry> outerExtras = new ArrayList<>();
        final List<Entry> specialWeapons = new ArrayList<>();
        final List<Entry> specialArmor = new ArrayList<>();
        final List<Entry> specialExtras = new ArrayList<>();
        final List<Entry> centerRefill = new ArrayList<>();
        final List<Entry> centerFood = new ArrayList<>();
        final List<List<Entry>> centerKits = new ArrayList<>();
        int centerFoodPick = 0;
        int bowArrows = 5;
        int outerBudget = 20;
        int specialBudget = 18;
        int centerBudget = 20;
    }

    private final EnumMap<Mode, Pools> pools = new EnumMap<>(Mode.class);
    private final List<ItemStack> fixedChest = new ArrayList<>();
    private final Random rnd = new Random();

    public LootTable(YamlConfiguration yaml, Logger log) {
        for (Mode mode : Mode.values()) {
            ConfigurationSection s = yaml.getConfigurationSection(mode.name());
            Pools p = new Pools();
            if (s == null) {
                log.warning("loot.yml has no section for " + mode.name());
            } else {
                p.bowArrows = s.getInt("bow-arrows", 5);
                p.centerFoodPick = s.getInt("center-food-pick", 0);
                p.outerBudget = s.getInt("outer-budget", 20);
                p.specialBudget = s.getInt("special-budget", 18);
                p.centerBudget = s.getInt("center-budget", 20);
                read(s, "outer-weapons", p.outerWeapons, s.getInt("outer-weapon-score", 10), log);
                read(s, "outer-extras", p.outerExtras, s.getInt("outer-extra-score", 5), log);
                read(s, "special-weapons", p.specialWeapons, s.getInt("special-weapon-score", 8), log);
                read(s, "special-armor", p.specialArmor, s.getInt("special-armor-score", 6), log);
                read(s, "special-extras", p.specialExtras, s.getInt("special-extra-score", 3), log);
                read(s, "center-refill", p.centerRefill, 0, log);
                read(s, "center-food", p.centerFood, s.getInt("center-food-score", 3), log);
                int kitItemScore = s.getInt("center-kit-item-score", 4);
                List<?> kits = s.getList("center-kits");
                if (kits != null) {
                    for (Object o : kits) {
                        if (o instanceof List<?> l) {
                            List<Entry> kit = new ArrayList<>();
                            for (Object x : l) {
                                Entry e = parse(String.valueOf(x), kitItemScore, log);
                                if (e != null) kit.add(e);
                            }
                            if (!kit.isEmpty()) p.centerKits.add(kit);
                        }
                    }
                }
            }
            pools.put(mode, p);
        }
        List<Entry> tmp = new ArrayList<>();
        for (String spec : yaml.getStringList("FIXED_HALLOWEEN")) {
            Entry e = parse(spec, 0, log);
            if (e != null) tmp.add(e);
        }
        for (Entry e : tmp) fixedChest.add(e.item());
    }

    private static void read(ConfigurationSection s, String key, List<Entry> out, int defaultScore, Logger log) {
        for (String spec : s.getStringList(key)) {
            Entry e = parse(spec, defaultScore, log);
            if (e != null) out.add(e);
        }
    }

    /** MATERIAL[*amount] [enchant:level] [potion:type] [dur:remaining] [score:n] */
    static Entry parse(String spec, int defaultScore, Logger log) {
        try {
            String[] t = spec.trim().split("\\s+");
            String head = t[0];
            int amount = 1;
            int star = head.indexOf('*');
            if (star >= 0) {
                amount = Integer.parseInt(head.substring(star + 1));
                head = head.substring(0, star);
            }
            Material m = Material.valueOf(head.toUpperCase(Locale.ROOT));
            ItemStack it = new ItemStack(m, amount);
            ItemMeta meta = it.getItemMeta();
            int dur = -1;
            int score = defaultScore;
            for (int i = 1; i < t.length; i++) {
                String[] kv = t[i].split(":", 2);
                String k = kv[0].toLowerCase(Locale.ROOT);
                String v = kv[1];
                switch (k) {
                    case "potion" -> {
                        PotionType pt = Registry.POTION.get(NamespacedKey.minecraft(v.toLowerCase(Locale.ROOT)));
                        if (pt == null) throw new IllegalArgumentException("unknown potion '" + v + "'");
                        if (!(meta instanceof PotionMeta pm)) throw new IllegalArgumentException(m + " cannot hold a potion type");
                        pm.setBasePotionType(pt);
                    }
                    case "dur" -> dur = Integer.parseInt(v);
                    case "score" -> score = Integer.parseInt(v);
                    default -> {
                        Enchantment en = Registry.ENCHANTMENT.get(NamespacedKey.minecraft(k));
                        if (en == null) throw new IllegalArgumentException("unknown enchantment '" + k + "'");
                        meta.addEnchant(en, Integer.parseInt(v), true);
                    }
                }
            }
            if (dur >= 0 && meta instanceof Damageable d) {
                d.setDamage(Math.max(0, m.getMaxDurability() - dur));
            }
            it.setItemMeta(meta);
            return new Entry(it, score);
        } catch (Exception ex) {
            log.warning("loot.yml: could not parse '" + spec + "': " + ex.getMessage());
            return null;
        }
    }

    // ----- filling -----

    /** Regular chest: one weapon kit, then extra stacks until the budget (default 20) is reached. */
    public void fillOuter(Inventory inv, Mode mode) {
        Pools p = pools.get(mode);
        int total = 0;
        Entry kit = pick(p.outerWeapons);
        if (kit != null) {
            place(inv, kit.item().clone());
            total += kit.score();
            addArrowsIfBow(inv, p, kit);
        }
        addUntil(inv, p.outerExtras, total, p.outerBudget, false);
    }

    /** Special (high value) chest: weapon + armor kit, then stacks up to the budget (default 18) without exceeding it. */
    public void fillSpecial(Inventory inv, Mode mode) {
        Pools p = pools.get(mode);
        int total = 0;
        Entry w = pick(p.specialWeapons);
        if (w != null) {
            place(inv, w.item().clone());
            total += w.score();
            addArrowsIfBow(inv, p, w);
        }
        Entry a = pick(p.specialArmor);
        if (a != null) {
            place(inv, a.item().clone());
            total += a.score();
        }
        addUntil(inv, p.specialExtras, total, p.specialBudget, true);
    }

    /** Center chest at round start: one saved kit, then food stacks until the budget (default 20). Always has food. */
    public void fillCenterStart(Inventory inv, Mode mode) {
        Pools p = pools.get(mode);
        int total = 0;
        if (!p.centerKits.isEmpty()) {
            for (Entry e : p.centerKits.get(rnd.nextInt(p.centerKits.size()))) {
                place(inv, e.item().clone());
                total += e.score();
            }
        }
        if (p.centerFood.isEmpty()) return;
        if (p.centerFoodPick > 0) {
            for (int i = 0; i < p.centerFoodPick; i++) place(inv, pick(p.centerFood).item().clone());
            return;
        }
        int guard = 0;
        do {
            Entry f = pick(p.centerFood);
            if (!place(inv, f.item().clone())) break;
            total += Math.max(1, f.score());
        } while (total < p.centerBudget && guard++ < 30);
    }

    /** Center chest restock: three rolls from the refill pool. */
    public void refillCenter(Inventory inv, Mode mode) {
        Pools p = pools.get(mode);
        for (int i = 0; i < 3; i++) {
            Entry e = pick(p.centerRefill);
            if (e != null) place(inv, e.item().clone());
        }
    }

    /** The Halloween map's fixed chest (same contents regardless of mode). */
    public void fillFixed(Inventory inv) {
        for (ItemStack it : fixedChest) place(inv, it.clone());
    }

    private void addArrowsIfBow(Inventory inv, Pools p, Entry e) {
        if (e.item().getType() == Material.BOW && p.bowArrows > 0) {
            place(inv, new ItemStack(Material.ARROW, p.bowArrows));
        }
    }

    private void addUntil(Inventory inv, List<Entry> pool, int total, int budget, boolean noExceed) {
        int guard = 0;
        while (total < budget && !pool.isEmpty() && guard++ < 50) {
            Entry e;
            if (noExceed) {
                final int t = total;
                List<Entry> fits = new ArrayList<>();
                for (Entry x : pool) if (t + x.score() <= budget) fits.add(x);
                if (fits.isEmpty()) break;
                e = fits.get(rnd.nextInt(fits.size()));
            } else {
                e = pick(pool);
            }
            if (!place(inv, e.item().clone())) break;
            total += Math.max(1, e.score());
        }
    }

    private Entry pick(List<Entry> list) {
        if (list.isEmpty()) return null;
        return list.get(rnd.nextInt(list.size()));
    }

    private boolean place(Inventory inv, ItemStack it) {
        if (it == null) return false;
        List<Integer> empty = new ArrayList<>();
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack cur = inv.getItem(i);
            if (cur == null || cur.getType() == Material.AIR) empty.add(i);
        }
        if (empty.isEmpty()) return false;
        inv.setItem(empty.get(rnd.nextInt(empty.size())), it);
        return true;
    }
}
