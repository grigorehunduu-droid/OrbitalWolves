package winter.orbitalwolves;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

/**
 * Real-player movement for every fake player. The body (a Mannequin) is a physical entity with gravity,
 * collisions and knockback. Nothing teleports it around: it walks, sprints, jumps up blocks, swims, climbs
 * ladders and falls by having its velocity pushed, like a player pressing keys. Paths are found over block
 * cells sized like a player (2 high), so they never squeeze through gaps a player couldn't.
 */
final class Legs {

    interface Goal { boolean ok(int x, int y, int z); double h(int x, int y, int z); }
    interface Dig { double cost(Block b); } // > 0 = it can be broken (cost), < 0 = it can't

    static final class W {
        List<Long> path;
        int pi, age, fails, stuck;
        long key = Long.MIN_VALUE;
        Location goal, last;
        int pushTick = -1;
        double bestD = Double.MAX_VALUE;
        Block mining;
        double prog;
        int mineT, minedTick = -9, wallT, placeTick = -99, improviseUntil = -1, windCd = -99;
        boolean dig, tunnel; // tunnel = this path goes through blocks: mine them on the way
    }

    private final OrbitalWolves plugin;
    private final NullRod rod;
    private final Map<UUID, W> ws = new HashMap<>();
    private int searchTick, searches;

    Legs(OrbitalWolves plugin, NullRod rod) {
        this.plugin = plugin;
        this.rod = rod;
    }

    private org.bukkit.configuration.ConfigurationSection cfg() {
        var c = plugin.getConfig().getConfigurationSection("survival");
        return c != null ? c : plugin.getConfig().createSection("survival");
    }

    W w(NullRod.Pair p) { return ws.computeIfAbsent(p.body.getUniqueId(), k -> new W()); }
    void forget(NullRod.Pair p) { ws.remove(p.body.getUniqueId()); }
    private static int now() { return Bukkit.getCurrentTick(); }

    // ---------------------------------------------------------------- water bucket: clutch falls, wash away cobwebs

    private final Map<Block, Integer> water = new HashMap<>(); // water a bot placed -> tick it picks it back up

    /** Like a player with a water bucket: place water just before landing a big fall, or on a cobweb they're stuck in. */
    void clutch(NullRod.Pair p) {
        if (!cfg().getBoolean("smart.water-bucket", true)) return;
        Mannequin m = p.body;
        World w = m.getWorld();
        if (w.isUltraWarm()) return; // water boils away in the Nether
        Location l = m.getLocation();
        Block feet = l.getBlock();
        for (Block b : new Block[]{feet, feet.getRelative(0, 1, 0)}) {
            if (b.getType() == Material.COBWEB) { pour(p, b); return; }
        }
        double vy = m.getVelocity().getY();
        if (m.isOnGround() || m.isInWater() || vy > -0.5 || m.getFallDistance() < cfg().getDouble("smart.clutch-fall", 5)) return;
        int look = 2 + (int) Math.ceil(-vy);
        for (int i = 1; i <= look; i++) {
            Block b = feet.getRelative(0, -i, 0);
            if (b.isLiquid()) return;
            if (b.isPassable()) continue;
            if (i <= 1 + (int) Math.ceil(-vy)) { // landing next tick or the one after
                Block at = b.getRelative(0, 1, 0);
                if (at.getType().isAir()) pour(p, at);
            }
            return;
        }
    }

    private void pour(NullRod.Pair p, Block at) {
        if (water.containsKey(at)) return;
        at.setType(Material.WATER);
        water.put(at, now() + 14);
        p.body.swingMainHand();
        at.getWorld().playSound(at.getLocation(), org.bukkit.Sound.ITEM_BUCKET_EMPTY, 0.8f, 1f);
    }

    /** Pick the water back up (every tick). */
    void waterTick() {
        if (water.isEmpty()) return;
        int t = now();
        for (var it = water.entrySet().iterator(); it.hasNext(); ) {
            var en = it.next();
            if (en.getValue() > t) continue;
            Block b = en.getKey();
            if (b.getType() == Material.WATER) {
                b.setType(Material.AIR);
                b.getWorld().playSound(b.getLocation(), org.bukkit.Sound.ITEM_BUCKET_FILL, 0.6f, 1f);
            }
            it.remove();
        }
    }

    /** Server stopping: take all placed water away. */
    void cleanupWater() {
        for (Block b : water.keySet()) if (b.getType() == Material.WATER) b.setType(Material.AIR);
        water.clear();
    }

    // ---------------------------------------------------------------- the body

    static void physical(Mannequin m) {
        m.setGravity(true);
        m.setImmovable(false);
    }

    /** Just got hit: let the knockback fly (don't steer over it). */
    static boolean hurt(NullRod.Pair p) { return p.body.getNoDamageTicks() > p.body.getMaximumNoDamageTicks() - 8; }

    /** Set the body's velocity (marks: an AI moved it this tick). */
    void vel(NullRod.Pair p, Vector v) {
        if (!Double.isFinite(v.getX()) || !Double.isFinite(v.getY()) || !Double.isFinite(v.getZ())) return;
        p.body.setVelocity(v);
        w(p).pushTick = now();
    }

    boolean pushedNow(NullRod.Pair p) { return w(p).pushTick == now(); }

