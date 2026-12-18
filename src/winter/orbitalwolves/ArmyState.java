package winter.orbitalwolves;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/**
 * The fighting bots (Nulls, Commanders, Royal Guards, the Supreme, Wraiths, Assassins) are saved to army-state.yml
 * and come back after a restart - when their owner is online (right away) or when the owner joins.
 * Workers have their own save (Workers), Realm Guards respawn by themselves, backups/mirrors are never kept.
 */
final class ArmyState implements Listener {

    private final OrbitalWolves plugin;
    private final NullRod rod;
    private final File file;
    private final Map<UUID, List<String>> waiting = new HashMap<>();
    private boolean restored;

    ArmyState(OrbitalWolves plugin, NullRod rod) {
        this.plugin = plugin;
        this.rod = rod;
        this.file = new File(plugin.getDataFolder(), "army-state.yml");
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskLater(plugin, this::restore, 120L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::save, 1200L, 1200L);
    }

    private boolean on() { return rod.cfg().getBoolean("remember-after-restart", true); }

    private static String type(NullRod.Pair p) {
        if (p.worker || p.realm != null || p.mirror || p.backupFor != null || p.expireAt > 0) return null;
        if (!p.body.isValid() || p.body.isDead()) return null;
        if (p.supreme) return "supreme";
        if (p.wraith) return "wraith";
        if (p.assassin) return "assassin";
        if (p.royal) return p.commander ? "royal-captain" : "royal";
        return p.commander ? "commander" : "null";
    }

    void save() {
        if (!restored || !on()) return;
        YamlConfiguration y = new YamlConfiguration();
        Map<UUID, List<String>> out = new HashMap<>();
        for (var en : waiting.entrySet()) out.put(en.getKey(), new ArrayList<>(en.getValue())); // owners not back yet: keep as it was
        for (NullRod.Pair p : rod.pairs()) {
            String t = type(p);
            if (t == null || waiting.containsKey(p.owner)) continue;
            Location l = p.body.getLocation();
            out.computeIfAbsent(p.owner, k -> new ArrayList<>()).add(t + "," + l.getWorld().getName() + ","
                    + Math.round(l.getX() * 10) / 10.0 + "," + Math.round(l.getY() * 10) / 10.0 + "," + Math.round(l.getZ() * 10) / 10.0 + "," + p.kills);
        }
        for (var en : out.entrySet()) y.set(en.getKey().toString(), en.getValue());
        try { y.save(file); } catch (Exception ex) { plugin.getLogger().warning("could not save army-state.yml: " + ex.getMessage()); }
    }

    private void restore() {
        restored = true;
        if (!on() || !file.isFile()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        for (String k : y.getKeys(false)) {
            try { waiting.put(UUID.fromString(k), y.getStringList(k)); } catch (IllegalArgumentException ignored) { }
        }
        for (Player p : Bukkit.getOnlinePlayers()) restoreFor(p);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (restored && waiting.containsKey(p.getUniqueId())) Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) restoreFor(p); }, 80L);
    }

    private void restoreFor(Player owner) {
        List<String> list = waiting.remove(owner.getUniqueId());
        if (list == null || list.isEmpty()) return;
        int n = 0, wraiths = 0, assassins = 0;
        boolean supremeDone = false;
        for (String s : list) {
            String[] a = s.split(",");
            if (a.length < 6) continue;
            World w = Bukkit.getWorld(a[1]);
            Location l;
            try { l = w == null ? owner.getLocation() : new Location(w, Double.parseDouble(a[2]), Double.parseDouble(a[3]), Double.parseDouble(a[4])); }
            catch (NumberFormatException ex) { l = owner.getLocation(); }
            int kills;
            try { kills = Integer.parseInt(a[5].trim()); } catch (NumberFormatException ex) { kills = 0; }
            l.getChunk().load();
            NullRod.Pair made;
            try {
                made = switch (a[0]) {
                    case "supreme" -> { if (supremeDone) yield null; supremeDone = true; yield rod.summonSupremeAt(owner, l); }
                    case "wraith" -> rod.spawnWraith(owner, l, wraiths++);
                    case "assassin" -> rod.spawnAssassin(owner, l, assassins++);
                    case "royal-captain" -> rod.summonCommanderAt(owner, l, true);
                    case "royal" -> rod.summonNullAt(owner, l, true);
                    case "commander" -> rod.summonCommanderAt(owner, l, false);
                    default -> rod.summonNullAt(owner, l, false);
                };
            } catch (Exception ex) { plugin.getLogger().warning("could not bring back a " + a[0] + ": " + ex); made = null; }
            if (made == null) continue;
            if (kills > 0 && rod.squad != null) rod.squad.restoreRank(made, kills);
            n++;
        }
        if (n > 0) owner.sendMessage("§5Back after the restart: " + n + " of your Nulls.");
        save();
    }
}
