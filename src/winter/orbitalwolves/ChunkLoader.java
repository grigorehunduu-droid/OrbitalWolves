package winter.orbitalwolves;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

/**
 * /chunkload: keep an area (e.g. an iron farm) loaded and running forever,
 * even with nobody online, and again after every restart.
 * Saved in config.yml under chunk-loaders as "name,world,chunkX,chunkZ,radius".
 */
final class ChunkLoader implements CommandExecutor, TabCompleter {

    private record Spot(String name, String world, int cx, int cz, int r) {
        String save() { return name + "," + world + "," + cx + "," + cz + "," + r; }
        int size() { return 2 * r + 1; }
        boolean contains(String w, int x, int z) { return world.equals(w) && Math.abs(x - cx) <= r && Math.abs(z - cz) <= r; }
        static Spot parse(String s) {
            String[] p = s.split(",");
            if (p.length < 5) return null;
            try { return new Spot(p[0], p[1], Integer.parseInt(p[2]), Integer.parseInt(p[3]), Integer.parseInt(p[4])); }
            catch (NumberFormatException e) { return null; }
        }
    }

    private final OrbitalWolves plugin;
    private final PearlTrap trap;

    ChunkLoader(OrbitalWolves plugin, PearlTrap trap) {
        this.plugin = plugin;
        this.trap = trap;
        trap.afterLoad = this::addAll; // the pearl trap clears tickets when it reloads; add ours back each time
        addAll();
    }

    private List<Spot> spots() {
        List<Spot> out = new ArrayList<>();
        for (String s : plugin.getConfig().getStringList("chunk-loaders")) { Spot sp = Spot.parse(s); if (sp != null) out.add(sp); }
        return out;
    }

    private void save(List<Spot> list) {
        List<String> raw = new ArrayList<>();
        for (Spot s : list) raw.add(s.save());
        plugin.getConfig().set("chunk-loaders", raw);
        plugin.saveConfig();
    }

    /** True if a /chunkload area or the pearl trap needs this chunk (so other code must not drop its ticket). */
    static boolean kept(OrbitalWolves plugin, World w, int x, int z) {
        if (RealmGuards.keeps(w, x, z)) return true; // a guarded realm
        for (String s : plugin.getConfig().getStringList("chunk-loaders")) {
            Spot sp = Spot.parse(s);
            if (sp != null && sp.contains(w.getName(), x, z)) return true;
        }
        var t = plugin.getConfig().getConfigurationSection("pearl-trap");
        return t != null && w.getName().equals(t.getString("world", "world"))
                && ((int) Math.floor(t.getDouble("x")) >> 4) == x && ((int) Math.floor(t.getDouble("z")) >> 4) == z;
    }

    /** Every chunk gets its own ticket, so the whole square fully runs (mobs, villagers, redstone). */
    void addAll() {
        int n = 0;
        for (Spot s : spots()) {
            World w = Bukkit.getWorld(s.world());
            if (w == null) continue;
            for (int x = -s.r(); x <= s.r(); x++)
                for (int z = -s.r(); z <= s.r(); z++) { w.addPluginChunkTicket(s.cx() + x, s.cz() + z, plugin); n++; }
        }
        if (n > 0) plugin.getLogger().info("[chunkload] keeping " + n + " chunks loaded");
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        String sub = a.length > 0 ? a[0].toLowerCase(Locale.ROOT) : "list";
        List<Spot> list = spots();
        switch (sub) {
            case "add" -> {
                if (!(s instanceof Player p)) { s.sendMessage("§cStand in the place in game."); return true; }
                String name = a.length > 1 ? a[1].replace(",", "") : "farm" + (list.size() + 1);
                int r = 1;
                if (a.length > 2) try { r = Math.max(0, Math.min(4, Integer.parseInt(a[2]))); } catch (NumberFormatException ignored) { }
                for (Spot sp : list) if (sp.name().equalsIgnoreCase(name)) { s.sendMessage("§cThere is already one called " + name + "."); return true; }
                Chunk c = p.getLocation().getChunk();
                Spot sp = new Spot(name, p.getWorld().getName(), c.getX(), c.getZ(), r);
                list.add(sp);
                save(list);
                addAll();
                s.sendMessage("§aNow keeping §f" + name + "§a loaded forever: " + sp.size() + "x" + sp.size()
                        + " chunks around you (" + (sp.size() * sp.size()) + " chunks), blocks "
                        + ((c.getX() - r) * 16) + " " + ((c.getZ() - r) * 16) + " to "
                        + ((c.getX() + r) * 16 + 15) + " " + ((c.getZ() + r) * 16 + 15) + ".");
                s.sendMessage("§7Press F3+G to see chunk borders and check your farm is inside.");
            }
            case "remove" -> {
                Spot gone = null;
                if (a.length > 1) { for (Spot sp : list) if (sp.name().equalsIgnoreCase(a[1])) gone = sp; }
                else if (s instanceof Player p) {
                    Chunk c = p.getLocation().getChunk();
                    for (Spot sp : list) if (sp.contains(p.getWorld().getName(), c.getX(), c.getZ())) gone = sp;
                }
                if (gone == null) { s.sendMessage("§cNo loaded area found. Use /chunkload list."); return true; }
                list.remove(gone);
                save(list);
                trap.load(); // clears all our tickets, re-adds the trap chunk, then afterLoad re-adds the rest
                s.sendMessage("§eStopped keeping §f" + gone.name() + "§e loaded.");
            }
            default -> {
                if (list.isEmpty()) { s.sendMessage("§7Nothing kept loaded. Stand in your farm and use §f/chunkload add <name> [radius]"); return true; }
                s.sendMessage("§bKept loaded forever:");
                for (Spot sp : list)
                    s.sendMessage("§f- " + sp.name() + " §7(" + sp.world() + ", " + sp.size() + "x" + sp.size() + " chunks, middle at block "
                            + (sp.cx() * 16 + 8) + " " + (sp.cz() * 16 + 8) + ")");
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) out.addAll(List.of("add", "remove", "list"));
        else if (a.length == 2 && a[0].equalsIgnoreCase("remove")) for (Spot sp : spots()) out.add(sp.name());
        else if (a.length == 2 && a[0].equalsIgnoreCase("add")) out.add("ironfarm");
        else if (a.length == 3 && a[0].equalsIgnoreCase("add")) out.addAll(List.of("1", "2", "3"));
        String last = a.length == 0 ? "" : a[a.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(x -> !x.toLowerCase(Locale.ROOT).startsWith(last));
        return out;
    }
}