    static void face(NullRod.Pair p, Vector dir) {
        if (dir.lengthSquared() < 1e-6) return;
        Location l = p.body.getLocation().setDirection(dir);
        p.body.setRotation(l.getYaw(), l.getPitch());
        try { p.body.setBodyYaw(l.getYaw()); } catch (Throwable ignored) { }
    }

    /** A player's speed in blocks per tick: walk 0.216, sprint 0.28, + Speed effect; no sprint when hungry. */
    double speed(NullRod.Pair p, boolean sprint) {
        if (sprint && rod.survival != null && !rod.survival.canSprint(p)) sprint = false;
        double s = sprint ? 0.28 : 0.216;
        PotionEffect sp = p.body.getPotionEffect(PotionEffectType.SPEED);
        if (sp != null) s *= 1 + 0.2 * (sp.getAmplifier() + 1);
        PotionEffect sl = p.body.getPotionEffect(PotionEffectType.SLOWNESS);
        if (sl != null) s *= Math.max(0, 1 - 0.15 * (sl.getAmplifier() + 1));
        return s * cfg().getDouble("move-speed", 1.0);
    }

    /** Like a player holding W toward a spot: walk, jump up blocks/walls, swim up, climb ladders. */
    void steer(NullRod.Pair p, double tx, double ty, double tz, double speed) { steer(p, tx, ty, tz, speed, false); }

    void steer(NullRod.Pair p, double tx, double ty, double tz, double speed, boolean hop) {
        if (hurt(p)) return;
        Location cur = p.body.getLocation();
        if (cur.getBlock().getType() == Material.LAVA || p.body.getFireTicks() > 0 && cur.getBlock().getType() == Material.FIRE) { // get out of lava first
            Location out = safeSpot(cur, 4);
            if (out != null) { tx = out.getX(); ty = out.getY() + 1; tz = out.getZ(); }
        }
        double dx = tx - cur.getX(), dz = tz - cur.getZ(), hd = Math.sqrt(dx * dx + dz * dz);
        double sp = Math.min(speed, hd);
        double vx = hd > 1e-3 ? dx / hd * sp : 0, vz = hd > 1e-3 ? dz / hd * sp : 0;
        Vector v = p.body.getVelocity();
        double vy = v.getY();
        Block feet = cur.getBlock();
        if (p.body.isInWater() || feet.getType() == Material.WATER) {
            boolean headWet = cur.clone().add(0, 1.6, 0).getBlock().getType() == Material.WATER;
            vy = ty > cur.getY() - 0.3 || headWet ? 0.12 : 0.02;
            vx *= 0.55; vz *= 0.55;
        } else if (Tag.CLIMBABLE.isTagged(feet.getType()) && ty > cur.getY() + 0.4) {
            vy = 0.2;
        } else if (p.body.isOnGround()) {
            boolean up = ty > cur.getY() + 0.55 && hd < 1.6;
            boolean wall = hd > 0.25 && blocked(cur, dx / hd, dz / hd);
            if (up || wall) { vy = 0.42; if (rod.survival != null) rod.survival.exhaust(p, sp > 0.25 ? 0.2 : 0.05); }
            else if (hd > 0.25 && danger(cur, dx / hd, dz / hd, ty)) { vx = 0; vz = 0; } // a cliff or lava right in front: stop
            else if (hop && sp > 0.25 && hd > 5 && cfg().getBoolean("smart.sprint-jump", true) && open(cur.clone().add(0, 2.2, 0).getBlock())) {
                vy = 0.42; vx *= 1.25; vz *= 1.25; // sprint-jumping is faster, like players do
                if (rod.survival != null) rod.survival.exhaust(p, 0.2);
            }
        }
        vel(p, new Vector(vx, vy, vz));
        if (hd > 0.15) face(p, new Vector(dx, 0, dz));
        if (rod.survival != null && sp > 0.25 && p.body.isOnGround()) rod.survival.exhaust(p, 0.1 * sp); // sprinting makes you hungry
    }

    /** A 1-block step right in front (jumpable): there is a block at the feet and free room above it. */
    private static boolean blocked(Location cur, double ux, double uz) {
        Block ahead = cur.clone().add(ux * 0.55, 0.1, uz * 0.55).getBlock();
        if (ahead.isPassable()) return false;
        return ahead.getRelative(0, 1, 0).isPassable() && ahead.getRelative(0, 2, 0).isPassable()
                && cur.getBlock().getRelative(0, 2, 0).isPassable();
    }

    /** Walking on would mean a big fall (4+ blocks, real fall damage) or stepping into lava/fire. */
    private static boolean danger(Location cur, double ux, double uz, double ty) {
        Location a = cur.clone().add(ux * 0.7, 0.1, uz * 0.7);
        Block feet = a.getBlock();
        Material fm = feet.getType();
        if (fm == Material.LAVA || fm == Material.FIRE || fm == Material.SOUL_FIRE || fm == Material.MAGMA_BLOCK) return true;
        Block floor = feet.getRelative(0, -1, 0);
        if (floor.getType() == Material.LAVA || floor.getType() == Material.MAGMA_BLOCK) return true;
        if (!feet.isPassable() || !floor.isPassable() || floor.getType() == Material.WATER) return false;
        if (ty < cur.getY() - 2) return false; // they want to go down there
        for (int i = 2; i <= 4; i++) {
            Block b = feet.getRelative(0, -i, 0);
            if (b.getType() == Material.WATER) return false;
            if (!b.isPassable()) return false;
        }
        return true;
    }

