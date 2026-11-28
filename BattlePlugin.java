package com.legacycraft.battle;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

public final class BattlePlugin extends JavaPlugin implements TabExecutor {

    private final Map<String, Arena> arenas = new LinkedHashMap<>();
    private final Map<UUID, Arena> playerArena = new HashMap<>();
    private final Set<UUID> propIds = new HashSet<>();
    private LootTable loot;
    private Stats stats;
    private File arenaFile;

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (!new File(getDataFolder(), "loot.yml").exists()) saveResource("loot.yml", false);
        arenaFile = new File(getDataFolder(), "arenas.yml");
        stats = new Stats(new File(getDataFolder(), "stats.yml"), getLogger());
        loadAll();
        getServer().getPluginManager().registerEvents(new BattleListener(this), this);
        getCommand("battle").setExecutor(this);
        getCommand("battle").setTabCompleter(this);
        getServer().getScheduler().runTaskTimer(this, () -> new ArrayList<>(arenas.values()).forEach(Arena::tick), 20L, 20L);
        getServer().getScheduler().runTaskTimer(this, () -> new ArrayList<>(arenas.values()).forEach(Arena::fastTick), 1L, 1L);
    }

    @Override
    public void onDisable() {
        for (Arena a : new ArrayList<>(arenas.values())) a.resetArena();
    }

    private void loadAll() {
        reloadConfig();
        loot = new LootTable(YamlConfiguration.loadConfiguration(new File(getDataFolder(), "loot.yml")), getLogger());
        loadArenas();
    }

    // ---------------------------------------------------------------- helpers

    public static Component c(String s) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(s);
    }

    private void msg(CommandSender s, String text) {
        s.sendMessage(c("&6[Battle] &r" + text));
    }

    public LootTable loot() { return loot; }
    public Stats stats() { return stats; }
    public Set<UUID> propIds() { return propIds; }

    public Arena arenaOf(Player p) { return playerArena.get(p.getUniqueId()); }

    public void setArena(Player p, Arena a) {
        if (a == null) playerArena.remove(p.getUniqueId());
        else playerArena.put(p.getUniqueId(), a);
    }

    public Arena arenaByWorld(String worldName) {
        for (Arena a : arenas.values()) if (a.worldName.equalsIgnoreCase(worldName)) return a;
        return null;
    }

    public Collection<Arena> arenas() { return arenas.values(); }

    public Location hubSpawn() {
        World w = Bukkit.getWorld(getConfig().getString("hub-world", "lobby"));
        if (w == null) w = Bukkit.getWorlds().get(0);
        return w.getSpawnLocation();
    }

    public GameMode hubGameMode() {
        try {
            return GameMode.valueOf(getConfig().getString("hub-gamemode", "ADVENTURE").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return GameMode.ADVENTURE;
        }
    }

    /**
     * Map sizes: players wait in one arena of a group, and the variant that matches the player count runs the round
     * (wiki: Small at 2-4 players, Large at 5-8, Large+ at 9-16; thresholds are in config.yml).
     */
    public Arena pickVariant(Arena from, int count) {
        if (from.group == null) return from;
        int smallMax = getConfig().getInt("size-small-max", 4);
        int largeMax = getConfig().getInt("size-large-max", 8);
        Arena.Size want = count <= smallMax ? Arena.Size.SMALL : (count <= largeMax ? Arena.Size.LARGE : Arena.Size.LARGE_PLUS);
        if (from.size == want) return from;
        for (Arena a : arenas.values()) {
            if (a != from && from.group.equalsIgnoreCase(a.group) && a.size == want
                    && a.isIdle() && a.capacity() >= count && a.world() != null) {
                return a;
            }
        }
        return from;
    }

    /** Players only see (and tab-list) others in the same arena; hub players see each other. */
    public void refreshVisibility() {
        for (Player a : Bukkit.getOnlinePlayers()) {
            for (Player b : Bukkit.getOnlinePlayers()) {
                if (a == b) continue;
                Arena aa = playerArena.get(a.getUniqueId());
                Arena ab = playerArena.get(b.getUniqueId());
                boolean visible = (aa == null && ab == null) || (aa != null && aa == ab);
                if (visible) a.showPlayer(this, b);
                else a.hidePlayer(this, b);
            }
        }
    }

    public static double maxHealth(Player p) {
        AttributeInstance a = p.getAttribute(Attribute.MAX_HEALTH);
        return a == null ? 20.0 : a.getValue();
    }

    /** Console PvP removes the attack cooldown by raising attack speed; 4.0 is the vanilla default. */
    public static void setAttackSpeed(Player p, double value) {
        AttributeInstance a = p.getAttribute(Attribute.ATTACK_SPEED);
        if (a != null) a.setBaseValue(value);
    }

    public static void resetPlayer(Player p, GameMode gm) {
        p.getInventory().clear();
        p.getInventory().setArmorContents(new ItemStack[4]);
        p.getInventory().setItemInOffHand(new ItemStack(Material.AIR));
        p.getActivePotionEffects().forEach(e -> p.removePotionEffect(e.getType()));
        p.setFireTicks(0);
        p.setFallDistance(0f);
        p.setHealth(20.0);
        p.setFoodLevel(20);
        p.setSaturation(5f);
        p.setExhaustion(0f);
        p.setLevel(0);
        p.setExp(0f);
        p.setInvulnerable(false);
        p.setAllowFlight(false);
        p.setFlying(false);
        p.setGameMode(gm);
        setAttackSpeed(p, 4.0);
        syncFood(p);
    }

    // The sprint fix uses Paper's Player#sendHealthUpdate. It's called via reflection so a missing method can never
    // break the build or the plugin - sprinting at low hunger just falls back to vanilla behavior.
    private static Method healthUpdate3;
    private static Method healthUpdate0;
    private static boolean reflected;

    private static void reflect() {
        if (reflected) return;
        reflected = true;
        try { healthUpdate3 = Player.class.getMethod("sendHealthUpdate", double.class, int.class, float.class); }
        catch (NoSuchMethodException ignored) { }
        try { healthUpdate0 = Player.class.getMethod("sendHealthUpdate"); }
        catch (NoSuchMethodException ignored) { }
    }

    /** Shows the client a food level it can sprint at, without changing the real food level. */
    public static void fakeFood(Player p, int level) {
        reflect();
        if (healthUpdate3 == null) return;
        try { healthUpdate3.invoke(p, p.getHealth(), level, 0f); } catch (Exception ignored) { }
    }

    /** Re-sends the real health/food values to the client. */
    public static void syncFood(Player p) {
        reflect();
        if (healthUpdate0 == null) return;
        try { healthUpdate0.invoke(p); } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- persistence

    private void loadArenas() {
        arenas.clear();
        if (!arenaFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(arenaFile);
        ConfigurationSection root = y.getConfigurationSection("arenas");
        if (root == null) return;
        for (String n : root.getKeys(false)) {
            ConfigurationSection s = root.getConfigurationSection(n);
            if (s == null) continue;
            Arena a = new Arena(this, n, s.getString("world", n));
            try {
                String v = s.getString("lobby");
                if (v != null) a.lobby = Arena.Spot.parse(v);
                v = s.getString("spectator");
                if (v != null) a.spectatorSpot = Arena.Spot.parse(v);
                for (String str : s.getStringList("spawns")) a.spawns.add(Arena.Spot.parse(str));
                for (String str : s.getStringList("random-spawns")) a.randomSpawns.add(Arena.Spot.parse(str));
                for (String str : s.getStringList("outer")) a.outer.add(Arena.Pos.parse(str));
                for (String str : s.getStringList("special")) a.special.add(Arena.Pos.parse(str));
                for (String str : s.getStringList("center")) a.center.add(Arena.Pos.parse(str));
                for (String str : s.getStringList("fixed")) a.fixed.add(Arena.Pos.parse(str));
                v = s.getString("bounds-a");
                if (v != null) a.boundsA = Arena.Pos.parse(v);
                v = s.getString("bounds-b");
                if (v != null) a.boundsB = Arena.Pos.parse(v);
                String mode = s.getString("mode", "NORMAL").toUpperCase(Locale.ROOT);
                if (mode.equals("RANDOM")) a.randomMode = true;
                else a.lootMode = LootTable.Mode.valueOf(mode);
                a.hunger = HungerProfile.valueOf(s.getString("hunger", "NORMAL").toUpperCase(Locale.ROOT));
                a.competitive = s.getBoolean("competitive", false);
                a.randomSpawn = s.getBoolean("random-spawn", false);
                a.smallInventory = s.getBoolean("small-inventory", false);
                a.specStyle = Arena.SpecStyle.valueOf(s.getString("spectator-style", "DEFAULT").toUpperCase(Locale.ROOT));
                a.group = s.getString("group");
                String sz = s.getString("size");
                if (sz != null) a.size = Arena.Size.valueOf(sz.toUpperCase(Locale.ROOT));
                a.music = s.getString("music");
                a.musicLoop = s.getInt("music-loop", 120);
                a.consolePvp = s.getBoolean("console-pvp", true);
            } catch (Exception ex) {
                getLogger().warning("Problem loading arena '" + n + "': " + ex.getMessage());
            }
            arenas.put(n, a);
        }
    }

    private void saveArenas() {
        YamlConfiguration y = new YamlConfiguration();
        for (Arena a : arenas.values()) {
            String p = "arenas." + a.name + ".";
            y.set(p + "world", a.worldName);
            y.set(p + "mode", a.randomMode ? "RANDOM" : a.lootMode.name());
            y.set(p + "hunger", a.hunger.name());
            y.set(p + "competitive", a.competitive);
            y.set(p + "random-spawn", a.randomSpawn);
            y.set(p + "small-inventory", a.smallInventory);
            y.set(p + "spectator-style", a.specStyle.name());
            if (a.group != null) y.set(p + "group", a.group);
            if (a.size != null) y.set(p + "size", a.size.name());
            if (a.music != null) y.set(p + "music", a.music);
            y.set(p + "music-loop", a.musicLoop);
            y.set(p + "console-pvp", a.consolePvp);
            if (a.lobby != null) y.set(p + "lobby", a.lobby.serialize());
            if (a.spectatorSpot != null) y.set(p + "spectator", a.spectatorSpot.serialize());
            if (a.boundsA != null) y.set(p + "bounds-a", a.boundsA.serialize());
            if (a.boundsB != null) y.set(p + "bounds-b", a.boundsB.serialize());
            y.set(p + "spawns", a.spawns.stream().map(Arena.Spot::serialize).collect(Collectors.toList()));
            y.set(p + "random-spawns", a.randomSpawns.stream().map(Arena.Spot::serialize).collect(Collectors.toList()));
            y.set(p + "outer", a.outer.stream().map(Arena.Pos::serialize).collect(Collectors.toList()));
            y.set(p + "special", a.special.stream().map(Arena.Pos::serialize).collect(Collectors.toList()));
            y.set(p + "center", a.center.stream().map(Arena.Pos::serialize).collect(Collectors.toList()));
            y.set(p + "fixed", a.fixed.stream().map(Arena.Pos::serialize).collect(Collectors.toList()));
        }
        try {
            y.save(arenaFile);
        } catch (IOException e) {
            getLogger().severe("Could not save arenas.yml: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- commands

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (a.length == 0) {
            help(sender);
            return true;
        }
        String sub = a[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "join" -> join(sender, a);
            case "leave" -> {
                if (!(sender instanceof Player p)) { msg(sender, "Players only."); return true; }
                Arena ar = arenaOf(p);
                if (ar == null) msg(p, "&cYou are not in a game.");
                else ar.leave(p, true);
            }
            case "list" -> {
                if (arenas.isEmpty()) msg(sender, "No arenas yet.");
                for (Arena ar : arenas.values()) {
                    msg(sender, "&e" + ar.name + " &7- " + ar.state() + " (" + ar.playerCount() + "/" + ar.capacity() + ")"
                            + (ar.group != null ? " &8group=" + ar.group + (ar.size != null ? "/" + ar.size : "") : ""));
                }
            }
            case "stats" -> stats(sender, a);
            default -> admin(sender, sub, a);
        }
        return true;
    }

    private void help(CommandSender s) {
        msg(s, "&e/battle join [arena|group] &7- join a game");
        msg(s, "&e/battle leave &7- leave your game");
        msg(s, "&e/battle list &7- list arenas");
        msg(s, "&e/battle stats [player] &7- wins, kills and achievements");
        if (s.hasPermission("battle.admin")) {
            msg(s, "&6Setup: &ecreate delete setlobby setspectator addspawn clearspawns addrandomspawn clearrandomspawns chest unchest bounds");
            msg(s, "&6Rules: &emode hunger pvp competitive randomspawn smallinventory spectatorstyle size group music");
            msg(s, "&6Control: &einfo forcestart stop reload");
        }
    }

    private void stats(CommandSender sender, String[] a) {
        Player target;
        if (a.length >= 2) {
            target = Bukkit.getPlayerExact(a[1]);
            if (target == null) { msg(sender, "&cThat player isn't online."); return; }
        } else if (sender instanceof Player p) {
            target = p;
        } else {
            msg(sender, "&cSpecify a player.");
            return;
        }
        UUID id = target.getUniqueId();
        msg(sender, "&e" + target.getName() + " &7- games &f" + stats.games(id) + "&7, wins &f" + stats.wins(id)
                + "&7, kills &f" + stats.kills(id) + "&7, win streak &f" + stats.streak(id));
        for (Stats.Ach ach : Stats.Ach.values()) {
            msg(sender, (stats.has(id, ach) ? "&a[x] " : "&8[ ] ") + "&f" + ach.title + " &7- " + ach.description);
        }
    }

    private void join(CommandSender sender, String[] a) {
        if (!(sender instanceof Player p)) { msg(sender, "Players only."); return; }
        if (arenaOf(p) != null) { msg(p, "&cYou are already in a game."); return; }
        Arena target = null;
        if (a.length >= 2) {
            String key = a[1].toLowerCase(Locale.ROOT);
            target = arenas.get(key);
            if (target == null) { // maybe a map group: join the open variant with the most players waiting
                for (Arena ar : arenas.values()) {
                    if (ar.group != null && ar.group.equalsIgnoreCase(key) && ar.canJoin()
                            && (target == null || ar.playerCount() > target.playerCount())) {
                        target = ar;
                    }
                }
            }
            if (target == null) { msg(p, "&cNo such arena or group, or none is open."); return; }
        } else {
            for (Arena ar : arenas.values()) {
                if (ar.canJoin() && (target == null || ar.playerCount() > target.playerCount())) target = ar;
            }
            if (target == null) { msg(p, "&cNo arena is open right now."); return; }
        }
        if (!target.join(p)) msg(p, "&cThat arena is full, in progress, or not set up.");
    }

    private static Boolean bool(String s) {
        return switch (s.toLowerCase(Locale.ROOT)) {
            case "on", "true", "yes", "enable" -> Boolean.TRUE;
            case "off", "false", "no", "disable" -> Boolean.FALSE;
            default -> null;
        };
    }

    private void admin(CommandSender sender, String sub, String[] a) {
        if (!sender.hasPermission("battle.admin")) { msg(sender, "&cNo permission."); return; }
        switch (sub) {
            case "reload" -> {
                for (Arena ar : new ArrayList<>(arenas.values())) ar.resetArena();
                loadAll();
                msg(sender, "&aReloaded config, loot.yml and arenas.");
            }
            case "create" -> {
                if (!(sender instanceof Player p) || a.length < 2) { msg(sender, "&cUsage (in-game): /battle create <name>"); return; }
                String n = a[1].toLowerCase(Locale.ROOT);
                if (arenas.containsKey(n)) { msg(p, "&cThat arena already exists."); return; }
                arenas.put(n, new Arena(this, n, p.getWorld().getName()));
                saveArenas();
                msg(p, "&aCreated arena &e" + n + " &ain world &e" + p.getWorld().getName() + "&a.");
            }
            case "delete" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                ar.resetArena();
                arenas.remove(ar.name);
                saveArenas();
                msg(sender, "&aDeleted " + ar.name);
            }
            case "setlobby" -> {
                Arena ar = need(sender, a);
                if (ar == null || !(sender instanceof Player p)) return;
                if (!inArenaWorld(p, ar)) return;
                ar.lobby = Arena.Spot.of(p.getLocation());
                saveArenas();
                msg(p, "&aWaiting-lobby spawn set.");
            }
            case "setspectator" -> {
                Arena ar = need(sender, a);
                if (ar == null || !(sender instanceof Player p)) return;
                if (!inArenaWorld(p, ar)) return;
                ar.spectatorSpot = Arena.Spot.of(p.getLocation());
                saveArenas();
                msg(p, "&aSpectator spawn set.");
            }
            case "addspawn", "addrandomspawn" -> {
                Arena ar = need(sender, a);
                if (ar == null || !(sender instanceof Player p)) return;
                if (!inArenaWorld(p, ar)) return;
                Location l = p.getLocation();
                l.setX(l.getBlockX() + 0.5);
                l.setZ(l.getBlockZ() + 0.5);
                List<Arena.Spot> list = sub.equals("addspawn") ? ar.spawns : ar.randomSpawns;
                list.add(Arena.Spot.of(l));
                saveArenas();
                msg(p, "&aAdded " + (sub.equals("addspawn") ? "pedestal" : "random spawn point") + " #" + list.size() + ".");
            }
            case "clearspawns" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                ar.spawns.clear();
                saveArenas();
                msg(sender, "&aCleared pedestals.");
            }
            case "clearrandomspawns" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                ar.randomSpawns.clear();
                saveArenas();
                msg(sender, "&aCleared random spawn points.");
            }
            case "chest" -> {
                Arena ar = need(sender, a);
                if (ar == null || !(sender instanceof Player p)) return;
                if (a.length < 3) { msg(p, "&cUsage: /battle chest <arena> <outer|special|center|fixed>"); return; }
                Block b = p.getTargetBlockExact(6);
                if (b == null || !(b.getState() instanceof org.bukkit.block.Container)) {
                    msg(p, "&cLook at a chest (within 6 blocks).");
                    return;
                }
                Arena.Pos pos = Arena.Pos.of(b);
                String type = a[2].toLowerCase(Locale.ROOT);
                List<Arena.Pos> dest = switch (type) {
                    case "outer" -> ar.outer;
                    case "special" -> ar.special;
                    case "center" -> ar.center;
                    case "fixed" -> ar.fixed;
                    default -> null;
                };
                if (dest == null) { msg(p, "&cType must be outer, special, center or fixed."); return; }
                ar.outer.remove(pos);
                ar.special.remove(pos);
                ar.center.remove(pos);
                ar.fixed.remove(pos);
                dest.add(pos);
                saveArenas();
                msg(p, "&aMarked chest as &e" + type + "&a. Mark only one half of a double chest unless you want both filled.");
            }
            case "unchest" -> {
                Arena ar = need(sender, a);
                if (ar == null || !(sender instanceof Player p)) return;
                Block b = p.getTargetBlockExact(6);
                if (b == null) { msg(p, "&cLook at a chest."); return; }
                Arena.Pos pos = Arena.Pos.of(b);
                boolean r = ar.outer.remove(pos) | ar.special.remove(pos) | ar.center.remove(pos) | ar.fixed.remove(pos);
                saveArenas();
                msg(p, r ? "&aChest unmarked." : "&cThat chest wasn't marked.");
            }
            case "bounds" -> {
                Arena ar = need(sender, a);
                if (ar == null || !(sender instanceof Player p)) return;
                if (a.length < 3) { msg(p, "&cUsage: /battle bounds <arena> <pos1|pos2|clear>"); return; }
                switch (a[2].toLowerCase(Locale.ROOT)) {
                    case "pos1" -> ar.boundsA = new Arena.Pos(p.getLocation().getBlockX(), p.getLocation().getBlockY(), p.getLocation().getBlockZ());
                    case "pos2" -> ar.boundsB = new Arena.Pos(p.getLocation().getBlockX(), p.getLocation().getBlockY(), p.getLocation().getBlockZ());
                    case "clear" -> { ar.boundsA = null; ar.boundsB = null; }
                    default -> { msg(p, "&cUse pos1, pos2 or clear."); return; }
                }
                saveArenas();
                msg(p, "&aBoundary updated" + (ar.hasBounds() ? " &7(active: players can't leave the box)" : "") + ".");
            }
            case "mode" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                if (a.length < 3) { msg(sender, "&cUsage: /battle mode <arena> <normal|no_armor|high_power|decayed|food_central|random>"); return; }
                String m = a[2].toUpperCase(Locale.ROOT);
                try {
                    if (m.equals("RANDOM")) ar.randomMode = true;
                    else { ar.randomMode = false; ar.lootMode = LootTable.Mode.valueOf(m); }
                } catch (IllegalArgumentException ex) { msg(sender, "&cUnknown mode."); return; }
                saveArenas();
                msg(sender, "&aLoot mode set to " + m);
            }
            case "hunger" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                if (a.length < 3) { msg(sender, "&cUsage: /battle hunger <arena> <" + names(HungerProfile.values()) + ">"); return; }
                try { ar.hunger = HungerProfile.valueOf(a[2].toUpperCase(Locale.ROOT)); }
                catch (IllegalArgumentException ex) { msg(sender, "&cOptions: " + names(HungerProfile.values())); return; }
                saveArenas();
                msg(sender, "&aHunger profile set to " + ar.hunger);
            }
            case "competitive", "randomspawn", "smallinventory" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                Boolean v = a.length >= 3 ? bool(a[2]) : null;
                if (v == null) { msg(sender, "&cUsage: /battle " + sub + " <arena> <on|off>"); return; }
                switch (sub) {
                    case "competitive" -> ar.competitive = v;
                    case "randomspawn" -> ar.randomSpawn = v;
                    default -> ar.smallInventory = v;
                }
                saveArenas();
                msg(sender, "&a" + sub + " is now " + (v ? "on" : "off") + ".");
            }
            case "pvp" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                if (a.length < 3 || !(a[2].equalsIgnoreCase("console") || a[2].equalsIgnoreCase("modern"))) {
                    msg(sender, "&cUsage: /battle pvp <arena> <console|modern>");
                    return;
                }
                ar.consolePvp = a[2].equalsIgnoreCase("console");
                saveArenas();
                msg(sender, ar.consolePvp ? "&aConsole PvP on: no attack cooldown, sword blocking."
                        : "&aModern PvP: normal 1.9+ attack cooldown.");
            }
            case "spectatorstyle" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                if (a.length < 3) { msg(sender, "&cUsage: /battle spectatorstyle <arena> <" + names(Arena.SpecStyle.values()) + ">"); return; }
                try { ar.specStyle = Arena.SpecStyle.valueOf(a[2].toUpperCase(Locale.ROOT)); }
                catch (IllegalArgumentException ex) { msg(sender, "&cOptions: " + names(Arena.SpecStyle.values())); return; }
                saveArenas();
                msg(sender, "&aSpectator style set to " + ar.specStyle + " (default = bat, or invisible when competitive).");
            }
            case "size" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                if (a.length < 3) { msg(sender, "&cUsage: /battle size <arena> <small|large|large_plus> [group]"); return; }
                try { ar.size = Arena.Size.valueOf(a[2].toUpperCase(Locale.ROOT)); }
                catch (IllegalArgumentException ex) { msg(sender, "&cOptions: " + names(Arena.Size.values())); return; }
                if (a.length >= 4) ar.group = a[3].toLowerCase(Locale.ROOT);
                saveArenas();
                msg(sender, "&aSize set to " + ar.size + (ar.group != null ? " in group " + ar.group : " (set a group so sizes can be auto-picked)") + ".");
            }
            case "group" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                if (a.length < 3) { msg(sender, "&cUsage: /battle group <arena> <name|none>"); return; }
                ar.group = a[2].equalsIgnoreCase("none") ? null : a[2].toLowerCase(Locale.ROOT);
                saveArenas();
                msg(sender, "&aGroup set to " + (ar.group == null ? "none" : ar.group) + ".");
            }
            case "music" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                if (a.length < 3) { msg(sender, "&cUsage: /battle music <arena> <sound.key|none> [loopSeconds]"); return; }
                ar.music = a[2].equalsIgnoreCase("none") ? null : a[2];
                if (a.length >= 4) {
                    try { ar.musicLoop = Math.max(5, Integer.parseInt(a[3])); }
                    catch (NumberFormatException ex) { msg(sender, "&cLoop must be a number of seconds."); return; }
                }
                saveArenas();
                msg(sender, ar.music == null ? "&aMusic removed." : "&aMusic set to &e" + ar.music + " &7(loops every " + ar.musicLoop + "s)");
            }
            case "info" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                msg(sender, "&e" + ar.name + " &7world=" + ar.worldName + " state=" + ar.state()
                        + " loot=" + (ar.randomMode ? "RANDOM" : ar.lootMode) + " hunger=" + ar.hunger
                        + " group=" + ar.group + " size=" + ar.size);
                msg(sender, "&7pedestals=" + ar.spawns.size() + " randomSpawns=" + ar.randomSpawns.size()
                        + " lobby=" + (ar.lobby != null) + " spectatorSpawn=" + (ar.spectatorSpot != null)
                        + " bounds=" + ar.hasBounds());
                msg(sender, "&7chests: outer=" + ar.outer.size() + " special=" + ar.special.size()
                        + " center=" + ar.center.size() + " fixed=" + ar.fixed.size()
                        + (Bukkit.getWorld(ar.worldName) == null ? " &c(WORLD NOT LOADED)" : ""));
                msg(sender, "&7competitive=" + ar.competitive + " randomSpawn=" + ar.randomSpawn
                        + " smallInventory=" + ar.smallInventory + " spectators=" + ar.specStyle
                        + " pvp=" + (ar.consolePvp ? "console" : "modern")
                        + " music=" + ar.music);
            }
            case "forcestart" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                ar.forceStart();
                msg(sender, "&aForce-started.");
            }
            case "stop" -> {
                Arena ar = need(sender, a);
                if (ar == null) return;
                ar.resetArena();
                msg(sender, "&aArena reset.");
            }
            default -> help(sender);
        }
    }

    private boolean inArenaWorld(Player p, Arena ar) {
        if (p.getWorld().getName().equalsIgnoreCase(ar.worldName)) return true;
        msg(p, "&cYou must be inside the arena's world (" + ar.worldName + ") to do that.");
        return false;
    }

    private static String names(Enum<?>[] values) {
        return java.util.Arrays.stream(values).map(v -> v.name().toLowerCase(Locale.ROOT)).collect(Collectors.joining("|"));
    }

    private Arena need(CommandSender s, String[] a) {
        if (a.length < 2) { msg(s, "&cSpecify an arena name."); return null; }
        Arena ar = arenas.get(a[1].toLowerCase(Locale.ROOT));
        if (ar == null) msg(s, "&cNo such arena.");
        return ar;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        List<String> out = new ArrayList<>();
        boolean admin = s.hasPermission("battle.admin");
        if (a.length == 1) {
            out.addAll(List.of("join", "leave", "list", "stats"));
            if (admin) {
                out.addAll(List.of("create", "delete", "setlobby", "setspectator", "addspawn", "clearspawns",
                        "addrandomspawn", "clearrandomspawns", "chest", "unchest", "bounds", "mode", "hunger",
                        "competitive", "randomspawn", "smallinventory", "spectatorstyle", "size", "group", "music", "pvp",
                        "info", "forcestart", "stop", "reload"));
            }
        } else if (a.length == 2) {
            String sub = a[0].toLowerCase(Locale.ROOT);
            if (sub.equals("stats")) Bukkit.getOnlinePlayers().forEach(p -> out.add(p.getName()));
            else if (!sub.equals("create") && !sub.equals("leave") && !sub.equals("list")) {
                out.addAll(arenas.keySet());
                if (sub.equals("join")) arenas.values().stream().map(x -> x.group).filter(g -> g != null).forEach(out::add);
            }
        } else if (a.length == 3 && admin) {
            switch (a[0].toLowerCase(Locale.ROOT)) {
                case "chest" -> out.addAll(List.of("outer", "special", "center", "fixed"));
                case "mode" -> out.addAll(List.of("normal", "no_armor", "high_power", "decayed", "food_central", "random"));
                case "hunger" -> { for (HungerProfile h : HungerProfile.values()) out.add(h.name().toLowerCase(Locale.ROOT)); }
                case "spectatorstyle" -> { for (Arena.SpecStyle h : Arena.SpecStyle.values()) out.add(h.name().toLowerCase(Locale.ROOT)); }
                case "size" -> { for (Arena.Size h : Arena.Size.values()) out.add(h.name().toLowerCase(Locale.ROOT)); }
                case "competitive", "randomspawn", "smallinventory" -> out.addAll(List.of("on", "off"));
                case "bounds" -> out.addAll(List.of("pos1", "pos2", "clear"));
                case "pvp" -> out.addAll(List.of("console", "modern"));
                default -> { }
            }
        }
        String prefix = a[a.length - 1].toLowerCase(Locale.ROOT);
        return out.stream().filter(x -> x.toLowerCase(Locale.ROOT).startsWith(prefix)).distinct().collect(Collectors.toList());
    }
}
