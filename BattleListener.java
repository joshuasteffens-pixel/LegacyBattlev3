package com.legacycraft.battle;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.Statistic;
import org.bukkit.block.Block;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityRegainHealthEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerStatisticIncrementEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Locale;
import java.util.UUID;

public final class BattleListener implements Listener {

    private final BattlePlugin plugin;
    /** Console-style sword blocking: right-click with a sword = half damage from the front, for a few ticks. */
    private final HashMap<UUID, Long> blocking = new HashMap<>();

    public BattleListener(BattlePlugin plugin) {
        this.plugin = plugin;
    }

    // ---------- joining / leaving the server ----------

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        BattlePlugin.setAttackSpeed(p, 4.0); // undo console-PvP attack speed if they quit mid-round
        // Anyone who logs back in inside an arena world (crash / quit mid-round) goes back to the hub.
        if (plugin.arenaOf(p) == null && plugin.arenaByWorld(p.getWorld().getName()) != null
                && !p.hasPermission("battle.admin")) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                BattlePlugin.resetPlayer(p, plugin.hubGameMode());
                p.teleport(plugin.hubSpawn());
            });
        }
        Bukkit.getScheduler().runTask(plugin, plugin::refreshVisibility);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Arena a = plugin.arenaOf(e.getPlayer());
        if (a != null) a.leave(e.getPlayer(), false);
    }

    // ---------- movement: pedestal freeze, boundaries, spectators ----------

    private static void snapBack(PlayerMoveEvent e) {
        Location n = e.getFrom().clone();
        n.setYaw(e.getTo().getYaw());
        n.setPitch(e.getTo().getPitch());
        e.setTo(n);
    }

    @EventHandler(ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        Arena a = plugin.arenaOf(p);
        if (a == null) return;
        Location f = e.getFrom();
        Location t = e.getTo();
        if (t == null) return;
        if (a.state() == Arena.State.STARTING && a.isAlive(p)) {
            if (f.getX() != t.getX() || f.getZ() != t.getZ() || t.getY() > f.getY()) snapBack(e);
            return;
        }
        if (f.getX() == t.getX() && f.getY() == t.getY() && f.getZ() == t.getZ()) return;
        if (a.isAlive(p) && a.inRound()) {
            if (!a.inBounds(t) && a.inBounds(f)) snapBack(e); // map boundary (invisible wall)
            return;
        }
        if (!a.isAlive(p) && a.spectatorsActive() && p.getGameMode() == GameMode.SPECTATOR
                && plugin.getConfig().getBoolean("spectator-solid-blocks", true)) {
            boolean intoWall = a.blocksSpectator(t) && !a.blocksSpectator(f);
            boolean outOfBounds = !a.inBounds(t) && a.inBounds(f);
            if (intoWall || outOfBounds) snapBack(e);
        }
    }

    @EventHandler
    public void onStat(PlayerStatisticIncrementEvent e) {
        if (e.getStatistic() != Statistic.JUMP) return;
        Arena a = plugin.arenaOf(e.getPlayer());
        if (a != null) a.onJump(e.getPlayer());
    }

    // ---------- damage / elimination ----------

    private static Player resolveAttacker(Entity d) {
        if (d instanceof Player p) return p;
        if (d instanceof Projectile pr && pr.getShooter() instanceof Player p) return p;
        if (d instanceof TNTPrimed t && t.getSource() instanceof Player p) return p;
        if (d instanceof AreaEffectCloud c && c.getSource() instanceof Player p) return p;
        return null;
    }

    private boolean isBlocking(Player p) {
        Long until = blocking.get(p.getUniqueId());
        return until != null && until >= System.currentTimeMillis()
                && p.getInventory().getItemInMainHand().getType().name().endsWith("_SWORD");
    }

    private static boolean holdsTotem(Player p) {
        return p.getInventory().getItemInMainHand().getType() == Material.TOTEM_OF_UNDYING
                || p.getInventory().getItemInOffHand().getType() == Material.TOTEM_OF_UNDYING;
    }

    /** Stand-in for the console red crosshair outline: an arrow showing where the hit came from. */
    private static void indicate(Player victim, Location from) {
        double dx = from.getX() - victim.getX();
        double dz = from.getZ() - victim.getZ();
        if (dx == 0 && dz == 0) return;
        double toAttacker = Math.toDegrees(Math.atan2(-dx, dz));
        double rel = ((toAttacker - victim.getLocation().getYaw()) % 360 + 540) % 360 - 180; // 0 = in front, + = right
        String arrow;
        if (rel >= -22.5 && rel < 22.5) arrow = "\u2191";
        else if (rel >= 22.5 && rel < 67.5) arrow = "\u2197";
        else if (rel >= 67.5 && rel < 112.5) arrow = "\u2192";
        else if (rel >= 112.5 && rel < 157.5) arrow = "\u2198";
        else if (rel >= -67.5 && rel < -22.5) arrow = "\u2196";
        else if (rel >= -112.5 && rel < -67.5) arrow = "\u2190";
        else if (rel >= -157.5 && rel < -112.5) arrow = "\u2199";
        else arrow = "\u2193";
        victim.sendActionBar(BattlePlugin.c("&c&l" + arrow + "  " + arrow + "  " + arrow));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Arena a = plugin.arenaOf(p);
        if (a == null) return;
        if (!a.inRound() || !a.isAlive(p)) {
            e.setCancelled(true);
            return;
        }
        if (e.getCause() == EntityDamageEvent.DamageCause.STARVATION) { // Battle has its own starvation (Arena#hungerTick)
            e.setCancelled(true);
            return;
        }
        Player attacker = null;
        boolean ranged = false;
        Location source = null;
        if (e instanceof EntityDamageByEntityEvent ee) {
            attacker = resolveAttacker(ee.getDamager());
            ranged = ee.getDamager() instanceof AbstractArrow;
            source = ee.getDamager().getLocation();
        }
        if (attacker != null) {
            Arena aa = plugin.arenaOf(attacker);
            if (aa != a || !a.isAlive(attacker) || !a.pvpOpen()) { // no PvP in the grace period
                e.setCancelled(true);
                return;
            }
            a.noteHit(p, attacker, ranged);
            a.addExhaustion(attacker, a.hunger.attack);
        }
        if (a.consolePvp && e instanceof EntityDamageByEntityEvent hit && isBlocking(p)) {
            Vector toDamager = hit.getDamager().getLocation().toVector().subtract(p.getLocation().toVector()).setY(0);
            if (toDamager.lengthSquared() > 0 && p.getLocation().getDirection().setY(0).dot(toDamager) > 0) {
                e.setDamage(e.getDamage() * 0.5); // blocked from the front: half damage
                p.getWorld().playSound(p.getLocation(), Sound.ITEM_SHIELD_BLOCK, 0.7f, 1.2f);
            }
        }
        boolean lethal = e.getFinalDamage() >= p.getHealth() && !holdsTotem(p);
        a.recordDamage(p, Math.min(e.getFinalDamage(), p.getHealth()));
        if (lethal) {
            e.setCancelled(true);
            a.eliminate(p, attacker, true);
        } else if (source != null) {
            indicate(p, source);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPotion(PotionSplashEvent e) {
        if (!(e.getPotion().getShooter() instanceof Player thrower)) return;
        Arena a = plugin.arenaOf(thrower);
        if (a == null) return;
        for (LivingEntity le : e.getAffectedEntities()) {
            if (le instanceof Player v && v != thrower && plugin.arenaOf(v) == a && a.pvpOpen()) {
                a.noteHit(v, thrower, false);
            }
        }
    }

    /** Arrows and potions pass straight through the spectator bats/parrots/vexes. */
    @EventHandler(ignoreCancelled = true)
    public void onProjectileHit(ProjectileHitEvent e) {
        Entity hit = e.getHitEntity();
        if (hit != null && plugin.propIds().contains(hit.getUniqueId())) e.setCancelled(true);
    }

    /** Safety net: if a player still dies through vanilla (e.g. /kill), treat it as an elimination. */
    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Player p = e.getEntity();
        Arena a = plugin.arenaOf(p);
        if (a == null) return;
        e.deathMessage(null);
        e.getDrops().removeIf(Arena::isPlaceholder);
        if (a.inRound() && a.isAlive(p)) a.eliminate(p, p.getKiller(), false);
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        Arena a = plugin.arenaOf(p);
        if (a == null) return;
        e.setRespawnLocation(a.spectatorSpawn());
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (plugin.arenaOf(p) == a && !a.isAlive(p)) a.spectate(p);
        });
    }

    // ---------- hunger / regen (Battle uses its own engine, see Arena#hungerTick) ----------

    @EventHandler(ignoreCancelled = true)
    public void onRegen(EntityRegainHealthEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Arena a = plugin.arenaOf(p);
        if (a == null || !a.inRound()) return;
        EntityRegainHealthEvent.RegainReason r = e.getRegainReason();
        if (r == EntityRegainHealthEvent.RegainReason.SATIATED || r == EntityRegainHealthEvent.RegainReason.REGEN) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onFood(FoodLevelChangeEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Arena a = plugin.arenaOf(p);
        if (a == null) return;
        if (!a.inRound()) {
            e.setCancelled(true);
        } else if (e.getFoodLevel() < p.getFoodLevel()) {
            e.setCancelled(true); // hunger loss is handled by the Battle hunger engine; eating still works
        }
    }

    // ---------- blocks / TNT ----------

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        Player p = e.getPlayer();
        if (plugin.arenaOf(p) != null
                || (plugin.arenaByWorld(p.getWorld().getName()) != null && !p.hasPermission("battle.admin"))) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        Player p = e.getPlayer();
        Arena a = plugin.arenaOf(p);
        if (a == null) {
            if (plugin.arenaByWorld(p.getWorld().getName()) != null && !p.hasPermission("battle.admin")) {
                e.setCancelled(true);
            }
            return;
        }
        e.setCancelled(true);
        // TNT is ignited the moment it is placed
        if (e.getBlockPlaced().getType() == Material.TNT && a.pvpOpen() && a.isAlive(p)) {
            Block b = e.getBlockPlaced();
            TNTPrimed t = b.getWorld().spawn(b.getLocation().add(0.5, 0, 0.5), TNTPrimed.class);
            t.setSource(p);
            t.setFuseTicks(80);
            EquipmentSlot hand = e.getHand();
            PlayerInventory inv = p.getInventory();
            ItemStack held = inv.getItem(hand);
            if (held != null) {
                held.setAmount(held.getAmount() - 1);
                inv.setItem(hand, held.getAmount() <= 0 ? null : held);
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent e) {
        if (plugin.arenaByWorld(e.getLocation().getWorld().getName()) != null
                && !plugin.getConfig().getBoolean("tnt-breaks-blocks", false)) {
            e.blockList().clear();
        }
    }

    // ---------- chests / items ----------

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        Player p = e.getPlayer();
        Arena a = plugin.arenaOf(p);
        if (a == null) return;
        if (!a.inRound() || !a.isAlive(p)) {
            e.setCancelled(true);
            return;
        }
        if ((e.getAction() == Action.RIGHT_CLICK_AIR || e.getAction() == Action.RIGHT_CLICK_BLOCK)
                && e.getHand() == EquipmentSlot.HAND && a.consolePvp && a.pvpOpen()
                && p.getInventory().getItemInMainHand().getType().name().endsWith("_SWORD")) {
            blocking.put(p.getUniqueId(), System.currentTimeMillis() + 400L);
        }
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getHand() != EquipmentSlot.HAND) return;
        Block b = e.getClickedBlock();
        if (b == null || !p.isSneaking() || !plugin.getConfig().getBoolean("take-everything", true)) return;
        if (b.getState() instanceof Container c) {
            e.setCancelled(true);
            Inventory inv = (c instanceof Chest ch) ? ch.getBlockInventory() : c.getInventory();
            takeAll(p, inv);
            a.chestOpened(p, Arena.Pos.of(b));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent e) {
        if (!(e.getPlayer() instanceof Player p)) return;
        Arena a = plugin.arenaOf(p);
        if (a == null) return;
        InventoryHolder h = e.getInventory().getHolder();
        if (h instanceof Container c) a.chestOpened(p, Arena.Pos.of(c.getBlock()));
    }

    private void takeAll(Player p, Inventory chest) {
        boolean any = false;
        for (int i = 0; i < chest.getSize(); i++) {
            ItemStack it = chest.getItem(i);
            if (it == null || it.getType() == Material.AIR) continue;
            HashMap<Integer, ItemStack> left = p.getInventory().addItem(it);
            chest.setItem(i, left.isEmpty() ? null : left.values().iterator().next());
            any = true;
        }
        if (any) p.playSound(p.getLocation(), Sound.ENTITY_ITEM_PICKUP, 0.6f, 1.0f);
        scheduleEquip(p);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Arena a = plugin.arenaOf(p);
        if (a == null) return;
        if (!a.inRound() || !a.isAlive(p)) {
            e.setCancelled(true);
            return;
        }
        scheduleEquip(p);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent e) {
        Arena a = plugin.arenaOf(e.getPlayer());
        if (a == null) return;
        if (!a.inRound() || !a.isAlive(e.getPlayer()) || Arena.isPlaceholder(e.getItemDrop().getItemStack())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        Arena a = plugin.arenaOf(p);
        if (a == null) return;
        if (!a.inRound() || !a.isAlive(p)) {
            e.setCancelled(true);
            return;
        }
        if (a.smallInventory && Arena.isPlaceholder(e.getCurrentItem())) { // Small Inventory: hotbar only
            e.setCancelled(true);
            return;
        }
        scheduleEquip(p);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrag(InventoryDragEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        Arena a = plugin.arenaOf(p);
        if (a != null && (!a.inRound() || a.smallInventory)) e.setCancelled(true);
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (e.getPlayer() instanceof Player p && plugin.arenaOf(p) != null) scheduleEquip(p);
    }

    @EventHandler(ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent e) {
        Player p = e.getPlayer();
        if (plugin.arenaOf(p) == null || p.hasPermission("battle.admin")) return;
        if (!plugin.getConfig().getBoolean("block-commands", true)) return;
        String m = e.getMessage().toLowerCase(Locale.ROOT);
        if (m.startsWith("/battle") || m.startsWith("/bt ")) return;
        e.setCancelled(true);
        p.sendMessage(BattlePlugin.c("&cYou can't use that command during a Battle. Use /battle leave."));
    }

    // ---------- automatic armor equipping: the piece with the most armor points wins ----------

    private void scheduleEquip(Player p) {
        Bukkit.getScheduler().runTask(plugin, () -> autoEquip(p));
    }

    /** Armor points (+ a little for toughness) for helmet/chestplate/leggings/boots; -1 if not armor. */
    private static double armorValue(Material m) {
        String n = m.name();
        int slot;
        if (n.endsWith("_HELMET")) slot = 0;
        else if (n.endsWith("_CHESTPLATE")) slot = 1;
        else if (n.endsWith("_LEGGINGS")) slot = 2;
        else if (n.endsWith("_BOOTS")) slot = 3;
        else return -1;
        int[] pts;
        double bonus = 0;
        if (n.startsWith("LEATHER")) pts = new int[]{1, 3, 2, 1};
        else if (n.startsWith("GOLDEN")) pts = new int[]{2, 5, 3, 1};
        else if (n.startsWith("CHAINMAIL")) pts = new int[]{2, 5, 4, 1};
        else if (n.startsWith("IRON")) pts = new int[]{2, 6, 5, 2};
        else if (n.startsWith("DIAMOND")) { pts = new int[]{3, 8, 6, 3}; bonus = 0.2; }
        else if (n.startsWith("NETHERITE")) { pts = new int[]{3, 8, 6, 3}; bonus = 0.3; }
        else return -1; // turtle shell etc.
        return pts[slot] + bonus;
    }

    private static boolean better(ItemStack candidate, ItemStack current) {
        return armorValue(candidate.getType()) > (current == null ? -1 : armorValue(current.getType()));
    }

    private void autoEquip(Player p) {
        Arena a = plugin.arenaOf(p);
        if (a == null || !a.inRound() || !a.isAlive(p)) return;
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack it = inv.getItem(i);
            if (it == null || it.getType() == Material.AIR || armorValue(it.getType()) < 0) continue;
            String n = it.getType().name();
            if (n.endsWith("_HELMET")) {
                ItemStack cur = inv.getHelmet();
                if (better(it, cur)) { inv.setHelmet(it); inv.setItem(i, cur); }
            } else if (n.endsWith("_CHESTPLATE")) {
                ItemStack cur = inv.getChestplate();
                if (better(it, cur)) { inv.setChestplate(it); inv.setItem(i, cur); }
            } else if (n.endsWith("_LEGGINGS")) {
                ItemStack cur = inv.getLeggings();
                if (better(it, cur)) { inv.setLeggings(it); inv.setItem(i, cur); }
            } else if (n.endsWith("_BOOTS")) {
                ItemStack cur = inv.getBoots();
                if (better(it, cur)) { inv.setBoots(it); inv.setItem(i, cur); }
            }
        }
    }
}
