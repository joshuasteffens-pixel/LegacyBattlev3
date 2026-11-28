package com.legacycraft.battle;

import org.bukkit.Sound;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

/** Persistent win/kill stats and the Legacy Battle achievements, stored in stats.yml. */
public final class Stats {

    public enum Ach {
        THE_STUDENT("The Student", "Win a Battle game"),
        HAS_BECOME_THE_MASTER("...has become the master", "Win 3 Battle games in a row"),
        TIS_BUT_A_SCRATCH("'Tis but a scratch", "Take 100 damage in a single round"),
        CUPID("Cupid", "Kill 2 players in a round using a bow and arrow"),
        HUNGER_PAIN("Hunger Pain", "While starving, kill a player"),
        MINE("Mine!", "Open every chest in an arena in one round");

        public final String title;
        public final String description;

        Ach(String title, String description) {
            this.title = title;
            this.description = description;
        }
    }

    private final File file;
    private final YamlConfiguration yaml;
    private final Logger log;

    public Stats(File file, Logger log) {
        this.file = file;
        this.log = log;
        this.yaml = YamlConfiguration.loadConfiguration(file);
    }

    private String key(UUID id, String field) { return "players." + id + "." + field; }

    private void save() {
        try {
            yaml.save(file);
        } catch (IOException e) {
            log.warning("Could not save stats.yml: " + e.getMessage());
        }
    }

    public boolean has(UUID id, Ach a) {
        return yaml.getStringList(key(id, "achievements")).contains(a.name());
    }

    /** Unlocks the achievement the first time only; returns true if it was newly unlocked. */
    public boolean award(Player p, Ach a) {
        if (p == null || has(p.getUniqueId(), a)) return false;
        List<String> list = yaml.getStringList(key(p.getUniqueId(), "achievements"));
        list.add(a.name());
        yaml.set(key(p.getUniqueId(), "achievements"), list);
        save();
        p.sendMessage(BattlePlugin.c("&a&lAchievement unlocked: &e" + a.title + " &7- " + a.description));
        p.playSound(p.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1.0f, 1.0f);
        return true;
    }

    public void addKills(UUID id, int n) {
        yaml.set(key(id, "kills"), yaml.getInt(key(id, "kills")) + n);
        save();
    }

    /** Records a finished round and returns the player's current win streak. */
    public int recordResult(UUID id, boolean won) {
        int streak = won ? yaml.getInt(key(id, "streak")) + 1 : 0;
        yaml.set(key(id, "streak"), streak);
        yaml.set(key(id, "games"), yaml.getInt(key(id, "games")) + 1);
        if (won) yaml.set(key(id, "wins"), yaml.getInt(key(id, "wins")) + 1);
        save();
        return streak;
    }

    public int wins(UUID id) { return yaml.getInt(key(id, "wins")); }
    public int games(UUID id) { return yaml.getInt(key(id, "games")); }
    public int kills(UUID id) { return yaml.getInt(key(id, "kills")); }
    public int streak(UUID id) { return yaml.getInt(key(id, "streak")); }
}
