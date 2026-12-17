package winter.orbitalwolves;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.Axis;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Orientable;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPortalEnterEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.util.Vector;

/**
 * /nullrod invasion: the sky goes dark, nether portals rise in a ring around you, a full Null legion
 * marches out of them (one mace Commander per portal), then the portals crumble and the ground is put back.
 */
final class Invasion implements Listener {

    private final OrbitalWolves plugin;
    private final NullRod rod;
    /** Every block a portal changed -> what was there before. */
    private final Map<Block, BlockData> saved = new LinkedHashMap<>();
    private final Map<UUID, Long> cooldown = new HashMap<>();
    private final List<Runnable> weatherBack = new ArrayList<>();

    Invasion(OrbitalWolves plugin, NullRod rod) {
        this.plugin = plugin;
        this.rod = rod;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    private ConfigurationSection c() {
        ConfigurationSection s = rod.cfg().getConfigurationSection("invasion");
        return s != null ? s : rod.cfg().createSection("invasion");
    }

    private record Portal(Location base, Vector along, Vector toOwner, List<Block> frame, List<Block> inside) { }

    void start(Player p) {
        long now = System.currentTimeMillis(), cd = c().getLong("cooldown-seconds", 60) * 1000L;
        Long last = cooldown.get(p.getUniqueId());
        if (last != null && now - last < cd) { p.sendMessage("§cThe portals are still cooling down (" + (cd - (now - last)) / 1000 + " s)."); return; }
        int portals = Math.max(1, c().getInt("portals", 6)), nulls = Math.max(1, c().getInt("nulls", 100));
        double radius = c().getDouble("radius", 15);
        World w = p.getWorld();
        Location me = p.getLocation();
        List<Portal> list = new ArrayList<>();
        double start = Math.toRadians(me.getYaw()); // first portal in front of you
        for (int i = 0; i < portals; i++) {
            Portal po = null;
            for (int tryAng = 0; tryAng < 5 && po == null; tryAng++) {
                double ang = start + i * (Math.PI * 2 / portals) + (tryAng == 0 ? 0 : (tryAng % 2 == 0 ? 1 : -1) * 0.12 * ((tryAng + 1) / 2));
                double r = radius + (tryAng >= 3 ? -4 : 0);
                po = plan(w, me, ang, r);
            }
            if (po != null) list.add(po);
        }
        if (list.isEmpty()) { p.sendMessage("§cNo room for portals here (too many chests or no ground around you)."); return; }
        cooldown.put(p.getUniqueId(), now);

        // dark sky + thunder
        if (c().getBoolean("dark-sky", true) && w.getEnvironment() == World.Environment.NORMAL) {
            boolean storm = w.hasStorm(), thunder = w.isThundering();
            int wd = w.getWeatherDuration(), td = w.getThunderDuration(), cl = w.getClearWeatherDuration();
            w.setStorm(true);
            w.setThundering(true);
            weatherBack.add(() -> {
                w.setStorm(storm);
                w.setThundering(thunder);
                if (storm) w.setWeatherDuration(Math.max(20, wd)); else w.setClearWeatherDuration(Math.max(20, cl));
                if (thunder) w.setThunderDuration(Math.max(20, td));
            });
        }
        for (Player pl : w.getPlayers()) if (pl.getLocation().distanceSquared(me) < 96 * 96) {
            pl.showTitle(Title.title(Component.text("THE NULL ARE COMING", NamedTextColor.DARK_PURPLE), Component.text("the portals are opening", NamedTextColor.DARK_GRAY)));
            pl.playSound(pl.getLocation(), Sound.ENTITY_WITHER_SPAWN, 0.6f, 0.5f);
        }
        p.sendMessage("§5Null invasion: " + list.size() + " portals, " + nulls + " Nulls.");

        // portals rise row by row
        for (Portal po : list) {
            w.strikeLightningEffect(po.base.clone().add(po.along.clone().multiply(0.5)));
            for (int row = 0; row < 5; row++) {
                int rr = row;
                Bukkit.getScheduler().runTaskLater(plugin, () -> buildRow(po, rr), 10L + row * 5L);
            }
        }
        // the army marches out: one Commander per portal first, then the Nulls, all portals at once
        long open = 10L + 5 * 5L + 10L;
        int per = nulls / list.size(), extra = nulls % list.size(), longest = 0;
        for (int i = 0; i < list.size(); i++) {
            Portal po = list.get(i);
            int count = per + (i < extra ? 1 : 0);
            longest = Math.max(longest, count + 1);
            for (int k = 0; k <= count; k++) {
                boolean commander = k == 0;
                Bukkit.getScheduler().runTaskLater(plugin, () -> marchOut(p, po, commander), open + k * 4L);
            }
        }
        long close = open + longest * 4L + 40L;
        for (int i = 0; i < list.size(); i++) {
            Portal po = list.get(i);
            Bukkit.getScheduler().runTaskLater(plugin, () -> collapse(po), close + i * 6L);
        }
        Bukkit.getScheduler().runTaskLater(plugin, this::weatherBack, close + 20L * c().getInt("dark-seconds-after", 20));
    }

    /** Where a 4x5 portal can stand: facing you, on the ground, no chests or bedrock in the way. */
    private Portal plan(World w, Location me, double ang, double r) {
        Vector out = new Vector(-Math.sin(ang), 0, Math.cos(ang)); // yaw 0 = +Z, like Minecraft
        Location spot = me.clone().add(out.clone().multiply(r));
        Block ground = groundNear(w, spot.getBlockX(), me.getBlockY(), spot.getBlockZ());
        if (ground == null) return null;
        Vector toOwner = out.clone().multiply(-1);
        boolean xPlane = Math.abs(toOwner.getZ()) >= Math.abs(toOwner.getX()); // portal faces you
        Vector along = xPlane ? new Vector(1, 0, 0) : new Vector(0, 0, 1);
        List<Block> frame = new ArrayList<>(), inside = new ArrayList<>();
        for (int a = -1; a <= 2; a++) for (int y = 0; y <= 4; y++) {
            Block b = ground.getRelative(xPlane ? a : 0, y, xPlane ? 0 : a);
            boolean edge = a == -1 || a == 2 || y == 0 || y == 4;
            if (b.getType() == Material.BEDROCK || b.getState() instanceof TileState || saved.containsKey(b)) return null;
            (edge ? frame : inside).add(b);
        }
        // room to walk out in front
        for (int a = 0; a <= 1; a++) for (int y = 1; y <= 2; y++) {
            Block f = ground.getRelative(xPlane ? a : 0, y, xPlane ? 0 : a).getRelative(
                    (int) Math.signum(xPlane ? 0 : toOwner.getX()), 0, (int) Math.signum(xPlane ? toOwner.getZ() : 0));
            if (f.getState() instanceof TileState) return null;
        }
        return new Portal(ground.getLocation(), along, toOwner, frame, inside);
    }

    /** The top solid block close to your height at x/z (so portals don't land on a roof or deep in a cave). */
    private static Block groundNear(World w, int x, int y, int z) {
        for (int d = 0; d <= 8; d++) {
            for (int s : new int[]{-1, 1}) {
                int yy = y + s * d - 1;
                if (yy <= w.getMinHeight() || yy >= w.getMaxHeight() - 6) continue;
                Block b = w.getBlockAt(x, yy, z);
                if (b.getType().isSolid() && b.getRelative(0, 1, 0).isPassable() && b.getRelative(0, 2, 0).isPassable()) return b;
                if (d == 0) break;
            }
        }
        int top = w.getHighestBlockYAt(x, z);
        Block b = w.getBlockAt(x, top, z);
        return b.getType().isSolid() && Math.abs(top - y) < 24 ? b : null;
    }

    private void set(Block b, BlockData d) {
        saved.putIfAbsent(b, b.getBlockData());
        b.setBlockData(d, false);
    }

    private void buildRow(Portal po, int row) {
        World w = po.base.getWorld();
        BlockData obsidian = Material.OBSIDIAN.createBlockData();
        Orientable portal = (Orientable) Material.NETHER_PORTAL.createBlockData();
        portal.setAxis(po.along.getX() != 0 ? Axis.X : Axis.Z);
        for (Block b : po.frame) if (b.getY() - po.base.getBlockY() == row) set(b, obsidian);
        if (row == 4) for (Block b : po.inside) set(b, portal); // light it when the frame is done
        Location mid = po.base.clone().add(0.5, row, 0.5).add(po.along.clone().multiply(0.5));
        w.spawnParticle(Particle.BLOCK, mid, 20, 1, 0.3, 1, Material.OBSIDIAN.createBlockData());
        w.playSound(mid, row == 4 ? Sound.BLOCK_PORTAL_TRIGGER : Sound.BLOCK_DEEPSLATE_PLACE, row == 4 ? 0.5f : 1.5f, row == 4 ? 0.6f : 0.5f);
        if (row == 4) w.playSound(mid, Sound.ENTITY_ENDER_DRAGON_GROWL, 1.2f, 0.6f);
    }

    private void marchOut(Player owner, Portal po, boolean commander) {
        if (!owner.isOnline()) return;
        World w = po.base.getWorld();
        // out of the portal's middle, one step in front of it (never inside the portal blocks)
        Location l = po.base.clone().add(0.5, 1, 0.5).add(po.along.clone().multiply(0.5))
                .add(po.toOwner.clone().normalize().multiply(1.3));
        l.setDirection(po.toOwner);
        w.spawnParticle(Particle.PORTAL, l.clone().add(0, 1, 0), 60, 0.4, 0.9, 0.4, 0.8);
        w.spawnParticle(Particle.REVERSE_PORTAL, l.clone().add(0, 1, 0), 20, 0.3, 0.8, 0.3, 0.05);
        w.playSound(l, commander ? Sound.ITEM_MACE_SMASH_GROUND_HEAVY : Sound.ENTITY_ENDERMAN_TELEPORT, commander ? 1.5f : 0.6f, 0.5f);
        NullRod.Pair made = commander ? rod.summonCommanderAt(owner, l) : rod.summonNullAt(owner, l);
        if (made != null) made.body.setVelocity(po.toOwner.clone().normalize().multiply(0.45).setY(0.15));
    }

    private void collapse(Portal po) {
        World w = po.base.getWorld();
        List<Block> all = new ArrayList<>(po.inside);
        all.addAll(po.frame);
        all.sort((a, b) -> b.getY() - a.getY()); // crumble from the top down
        Location mid = po.base.clone().add(0.5, 2, 0.5).add(po.along.clone().multiply(0.5));
        w.playSound(mid, Sound.BLOCK_RESPAWN_ANCHOR_DEPLETE, 1.5f, 0.6f);
        int i = 0;
        for (Block b : all) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                BlockData old = saved.remove(b);
                if (old == null) return;
                w.spawnParticle(Particle.BLOCK, b.getLocation().add(0.5, 0.5, 0.5), 6, 0.3, 0.3, 0.3, Material.OBSIDIAN.createBlockData());
                b.setBlockData(old, false);
            }, 1L + (i++ / 4));
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> w.playSound(mid, Sound.BLOCK_GLASS_BREAK, 1.2f, 0.5f), 4L);
    }

    private void weatherBack() {
        for (Runnable r : weatherBack) r.run();
        weatherBack.clear();
    }

    /** Server stopping: put every changed block and the weather back right away. */
    void shutdown() {
        for (var en : saved.entrySet()) en.getKey().setBlockData(en.getValue(), false);
        saved.clear();
        weatherBack();
    }

    // ---- while a portal stands: it can't be broken, blown up, or used to travel

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) { if (saved.containsKey(e.getBlock())) e.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void onBoom(EntityExplodeEvent e) { e.blockList().removeIf(saved::containsKey); }

    @EventHandler(ignoreCancelled = true)
    public void onPhysics(BlockPhysicsEvent e) { if (saved.containsKey(e.getBlock())) e.setCancelled(true); }

    private boolean ours(Location l) {
        if (l == null || saved.isEmpty()) return false;
        Block b = l.getBlock();
        for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 2; dy++) for (int dz = -1; dz <= 1; dz++)
            if (saved.containsKey(b.getRelative(dx, dy, dz)) && b.getRelative(dx, dy, dz).getType() == Material.NETHER_PORTAL) return true;
        return false;
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlayerPortal(PlayerPortalEvent e) { if (ours(e.getFrom())) e.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void onEntityPortal(EntityPortalEvent e) { if (ours(e.getFrom())) e.setCancelled(true); }

    @EventHandler
    public void onEnterPortal(EntityPortalEnterEvent e) { if (ours(e.getLocation())) e.setCancelled(true); }
}