    // ---------------------------------------------------------------- never stuck in a wall

    static boolean inside(Block b) { return !b.isPassable() && b.getType().isOccluding(); }

    /** Stuck inside a block (falling sand, a bad landing): step out to the closest free spot, like the game pushes players out. */
    boolean unstuck(NullRod.Pair p) {
        W s = w(p);
        if (s.mining != null && s.minedTick < now() - 1) { crack(p, s.mining, 0f); s.mining = null; s.prog = 0; }
        Location l = p.body.getLocation();
        if (!inside(l.getBlock()) && !inside(p.body.getEyeLocation().getBlock())) { s.wallT = 0; return false; }
        if (++s.wallT < 3) return false;
        s.wallT = 0;
        s.path = null;
        Location to = safeSpot(l, 3);
        if (to == null) to = safeSpot(l, 10);
        if (to == null) to = l.getWorld().getHighestBlockAt(l).getLocation().add(0.5, 1, 0.5);
        to.setYaw(l.getYaw());
        to.setPitch(l.getPitch());
        p.body.teleport(to);
        p.body.setVelocity(new Vector());
        p.brain.teleport(to);
        return true;
    }

    /** The closest spot (within r blocks) where a player fits: 2 free blocks and something to stand on. */
    static Location safeSpot(Location near, int r) {
        World w = near.getWorld();
        int bx = near.getBlockX(), by = near.getBlockY(), bz = near.getBlockZ();
        for (int d = 0; d <= r; d++) {
            Location best = null;
            double bd = Double.MAX_VALUE;
            for (int dx = -d; dx <= d; dx++) for (int dz = -d; dz <= d; dz++) for (int dy = -d; dy <= d; dy++) {
                if (Math.max(Math.abs(dx), Math.max(Math.abs(dz), Math.abs(dy))) != d) continue;
                int x = bx + dx, y = by + dy, z = bz + dz;
                if (y <= w.getMinHeight() || y >= w.getMaxHeight() - 2 || !w.isChunkLoaded(x >> 4, z >> 4)) continue;
                Block feet = w.getBlockAt(x, y, z);
                if (feet.getType() == Material.LAVA || !open(feet) || !open(feet.getRelative(0, 1, 0)) || !standable(w, x, y, z)) continue;
                double dist = dx * dx + dz * dz + dy * dy * 1.5 - (dy > 0 ? 0.2 : 0);
                if (dist < bd) { bd = dist; best = new Location(w, x + 0.5, y, z + 0.5); }
            }
            if (best != null) return best;
        }
        return null;
    }

    // ---------------------------------------------------------------- doing what a player would: dig, bridge, pillar

    private static final org.bukkit.inventory.ItemStack PICK = pick();
    private static org.bukkit.inventory.ItemStack pick() {
        org.bukkit.inventory.ItemStack it = new org.bukkit.inventory.ItemStack(Material.NETHERITE_PICKAXE);
        it.addUnsafeEnchantment(org.bukkit.enchantments.Enchantment.EFFICIENCY, 5);
        return it;
    }

    static boolean breakable(Block b) {
        Material m = b.getType();
        if (m.isAir() || b.isLiquid() || b.isPassable()) return false;
        float h = m.getHardness();
        if (h < 0 || h >= 50) return false;
        return !(b.getState() instanceof org.bukkit.block.TileState);
    }

    /** Blocks people build with. Bots don't tunnel through these (bases stay safe) unless smart.dig-built-blocks is on. */
    static boolean built(Material m) {
        String n = m.name();
        return n.endsWith("PLANKS") || n.contains("BRICK") || n.contains("GLASS") || n.endsWith("_WOOL") || n.contains("CONCRETE")
                || n.endsWith("GLAZED_TERRACOTTA") || n.endsWith("_STAIRS") || n.endsWith("_SLAB") || n.endsWith("_FENCE") || n.endsWith("_WALL")
                || n.endsWith("_DOOR") || n.endsWith("_TRAPDOOR") || n.startsWith("POLISHED_") || n.startsWith("SMOOTH_") || n.startsWith("CHISELED_")
                || n.startsWith("CUT_") || n.startsWith("STRIPPED_") || n.contains("QUARTZ") || n.contains("COPPER") || n.endsWith("_CARPET")
                || m == Material.BOOKSHELF || m == Material.IRON_BARS || m == Material.HAY_BLOCK || m == Material.GLOWSTONE || m == Material.SEA_LANTERN
                || m == Material.IRON_BLOCK || m == Material.GOLD_BLOCK || m == Material.DIAMOND_BLOCK || m == Material.EMERALD_BLOCK
                || m == Material.NETHERITE_BLOCK || m == Material.LAPIS_BLOCK || m == Material.REDSTONE_BLOCK || m == Material.OBSIDIAN
                || m == Material.TNT || m == Material.SLIME_BLOCK || m == Material.HONEY_BLOCK || m == Material.PURPUR_BLOCK || m == Material.PURPUR_PILLAR;
    }

