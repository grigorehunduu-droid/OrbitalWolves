package winter.orbitalwolves;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Bukkit;
import org.bukkit.DyeColor;
import org.bukkit.GameMode;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.util.Vector;

/**
 * Realm Guards: NULL soldiers tied to a kingdom / empire / region / city from the Realms map.
 * They patrol their realm in squads (some hold the center, some walk the border, some roam inside),
 * and kill everyone in the realm who belongs to a realm at war with it, hostile mobs, and anyone who hits them.
 * They keep their realm loaded so they patrol even when nobody is around, and slowly come back when killed.
 * Realm data (shape, members, wars) is read from plugins/Realms/realms.json whenever it changes.
 */
final class RealmGuards implements Listener, CommandExecutor, TabCompleter {

    static RealmGuards INSTANCE;

    /** Same fields as the Realms plugin saves. */
    static final class Realm {
        String id, name, type, color, world, king;
        List<String> members, wars, allies;
        List<double[]> points;
        List<int[]> claims;
        Double x, z;
    }

    static final class Area {
        Realm r;
        double minX, maxX, minZ, maxZ, cx, cz, radius;
        final Set<Long> claims = new HashSet<>();
        final List<double[]> route = new ArrayList<>(); // patrol points along the border, a little inside
        Set<Long> chunks = new HashSet<>();
    }

    static final class Post { int want; UUID owner; long lastSpawn; int fast; }

    static final class Squad { double gx, gz; boolean has; long waitUntil, since; int wp = -1; }

    private final OrbitalWolves plugin;
    private final NullRod rod;
    private final Gson gson = new Gson();
    private final Map<String, Area> areas = new HashMap<>();
    private final Map<String, Post> posts = new LinkedHashMap<>();
    private final Map<String, Squad> squads = new HashMap<>();
    private final Map<String, Long> provoked = new HashMap<>(), seen = new HashMap<>();
    private final Map<String, Set<Long>> held = new HashMap<>(); // world name -> chunk tickets we hold
    private final File realmsFile, dataFile;
    private long stamp = -1;
    private int ticks;

