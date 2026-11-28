package com.legacycraft.battle;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FireworkEffect;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Bat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Firework;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Parrot;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.Vex;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.FireworkMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * One Battle arena. Assumes each arena lives in its own world (battle_map1, battle_map2, ...).
 * Flow: WAITING -> COUNTDOWN -> STARTING (frozen on pedestals) -> GRACE -> RUNNING -> SHOWDOWN -> ENDING.
 */
public final class Arena {

    public enum State { WAITING, COUNTDOWN, STARTING, GRACE, RUNNING, SHOWDOWN, ENDING }
    public enum Size { SMALL, LARGE, LARGE_PLUS }
    public enum SpecStyle { DEFAULT, BAT, PARROT, VEX, HEAD, INVISIBLE }

    public record Spot(double x, double y, double z, float yaw, float pitch) {
        public Location at(World w) { return new Location(w, x, y, z, yaw, pitch); }
        public static Spot of(Location l) { return new Spot(l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch()); }
        public String serialize() { return x + "," + y + "," + z + "," + yaw + "," + pitch; }
        public static Spot parse(String s) {
            String[] p = s.split(",");
            return new Spot(Double.parseDouble(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2]),
                    Float.parseFloat(p[3]), Float.parseFloat(p[4]));
        }
    }

    public record Pos(int x, int y, int z) {
        public static Pos of(Block b) { return new Pos(b.getX(), b.getY(), b.getZ()); }
        public String serialize() { return x + "," + y + "," + z; }
        public static Pos parse(String s) {
            String[] p = s.split(",");
            return new Pos(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
        }
    }

    private static final class HState {
        World world;
        double x, z, exh;
        int ticks;
        boolean fake;
    }

    // ----- saved data -----
    public final String name;
    public String worldName;
    public Spot lobby;
    public Spot spectatorSpot;
    public final List<Spot> spawns = new ArrayList<>();
    public final List<Spot> randomSpawns = new ArrayList<>();
    public final List<Pos> outer = new ArrayList<>();
    public final List<Pos> special = new ArrayList<>();
    public final List<Pos> center = new ArrayList<>();
    public final List<Pos> fixed = new ArrayList<>();
    public Pos boundsA;
    public Pos boundsB;
    public LootTable.Mode lootMode = LootTable.Mode.NORMAL;
    public boolean randomMode = false;
    public HungerProfile hunger = HungerProfile.NORMAL;
    public boolean competitive = false;
    public boolean randomSpawn = false;
    public boolean smallInventory = false;
    public SpecStyle specStyle = SpecStyle.DEFAULT;
    public String group;
    public Size size;
    public String music;
    public int musicLoop = 120;
    public boolean consolePvp = true;   // no attack cooldown + sword blocking, like the console editions

    // ----- runtime -----
    private final BattlePlugin plugin;
    private final Random rnd = new Random();
    private State state = State.WAITING;
    private final Set<UUID> players = new LinkedHashSet<>();
    private final Set<UUID> alive = new LinkedHashSet<>();
    private final Map<UUID, Integer> kills = new HashMap<>();
    private final Map<UUID, UUID> lastAttacker = new HashMap<>();
    private final Map<UUID, Long> lastAttackTime = new HashMap<>();
    private final Map<UUID, Boolean> lastRanged = new HashMap<>();
    private final Map<UUID, Double> damageTaken = new HashMap<>();
    private final Map<UUID, Integer> bowKills = new HashMap<>();
    private final Map<UUID, Set<Pos>> opened = new HashMap<>();
    private final Map<UUID, HState> hstates = new HashMap<>();
    private final Map<UUID, Entity> props = new HashMap<>();
    private LootTable.Mode activeMode = LootTable.Mode.NORMAL;
    private int timer;
    private int roundTime;
    private int showdownLeft;
    private int tickCounter;

    private Scoreboard board;
    private Team team;
    private Objective objective;
    private List<String> lastLines = List.of();
    private BossBar bar;
    private static final int MAX_LINES = 10;
    private final Team[] lineTeams = new Team[MAX_LINES];
    private final String[] lineEntries = new String[MAX_LINES];

    public Arena(BattlePlugin plugin, String name, String worldName) {
        this.plugin = plugin;
        this.name = name;
        this.worldName = worldName;
    }

    // ----- accessors -----
    public World world() { return Bukkit.getWorld(worldName); }
    public State state() { return state; }
    public int playerCount() { return players.size(); }
    public boolean isMember(Player p) { return players.contains(p.getUniqueId()); }
    public boolean isAlive(Player p) { return alive.contains(p.getUniqueId()); }
    public boolean inRound() { return state == State.GRACE || state == State.RUNNING || state == State.SHOWDOWN; }
    public boolean pvpOpen() { return state == State.RUNNING || state == State.SHOWDOWN; }
    public boolean isIdle() { return state == State.WAITING && players.isEmpty(); }
    public boolean spectatorsActive() { return inRound() || state == State.ENDING; }

    public int capacity() {
        int points = (randomSpawn && !randomSpawns.isEmpty()) ? randomSpawns.size() : spawns.size();
        return Math.min(ci("max-players", 8), points);
    }

    public boolean canJoin() {
        return (state == State.WAITING || state == State.COUNTDOWN)
                && lobby != null && world() != null && players.size() < capacity();
    }

    public int markedChestCount() { return outer.size() + special.size() + center.size() + fixed.size(); }

    public boolean hasBounds() { return boundsA != null && boundsB != null; }

    public boolean inBounds(Location l) {
        if (!hasBounds()) return true;
        int minX = Math.min(boundsA.x(), boundsB.x()), maxX = Math.max(boundsA.x(), boundsB.x()) + 1;
        int minY = Math.min(boundsA.y(), boundsB.y()), maxY = Math.max(boundsA.y(), boundsB.y()) + 1;
        int minZ = Math.min(boundsA.z(), boundsB.z()), maxZ = Math.max(boundsA.z(), boundsB.z()) + 1;
        return l.getX() >= minX && l.getX() < maxX && l.getY() >= minY && l.getY() < maxY
                && l.getZ() >= minZ && l.getZ() < maxZ;
    }

    /** Spectators can't pass through blocks (but can fit through one-block-tall gaps). */
    public boolean blocksSpectator(Location to) {
        Block a = to.getBlock();
        Block b = to.clone().add(0, 0.9, 0).getBlock();
        return !a.isPassable() || !b.isPassable();
    }

    private int ci(String key, int def) { return plugin.getConfig().getInt(key, def); }

    private SpecStyle effectiveStyle() {
        if (specStyle != SpecStyle.DEFAULT) return specStyle;
        return competitive ? SpecStyle.INVISIBLE : SpecStyle.BAT; // wiki: Casual = bat, Competitive = invisible
    }

    // ----- small inventory -----
    public static boolean isPlaceholder(ItemStack it) { return it != null && it.getType() == Material.BARRIER; }

    private void applySmallInventory(Player p) {
        for (int i = 9; i < 36; i++) {
            ItemStack ph = new ItemStack(Material.BARRIER);
            ItemMeta m = ph.getItemMeta();
            m.displayName(Component.text(" "));
            ph.setItemMeta(m);
            p.getInventory().setItem(i, ph);
        }
    }

    // ----- join / leave -----
    public boolean join(Player p) {
        if (!canJoin()) return false;
        players.add(p.getUniqueId());
        plugin.setArena(p, this);
        BattlePlugin.resetPlayer(p, GameMode.ADVENTURE);
        p.teleport(lobby.at(world()));
        ensureBoard();
        team.addEntry(p.getName());
        p.setScoreboard(board);
        addToBar(p);
        broadcast("&e" + p.getName() + " &7joined (" + players.size() + "/" + capacity() + ")");
        sound(Sound.ENTITY_EXPERIENCE_ORB_PICKUP, Math.min(2.0f, 0.8f + 0.1f * players.size()));
        plugin.refreshVisibility();
        lobbyBar();
        updateBoard();
        return true;
    }

    public void leave(Player p, boolean toHub) {
        UUID id = p.getUniqueId();
        if (!players.contains(id)) return;
        if (inRound() && alive.contains(id)) eliminate(p, null, true);
        players.remove(id);
        alive.remove(id);
        removeProp(id);
        hstates.remove(id);
        plugin.setArena(p, null);
        BattlePlugin.setAttackSpeed(p, 4.0);
        if (bar != null) bar.removePlayer(p);
        if (team != null) team.removeEntry(p.getName());
        p.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
        if (music != null) p.stopSound(music, SoundCategory.MUSIC);
        if (toHub) {
            BattlePlugin.resetPlayer(p, plugin.hubGameMode());
            p.teleport(plugin.hubSpawn());
        }
        broadcast("&7" + p.getName() + " left the game.");
        plugin.refreshVisibility();
        lobbyBar();
        updateBoard();
    }

    // ----- ticking -----
    /** Once per second. */
    public void tick() {
        if (world() == null) return;
        switch (state) {
            case WAITING -> {
                if (players.size() >= ci("min-players", 2)) {
                    state = State.COUNTDOWN;
                    timer = ci("lobby-countdown", 20);
                }
            }
            case COUNTDOWN -> {
                if (players.size() < ci("min-players", 2)) {
                    state = State.WAITING;
                    broadcast("&cNot enough players. Waiting...");
                } else if (timer <= 0) {
                    beginRound();
                } else {
                    if (players.size() >= capacity() && timer > 5) timer = 5; // full lobby: don't wait
                    if (timer <= 5 || timer % 10 == 0) broadcast("&eBattle starts in &f" + timer + "&e...");
                    if (timer <= 5) sound(Sound.BLOCK_NOTE_BLOCK_PLING, 1.0f);
                    timer--;
                }
            }
            case STARTING -> {
                if (timer <= 0) {
                    state = State.GRACE;
                    timer = ci("grace-seconds", 20);
                    title("&6&lFIGHT!", "&7Grace period: " + timer + "s - no PvP");
                    sound(Sound.ENTITY_ENDER_DRAGON_GROWL, 1.0f);
                } else {
                    if (timer <= 5) {
                        title("&e&l" + timer, "");
                        sound(Sound.BLOCK_NOTE_BLOCK_PLING, 1.0f + (5 - timer) * 0.1f);
                    }
                    timer--;
                }
            }
            case GRACE, RUNNING, SHOWDOWN -> roundTick();
            case ENDING -> {
                if (timer <= 0) resetArena();
                else timer--;
            }
        }
        if (state == State.WAITING || state == State.COUNTDOWN) lobbyBar();
        if (spectatorsActive()) spectatorBar();
        updateBoard();
    }

    private void roundTick() {
        roundTime++;
        if (state == State.GRACE) {
            if (timer <= 0) {
                state = State.RUNNING;
                broadcast("&cGrace period over - PvP enabled!");
                sound(Sound.ENTITY_ENDER_DRAGON_GROWL, 1.4f);
            } else {
                timer--;
            }
        }
        int interval = ci("restock-interval", 30);
        if (interval > 0 && roundTime % interval == 0) restock();
        if (music != null && musicLoop > 0 && roundTime % musicLoop == 0) playMusic();
        if (state == State.RUNNING && roundTime >= ci("showdown-after", 600)) startShowdown();
        if (state == State.SHOWDOWN) {
            showdownLeft--;
            if (showdownLeft <= 0) endByTime();
        }
    }

    /** Every server tick: Battle hunger engine and spectator props. */
    public void fastTick() {
        tickCounter++;
        hungerTick();
        if (tickCounter % 2 == 0 && !props.isEmpty()) propTick();
    }

    // ----- hunger engine -----
    public void addExhaustion(Player p, double amount) {
        if (!inRound() || amount <= 0 || !alive.contains(p.getUniqueId())) return;
        hstates.computeIfAbsent(p.getUniqueId(), k -> new HState()).exh += amount;
    }

    public void onJump(Player p) {
        addExhaustion(p, p.isSprinting() ? hunger.sprintJump : hunger.jump);
    }

    private void hungerTick() {
        if (!inRound()) return;
        HungerProfile hp = hunger;
        boolean sprintFix = plugin.getConfig().getBoolean("sprint-fix", true);
        for (UUID id : new ArrayList<>(alive)) { // copy: starvation damage can eliminate a player mid-loop
            Player p = Bukkit.getPlayer(id);
            if (p == null || p.isDead()) continue;
            HState s = hstates.computeIfAbsent(id, k -> new HState());
            Location now = p.getLocation();
            if (s.world == now.getWorld()) {
                double dx = now.getX() - s.x, dz = now.getZ() - s.z;
                double d = Math.sqrt(dx * dx + dz * dz);
                if (d > 0 && d < 3) {
                    if (p.isSprinting()) s.exh += d * hp.sprint;
                    else if (p.isSwimming() || p.isInWater()) s.exh += d * hp.swim;
                    else if (p.isSneaking()) s.exh += d * hp.sneak;
                    else s.exh += d * hp.walk;
                }
            }
            s.world = now.getWorld();
            s.x = now.getX();
            s.z = now.getZ();
            s.exh += hp.idle;
            p.setExhaustion(0f); // vanilla exhaustion is replaced by this engine

            int food = p.getFoodLevel();
            if (hp == HungerProfile.NO_HUNGER) {
                s.exh = 0;
                if (food != 20) p.setFoodLevel(20);
                food = 20;
            } else {
                int before = food;
                while (s.exh >= hp.drop) {
                    s.exh -= hp.drop;
                    food = Math.max(0, food - 1);
                }
                if (food != before) p.setFoodLevel(food);
            }

            s.ticks++;
            if (s.ticks >= hp.healTicks) {
                s.ticks = 0;
                double max = BattlePlugin.maxHealth(p);
                if (hp.healLevel <= 20 && food >= hp.healLevel && p.getHealth() < max) {
                    p.setHealth(Math.min(max, p.getHealth() + 1.0));
                    s.exh += hp.exHeal;
                } else if (hp.starveLevel >= 0 && food <= hp.starveLevel) {
                    p.damage(1.0); // starvation tick (Battle rules, not vanilla)
                }
            }

            if (sprintFix) {
                boolean wantFake = food <= 6 && food > hp.sprintLevel;
                if (wantFake && (!s.fake || tickCounter % 20 == 0)) {
                    BattlePlugin.fakeFood(p, 7);
                    s.fake = true;
                } else if (!wantFake && s.fake) {
                    BattlePlugin.syncFood(p);
                    s.fake = false;
                }
            }
        }
    }

    // ----- round control -----
    public void forceStart() {
        if ((state == State.WAITING || state == State.COUNTDOWN) && !players.isEmpty()) beginRound();
    }

    private void beginRound() {
        if (group != null) {
            Arena target = plugin.pickVariant(this, players.size());
            if (target != null && target != this) {
                transferTo(target);
                return;
            }
        }
        startHere();
    }

    /** Auto map size: players waited here, but the right-sized variant of the map group runs the round. */
    private void transferTo(Arena target) {
        List<UUID> ids = new ArrayList<>(players);
        for (UUID id : ids) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            if (team != null) team.removeEntry(p.getName());
            p.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
        }
        players.clear();
        state = State.WAITING;
        timer = 0;
        resetBoard();
        target.adopt(ids);
    }

    private void adopt(List<UUID> ids) {
        ensureBoard();
        for (UUID id : ids) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            players.add(id);
            plugin.setArena(p, this);
            team.addEntry(p.getName());
            p.setScoreboard(board);
            addToBar(p);
        }
        plugin.refreshVisibility();
        startHere();
    }

    private List<Spot> pickSpawnPoints(int needed) {
        List<Spot> src = (randomSpawn && randomSpawns.size() >= needed)
                ? new ArrayList<>(randomSpawns)
                : new ArrayList<>(spawns);
        Collections.shuffle(src, rnd);
        return src;
    }

    private void startHere() {
        World w = world();
        if (w == null || spawns.isEmpty()) {
            broadcast("&cThis arena has no pedestals set up.");
            state = State.WAITING;
            return;
        }
        activeMode = randomMode
                ? LootTable.Mode.values()[rnd.nextInt(LootTable.Mode.values().length)]
                : lootMode;
        fillChests();
        alive.clear();
        kills.clear();
        lastAttacker.clear();
        lastAttackTime.clear();
        lastRanged.clear();
        damageTaken.clear();
        bowKills.clear();
        opened.clear();
        hstates.clear();
        removeAllProps();

        List<UUID> order = new ArrayList<>(players);
        Collections.shuffle(order, rnd);
        List<Spot> points = pickSpawnPoints(order.size());
        int i = 0;
        for (UUID id : order) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            if (i >= points.size()) {
                leave(p, true);
                continue;
            }
            BattlePlugin.resetPlayer(p, GameMode.SURVIVAL);
            BattlePlugin.setAttackSpeed(p, consolePvp ? 100.0 : 4.0); // console PvP: no attack cooldown
            if (smallInventory) applySmallInventory(p);
            p.teleport(points.get(i++).at(w));
            alive.add(id);
            kills.put(id, 0);
        }
        if (alive.isEmpty()) {
            state = State.WAITING;
            return;
        }
        if (team != null) team.setOption(Team.Option.NAME_TAG_VISIBILITY, Team.OptionStatus.NEVER);
        state = State.STARTING;
        timer = ci("prestart-seconds", 10);
        roundTime = 0;
        title("&6&lBATTLE", "&7Map: " + name);
        playMusic();
    }

    private void startShowdown() {
        state = State.SHOWDOWN;
        showdownLeft = ci("showdown-duration", 120);
        if (team != null) team.setOption(Team.Option.NAME_TAG_VISIBILITY, Team.OptionStatus.ALWAYS);
        title("&c&lSHOWDOWN", "&7Name tags are visible - most kills wins!");
    }

    private void endByTime() {
        int max = -1;
        List<UUID> top = new ArrayList<>();
        for (UUID id : alive) {
            int k = kills.getOrDefault(id, 0);
            if (k > max) {
                max = k;
                top.clear();
            }
            if (k == max) top.add(id);
        }
        endRound(top);
    }

    private void checkWin() {
        if (!inRound()) return;
        if (alive.size() <= 1) endRound(new ArrayList<>(alive));
    }

    private void endRound(List<UUID> winners) {
        if (state == State.ENDING) return;
        state = State.ENDING;
        timer = ci("end-delay", 10);
        stopMusic();
        String names = winners.stream().map(this::nameOf).collect(Collectors.joining(", "));
        if (winners.isEmpty()) title("&cNo winner", "");
        else title("&6" + names, winners.size() == 1 ? "&ewins the Battle!" : "&ewin the Battle!");
        if (fx("winner-fireworks")) for (UUID id : winners) celebrate(id);
        broadcast("&6&lLeaderboard");
        List<Map.Entry<UUID, Integer>> rows = new ArrayList<>(kills.entrySet());
        rows.sort((a, b) -> b.getValue() - a.getValue());
        int rank = 1;
        for (Map.Entry<UUID, Integer> e : rows) {
            broadcast("&e#" + (rank++) + " &f" + nameOf(e.getKey()) + " &7- &c" + e.getValue() + " kills");
        }
        for (UUID id : new HashSet<>(kills.keySet())) {
            boolean won = winners.contains(id);
            int streak = plugin.stats().recordResult(id, won);
            Player p = Bukkit.getPlayer(id);
            if (won && p != null) {
                plugin.stats().award(p, Stats.Ach.THE_STUDENT);
                if (streak >= 3) plugin.stats().award(p, Stats.Ach.HAS_BECOME_THE_MASTER);
            }
        }
    }

    public void resetArena() {
        World w = world();
        stopMusic();
        removeAllProps();
        for (UUID id : new ArrayList<>(players)) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            plugin.setArena(p, null);
            p.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
            BattlePlugin.resetPlayer(p, plugin.hubGameMode());
            p.teleport(plugin.hubSpawn());
        }
        players.clear();
        alive.clear();
        kills.clear();
        lastAttacker.clear();
        lastAttackTime.clear();
        lastRanged.clear();
        damageTaken.clear();
        bowKills.clear();
        opened.clear();
        hstates.clear();
        if (w != null) {
            for (Entity e : w.getEntities()) {
                if (e instanceof Item || e instanceof Projectile || e instanceof TNTPrimed || e instanceof AreaEffectCloud) {
                    e.remove();
                }
            }
        }
        clearChests();
        state = State.WAITING;
        timer = 0;
        roundTime = 0;
        resetBoard();
        plugin.refreshVisibility();
    }

    // ----- hits / eliminations / achievements -----
    public void noteHit(Player victim, Player attacker, boolean ranged) {
        lastAttacker.put(victim.getUniqueId(), attacker.getUniqueId());
        lastAttackTime.put(victim.getUniqueId(), System.currentTimeMillis());
        lastRanged.put(victim.getUniqueId(), ranged);
    }

    public void recordDamage(Player victim, double amount) {
        if (!inRound() || amount <= 0) return;
        double total = damageTaken.merge(victim.getUniqueId(), amount, Double::sum);
        if (total >= 100.0) plugin.stats().award(victim, Stats.Ach.TIS_BUT_A_SCRATCH);
        addExhaustion(victim, hunger.damage);
    }

    private Player recentAttacker(UUID victim) {
        Long t = lastAttackTime.get(victim);
        if (t == null || System.currentTimeMillis() - t > 15_000L) return null;
        UUID a = lastAttacker.get(victim);
        return a == null ? null : Bukkit.getPlayer(a);
    }

    private boolean isMarked(Pos pos) {
        return outer.contains(pos) || special.contains(pos) || center.contains(pos) || fixed.contains(pos);
    }

    /** Called when a player opens a marked chest (for the "Mine!" achievement). */
    public void chestOpened(Player p, Pos pos) {
        if (!inRound() || !alive.contains(p.getUniqueId()) || !isMarked(pos)) return;
        Set<Pos> set = opened.computeIfAbsent(p.getUniqueId(), k -> new HashSet<>());
        set.add(pos);
        if (markedChestCount() > 0 && set.size() >= markedChestCount()) {
            plugin.stats().award(p, Stats.Ach.MINE);
        }
    }

    public void eliminate(Player p, Player killer, boolean dropItems) {
        UUID id = p.getUniqueId();
        if (!alive.remove(id)) return;
        if (killer == null) killer = recentAttacker(id);
        if (killer != null && !killer.getUniqueId().equals(id) && alive.contains(killer.getUniqueId())) {
            UUID kid = killer.getUniqueId();
            kills.merge(kid, 1, Integer::sum);
            plugin.stats().addKills(kid, 1);
            if (Boolean.TRUE.equals(lastRanged.get(id)) && bowKills.merge(kid, 1, Integer::sum) >= 2) {
                plugin.stats().award(killer, Stats.Ach.CUPID);
            }
            if (killer.getFoodLevel() <= 0) plugin.stats().award(killer, Stats.Ach.HUNGER_PAIN);
        } else {
            killer = null;
        }
        World w = world();
        Location loc = p.getLocation();
        if (w != null && loc.getY() < w.getMinHeight() + 5 && !spawns.isEmpty()) {
            loc = spawns.get(0).at(w);
        }
        if (dropItems && w != null) {
            for (ItemStack it : p.getInventory().getContents()) {
                if (it != null && it.getType() != Material.AIR && !isPlaceholder(it)) w.dropItemNaturally(loc, it);
            }
            p.getInventory().clear();
        }
        broadcast(killer != null
                ? "&c" + p.getName() + " &7was eliminated by &e" + killer.getName()
                : "&c" + p.getName() + " &7was eliminated.");
        if (w != null && fx("death-lightning")) w.strikeLightningEffect(loc);
        if (!p.isDead()) {
            p.setHealth(BattlePlugin.maxHealth(p));
            p.setFireTicks(0);
            p.setFoodLevel(20);
            BattlePlugin.syncFood(p);
            p.showTitle(Title.title(BattlePlugin.c("&c&lELIMINATED"), BattlePlugin.c("&7You are now spectating"),
                    Title.Times.times(Duration.ofMillis(100), Duration.ofMillis(1500), Duration.ofMillis(300))));
            p.getActivePotionEffects().forEach(e -> p.removePotionEffect(e.getType()));
            spectate(p);
            if (w != null && p.getLocation().getY() < w.getMinHeight() + 5) p.teleport(spectatorSpawn());
        }
        checkWin();
    }

    public Location spectatorSpawn() {
        World w = world();
        if (spectatorSpot != null) return spectatorSpot.at(w);
        if (!spawns.isEmpty()) return spawns.get(0).at(w).add(0, 4, 0);
        return lobby != null ? lobby.at(w) : plugin.hubSpawn();
    }

    // ----- spectators (bat / parrot / vex / head / invisible) -----
    public void spectate(Player p) {
        p.setGameMode(GameMode.SPECTATOR);
        removeProp(p.getUniqueId());
        spawnProp(p);
    }

    private void spawnProp(Player p) {
        SpecStyle st = effectiveStyle();
        World w = world();
        if (st == SpecStyle.INVISIBLE || w == null) return;
        Location l = p.getLocation();
        Entity e = null;
        switch (st) {
            case BAT -> {
                Bat b = w.spawn(l, Bat.class);
                b.setAwake(true);
                prepare(b);
                e = b;
            }
            case PARROT -> {
                Parrot b = w.spawn(l, Parrot.class);
                prepare(b);
                e = b;
            }
            case VEX -> {
                Vex b = w.spawn(l, Vex.class);
                prepare(b);
                e = b;
            }
            case HEAD -> {
                ItemDisplay d = w.spawn(l, ItemDisplay.class);
                ItemStack head = new ItemStack(Material.PLAYER_HEAD);
                if (head.getItemMeta() instanceof SkullMeta sm) {
                    sm.setOwningPlayer(p);
                    head.setItemMeta(sm);
                }
                d.setItemStack(head);
                d.setGravity(false);
                e = d;
            }
            default -> { }
        }
        if (e == null) return;
        props.put(p.getUniqueId(), e);
        plugin.propIds().add(e.getUniqueId());
        p.hideEntity(plugin, e); // you don't see your own model
    }

    private void prepare(LivingEntity le) {
        le.setAI(false);
        le.setSilent(true);
        le.setInvulnerable(true);
        le.setCollidable(false);
        le.setPersistent(false);
        le.setGravity(false);
    }

    private void propTick() {
        for (Map.Entry<UUID, Entity> en : new ArrayList<>(props.entrySet())) {
            Player p = Bukkit.getPlayer(en.getKey());
            Entity e = en.getValue();
            if (p == null || !p.isOnline() || !e.isValid()) {
                removeProp(en.getKey());
                continue;
            }
            e.teleport(p.getLocation().add(0, 0.3, 0));
        }
    }

    private void removeProp(UUID id) {
        Entity e = props.remove(id);
        if (e != null) {
            plugin.propIds().remove(e.getUniqueId());
            e.remove();
        }
    }

    private void removeAllProps() {
        for (UUID id : new ArrayList<>(props.keySet())) removeProp(id);
    }

    // ----- chests -----
    private Inventory invAt(Pos pos) {
        World w = world();
        if (w == null) return null;
        Block b = w.getBlockAt(pos.x(), pos.y(), pos.z());
        if (b.getState() instanceof Chest c) return c.getBlockInventory();
        if (b.getState() instanceof Container c) return c.getInventory();
        return null;
    }

    private void fillChests() {
        LootTable loot = plugin.loot();
        for (Pos p : outer) {
            Inventory inv = invAt(p);
            if (inv != null) { inv.clear(); loot.fillOuter(inv, activeMode); }
        }
        for (Pos p : special) {
            Inventory inv = invAt(p);
            if (inv != null) { inv.clear(); loot.fillSpecial(inv, activeMode); }
        }
        for (Pos p : center) {
            Inventory inv = invAt(p);
            if (inv != null) { inv.clear(); loot.fillCenterStart(inv, activeMode); }
        }
        for (Pos p : fixed) {
            Inventory inv = invAt(p);
            if (inv != null) { inv.clear(); loot.fillFixed(inv); }
        }
    }

    private void clearChests() {
        List<Pos> all = new ArrayList<>();
        all.addAll(outer);
        all.addAll(special);
        all.addAll(center);
        all.addAll(fixed);
        for (Pos p : all) {
            Inventory inv = invAt(p);
            if (inv != null) inv.clear();
        }
    }

    private void restock() {
        List<Pos> all = new ArrayList<>();
        all.addAll(outer);
        all.addAll(special);
        all.addAll(center);
        Collections.shuffle(all, rnd);
        int count = ci("restock-chests", 4);
        double skip = plugin.getConfig().getDouble("restock-nearby-skip", 0.7);
        int done = 0;
        for (Pos pos : all) {
            if (done >= count) break;
            if (playerNear(pos) && rnd.nextDouble() < skip) continue;
            Inventory inv = invAt(pos);
            if (inv == null) continue;
            if (center.contains(pos)) {
                plugin.loot().refillCenter(inv, activeMode);
            } else {
                inv.clear();
                if (special.contains(pos)) plugin.loot().fillSpecial(inv, activeMode);
                else plugin.loot().fillOuter(inv, activeMode);
            }
            if (fx("restock-particles")) sparkle(pos);
            done++;
        }
    }

    private void sparkle(Pos pos) {
        World w = world();
        if (w == null) return;
        w.spawnParticle(Particle.END_ROD, new Location(w, pos.x() + 0.5, pos.y() + 1.2, pos.z() + 0.5),
                14, 0.25, 0.25, 0.25, 0.02);
    }

    private boolean playerNear(Pos pos) {
        World w = world();
        double r = plugin.getConfig().getDouble("restock-nearby-radius", 6);
        for (UUID id : alive) {
            Player p = Bukkit.getPlayer(id);
            if (p == null || p.getWorld() != w) continue;
            Location l = p.getLocation();
            double dx = l.getX() - (pos.x() + 0.5), dy = l.getY() - pos.y(), dz = l.getZ() - (pos.z() + 0.5);
            if (dx * dx + dy * dy + dz * dz < r * r) return true;
        }
        return false;
    }

    // ----- music -----
    private void playMusic() {
        if (music == null) return;
        forEachPlayer(p -> p.playSound(p.getLocation(), music, SoundCategory.MUSIC, 1.0f, 1.0f));
    }

    private void stopMusic() {
        if (music == null) return;
        forEachPlayer(p -> p.stopSound(music, SoundCategory.MUSIC));
    }

    // ----- messaging / board -----
    private String nameOf(UUID id) {
        Player p = Bukkit.getPlayer(id);
        if (p != null) return p.getName();
        String n = Bukkit.getOfflinePlayer(id).getName();
        return n == null ? "Unknown" : n;
    }

    private void forEachPlayer(Consumer<Player> f) {
        for (UUID id : new ArrayList<>(players)) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) f.accept(p);
        }
    }

    public void broadcast(String msg) {
        Component c = BattlePlugin.c("&6[Battle] &r" + msg);
        forEachPlayer(p -> p.sendMessage(c));
    }

    private void title(String main, String sub) {
        Title t = Title.title(BattlePlugin.c(main), BattlePlugin.c(sub),
                Title.Times.times(Duration.ofMillis(100), Duration.ofMillis(800), Duration.ofMillis(150)));
        forEachPlayer(p -> p.showTitle(t));
    }

    private boolean fx(String key) { return plugin.getConfig().getBoolean(key, true); }

    private void sound(Sound s, float pitch) {
        forEachPlayer(p -> p.playSound(p.getLocation(), s, 0.8f, pitch));
    }

    private void celebrate(UUID id) {
        new BukkitRunnable() {
            int n = 0;

            @Override
            public void run() {
                Player p = Bukkit.getPlayer(id);
                if (p == null || !p.isOnline() || n++ >= 8 || state != State.ENDING) {
                    cancel();
                    return;
                }
                Location l = p.getLocation().add(rnd.nextDouble() * 4 - 2, 2.5, rnd.nextDouble() * 4 - 2);
                Firework fw = l.getWorld().spawn(l, Firework.class);
                FireworkMeta m = fw.getFireworkMeta();
                m.addEffect(FireworkEffect.builder()
                        .with(FireworkEffect.Type.BALL_LARGE)
                        .withColor(Color.fromRGB(255, 170, 0), Color.fromRGB(255, 255, 85))
                        .withFade(Color.WHITE)
                        .flicker(true)
                        .trail(true)
                        .build());
                fw.setFireworkMeta(m);
                fw.detonate();
            }
        }.runTaskTimer(plugin, 0L, 10L);
    }

    // ----- lobby "filling squares" (like the console waiting lobby) -----
    private static final String[] SQUARE_COLORS = {"c", "e", "a", "b", "d", "9", "6", "5"};

    private void lobbyBar() {
        if (state != State.WAITING && state != State.COUNTDOWN) return;
        int cap = Math.max(capacity(), players.size());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cap; i++) {
            if (i < players.size()) sb.append('&').append(SQUARE_COLORS[i % SQUARE_COLORS.length]).append("\u25A0 ");
            else sb.append("&8\u25A0 ");
        }
        sb.append("&7 ").append(players.size()).append("/").append(cap);
        Component line = BattlePlugin.c(sb.toString());
        forEachPlayer(p -> p.sendActionBar(line));
    }

    private void spectatorBar() {
        Component line = BattlePlugin.c("&7Spectating &8| &a" + alive.size() + " &7alive");
        forEachPlayer(p -> {
            if (!alive.contains(p.getUniqueId())) p.sendActionBar(line);
        });
    }

    // ----- scoreboard (flicker-free: one team per line) and boss bar -----
    private void ensureBoard() {
        if (board != null) return;
        board = Bukkit.getScoreboardManager().getNewScoreboard();
        team = board.registerNewTeam("battle");
        team.setOption(Team.Option.NAME_TAG_VISIBILITY, Team.OptionStatus.NEVER);
        objective = board.registerNewObjective("battle", Criteria.DUMMY, Component.text("BATTLE", NamedTextColor.GOLD));
        objective.setDisplaySlot(DisplaySlot.SIDEBAR);
        for (int i = 0; i < MAX_LINES; i++) {
            lineEntries[i] = "\u00a7" + Integer.toHexString(i) + "\u00a7r";
            lineTeams[i] = board.registerNewTeam("line" + i);
            lineTeams[i].addEntry(lineEntries[i]);
        }
        bar = Bukkit.createBossBar("", BarColor.YELLOW, BarStyle.SOLID);
    }

    private void addToBar(Player p) {
        if (bar != null && fx("boss-bar")) bar.addPlayer(p);
    }

    private void resetBoard() {
        if (bar != null) bar.removeAll();
        bar = null;
        board = null;
        team = null;
        objective = null;
        lastLines = List.of();
    }

    private static String fmt(int s) { return String.format("%d:%02d", s / 60, s % 60); }

    private static double clamp(double v) { return Math.max(0.0, Math.min(1.0, v)); }

    private void updateBar() {
        if (bar == null || !fx("boss-bar")) return;
        String title = "";
        BarColor color = BarColor.WHITE;
        double prog = 1.0;
        switch (state) {
            case WAITING -> {
                title = "\u00a7eWaiting for players (" + players.size() + "/" + capacity() + ")";
                color = BarColor.YELLOW;
                prog = capacity() == 0 ? 0 : clamp((double) players.size() / capacity());
            }
            case COUNTDOWN -> {
                title = "\u00a7aStarting in " + timer + "s";
                color = BarColor.GREEN;
                prog = clamp(timer / (double) Math.max(1, ci("lobby-countdown", 20)));
            }
            case STARTING -> {
                title = "\u00a76Get ready!";
                color = BarColor.GREEN;
            }
            case GRACE -> {
                title = "\u00a7bGrace period: " + timer + "s";
                color = BarColor.BLUE;
                prog = clamp(timer / (double) Math.max(1, ci("grace-seconds", 20)));
            }
            case RUNNING -> {
                int total = ci("showdown-after", 600);
                int left = Math.max(0, total - roundTime);
                title = "\u00a7fShowdown in " + fmt(left);
                color = BarColor.WHITE;
                prog = clamp(left / (double) Math.max(1, total));
            }
            case SHOWDOWN -> {
                title = "\u00a7c\u00a7lSHOWDOWN \u00a7f" + fmt(Math.max(0, showdownLeft));
                color = BarColor.RED;
                prog = clamp(showdownLeft / (double) Math.max(1, ci("showdown-duration", 120)));
            }
            default -> {
                title = "\u00a76Round over";
                color = BarColor.PURPLE;
            }
        }
        bar.setTitle(title);
        bar.setColor(color);
        bar.setProgress(prog);
    }

    private void updateBoard() {
        if (board == null) return;
        updateBar();
        List<String> lines = new ArrayList<>();
        lines.add("\u00a77Map: \u00a7f" + name);
        switch (state) {
            case WAITING -> {
                lines.add("\u00a77Players: \u00a7f" + players.size() + "/" + capacity());
                lines.add("\u00a7eWaiting for players");
            }
            case COUNTDOWN -> {
                lines.add("\u00a77Players: \u00a7f" + players.size() + "/" + capacity());
                lines.add("\u00a7eStarting in \u00a7f" + timer + "s");
            }
            case STARTING -> lines.add("\u00a7eGet ready: \u00a7f" + timer);
            case GRACE -> {
                lines.add("\u00a7aAlive: \u00a7f" + alive.size());
                lines.add("\u00a7bGrace: \u00a7f" + timer + "s");
            }
            case RUNNING -> {
                lines.add("\u00a7aAlive: \u00a7f" + alive.size());
                lines.add("\u00a77Time: \u00a7f" + fmt(roundTime));
            }
            case SHOWDOWN -> {
                lines.add("\u00a7aAlive: \u00a7f" + alive.size());
                lines.add("\u00a7cShowdown: \u00a7f" + fmt(Math.max(0, showdownLeft)));
            }
            case ENDING -> lines.add("\u00a76Round over");
        }
        if (lines.equals(lastLines)) return;
        LegacyComponentSerializer ser = LegacyComponentSerializer.legacySection();
        for (int i = 0; i < MAX_LINES; i++) {
            if (i < lines.size()) {
                lineTeams[i].prefix(ser.deserialize(lines.get(i)));
                objective.getScore(lineEntries[i]).setScore(lines.size() - i);
            } else {
                board.resetScores(lineEntries[i]);
            }
        }
        lastLines = lines;
    }
}