    /** Can a bot break this to get where it's going? Not lava-side blocks (lava would pour in), not base blocks. */
    boolean diggable(Block b) {
        if (!cfg().getBoolean("smart.dig-to-reach", true) || !breakable(b)) return false;
        if (!cfg().getBoolean("smart.dig-built-blocks", false) && built(b.getType())) return false;
        for (org.bukkit.block.BlockFace f : new org.bukkit.block.BlockFace[]{org.bukkit.block.BlockFace.UP, org.bukkit.block.BlockFace.NORTH,
                org.bukkit.block.BlockFace.SOUTH, org.bukkit.block.BlockFace.EAST, org.bukkit.block.BlockFace.WEST})
            if (b.getRelative(f).getType() == Material.LAVA) return false;
        return true;
    }

    /** Path cost of breaking a block: walking around is always preferred unless it's much longer. */
    private final Dig tunnelDig = b -> {
        if (!diggable(b)) return -1;
        double speed;
        try { speed = b.getDestroySpeed(PICK, true); } catch (Throwable e) { speed = 35; }
        double ticks = b.getType().getHardness() * 30 / Math.max(1, speed);
        return 3 + ticks / 8;
    };

    /**
     * Like a player throwing a wind charge at their feet: launch up to a ledge, a tower or an enemy up high.
     * true = launched.
     */
    boolean windClimb(NullRod.Pair p, Location goal) {
        if (!cfg().getBoolean("smart.wind-climb", true) || !p.body.isOnGround() || hurt(p) || p.body.isInWater()) return false;
        W s = w(p);
        if (now() < s.windCd) return false;
        Location cur = p.body.getLocation();
        if (!cur.getWorld().equals(goal.getWorld())) return false;
        double dy = goal.getY() - cur.getY(), hx = goal.getX() - cur.getX(), hz = goal.getZ() - cur.getZ(), hd = Math.sqrt(hx * hx + hz * hz);
        if (dy < 2.5 || dy > cfg().getDouble("smart.wind-climb-max", 10) || hd > 6) return false;
        Block feet = cur.getBlock();
        for (int i = 2, up = (int) Math.ceil(dy) + 2; i <= up; i++) if (!feet.getRelative(0, i, 0).isPassable()) return false; // a roof: no room
        if (rod.survival != null && !rod.survival.useLimited(p, "wind")) return false;
        s.windCd = now() + cfg().getInt("smart.wind-climb-cooldown-ticks", 30);
        double vy = Math.min(1.6, Math.sqrt((dy + 1.5) * 0.19));
        Vector v = hd > 0.01 ? new Vector(hx / hd, 0, hz / hd).multiply(Math.min(0.35, hd * 0.07)) : new Vector();
        p.body.setRotation(cur.getYaw(), 90f); // look down, throw it at the feet
        p.body.swingOffHand();
        World w = cur.getWorld();
        w.spawnParticle(org.bukkit.Particle.GUST_EMITTER_SMALL, cur, 1);
        w.playSound(cur, org.bukkit.Sound.ENTITY_WIND_CHARGE_WIND_BURST, 1f, 1f);
        p.body.setFallDistance(0);
        vel(p, v.setY(vy));
        return true;
    }

    /** Mine a block like a player with an Efficiency V netherite pickaxe: swings, cracks, then it breaks. true = broken. */
    boolean mine(NullRod.Pair p, Block b) {
        W s = w(p);
        s.minedTick = now();
        if (!b.equals(s.mining)) { if (s.mining != null) crack(p, s.mining, 0f); s.mining = b; s.prog = 0; s.mineT = 0; }
        face(p, b.getLocation().add(0.5, 0.5, 0.5).toVector().subtract(p.body.getEyeLocation().toVector()));
        float h = b.getType().getHardness();
        double speed;
        try { speed = b.getDestroySpeed(PICK, true); } catch (Throwable e) { speed = 35; }
        boolean harvest = !b.getBlockData().requiresCorrectToolForDrops() || b.isPreferredTool(PICK);
        s.prog += h <= 0 ? 1 : speed / h / (harvest ? 30.0 : 100.0) * cfg().getDouble("smart.dig-speed", 1.0);
        if (s.mineT++ % 4 == 0) {
            p.body.swingMainHand();
            b.getWorld().playSound(b.getLocation().add(0.5, 0.5, 0.5), b.getBlockData().getSoundGroup().getHitSound(), 0.3f, 0.6f);
        }
        if (s.prog < 1) { crack(p, b, (float) Math.min(0.99, s.prog)); return false; }
        crack(p, b, 0f);
        s.mining = null;
        s.prog = 0;
        b.breakNaturally(PICK, true);
        if (rod.survival != null) rod.survival.exhaust(p, 0.005);
        return true;
    }

    private static void crack(NullRod.Pair p, Block b, float prog) {
        if (b == null) return;
        Location l = b.getLocation();
        for (Player pl : b.getWorld().getPlayers()) if (pl.getLocation().distanceSquared(l) < 48 * 48) pl.sendBlockDamage(l, prog, p.body.getEntityId());
    }

    /** Something solid within 3 blocks under this spot. */
    private static boolean grounded(Location l) {
        Block b = l.getBlock();
        for (int i = 0; i <= 3; i++) { Block x = b.getRelative(0, -i, 0); if (!x.isPassable() || x.getType() == Material.WATER) return true; }
        return false;
    }

    /** Told about every pillar/bridge block a Null puts down (Workers use it to take them away after a build). */
    java.util.function.BiConsumer<NullRod.Pair, Block> placed;