    RealmGuards(OrbitalWolves plugin, NullRod rod) {
        INSTANCE = this;
        this.plugin = plugin;
        this.rod = rod;
        this.realmsFile = new File(plugin.getDataFolder().getParentFile(), "Realms/realms.json");
        this.dataFile = new File(plugin.getDataFolder(), "realm-guards.yml");
        loadPosts();
        reload();
        for (Post p : posts.values()) p.fast = p.want; // after a restart they all come back at once
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 60L, 20L);
    }

    private ConfigurationSection cfg() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("realm-guards");
        return c != null ? c : plugin.getConfig().createSection("realm-guards");
    }

    private static ThreadLocalRandom R() { return ThreadLocalRandom.current(); }

    private static long ck(int x, int z) { return ((long) x << 32) ^ (z & 0xFFFFFFFFL); }

    static boolean keeps(World w, int x, int z) {
        RealmGuards g = INSTANCE;
        if (g == null) return false;
        Set<Long> s = g.held.get(w.getName());
        return s != null && s.contains(ck(x, z));
    }

    // ---------------------------------------------------------------- data

    private void loadPosts() {
        posts.clear();
        if (!dataFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection rs = y.getConfigurationSection("realms");
        if (rs == null) return;
        for (String id : rs.getKeys(false)) {
            Post p = new Post();
            p.want = rs.getInt(id + ".count");
            try { p.owner = UUID.fromString(rs.getString(id + ".owner", "")); } catch (Exception e) { continue; }
            if (p.want > 0) posts.put(id, p);
        }
    }

    private void savePosts() {
        YamlConfiguration y = new YamlConfiguration();
        for (var en : posts.entrySet()) {
            y.set("realms." + en.getKey() + ".count", en.getValue().want);
            y.set("realms." + en.getKey() + ".owner", en.getValue().owner.toString());
        }
        try { plugin.getDataFolder().mkdirs(); y.save(dataFile); }
        catch (Exception e) { plugin.getLogger().warning("[realm-guards] could not save: " + e.getMessage()); }
    }

    private void reload() {
        stamp = realmsFile.lastModified();
        List<Realm> list;
        try (Reader r = new InputStreamReader(new FileInputStream(realmsFile), StandardCharsets.UTF_8)) {
            list = gson.fromJson(r, new TypeToken<List<Realm>>() {}.getType());
        } catch (Exception e) {
            if (realmsFile.exists()) plugin.getLogger().warning("[realm-guards] could not read realms.json: " + e.getMessage());
            return;
        }
        areas.clear();
        if (list == null) return;
        for (Realm r : list) {
            if (r == null || r.id == null || r.world == null) continue;
            if (!List.of("kingdom", "empire", "region", "city").contains(r.type)) continue;
            Area a = build(r);
            if (a != null) areas.put(r.id, a);
        }
        for (Area a : areas.values()) a.chunks = chunksOf(a);
    }

    private Area build(Realm r) {
        Area a = new Area();
        a.r = r;
        a.minX = a.minZ = Double.MAX_VALUE;
        a.maxX = a.maxZ = -Double.MAX_VALUE;
        if (r.points != null && r.points.size() >= 3) {
            double sx = 0, sz = 0;
            for (double[] p : r.points) { grow(a, p[0], p[1]); sx += p[0]; sz += p[1]; }
            a.cx = sx / r.points.size(); a.cz = sz / r.points.size();
            double step = cfg().getDouble("route-step", 20);
            for (int i = 0; i < r.points.size(); i++) {
                double[] p = r.points.get(i), q = r.points.get((i + 1) % r.points.size());
                double len = Math.hypot(q[0] - p[0], q[1] - p[1]);
                int n = Math.max(1, (int) Math.ceil(len / step));
                for (int k = 0; k < n; k++) {
                    double x = p[0] + (q[0] - p[0]) * k / n, z = p[1] + (q[1] - p[1]) * k / n;
                    double dx = a.cx - x, dz = a.cz - z, dl = Math.hypot(dx, dz);
                    if (dl > 0.1) { x += dx / dl * 4; z += dz / dl * 4; }
                    a.route.add(new double[]{x, z});
                }
            }
        }
        if (r.claims != null && !r.claims.isEmpty()) {
            double sx = 0, sz = 0;
            for (int[] c : r.claims) {
                a.claims.add(ck(c[0], c[1]));
                grow(a, c[0] * 16, c[1] * 16); grow(a, c[0] * 16 + 16, c[1] * 16 + 16);
                sx += c[0] * 16 + 8; sz += c[1] * 16 + 8;
            }
            if (r.points == null || r.points.size() < 3) {
                a.cx = sx / r.claims.size(); a.cz = sz / r.claims.size();
                List<double[]> edge = new ArrayList<>();
                for (int[] c : r.claims)
                    if (!a.claims.contains(ck(c[0] + 1, c[1])) || !a.claims.contains(ck(c[0] - 1, c[1]))
                            || !a.claims.contains(ck(c[0], c[1] + 1)) || !a.claims.contains(ck(c[0], c[1] - 1)))
                        edge.add(new double[]{c[0] * 16 + 8, c[1] * 16 + 8});
                final double cx = a.cx, cz = a.cz;
                edge.sort(Comparator.comparingDouble(p -> Math.atan2(p[1] - cz, p[0] - cx)));
                a.route.addAll(edge);
            }
        }
        if ((r.points == null || r.points.size() < 3) && (r.claims == null || r.claims.isEmpty())) {
            if (r.x == null || r.z == null) return null;
            a.radius = cfg().getDouble("pin-radius", 40);
            a.cx = r.x; a.cz = r.z;
            grow(a, r.x - a.radius, r.z - a.radius); grow(a, r.x + a.radius, r.z + a.radius);
            for (int i = 0; i < 8; i++) {
                double ang = i * Math.PI / 4;
                a.route.add(new double[]{a.cx + Math.cos(ang) * (a.radius - 6), a.cz + Math.sin(ang) * (a.radius - 6)});
            }
        }
        return a;
    }

    private static void grow(Area a, double x, double z) {
        a.minX = Math.min(a.minX, x); a.maxX = Math.max(a.maxX, x);
        a.minZ = Math.min(a.minZ, z); a.maxZ = Math.max(a.maxZ, z);
    }

    private static boolean inPoly(double x, double z, List<double[]> pts) {
        boolean in = false;
        for (int i = 0, j = pts.size() - 1; i < pts.size(); j = i++) {
            double xi = pts.get(i)[0], zi = pts.get(i)[1], xj = pts.get(j)[0], zj = pts.get(j)[1];
            if ((zi > z) != (zj > z) && x < (xj - xi) * (z - zi) / (zj - zi) + xi) in = !in;
        }
        return in;
    }

    static boolean contains(Area a, double x, double z) {
        if (a.radius > 0) return Math.hypot(x - a.cx, z - a.cz) <= a.radius;
        if (a.r.points != null && a.r.points.size() >= 3 && inPoly(x, z, a.r.points)) return true;
        return a.claims.contains(ck((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4));
    }

    World world(Area a) {
        NamespacedKey k = NamespacedKey.fromString(a.r.world);
        return k == null ? null : Bukkit.getWorld(k);
    }

    boolean inside(Area a, Location l) {
        return l.getWorld() != null && l.getWorld().getKey().toString().equals(a.r.world) && contains(a, l.getX(), l.getZ());
    }

    private Set<Long> chunksOf(Area a) {
        Set<Long> out = new HashSet<>();
        int x0 = (int) Math.floor(a.minX) >> 4, x1 = (int) Math.floor(a.maxX) >> 4, z0 = (int) Math.floor(a.minZ) >> 4, z1 = (int) Math.floor(a.maxZ) >> 4;
        if ((long) (x1 - x0 + 1) * (z1 - z0 + 1) > 250_000) return out; // giant: don't even try
        List<long[]> list = new ArrayList<>();
        for (int x = x0; x <= x1; x++)
            for (int z = z0; z <= z1; z++) {
                double bx = x * 16, bz = z * 16;
                if (contains(a, bx + 8, bz + 8) || contains(a, bx, bz) || contains(a, bx + 16, bz) || contains(a, bx, bz + 16) || contains(a, bx + 16, bz + 16))
                    list.add(new long[]{x, z});
            }
        int max = cfg().getInt("max-chunks-per-realm", 400);
        if (list.size() > max) list.sort(Comparator.comparingDouble(c -> Math.hypot(c[0] * 16 + 8 - a.cx, c[1] * 16 + 8 - a.cz)));
        for (int i = 0; i < Math.min(max, list.size()); i++) out.add(ck((int) list.get(i)[0], (int) list.get(i)[1]));
        return out;
    }

    // ---------------------------------------------------------------- main loop (every second)

    private List<NullRod.Pair> guardsOf(String id) {
        List<NullRod.Pair> out = new ArrayList<>();
        for (NullRod.Pair p : rod.pairs()) if (id.equals(p.realm) && p.body.isValid()) out.add(p);
        return out;
    }

    private void tick() {
        ticks++;
        if (realmsFile.lastModified() != stamp) reload();
        long now = System.currentTimeMillis();
        if (ticks % 60 == 0) { provoked.values().removeIf(t -> t < now); seen.values().removeIf(t -> now - t > 60_000); }
        boolean changed = false;
        for (var it = posts.entrySet().iterator(); it.hasNext(); ) {
            var en = it.next();
            String id = en.getKey();
            Post post = en.getValue();
            Area a = areas.get(id);
            if (a == null && stamp > 0) { // the realm was deleted from the map
                for (NullRod.Pair p : guardsOf(id)) rod.removePair(p);
                it.remove();
                changed = true;
                continue;
            }
            if (a == null) continue;
            World w = world(a);
            if (w == null) continue;
            List<NullRod.Pair> alive = guardsOf(id);
            for (int i = post.want; i < alive.size(); i++) rod.removePair(alive.get(i));
            int missing = post.want - alive.size();
            if (missing <= 0) { post.fast = 0; continue; }
            int n = 0;
            if (post.fast > 0) n = Math.min(Math.min(missing, post.fast), 3);
            else if (now - post.lastSpawn >= cfg().getInt("respawn-seconds", 60) * 1000L) n = 1;
            if (n <= 0) continue;
            boolean hasCaptain = alive.stream().anyMatch(p -> p.commander);
            OfflinePlayer owner = Bukkit.getOfflinePlayer(post.owner);
            for (int i = 0; i < n; i++) {
                Location l = spawnSpot(a, w);
                if (l == null) break;
                boolean captain = !hasCaptain && post.want >= cfg().getInt("captain-min", 6);
                rod.spawnGuard(owner, l, id, a.r.name, a.r.color, captain);
                hasCaptain |= captain;
                w.spawnParticle(Particle.REVERSE_PORTAL, l.clone().add(0, 1, 0), 40, 0.3, 0.9, 0.3, 0.05);
                w.playSound(l, Sound.ENTITY_ENDERMAN_TELEPORT, 0.7f, 0.6f);
                if (post.fast > 0) post.fast--;
                post.lastSpawn = now;
            }
        }
        if (changed) savePosts();
        if (ticks % 5 == 1) tickets();
    }

    /** Keep every guarded realm loaded (so the guards are there even when nobody is near). */
    private void tickets() {
        Map<String, Set<Long>> want = new HashMap<>();
        if (cfg().getBoolean("load-chunks", true))
            for (var en : posts.entrySet()) {
                Area a = areas.get(en.getKey());
                if (a == null || en.getValue().want <= 0) continue;
                World w = world(a);
                if (w != null) want.computeIfAbsent(w.getName(), k -> new HashSet<>()).addAll(a.chunks);
            }
        for (World w : Bukkit.getWorlds()) {
            Set<Long> have = held.computeIfAbsent(w.getName(), k -> new HashSet<>());
            Set<Long> need = want.getOrDefault(w.getName(), Set.of());
            for (Long k : need) if (have.add(k)) w.addPluginChunkTicket((int) (k >> 32), (int) (long) k, plugin);
            for (var it = have.iterator(); it.hasNext(); ) {
                long k = it.next();
                if (need.contains(k)) continue;
                it.remove();
                if (!ChunkLoader.kept(plugin, w, (int) (k >> 32), (int) k)) w.removePluginChunkTicket((int) (k >> 32), (int) k, plugin);
            }
        }
    }

    void shutdown() {
        for (World w : Bukkit.getWorlds()) {
            Set<Long> have = held.remove(w.getName());
            if (have == null) continue;
            for (long k : have) if (!ChunkLoader.kept(plugin, w, (int) (k >> 32), (int) k)) w.removePluginChunkTicket((int) (k >> 32), (int) k, plugin);
        }
    }

    /** A free spot on the ground somewhere in the realm. */
    private Location spawnSpot(Area a, World w) {
        for (int i = 0; i < 40; i++) {
            double x = i == 39 ? a.cx : a.minX + R().nextDouble() * (a.maxX - a.minX);
            double z = i == 39 ? a.cz : a.minZ + R().nextDouble() * (a.maxZ - a.minZ);
            if (!contains(a, x, z)) continue;
            Location g = ground(w, x, z, Double.NaN);
            if (g == null) continue;
            Location safe = Legs.safeSpot(g, 4);
            if (safe != null) return safe;
        }
        return null;
    }

    /** The ground at x z: close to nearY if given (so patrols stay on their level), else the surface. */
    static Location ground(World w, double x, double z, double nearY) {
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        if (!w.isChunkLoaded(bx >> 4, bz >> 4)) return null;
        if (!Double.isNaN(nearY)) {
            int y0 = (int) Math.floor(nearY);
            for (int dy = 0; dy <= 12; dy++)
                for (int y : new int[]{y0 + dy, y0 - dy})
                    if (y > w.getMinHeight() && y < w.getMaxHeight() - 2 && fits(w, bx, y, bz)) return new Location(w, bx + 0.5, y, bz + 0.5);
        }
        if (w.hasCeiling()) { // Nether: under the bedrock roof, find a floor
            for (int y = Math.min(w.getMaxHeight() - 3, 118); y > w.getMinHeight() + 1; y--)
                if (fits(w, bx, y, bz)) return new Location(w, bx + 0.5, y, bz + 0.5);
            return null;
        }
        int y = w.getHighestBlockYAt(bx, bz, HeightMap.MOTION_BLOCKING_NO_LEAVES) + 1;
        if (y <= w.getMinHeight() + 1) return null; // the void (the End)
        return fits(w, bx, y, bz) ? new Location(w, bx + 0.5, y, bz + 0.5) : null;
    }

    private static boolean fits(World w, int x, int y, int z) {
        return Legs.open(w.getBlockAt(x, y, z)) && Legs.open(w.getBlockAt(x, y + 1, z)) && Legs.standable(w, x, y, z)
                && !w.getBlockAt(x, y, z).isLiquid();
    }

    // ---------------------------------------------------------------- who is an enemy

    Area areaOf(NullRod.Pair p) { return p == null || p.realm == null ? null : areas.get(p.realm); }

    private static boolean has(List<String> l, Realm r) {
        if (l == null) return false;
        for (String s : l) if (s.equals(r.id) || s.equalsIgnoreCase(r.name)) return true;
        return false;
    }

    static boolean war(Realm x, Realm y) { return x != y && (has(x.wars, y) || has(y.wars, x)); }
    static boolean ally(Realm x, Realm y) { return has(x.allies, y) || has(y.allies, x); }

    private static boolean belongs(Realm r, String name) {
        if (r.king != null && r.king.equalsIgnoreCase(name)) return true;
        if (r.members != null) for (String m : r.members) if (m.equalsIgnoreCase(name)) return true;
        return false;
    }

    /** Two players in the same realm, or in allied realms. */
    boolean friendly(String a, String b) {
        if (a.equalsIgnoreCase(b)) return true;
        for (Area x : areas.values()) {
            if (!belongs(x.r, a)) continue;
            for (Area y : areas.values()) if (belongs(y.r, b) && (x == y || ally(x.r, y.r))) return true;
        }
        return false;
    }

    /** Guards of two realms at war with each other. */
    boolean atWar(NullRod.Pair a, NullRod.Pair b) {
        if (a.realm == null || b.realm == null || a.realm.equals(b.realm)) return false;
        Area x = areas.get(a.realm), y = areas.get(b.realm);
        return x != null && y != null && war(x.r, y.r);
    }

    /** A player who belongs to a realm at war with this one (and not to this realm or a friend of it). */
    boolean enemyPlayer(Area a, Player pl, UUID owner) {
        if (pl.getUniqueId().equals(owner)) return false;
        String name = pl.getName();
        if (belongs(a.r, name)) return false;
        boolean enemy = false;
        for (Area o : areas.values()) {
            if (o == a || !belongs(o.r, name)) continue;
            if (ally(a.r, o.r)) return false;
            if (war(a.r, o.r)) enemy = true;
        }
        return enemy;
    }

    private boolean provoked(Area a, Entity t) {
        Long u = provoked.get(a.r.id + ":" + t.getUniqueId());
        return u != null && u > System.currentTimeMillis();
    }

    /** Should this guard fight t? */
    boolean validTarget(NullRod.Pair p, LivingEntity t) {
        Area a = areaOf(p);
        if (a == null || t.getUniqueId().equals(p.owner)) return false;
        if (t instanceof Player pl && (pl.getGameMode() == GameMode.CREATIVE || pl.getGameMode() == GameMode.SPECTATOR)) return false;
        NullRod.Pair o = rod.pairOfBody(t.getUniqueId());
        boolean angry = provoked(a, t);
        boolean enemy;
        if (o != null) enemy = atWar(p, o) || (angry && !rod.isFriendly(p.owner, t));
        else if (rod.isFriendly(p.owner, t)) return false;
        else if (t instanceof Player pl) enemy = angry || enemyPlayer(a, pl, p.owner);
        else if (t instanceof Enemy) enemy = angry || cfg().getBoolean("attack-mobs", true);
        else enemy = angry;
        if (!enemy) return false;
        long now = System.currentTimeMillis();
        String k = a.r.id + ":" + t.getUniqueId();
        if (inside(a, t.getLocation())) { seen.put(k, now); return true; }
        if (!t.getWorld().equals(p.body.getWorld())) return false;
        double d2 = t.getLocation().distanceSquared(p.body.getLocation());
        if (angry && d2 < 32 * 32) return true; // shooting at us from outside
        Long s = seen.get(k);
        return s != null && now - s < cfg().getInt("chase-seconds", 10) * 1000L && d2 < 48 * 48;
    }

    /** The closest enemy this guard can see. */
    LivingEntity findEnemy(NullRod.Pair p) {
        Area a = areaOf(p);
        if (a == null) return null;
        double r = cfg().getDouble("sight", 24);
        LivingEntity best = null;
        double bd = r * r;
        for (Entity e : p.body.getNearbyEntities(r, 12, r)) {
            if (!(e instanceof LivingEntity le) || le.isDead() || e == p.brain) continue;
            double d = e.getLocation().distanceSquared(p.body.getLocation());
            if (d >= bd || !validTarget(p, le)) continue;
            bd = d;
            best = le;
        }
        return best;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGuardHit(EntityDamageByEntityEvent e) {
        NullRod.Pair v = rod.pairOfBody(e.getEntity().getUniqueId());
        if (v == null || v.realm == null) return;
        Entity src = e.getDamager() instanceof Projectile pr && pr.getShooter() instanceof Entity sh ? sh : e.getDamager();
        if (!(src instanceof LivingEntity) || rod.friendlyTo(v, src)) return;
        provoked.put(v.realm + ":" + src.getUniqueId(), System.currentTimeMillis() + cfg().getInt("provoke-seconds", 60) * 1000L);
    }

    @EventHandler
    public void onGuardDeath(EntityDeathEvent e) {
        NullRod.Pair p = rod.pairOfBody(e.getEntity().getUniqueId());
        if (p == null || p.realm == null) return;
        Post post = posts.get(p.realm);
        if (post != null) post.lastSpawn = System.currentTimeMillis(); // the next one comes a minute later
    }

    // ---------------------------------------------------------------- patrols

    private int squadSize() { return Math.max(2, cfg().getInt("squad-size", 4)); }

    private boolean holdsCenter(int squadNo, int total) {
        return squadNo == 0 && (total + squadSize() - 1) / squadSize() >= 3;
    }

    boolean isLeader(NullRod.Pair p, List<NullRod.Pair> row) {
        int i = row == null ? 0 : row.indexOf(p);
        int total = row == null ? 1 : row.size();
        return i >= 0 && i % squadSize() == 0 && !holdsCenter(i / squadSize(), total);
    }

    /** Where this guard should be right now (the Location's direction = where to look). */
    Location patrolSlot(NullRod.Pair p, List<NullRod.Pair> row) {
        Area a = areaOf(p);
        if (a == null) return null;
        World w = world(a);
        if (w == null || !w.equals(p.body.getWorld())) return null;
        int size = squadSize();
        int i = row == null ? 0 : Math.max(0, row.indexOf(p));
        int total = row == null ? 1 : row.size();
        int squadNo = i / size, pos = i % size;
        Location me = p.body.getLocation();
        if (holdsCenter(squadNo, total)) { // the center squad stands guard in a ring, facing out
            int n = Math.min(size, total);
            double ang = pos * Math.PI * 2 / n;
            Vector out = new Vector(Math.cos(ang), 0, Math.sin(ang));
            Location c = ground(w, a.cx + out.getX() * 3, a.cz + out.getZ() * 3, me.getY());
            if (c == null) c = ground(w, a.cx + out.getX() * 3, a.cz + out.getZ() * 3, Double.NaN);
            if (c == null) return null;
            c.setDirection(out);
            return c;
        }
        NullRod.Pair leader = row == null || squadNo * size >= row.size() ? p : row.get(squadNo * size);
        Squad sq = squads.computeIfAbsent(a.r.id + ":" + squadNo, k -> new Squad());
        long now = System.currentTimeMillis();
        if (p == leader) {
            if (!sq.has) nextGoal(a, sq, squadNo, me);
            double d = Math.hypot(sq.gx - me.getX(), sq.gz - me.getZ());
            if (d < 3) {
                if (sq.waitUntil == 0) sq.waitUntil = now + 2000 + R().nextInt(4000); // look around a bit
                else if (now > sq.waitUntil) nextGoal(a, sq, squadNo, me);
            } else if (now - sq.since > 45_000) nextGoal(a, sq, squadNo, me); // could not get there
            Location g = ground(w, sq.gx, sq.gz, me.getY());
            if (g == null) g = ground(w, sq.gx, sq.gz, Double.NaN);
            if (g == null) { nextGoal(a, sq, squadNo, me); return null; }
            Vector look = g.toVector().subtract(me.toVector()).setY(0);
            g.setDirection(look.lengthSquared() > 0.01 ? look : me.getDirection());
            return g;
        }
        // followers: rows of two behind the leader
        Location ll = leader.body.getLocation();
        Vector fwd = ll.getDirection().setY(0);
        if (fwd.lengthSquared() < 0.01) fwd = new Vector(0, 0, 1);
        fwd.normalize();
        Vector right = new Vector(-fwd.getZ(), 0, fwd.getX());
        int r = (pos - 1) / 2 + 1, c = (pos - 1) % 2;
        Location slot = ll.clone().subtract(fwd.clone().multiply(1.8 * r)).add(right.multiply(c == 0 ? -0.9 : 0.9));
        slot.setDirection(fwd);
        return slot;
    }

    /** Odd squads walk the border (half each way), even squads roam the inside. */
    private void nextGoal(Area a, Squad sq, int squadNo, Location me) {
        sq.has = true;
        sq.since = System.currentTimeMillis();
        sq.waitUntil = 0;
        if (squadNo % 2 == 1 && !a.route.isEmpty()) {
            int n = a.route.size();
            if (sq.wp < 0) {
                double best = Double.MAX_VALUE;
                for (int k = 0; k < n; k++) {
                    double d = Math.hypot(a.route.get(k)[0] - me.getX(), a.route.get(k)[1] - me.getZ());
                    if (d < best) { best = d; sq.wp = k; }
                }
            } else sq.wp = Math.floorMod(sq.wp + (squadNo % 4 == 1 ? 1 : -1), n);
            sq.gx = a.route.get(sq.wp)[0];
            sq.gz = a.route.get(sq.wp)[1];
            return;
        }
        for (int k = 0; k < 30; k++) {
            double x = a.minX + R().nextDouble() * (a.maxX - a.minX), z = a.minZ + R().nextDouble() * (a.maxZ - a.minZ);
            if (contains(a, x, z)) { sq.gx = x; sq.gz = z; return; }
        }
        sq.gx = a.cx; sq.gz = a.cz;
    }

    // ---------------------------------------------------------------- looks

    private static int[] rgb(String hex) {
        try { int v = Integer.parseInt(hex.replace("#", ""), 16); return new int[]{v >> 16 & 255, v >> 8 & 255, v & 255}; }
        catch (Exception e) { return new int[]{255, 255, 255}; }
    }

    private static final Object[][] TRIMS = {
            {"quartz", 0xE3D4C4}, {"iron", 0xCECACA}, {"netherite", 0x625859}, {"redstone", 0x971607}, {"copper", 0xB4684D},
            {"gold", 0xDEB12D}, {"emerald", 0x11A036}, {"diamond", 0x6EECD2}, {"lapis", 0x416E97}, {"amethyst", 0x9A5CC6}, {"resin", 0xFC7812}};

    /** The armor-trim material closest to a realm color. */
    static String trimFor(String hex) {
        int[] c = rgb(hex == null ? "#ffffff" : hex);
        String best = "quartz";
        double bd = Double.MAX_VALUE;
        for (Object[] t : TRIMS) {
            int v = (Integer) t[1];
            double d = Math.pow(c[0] - (v >> 16 & 255), 2) + Math.pow(c[1] - (v >> 8 & 255), 2) + Math.pow(c[2] - (v & 255), 2);
            if (d < bd) { bd = d; best = (String) t[0]; }
        }
        return best;
    }

    /** The dye (shield color) closest to a realm color. */
    static DyeColor dyeFor(String hex) {
        int[] c = rgb(hex == null ? "#ffffff" : hex);
        DyeColor best = DyeColor.WHITE;
        double bd = Double.MAX_VALUE;
        for (DyeColor dc : DyeColor.values()) {
            var v = dc.getColor();
            double d = Math.pow(c[0] - v.getRed(), 2) + Math.pow(c[1] - v.getGreen(), 2) + Math.pow(c[2] - v.getBlue(), 2);
            if (d < bd) { bd = d; best = dc; }
        }
        return best;
    }

    // ---------------------------------------------------------------- command

    private Area find(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        for (Area a : areas.values()) if (a.r.name.equalsIgnoreCase(n) || a.r.id.equalsIgnoreCase(n)) return a;
        return null;
    }

    private static String nice(String n) { return n.replace('_', ' '); }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (realmsFile.lastModified() != stamp) reload();
        String sub = a.length > 0 ? a[0].toLowerCase(Locale.ROOT) : "";
        if (sub.isEmpty() || sub.equals("help")) {
            s.sendMessage("§8[§5Realm Guards§8] §7NULL soldiers that patrol a realm from the map.");
            s.sendMessage("§5/realmguard <realm> <count> §7- set how many guard it (0 = none)");
            s.sendMessage("§5/realmguard list §7- every guarded realm");
            s.sendMessage("§5/realmguard remove <realm>");
            s.sendMessage("§7They kill: people of realms at war with theirs (§f/realm war <a> <b>§7), hostile mobs, and anyone who hits them.");
            return true;
        }
        if (sub.equals("list")) {
            if (posts.isEmpty()) { s.sendMessage("§7No realm has guards yet."); return true; }
            for (var en : posts.entrySet()) {
                Area ar = areas.get(en.getKey());
                if (ar == null) continue;
                List<String> foes = new ArrayList<>();
                for (Area o : areas.values()) if (war(ar.r, o.r)) foes.add(nice(o.r.name));
                s.sendMessage("§5" + nice(ar.r.name) + " §7(" + ar.r.type + ", " + ar.r.world.replace("minecraft:", "") + "): §f"
                        + guardsOf(en.getKey()).size() + "/" + en.getValue().want + " §7guards, " + ar.chunks.size() + " chunks loaded"
                        + (foes.isEmpty() ? ", at peace" : ", §cat war with " + String.join(", ", foes)));
            }
            return true;
        }
        String realmName = sub.equals("remove") ? (a.length > 1 ? a[1] : null) : a[0];
        int count;
        if (sub.equals("remove")) count = 0;
        else if (a.length >= 2) {
            try { count = Integer.parseInt(a[1]); } catch (NumberFormatException e) { s.sendMessage("§cThe count must be a number."); return true; }
        } else { s.sendMessage("§cUse: /realmguard <realm> <count>"); return true; }
        if (realmName == null) { s.sendMessage("§cUse: /realmguard remove <realm>"); return true; }
        Area ar = find(realmName);
        if (ar == null) { s.sendMessage("§cNo kingdom, empire, region or city called " + realmName + " on the map."); return true; }
        int max = cfg().getInt("max-per-realm", 100);
        count = Math.max(0, Math.min(max, count));
        if (count == 0) {
            posts.remove(ar.r.id);
            int n = 0;
            for (NullRod.Pair p : guardsOf(ar.r.id)) { rod.removePair(p); n++; }
            savePosts();
            tickets();
            s.sendMessage("§5" + nice(ar.r.name) + " §7has no guards now (" + n + " sent away).");
            return true;
        }
        UUID owner;
        Post old = posts.get(ar.r.id);
        if (s instanceof Player pl) owner = pl.getUniqueId();
        else if (a.length >= 3 && Bukkit.getOfflinePlayerIfCached(a[2]) != null) owner = Bukkit.getOfflinePlayerIfCached(a[2]).getUniqueId();
        else if (old != null) owner = old.owner;
        else { s.sendMessage("§cFrom the console: /realmguard <realm> <count> <owner>"); return true; }
        Post p = old != null ? old : new Post();
        p.owner = owner;
        p.want = count;
        p.fast = Math.max(0, count - guardsOf(ar.r.id).size());
        posts.put(ar.r.id, p);
        savePosts();
        tickets();
        World w = world(ar);
        s.sendMessage("§5" + nice(ar.r.name) + " §7now has §f" + count + " §7NULL guards" + (p.fast > 0 ? " (they are arriving now)" : "") + ".");
        if (w == null) s.sendMessage("§cIts world (" + ar.r.world + ") is not loaded, they will come when it is.");
        if (ar.chunks.isEmpty()) s.sendMessage("§eThis realm is too big to keep loaded: guards only patrol where players are.");
        else if (ar.chunks.size() >= cfg().getInt("max-chunks-per-realm", 400)) s.sendMessage("§eOnly the middle " + ar.chunks.size() + " chunks stay loaded (it's big).");
        List<String> foes = new ArrayList<>();
        for (Area o : areas.values()) if (war(ar.r, o.r)) foes.add(nice(o.r.name));
        s.sendMessage(foes.isEmpty() ? "§7At peace right now. Start a war with §f/realm war " + ar.r.name + " <other realm>"
                : "§cAt war with: " + String.join(", ", foes));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        String last = a.length == 0 ? "" : a[a.length - 1].toLowerCase(Locale.ROOT);
        if (a.length == 1) { out.add("list"); out.add("remove"); out.add("help"); for (Area ar : areas.values()) out.add(ar.r.name); }
        else if (a.length == 2 && a[0].equalsIgnoreCase("remove")) for (String id : posts.keySet()) { Area ar = areas.get(id); if (ar != null) out.add(ar.r.name); }
        else if (a.length == 2) out.addAll(List.of("5", "10", "20", "30", "50"));
        out.removeIf(x -> !x.toLowerCase(Locale.ROOT).startsWith(last));
        return out;
    }
}
