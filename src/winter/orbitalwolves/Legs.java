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
    void steer(NullRod.Pair p, double tx, double ty, double tz, double speed) {
        if (hurt(p)) return;
        Location cur = p.body.getLocation();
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
        double d = hd + Math.abs(cur.getY() - ny);
        if (d < s.bestD - 0.05) { s.bestD = d; s.stuck = 0; }
        else if (++s.stuck > 40) { s.path = null; s.fails++; return true; } // not getting closer: look for another way
        steer(p, nx, ny, nz, speed);
        return false;
    }

    /** Walk (with a path) to within radius of a point. true = there. */
    boolean walkTo(NullRod.Pair p, Location point, double radius, double speed) {
        W s = w(p);
        Location cur = p.body.getLocation();
        if (!cur.getWorld().equals(point.getWorld())) return false;
        double dx = point.getX() - cur.getX(), dz = point.getZ() - cur.getZ();
        if (dx * dx + dz * dz <= radius * radius && Math.abs(point.getY() - cur.getY()) < 2.2) {
            s.path = null;
            brake(p);
            return true;
        }
        if (s.goal == null || !s.goal.getWorld().equals(point.getWorld()) || s.goal.distanceSquared(point) > 4) { s.goal = point.clone(); s.path = null; s.fails = 0; }
        if (s.path == null) {
            // short and clear: just walk straight (cheap)
            if (dx * dx + dz * dz < 64 && Math.abs(point.getY() - cur.getY()) < 1.5 && clearLine(cur, point)) {
                steer(p, point.getX(), point.getY(), point.getZ(), speed);
                return false;
            }
            if (!canSearch()) { steer(p, point.getX(), point.getY(), point.getZ(), speed); return false; }
            int fy = (int) Math.floor(cur.getY() + 0.01);
            s.path = search(cur.getWorld(), cur.getBlockX(), fy, cur.getBlockZ(), near(point, radius), null, cfg().getInt("path-max-nodes", 2000));
            s.pi = 0; s.age = 0; s.stuck = 0; s.bestD = Double.MAX_VALUE;
            if (s.path == null) { s.fails++; steer(p, point.getX(), point.getY(), point.getZ(), speed); return false; }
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
            steer(p, tl.getX(), tl.getY(), tl.getZ(), sp);
            return;
        }
        walkTo(p, tl, Math.max(1.2, stop), sp);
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