    /** Put a block (from their inventory) at a spot. */
    boolean place(NullRod.Pair p, Block at) {
        W s = w(p);
        if (now() - s.placeTick < 4) return false;
        if (!(at.isEmpty() || at.getType() == Material.WATER || at.isReplaceable())) return false;
        if (!p.body.getBoundingBox().overlaps(at.getBoundingBox().expand(0.01)) || at.getY() < p.body.getLocation().getY() - 0.5) {
            if (rod.survival != null && !rod.survival.take(p, "block")) return false;
            Material m = at.getWorld().getEnvironment() == World.Environment.NETHER ? Material.NETHERRACK : Material.COBBLESTONE;
            at.setType(m);
            if (placed != null) placed.accept(p, at);
            p.body.swingMainHand();
            at.getWorld().playSound(at.getLocation(), org.bukkit.Sound.BLOCK_STONE_PLACE, 1f, 0.8f);
            s.placeTick = now();
            return true;
        }
        return false;
    }

    /** Jump and put a block under the feet (pillar up). */
    boolean pillar(NullRod.Pair p) {
        if (!p.body.isOnGround()) return true;
        Location l = p.body.getLocation();
        Block feet = l.getBlock();
        if (!open(feet.getRelative(0, 2, 0))) return false;
        if (rod.survival != null && !rod.survival.has(p, "block")) return false;
        vel(p, new Vector(0, 0.42, 0));
        p.body.setRotation(l.getYaw(), 90f);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.body.isValid() || !open(feet) || p.body.getLocation().getY() < feet.getY() + 1.0) return;
            w(p).placeTick = -99;
            place(p, feet);
        }, 5L);
        return true;
    }

    /**
     * No path: do what a player would. Higher up = pillar; a gap = bridge over it; a wall = jump it or (only when
     * allowed, e.g. chasing an enemy) mine through it. true = doing something.
     */
    boolean improvise(NullRod.Pair p, Location goal, boolean dig, double speed) {
        if (!cfg().getBoolean("smart.build-and-dig", true)) return false;
        if (!grounded(goal)) return false; // you are flying / in the air: don't build towers into the sky
        if (windClimb(p, goal)) return true;
        Location cur = p.body.getLocation();
        World w = cur.getWorld();
        Vector to = goal.toVector().subtract(cur.toVector());
        double dy = to.getY();
        Vector flat = to.clone().setY(0);
        double hd = flat.length();
        int bx = cur.getBlockX(), fy = (int) Math.floor(cur.getY() + 0.01), bz = cur.getBlockZ();
        if (dy > 1.5 && hd < 2.5) { // they are up there
            if (pillar(p)) return true;
            Block ceiling = w.getBlockAt(bx, fy + 2, bz);
            if (dig && breakable(ceiling)) { brake(p); mine(p, ceiling); return true; }
            return false;
        }
        if (hd < 0.7) {
            if (dy < -1.5 && dig) { Block below = w.getBlockAt(bx, fy - 1, bz); if (breakable(below)) { brake(p); mine(p, below); return true; } }
            return false;
        }
        int sx = 0, sz = 0;
        if (Math.abs(flat.getX()) >= Math.abs(flat.getZ())) sx = flat.getX() > 0 ? 1 : -1; else sz = flat.getZ() > 0 ? 1 : -1;
        Block f = w.getBlockAt(bx + sx, fy, bz + sz), h = f.getRelative(0, 1, 0);
        boolean fOpen = open(f), hOpen = open(h);
        if (fOpen && hOpen) {
            Block floor = f.getRelative(0, -1, 0);
            if (floor.isPassable() && floor.getType() != Material.WATER && floor.getRelative(0, -1, 0).isPassable() && dy > -2) { // a gap: bridge it
                brake(p);
                face(p, floor.getLocation().add(0.5, 0.5, 0.5).toVector().subtract(p.body.getEyeLocation().toVector()));
                double ex = cur.getX() - bx - 0.5, ez = cur.getZ() - bz - 0.5;
                if (Math.abs(sx != 0 ? ex - sx * 0.25 : ez - sz * 0.25) > 0.2) steer(p, bx + 0.5 + sx * 0.25, fy, bz + 0.5 + sz * 0.25, 0.1); // edge of the block, sneaking
                return place(p, floor) || true;
            }
            steer(p, f.getX() + 0.5, fy, f.getZ() + 0.5, speed);
            return true;
        }
        if (!fOpen && hOpen && open(f.getRelative(0, 2, 0)) && open(w.getBlockAt(bx, fy + 2, bz))) { // a step: jump up
            steer(p, f.getX() + 0.5, fy + 1, f.getZ() + 0.5, speed);
            return true;
        }
        if (!dig) return false;
        Block b = !hOpen ? h : f; // head height first, like players
        if (!breakable(b)) return false;
        brake(p);
        mine(p, b);
        return true;
    }

    /** Stop like a player letting go of W. */
    void brake(NullRod.Pair p) {
        if (hurt(p)) return;
        Vector v = p.body.getVelocity();
        vel(p, new Vector(v.getX() * 0.35, v.getY(), v.getZ() * 0.35));
    }

    /** Move toward a spot the AI picked for this tick (it was a teleport before): velocity instead, blocks stop it. */
    void moveTo(NullRod.Pair p, Location next) {
        if (hurt(p)) return;
        Location cur = p.body.getLocation();
        Vector d = next.toVector().subtract(cur.toVector());
        double vy = p.body.getVelocity().getY();
        if (d.getY() > 0.3 && p.body.isOnGround()) vy = 0.42;
        else if (p.body.isInWater()) vy = d.getY() > -0.2 ? 0.1 : 0.02;
        vel(p, new Vector(d.getX(), vy, d.getZ()));
        p.body.setRotation(next.getYaw(), next.getPitch());
        try { p.body.setBodyYaw(next.getYaw()); } catch (Throwable ignored) { }
    }

    /** Flying (elytra, riptide, a dash): straight velocity to the next spot; walls still stop it. */
    void flyTo(NullRod.Pair p, Location next) {
        Vector d = next.toVector().subtract(p.body.getLocation().toVector());
        vel(p, d);
        p.body.setRotation(next.getYaw(), next.getPitch());
    }

    // ---------------------------------------------------------------- path finding

    static long pk(int x, int y, int z) { return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF); }
    static int px(long k) { return (int) (k >> 38); }
    static int pz(long k) { return (int) ((k << 26) >> 38); }
    static int py(long k) { return (int) ((k << 52) >> 52); }

    /** Air-like: you can walk through it (no lava, fire, cobwebs, berry bushes, powder snow). */
    static boolean open(Block b) {
        Material m = b.getType();
        if (m == Material.LAVA || m == Material.FIRE || m == Material.SOUL_FIRE || m == Material.COBWEB
                || m == Material.SWEET_BERRY_BUSH || m == Material.POWDER_SNOW || m == Material.WITHER_ROSE) return false;
        return b.isPassable();
    }

    /** You can stand here: something solid under you (or in water / on a ladder). */
    static boolean standable(World w, int x, int y, int z) {
        Block feet = w.getBlockAt(x, y, z);
        if (feet.getType() == Material.WATER || Tag.CLIMBABLE.isTagged(feet.getType())) return true;
        Block floor = w.getBlockAt(x, y - 1, z);
        Material f = floor.getType();
        if (floor.isPassable() || f == Material.LAVA || f == Material.MAGMA_BLOCK || f == Material.CACTUS || f == Material.CAMPFIRE) return false;
        return !Tag.FENCES.isTagged(f) && !Tag.WALLS.isTagged(f) && !Tag.FENCE_GATES.isTagged(f);
    }

    private static double cellCost(World w, int x, int y, int z, Dig dig) {
        if (!w.isChunkLoaded(x >> 4, z >> 4) || y < w.getMinHeight() || y >= w.getMaxHeight()) return -1;
        Block b = w.getBlockAt(x, y, z);
        if (open(b)) return 0;
        return dig == null ? -1 : dig.cost(b);
    }

    private record Node(long k, double f) { }

    boolean canSearch() {
        if (searchTick != now()) { searchTick = now(); searches = 0; }
        return searches < cfg().getInt("path-searches-per-tick", 6);
    }

    /** A* over player-sized cells: walk, jump up 1, drop up to 3, swim, and (with dig) tunnel. Null = no way. */
    List<Long> search(World w, int sx, int sy, int sz, Goal g, Dig dig, int limit) {
        if (searchTick != now()) { searchTick = now(); searches = 0; }
        searches++;
        long start = pk(sx, sy, sz);
        Map<Long, Long> from = new HashMap<>();
        Map<Long, Double> gs = new HashMap<>();
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::f));
        gs.put(start, 0.0);
        open.add(new Node(start, g.h(sx, sy, sz)));
        long best = start;
        double bestH = g.h(sx, sy, sz), startH = bestH;
        int n = 0;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        while (!open.isEmpty() && n++ < limit) {
            Node cur = open.poll();
            long k = cur.k();
            int x = px(k), y = py(k), z = pz(k);
            double gk = gs.get(k);
            double h0 = g.h(x, y, z);
            if (cur.f() > gk + h0 + 1e-6) continue;
            if (g.ok(x, y, z)) return trace(from, k);
            if (h0 < bestH) { bestH = h0; best = k; }
            for (int[] d : dirs) for (int dy = 1; dy >= -3; dy--) {
                int nx = x + d[0], nz = z + d[1], ny = y + dy;
                if (!w.isChunkLoaded(nx >> 4, nz >> 4) || !standable(w, nx, ny, nz)) continue;
                Dig dg = dy >= -1 ? dig : null;
                double cost = dy == 1 ? 1.6 : dy == 0 ? 1.0 : 1.0 + 0.3 * -dy;
                if (w.getBlockAt(nx, ny, nz).getType() == Material.WATER) cost += 1.5;
                boolean ok = true;
                for (int yy = ny; yy <= Math.max(ny + 1, y + 1) && ok; yy++) { double cc = cellCost(w, nx, yy, nz, dg); if (cc < 0) ok = false; else cost += cc; }
                if (ok && dy == 1) { double cc = cellCost(w, x, y + 2, z, dg); if (cc < 0) ok = false; else cost += cc; }
                if (ok) relax(open, from, gs, k, pk(nx, ny, nz), gk + cost, g);
            }
            Block here = w.getBlockAt(x, y, z);
            if ((here.getType() == Material.WATER || Tag.CLIMBABLE.isTagged(here.getType())) && open(w.getBlockAt(x, y + 2, z))) // swim / climb up
                relax(open, from, gs, k, pk(x, y + 1, z), gk + 1.4, g);
            if (dig != null && standable(w, x, y - 1, z)) { // dig straight down
                double cc = cellCost(w, x, y - 1, z, dig);
                if (cc > 0) relax(open, from, gs, k, pk(x, y - 1, z), gk + 1 + cc, g);
            }
        }
        if (best != start && bestH < startH - 1.5) return trace(from, best); // not all the way: get closer, then look again
        return null;
    }

    private static void relax(PriorityQueue<Node> open, Map<Long, Long> from, Map<Long, Double> gs, long k, long nk, double ng, Goal g) {
        Double old = gs.get(nk);
        if (old != null && old <= ng) return;
        gs.put(nk, ng);
        from.put(nk, k);
        open.add(new Node(nk, ng + g.h(px(nk), py(nk), pz(nk))));
    }

    private static List<Long> trace(Map<Long, Long> from, long k) {
        ArrayList<Long> out = new ArrayList<>();
        Long c = k;
        while (c != null && from.containsKey(c)) { out.add(c); c = from.get(c); }
        Collections.reverse(out);
        return out;
    }

    static Goal near(Location point, double radius) {
        return new Goal() {
            public boolean ok(int x, int y, int z) {
                double dx = x + 0.5 - point.getX(), dz = z + 0.5 - point.getZ();
                return dx * dx + dz * dz <= radius * radius && Math.abs(y - point.getY()) <= 2;
            }
            public double h(int x, int y, int z) {
                double dx = x + 0.5 - point.getX(), dz = z + 0.5 - point.getZ();
                return Math.max(0, Math.sqrt(dx * dx + dz * dz) - radius) + Math.abs(y - point.getY()) * 0.5;
            }
        };
    }

    // ---------------------------------------------------------------- going places

    /** Follow a found path one tick: steer to the next cell; true = path finished. */
    boolean follow(NullRod.Pair p, W s, double speed) {
        if (s.path == null || s.pi >= s.path.size()) { s.path = null; return true; }
        if (++s.age > 400) { s.path = null; return true; }
        long nk = s.path.get(s.pi);
        double nx = Legs.px(nk) + 0.5, ny = Legs.py(nk), nz = Legs.pz(nk) + 0.5;
        Location cur = p.body.getLocation();
        double dx = nx - cur.getX(), dz = nz - cur.getZ(), hd = Math.sqrt(dx * dx + dz * dz);
        if (hd < 0.4 && Math.abs(cur.getY() - ny) < 0.7) {
            s.pi++;
            s.bestD = Double.MAX_VALUE;
            s.stuck = 0;
            if (s.pi >= s.path.size()) { s.path = null; brake(p); return true; }
            return follow(p, s, speed);
        }
        if (s.tunnel) { // this way goes through blocks: break what is in the way, head height first (like players)
            World w = cur.getWorld();
            int bx = Legs.px(nk), by = Legs.py(nk), bz = Legs.pz(nk), fy = (int) Math.floor(cur.getY() + 0.01);
            List<Block> check = new ArrayList<>();
            if (by > fy) check.add(w.getBlockAt(cur.getBlockX(), fy + 2, cur.getBlockZ())); // stepping up: the block over your head
            for (int yy = Math.max(by + 1, fy + 1); yy >= by; yy--) check.add(w.getBlockAt(bx, yy, bz));
            for (Block b : check) {
                if (open(b)) continue;
                if (!diggable(b)) { s.path = null; s.fails++; return true; }
                brake(p);
                mine(p, b);
                s.stuck = 0;
                s.age = Math.max(0, s.age - 1);
                return false;
            }
        }
        double d = hd + Math.abs(cur.getY() - ny);
        if (d < s.bestD - 0.05) { s.bestD = d; s.stuck = 0; }
        else if (++s.stuck > 40) { s.path = null; s.fails++; s.improviseUntil = now() + 20; return true; } // not getting closer: look for another way
        steer(p, nx, ny, nz, speed);
        return false;
    }

    /** Walk (with a path) to within radius of a point. true = there. */
    boolean walkTo(NullRod.Pair p, Location point, double radius, double speed) { return walkTo(p, point, radius, speed, false); }

    boolean walkTo(NullRod.Pair p, Location point, double radius, double speed, boolean dig) {
        W s = w(p);
        s.dig = dig;
        Location cur = p.body.getLocation();
        if (!cur.getWorld().equals(point.getWorld())) return false;
        double dx = point.getX() - cur.getX(), dz = point.getZ() - cur.getZ();
        if (dx * dx + dz * dz <= radius * radius && Math.abs(point.getY() - cur.getY()) < 2.2) {
            s.path = null;
            brake(p);
            return true;
        }
        if (s.goal == null || !s.goal.getWorld().equals(point.getWorld()) || s.goal.distanceSquared(point) > 4) { s.goal = point.clone(); s.path = null; s.fails = 0; }
        if (s.path == null && s.improviseUntil > now()) { // no way found a moment ago: keep working on it (pillar, bridge, dig)
            if (!improvise(p, point, dig, speed)) steer(p, point.getX(), point.getY(), point.getZ(), speed);
            return false;
        }
        if (s.path == null) {
            // short and clear: just walk straight (cheap)
            if (dx * dx + dz * dz < 64 && Math.abs(point.getY() - cur.getY()) < 1.5 && clearLine(cur, point)) {
                steer(p, point.getX(), point.getY(), point.getZ(), speed);
                return false;
            }
            if (!canSearch()) { steer(p, point.getX(), point.getY(), point.getZ(), speed); return false; }
            int fy = (int) Math.floor(cur.getY() + 0.01);
            s.path = search(cur.getWorld(), cur.getBlockX(), fy, cur.getBlockZ(), near(point, radius), null, cfg().getInt("path-max-nodes", 2000));
            s.tunnel = false;
            if (s.path == null && cfg().getBoolean("smart.dig-to-reach", true) && canSearch()) { // no way around: dig through, like a player
                s.path = search(cur.getWorld(), cur.getBlockX(), fy, cur.getBlockZ(), near(point, radius), tunnelDig, cfg().getInt("path-max-nodes", 2000));
                s.tunnel = s.path != null;
            }
            s.pi = 0; s.age = 0; s.stuck = 0; s.bestD = Double.MAX_VALUE;
            if (s.path == null) {
                s.fails++;
                s.improviseUntil = now() + 20;
                if (!improvise(p, point, dig, speed)) steer(p, point.getX(), point.getY(), point.getZ(), speed);
                return false;
            }
        }
        follow(p, s, speed);
        return false;
    }

    /** Nothing in the way at feet or head height on a straight walk. */
    static boolean clearLine(Location a, Location b) {
        Vector d = b.toVector().subtract(a.toVector()).setY(0);
        double len = d.length();
        if (len < 0.01) return true;
        d.multiply(1 / len);
        for (double t = 0.5; t < len; t += 0.5) {
            Location l = a.clone().add(d.clone().multiply(t));
            Block feet = l.getBlock();
            if (!open(feet) || !open(feet.getRelative(0, 1, 0))) return false;
            Block floor = feet.getRelative(0, -1, 0);
            if (open(feet) && floor.isPassable() && floor.getRelative(0, -1, 0).isPassable() && floor.getRelative(0, -2, 0).isPassable()) return false; // a drop
        }
        return true;
    }

    /** Go after a target like a player: straight at them when in sight, around things when not. */
    void chase(NullRod.Pair p, LivingEntity t, double stop, boolean sprint) {
        Location me = p.body.getLocation(), tl = t.getLocation();
        if (!me.getWorld().equals(tl.getWorld())) return;
        double d = me.distance(tl);
        double sp = speed(p, sprint && d > 3);
        if (d <= stop) {
            brake(p);
            face(p, tl.toVector().subtract(me.toVector()));
            return;
        }
        if (d < 14 && Math.abs(tl.getY() - me.getY()) < 1.6 && p.body.hasLineOfSight(t) && clearLine(me, tl)) {
            w(p).path = null;
            // aim where they are going, not where they are
            Vector lead = t.getVelocity().clone().setY(0).multiply(Math.min(8, d * 0.6));
            Location aim = tl.clone().add(lead);
            if (!clearLine(me, aim)) aim = tl;
            steer(p, aim.getX(), tl.getY(), aim.getZ(), sp, d > 6);
            return;
        }
        W s = w(p);
        if (tl.getY() - me.getY() > 2.5 && d < 8 && windClimb(p, tl)) return;
        walkTo(p, tl, Math.max(1.2, stop), sp, cfg().getBoolean("smart.dig-when-chasing", true));
        if (s.fails >= 4 && d > 10 && d < 40 && rod.survival != null && rod.survival.take(p, "pearl")) { throwPearl(p, tl); s.fails = 0; s.path = null; }
    }

    /** No fight: stay with the owner. Far away: run; very far: pearl (if it has one), else come back like a pet. */
    void followOwner(NullRod.Pair p, Player o, double min) {
        Location me = p.body.getLocation(), ol = o.getLocation();
        if (!me.getWorld().equals(ol.getWorld()) || me.distanceSquared(ol) > 64 * 64) {
            ol.getWorld().spawnParticle(org.bukkit.Particle.PORTAL, ol.clone().add(0, 1, 0), 20, 0.4, 0.8, 0.4, 0.4);
            p.body.teleport(ol);
            p.brain.teleport(ol);
            w(p).path = null;
            return;
        }
        double d = me.distance(ol);
        if (d > 24 && w(p).fails >= 2 && rod.survival != null && rod.survival.take(p, "pearl")) { throwPearl(p, ol); w(p).fails = 0; return; }
        if (d <= min) { brake(p); return; }
        walkTo(p, ol, min, speed(p, d > 10));
    }

    /** Throw a real ender pearl (the game teleports the thrower where it lands). */
    void throwPearl(NullRod.Pair p, Location at) {
        Location eye = p.body.getEyeLocation();
        Vector to = at.toVector().add(new Vector(0, 0.5, 0)).subtract(eye.toVector());
        double dist = to.length();
        Vector v = to.normalize().multiply(1.5).add(new Vector(0, Math.min(0.7, dist / 55.0), 0));
        face(p, v);
        p.body.swingMainHand();
        eye.getWorld().playSound(eye, org.bukkit.Sound.ENTITY_ENDER_PEARL_THROW, 1f, 0.5f);
        try { p.body.launchProjectile(EnderPearl.class, v); }
        catch (Throwable e) { eye.getWorld().spawn(eye.add(v.clone().normalize()), EnderPearl.class, x -> { x.setVelocity(v); x.setShooter(p.body); }); }
    }
}
