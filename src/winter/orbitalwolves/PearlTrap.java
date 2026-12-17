package winter.orbitalwolves;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.BubbleColumn;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.util.Vector;

/**
 * Keeps one ender pearl per online player floating in the owner's bubble-column trap.
 * Only refills while the trap is armed (an upward bubble column right under the pearls),
 * so once the switch drains it, nobody gets pulled again and again.
 */
final class PearlTrap implements Listener, CommandExecutor, TabCompleter {

    private final OrbitalWolves plugin;
    private boolean enabled;
    private Location spot;
    private final Set<String> exclude = new HashSet<>();

    PearlTrap(OrbitalWolves plugin) {
        this.plugin = plugin;
        load();
        Bukkit.getScheduler().runTaskTimer(plugin, this::fillAll, 200L, 600L); // every 30 s
    }

    void load() {
        for (World w : Bukkit.getWorlds()) w.removePluginChunkTickets(plugin);
        FileConfiguration c = plugin.getConfig();
        enabled = c.getBoolean("pearl-trap.enabled", true);
        exclude.clear();
        for (String n : c.getStringList("pearl-trap.exclude")) exclude.add(n.toLowerCase());
        World w = Bukkit.getWorld(c.getString("pearl-trap.world", "world"));
        spot = w == null ? null : new Location(w,
                c.getDouble("pearl-trap.x", 990.5), c.getDouble("pearl-trap.y", -61.0), c.getDouble("pearl-trap.z", -1448.5));
        // Keep the trap's chunk loaded so the pearls and the redstone always work.
        if (spot != null) w.addPluginChunkTicket(spot.getBlockX() >> 4, spot.getBlockZ() >> 4, plugin);
        if (afterLoad != null) afterLoad.run();
    }

    /** Runs after tickets are reset, so other chunk loaders (ChunkLoader) can add theirs back. */
    Runnable afterLoad;

    /** Armed = upward bubble column (soul sand) right under where the pearls float. */
    boolean armed() {
        if (spot == null) return false;
        Block b = spot.getBlock().getRelative(0, -1, 0);
        return b.getType() == Material.BUBBLE_COLUMN && b.getBlockData() instanceof BubbleColumn bc && !bc.isDrag();
    }

    private boolean hasPearl(UUID id) {
        for (Entity e : spot.getWorld().getNearbyEntities(spot, 3, 3, 3)) {
            if (e instanceof EnderPearl p && id.equals(p.getOwnerUniqueId())) return true;
        }
        return false;
    }

    /** Returns true if a new pearl was added for this player. */
    boolean fill(Player p) {
        if (!enabled || spot == null || !p.isOnline() || exclude.contains(p.getName().toLowerCase())) return false;
        if (!spot.getChunk().isEntitiesLoaded() || !armed() || hasPearl(p.getUniqueId())) return false;
        spot.getWorld().spawn(spot, EnderPearl.class, e -> {
            e.setShooter(p);
            e.setVelocity(new Vector());
        });
        plugin.getLogger().info("Pearl trap: added a pearl for " + p.getName());
        return true;
    }

    int fillAll() {
        int n = 0;
        for (Player p : Bukkit.getOnlinePlayers()) if (fill(p)) n++;
        return n;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        // Wait a bit: Minecraft puts a returning player's saved pearls back right after they join.
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> fill(p), 80L);
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> fill(p), 40L);
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        String sub = a.length == 0 ? "status" : a[0].toLowerCase();
        switch (sub) {
            case "on", "off" -> {
                plugin.getConfig().set("pearl-trap.enabled", sub.equals("on"));
                plugin.saveConfig();
                load();
                s.sendMessage("§dPearl trap refill: " + (enabled ? "§aON" : "§cOFF"));
            }
            case "fill" -> s.sendMessage("§dAdded " + fillAll() + " pearl(s)." + (armed() ? "" : " §c(trap not armed: no bubble column)"));
            default -> {
                int count = 0;
                if (spot != null && spot.getChunk().isEntitiesLoaded())
                    for (Entity e : spot.getWorld().getNearbyEntities(spot, 3, 3, 3)) if (e instanceof EnderPearl) count++;
                s.sendMessage("§dPearl trap: " + (enabled ? "§aON" : "§cOFF") + "§d, armed: " + (armed() ? "§ayes" : "§cno")
                        + "§d, pearls there: §f" + count);
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        return a.length == 1 ? List.of("status", "fill", "on", "off") : List.of();
    }
}
