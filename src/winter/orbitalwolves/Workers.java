package winter.orbitalwolves;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import org.bukkit.block.structure.Mirror;
import org.bukkit.block.structure.StructureRotation;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Leaves;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

/**
 * Worker Nulls: summoned with the Worker Null Rod, they never fight. They float through blocks and work:
 * dig an area (or only its edge) down to bedrock, mine ores, chop trees (and replant), harvest + replant farms,
 * and pick up items. Everything goes into chests you link (then your inventory). Command: /worker
 */
final class Workers implements Listener, CommandExecutor, TabCompleter {

    enum Kind { DIG, TRENCH, MINE, CHOP, FARM, COLLECT, BUILD }

    static final class Job {
        final UUID owner;
        final Kind kind;
        final World world;
        final int x1, y1, z1, x2, y2, z2; // inclusive box
        final int edge;                   // trench width
        final Set<Material> want = new HashSet<>();
        final Location center;
        final int radius;
        int cx, cy, cz;
        boolean scanDone;
        final ArrayDeque<Block> queue = new ArrayDeque<>();
        int scanLeft; // blocks the scan may still check this tick (shared by the whole crew)
        int scanTick = -1;
        final Set<Long> queued = new HashSet<>();
        final Set<UUID> claimedItems = new HashSet<>();
        List<Item> items = new ArrayList<>();
        final List<ItemStack> pending = new ArrayList<>();
        final Set<Long> chunks = new HashSet<>();
        boolean paused;
        long broken, total;
        int age, idle, loopWait;
        // building a schematic
        Schematics.Plan plan;
        int ox, oy, oz;
        long[] order;
        int phase, ord, inFlight, skipped, placed;   // phase 0 = clear (top-down), 1 = place (bottom-up)
        final ArrayDeque<Integer> bq = new ArrayDeque<>();
        final List<Integer> pool = new ArrayList<>(); // next spots, handed to the nearest worker
        final List<Integer> waiting = new ArrayList<>();
        final Map<Material, Integer> missing = new LinkedHashMap<>();
        boolean needMats;
        // gathering missing materials
        boolean gathering;
        Map<Material, Integer> raw = new LinkedHashMap<>(), cant = new LinkedHashMap<>();
        Set<Material> sources = new HashSet<>();
        final ArrayDeque<Block> gq = new ArrayDeque<>();
        final Set<Long> gqueued = new HashSet<>();
        final List<NullRod.Pair> temps = new ArrayList<>();
        final Map<Long, int[]> tiles = new HashMap<>();
        final ArrayDeque<UUID> pq = new ArrayDeque<>();
        final Set<UUID> pqueued = new HashSet<>();
        String lastNote;
        int gatherTicks;
        boolean travel; // not a real job: lets workers dig through natural blocks to reach a spot
        boolean voidNote;
        // mining with no size limit: search chunk by chunk in rings around the start, closest first
        boolean spiral, chunkOk, ringHadLand;
        int c0x, c0z, ring, ringPos, dx, dz, maxRing = -1; // maxRing -1 = no limit
        int lx, ly, lz;
        long chunksSearched;
        // where a build came from (so it can be picked up again after a restart)
        File src;
        String srcName;
        StructureRotation rot = StructureRotation.NONE;
        Mirror mir = Mirror.NONE;
        Map<String, Schematics.RegionOverride> ov;
        boolean pausedByOwner;

        Job(UUID owner, Kind kind, World w, int x1, int y1, int z1, int x2, int y2, int z2, int edge, Location center, int radius) {
            this.owner = owner; this.kind = kind; this.world = w;
            this.x1 = Math.min(x1, x2); this.x2 = Math.max(x1, x2);
            this.y1 = Math.min(y1, y2); this.y2 = Math.max(y1, y2);
            this.z1 = Math.min(z1, z2); this.z2 = Math.max(z1, z2);
            this.edge = edge; this.center = center; this.radius = radius;
            reset();
            long sx = this.x2 - this.x1 + 1L, sy = this.y2 - this.y1 + 1L, sz = this.z2 - this.z1 + 1L;
            total = sx * sy * sz;
            if (kind == Kind.TRENCH) {
                long in = Math.max(0, sx - 2L * edge) * Math.max(0, sz - 2L * edge);
                total = (sx * sz - in) * sy;
            }
        }

        void reset() { cx = x1; cy = y2; cz = z1; scanDone = false; }

        long done() { // blocks the cursor has passed
            long layer = (long) (x2 - x1 + 1) * (z2 - z1 + 1);
            long passed = (long) (y2 - cy) * layer + (long) (cz - z1) * (x2 - x1 + 1) + (cx - x1);
            if (kind == Kind.TRENCH) return Math.min(total, passed * total / Math.max(1, layer * (y2 - y1 + 1L)));
            return Math.min(total, passed);
        }
    }

    static final class WS {
        Block target;
        Item item;
        int breakT = -1;
        int entry = -1, phase, entryAge;
        org.bukkit.entity.LivingEntity prey;
        int chase;
        // walking: a path of block cells (feet positions) and where it leads
        List<Long> path;
        int pi, pathAge, fails, stuck;
        double bestD = Double.MAX_VALUE;
        long goalKey = Long.MIN_VALUE;
        Location goalPoint;
        boolean giveUp, tunnel; // tunnel = the path digs through natural blocks (no way around)
        // breaking like a player: one block at a time, with progress and cracks
        Block mining;
        double prog;
        int mineT, delay, minedTick = -1;
        final ArrayDeque<Block> pillar = new ArrayDeque<>(); // dirt they stood on to reach high logs (taken down after)
    }

    /** Mobs a gatherer is hunting -> the build job that wants their drops. */
    private final Map<UUID, Job> hunted = new HashMap<>();

    /** A schematic waiting for /worker build confirm, shown as a glowing box. */
    static final class Preview {
        Schematics.Raw raw;
        String name;
        World world;
        StructureRotation rot = StructureRotation.NONE;
        Mirror mir = Mirror.NONE;
        Map<String, Schematics.RegionOverride> ov;
        Schematics.Plan plan;
        int ox, oy, oz, age;
        boolean litematica;
        File src;
    }

    private static final Set<Material> NEVER = EnumSet.noneOf(Material.class);
    private static final Map<Material, Material> SEEDS = new HashMap<>();
    static {
        for (String n : new String[]{"BEDROCK", "BARRIER", "END_PORTAL_FRAME", "END_PORTAL", "END_GATEWAY", "NETHER_PORTAL",
                "SPAWNER", "TRIAL_SPAWNER", "VAULT", "REINFORCED_DEEPSLATE", "LIGHT", "COMMAND_BLOCK", "CHAIN_COMMAND_BLOCK",
                "REPEATING_COMMAND_BLOCK", "STRUCTURE_BLOCK", "STRUCTURE_VOID", "JIGSAW", "MOVING_PISTON", "PISTON_HEAD",
                "BUDDING_AMETHYST", "DRAGON_EGG"}) {
            Material m = Material.getMaterial(n);
            if (m != null) NEVER.add(m);
        }
        SEEDS.put(Material.WHEAT, Material.WHEAT_SEEDS);
        SEEDS.put(Material.CARROTS, Material.CARROT);
        SEEDS.put(Material.POTATOES, Material.POTATO);
        SEEDS.put(Material.BEETROOTS, Material.BEETROOT_SEEDS);
        SEEDS.put(Material.NETHER_WART, Material.NETHER_WART);
        SEEDS.put(Material.COCOA, Material.COCOA_BEANS);
    }

    private static ItemStack tool(Material m) {
        ItemStack it = new ItemStack(m);
        it.addUnsafeEnchantment(Enchantment.EFFICIENCY, 5);
        it.addUnsafeEnchantment(Enchantment.FORTUNE, 3);
        it.addUnsafeEnchantment(Enchantment.UNBREAKING, 3);
        it.addUnsafeEnchantment(Enchantment.MENDING, 1);
        return it;
    }
    private static final ItemStack PICK = tool(Material.NETHERITE_PICKAXE), AXE = tool(Material.NETHERITE_AXE),
            SHOVEL = tool(Material.NETHERITE_SHOVEL), HOE = tool(Material.NETHERITE_HOE);

    private final OrbitalWolves plugin;
    private final NullRod rod;
    private final Runnable reAddOtherTickets;
    private final NamespacedKey rodKey, sizeKey, pearlKey;
    private final Map<UUID, Job> jobs = new HashMap<>();
    private final Map<NullRod.Pair, WS> ws = new HashMap<>();
    private final Map<UUID, Location> pos1 = new HashMap<>(), pos2 = new HashMap<>();
    private final Map<UUID, Long> cooldown = new HashMap<>();
    private final Map<UUID, Preview> previews = new HashMap<>();
    private int ticks;

    Workers(OrbitalWolves plugin, NullRod rod, Runnable reAddOtherTickets) {
        this.plugin = plugin;
        this.rod = rod;
        this.reAddOtherTickets = reAddOtherTickets;
        this.rodKey = new NamespacedKey(plugin, "worker_rod");
        this.sizeKey = new NamespacedKey(plugin, "worker_size");
        this.pearlKey = new NamespacedKey(plugin, "worker_pearl");
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        rod.legs.placed = this::notePlaced;
        Bukkit.getScheduler().runTaskLater(plugin, this::restoreState, 100L); // after the worlds are up
    }

    private ConfigurationSection c() {
        ConfigurationSection s = plugin.getConfig().getConfigurationSection("workers");
        return s != null ? s : plugin.getConfig().createSection("workers");
    }

    // ================================================================ the rod

    Map<String, Integer> sizes() {
        Map<String, Integer> out = new LinkedHashMap<>();
        ConfigurationSection s = c().getConfigurationSection("sizes");
        if (s != null) for (String k : s.getKeys(false)) out.put(k.toLowerCase(Locale.ROOT), Math.max(1, s.getInt(k)));
        if (out.isEmpty()) { out.put("small", 2); out.put("medium", 4); out.put("large", 8); out.put("mega", 16); }
        return out;
    }

    ItemStack rodItem(String size) {
        int n = sizes().getOrDefault(size, 2);
        String nice = size.substring(0, 1).toUpperCase(Locale.ROOT) + size.substring(1);
        ItemStack it = new ItemStack(Material.FISHING_ROD);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text("Worker Null Rod", NamedTextColor.AQUA, TextDecoration.BOLD)
                .append(Component.text(" - ", NamedTextColor.GRAY).decoration(TextDecoration.BOLD, false))
                .append(Component.text(nice, NamedTextColor.WHITE).decoration(TextDecoration.BOLD, false))
                .decoration(TextDecoration.ITALIC, false));
        m.lore(List.of(
                Component.text("Right-click: " + n + " Worker Nulls", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("They dig, mine, chop, farm and", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("collect into your chests. Never fight.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Jobs: /worker", NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false),
                Component.text("Sneak + right-click: send them away", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
        m.setEnchantmentGlintOverride(true);
        m.setUnbreakable(true);
        m.getPersistentDataContainer().set(rodKey, PersistentDataType.BYTE, (byte) 1);
        m.getPersistentDataContainer().set(sizeKey, PersistentDataType.STRING, size);
        it.setItemMeta(m);
        return it;
    }

    private boolean isRod(ItemStack it) {
        return it != null && it.hasItemMeta() && it.getItemMeta().getPersistentDataContainer().has(rodKey, PersistentDataType.BYTE);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onUse(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        ItemStack held = p.getInventory().getItemInMainHand();
        if (!isRod(held)) return;
        e.setCancelled(true);
        UUID me = p.getUniqueId();
        if (p.isSneaking()) {
            int n = 0;
            for (NullRod.Pair x : rod.workersOf(me)) { rod.removePair(x); n++; }
            stopJob(me, null);
            p.sendActionBar(Component.text("Sent away " + n + " Worker Null(s).", NamedTextColor.AQUA));
            return;
        }
        long now = System.currentTimeMillis(), wait = cooldown.getOrDefault(me, 0L) - now;
        if (wait > 0) { p.sendActionBar(Component.text("Worker Rod recharging: " + (wait / 1000 + 1) + "s", NamedTextColor.RED)); return; }
        int cap = c().getInt("max-alive", 0); // 0 = no limit
        int room = cap <= 0 ? Integer.MAX_VALUE : Math.max(0, cap - rod.workersOf(me).size());
        int n = Math.min(room, sizes().getOrDefault(held.getItemMeta().getPersistentDataContainer()
                .getOrDefault(sizeKey, PersistentDataType.STRING, "small"), 2));
        if (n <= 0) { p.sendActionBar(Component.text("You already have the max Worker Nulls.", NamedTextColor.RED)); return; }
        cooldown.put(me, now + c().getInt("cooldown-seconds", 10) * 1000L);
        callWorkers(p, n);
    }

    /** n Worker Nulls drop in (as ender pearls) where the player looks. */
    private void callWorkers(Player p, int n) {
        UUID me = p.getUniqueId();
        Block tb = p.getTargetBlockExact(100, FluidCollisionMode.NEVER);
        Location center = tb != null ? tb.getLocation().add(0.5, 1, 0.5) : p.getLocation();
        World w = center.getWorld();
        double top = Math.min(center.getY() + 30, w.getMaxHeight() - 2), spread = 1 + Math.sqrt(n);
        w.playSound(center, Sound.BLOCK_BEACON_ACTIVATE, 1.5f, 1.2f);
        p.sendActionBar(Component.text(n + " Worker Null(s) coming. Give them a job: /worker", NamedTextColor.AQUA));
        String owner = me.toString();
        for (int i = 0; i < n; i++) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                ThreadLocalRandom r = ThreadLocalRandom.current();
                double a = r.nextDouble(Math.PI * 2), d = Math.sqrt(r.nextDouble()) * spread;
                w.spawn(new Location(w, center.getX() + Math.cos(a) * d, top, center.getZ() + Math.sin(a) * d), EnderPearl.class, pe -> {
                    pe.setVelocity(new Vector(0, -1.6, 0));
                    pe.getPersistentDataContainer().set(pearlKey, PersistentDataType.STRING, owner);
                });
            }, 10L + i * 2L);
        }
    }

    @EventHandler
    public void onPearl(ProjectileHitEvent e) {
        if (!(e.getEntity() instanceof EnderPearl pe)) return;
        String o = pe.getPersistentDataContainer().get(pearlKey, PersistentDataType.STRING);
        if (o == null) return;
        Location l = pe.getLocation();
        if (e.getHitBlock() != null) {
            Block b = e.getHitBlock().getRelative(e.getHitBlockFace() != null ? e.getHitBlockFace() : BlockFace.UP);
            for (int up = 0; up < 4 && !(b.isPassable() && b.getRelative(BlockFace.UP).isPassable()); up++) b = b.getRelative(BlockFace.UP);
            l = b.getLocation().add(0.5, 0, 0.5);
        }
        pe.remove();
        l.getWorld().spawnParticle(Particle.PORTAL, l.clone().add(0, 1, 0), 50, 0.3, 0.8, 0.3, 0.8);
        l.getWorld().playSound(l, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1.3f);
        Player owner = Bukkit.getPlayer(UUID.fromString(o));
        if (owner != null) rod.spawnWorker(owner, l);
    }

    @EventHandler(ignoreCancelled = true)
    public void onFish(PlayerFishEvent e) {
        if (isRod(e.getPlayer().getInventory().getItemInMainHand())) e.setCancelled(true);
    }

    // ================================================================ chunk loading around every Worker

    private final Map<UUID, Set<Long>> workerChunks = new HashMap<>(); // world -> chunks kept loaded for Workers

    /** Keeps the chunks around every Worker Null loaded, so they keep working (and walking) with nobody near. */
    private void keepWorkerChunks(boolean refresh) {
        boolean on = c().getBoolean("load-chunks", true);
        int r = Math.max(0, Math.min(3, c().getInt("load-chunk-radius", 1)));
        Map<UUID, Set<Long>> want = new HashMap<>();
        if (on) for (NullRod.Pair p : rod.workersOfAll()) {
            Location l = p.body.getLocation();
            Set<Long> s = want.computeIfAbsent(l.getWorld().getUID(), k -> new HashSet<>());
            int cx = l.getBlockX() >> 4, cz = l.getBlockZ() >> 4;
            for (int x = -r; x <= r; x++) for (int z = -r; z <= r; z++) s.add(((long) (cx + x) << 32) | ((cz + z) & 0xFFFFFFFFL));
        }
        for (var en : workerChunks.entrySet()) { // let go of chunks no Worker is near any more
            World w = Bukkit.getWorld(en.getKey());
            if (w == null) continue;
            Set<Long> keep = want.getOrDefault(en.getKey(), Set.of());
            for (long k : en.getValue()) {
                if (keep.contains(k)) continue;
                int x = (int) (k >> 32), z = (int) k;
                boolean job = false;
                for (Job j : jobs.values()) if (j.world.equals(w) && j.chunks.contains(k)) { job = true; break; }
                if (!job && !ChunkLoader.kept(plugin, w, x, z)) w.removePluginChunkTicket(x, z, plugin);
            }
        }
        for (var en : want.entrySet()) {
            World w = Bukkit.getWorld(en.getKey());
            if (w == null) continue;
            Set<Long> had = workerChunks.getOrDefault(en.getKey(), Set.of());
            for (long k : en.getValue()) if (refresh || !had.contains(k)) w.addPluginChunkTicket((int) (k >> 32), (int) k, plugin);
        }
        workerChunks.clear();
        workerChunks.putAll(want);
    }

    // ================================================================ main loop

    private void tick() {
        ticks++;
        searches = 0;
        cleaningTick();
        if (ticks % 1200 == 0 || (stateDirty && ticks % 100 == 0)) saveState();
        if (ticks % 40 == 0) bars();
        if (ticks % 200 == 0) lagCheck();
        if (ticks % 20 == 0) keepWorkerChunks(ticks % 200 == 0); // every 10 s re-add, in case the pearl trap reset tickets
        Map<UUID, List<NullRod.Pair>> byOwner = new HashMap<>();
        for (NullRod.Pair p : rod.allWorkers()) byOwner.computeIfAbsent(p.owner, k -> new ArrayList<>()).add(p);
        // forget dead workers; give their unfinished block back to the job
        for (var it = ws.entrySet().iterator(); it.hasNext(); ) {
            var en = it.next();
            if (en.getKey().body.isValid()) continue;
            Job j = jobs.get(en.getKey().owner);
            if (j != null && en.getValue().target != null) (j.kind == Kind.BUILD ? j.gq : j.queue).addFirst(en.getValue().target);
            if (j != null && en.getValue().item != null) j.claimedItems.remove(en.getValue().item.getUniqueId());
            if (en.getValue().prey != null) hunted.remove(en.getValue().prey.getUniqueId());
            if (j != null && en.getValue().entry >= 0) { j.bq.addFirst(en.getValue().entry); j.inFlight--; }
            it.remove();
        }
        if (ticks % 20 == 0) for (var en : new ArrayList<>(previews.entrySet())) {
            Preview v = en.getValue();
            Player o = Bukkit.getPlayer(en.getKey());
            if ((v.age += 20) > 20 * 60 * 10 || o == null) { previews.remove(en.getKey()); continue; }
            if (o.getWorld().equals(v.world)) box(o, v.ox + v.plan.minX, v.oy + v.plan.minY, v.oz + v.plan.minZ,
                    v.ox + v.plan.maxX + 1, v.oy + v.plan.maxY + 1, v.oz + v.plan.maxZ + 1);
        }
        for (Job j : new ArrayList<>(jobs.values())) {
            j.age++;
            List<NullRod.Pair> crew = byOwner.get(j.owner);
            if (c().getBoolean("debug-log", false) && j.age % 600 == 1) debugJob(j, crew);
            if (crew == null || crew.isEmpty()) {
                if (++j.idle > 20 * 60 * 5) stopJob(j.owner, "Job stopped: you have no Worker Nulls left.");
                continue;
            }
            j.idle = 0;
            if (j.age % 100 == 0) { for (long k : j.chunks) j.world.addPluginChunkTicket((int) (k >> 32), (int) k, plugin); }
            if (j.pausedByOwner) { j.paused = true; continue; }
            if (j.age % 600 == 300) chestWarn(j);
            if (j.paused && j.kind == Kind.BUILD && free(j.owner)) { j.pending.clear(); j.paused = false; }
            if (j.paused && j.age % 100 == 0) {
                List<ItemStack> left = deposit(j.owner, new ArrayList<>(j.pending), j.kind != Kind.BUILD);
                j.pending.clear();
                j.pending.addAll(left);
                if (left.isEmpty() && (j.kind != Kind.COLLECT || hasRoom(j.owner))) {
                    j.paused = false;
                    tell(j.owner, "There is room again - Worker Nulls are back to work.");
                }
            }
            if (j.kind == Kind.COLLECT && j.age % 10 == 0) {
                List<Item> found = new ArrayList<>();
                for (Item i : j.world.getNearbyEntitiesByType(Item.class, j.center, j.radius, j.radius, j.radius))
                    if (i.getPickupDelay() < 1000 && i.getTicksLived() > 20) found.add(i);
                j.items = found;
            }
            if (j.kind == Kind.BUILD) {
                if (j.needMats && j.age % 100 == 0) needMatsTick(j);
                if (j.needMats && j.gathering && j.gq.size() < 128) gatherSearch(j);
                if (!j.needMats && j.phase == 1 && j.ord >= j.order.length && j.bq.isEmpty() && j.pool.isEmpty() && j.inFlight == 0) {
                    if (!j.waiting.isEmpty()) {
                        j.needMats = true;
                        j.lastNote = null;
                        tell(j.owner, missingText(j));
                        needMatsTick(j);
                    }
                    else { int sc = clearScaffold(j.owner, j);
                        if (rod.voice != null) rod.voice.notice(j.owner, "build-done", "Master, the workers finished " + (j.srcName != null ? j.srcName : j.plan.name) + "."); stopJob(j.owner, "Build done! " + j.plan.name + ": placed " + j.placed + " blocks"
                            + (sc > 0 ? ", taking away " + sc + " cobblestone they put down to reach spots" : "")
                            + (j.skipped > 0 ? ", " + j.skipped + " spots blocked by bedrock/unbreakable blocks" : "") + "."); }
                }
            }
            // whole job done?
            if (j.kind != Kind.COLLECT && j.kind != Kind.BUILD && j.scanDone && j.queue.isEmpty()) {
                boolean busy = false;
                for (NullRod.Pair p : crew) { WS s = ws.get(p); if (s != null && s.target != null) busy = true; }
                if (!busy) {
                    if (j.kind == Kind.FARM) {
                        if (++j.loopWait > 200) { j.loopWait = 0; j.reset(); j.queued.clear(); }
                    } else {
                        if (rod.voice != null) rod.voice.notice(j.owner, "job-done", "Master, the workers are done. " + j.broken + " blocks.");
                        stopJob(j.owner, "Job done! " + j.kind.name().toLowerCase(Locale.ROOT) + ": " + j.broken + " blocks.");
                    }
                }
            }
            Player o = Bukkit.getPlayer(j.owner);
            if (o != null && j.age % 40 == 0 && isRod(o.getInventory().getItemInMainHand())) o.sendActionBar(statusLine(j));
        }
        for (var en : byOwner.entrySet()) {
            Job j = jobs.get(en.getKey());
            Player o = Bukkit.getPlayer(en.getKey());
            List<NullRod.Pair> crew = en.getValue();
            for (int i = 0; i < crew.size(); i++) {
                NullRod.Pair p = crew.get(i);
                WS s = ws.computeIfAbsent(p, k -> new WS());
                try {
                    if (j != null && !j.paused && j.needMats && j.gathering) gather(p, s, j, o, i, crew.size());
                    else if (j == null || j.paused || j.needMats) follow(p, o, i, crew.size());
                    else if (j.kind == Kind.BUILD) build(p, s, j, o, i, crew.size());
                    else if (j.kind == Kind.COLLECT) collect(p, s, j);
                    else work(p, s, j, o, i, crew.size());
                } catch (Throwable ex) {
                    plugin.getLogger().warning("[workers] " + ex);
                    s.target = null;
                    s.path = null;
                }
                if (s.mining != null && s.minedTick != ticks) { crack(p, s.mining, 0f); s.mining = null; s.prog = 0; } // stopped: crack goes away
            }
        }
    }

    /** Every 30 s: what a job is doing, in the server log (to find out why one is stuck). Never item contents. */
    private void debugJob(Job j, List<NullRod.Pair> crew) {
        StringBuilder sb = new StringBuilder("[workers] job " + j.kind + " in " + j.world.getName() + ": "
                + net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(statusLine(j))
                + " | crew " + (crew == null ? 0 : crew.size()) + ", paused " + j.paused + ", pending " + j.pending.size()
                + ", linked chests " + chests(j.owner).size() + ", free chest slots " + freeSlots(j.owner));
        if (j.kind == Kind.BUILD) sb.append(" | phase ").append(j.phase).append(", ord ").append(j.ord).append('/').append(j.order.length)
                .append(", queue ").append(j.bq.size()).append(", inFlight ").append(j.inFlight).append(", needMats ").append(j.needMats)
                .append(", waiting ").append(j.waiting.size()).append(", skipped ").append(j.skipped).append(", placed ").append(j.placed)
                .append(", box ").append(j.x1).append(' ').append(j.y1).append(' ').append(j.z1).append(" -> ")
                .append(j.x2).append(' ').append(j.y2).append(' ').append(j.z2);
        plugin.getLogger().info(sb.toString());
        if (crew == null) return;
        int shown = 0;
        for (NullRod.Pair p : crew) {
            if (shown++ >= 6) break;
            WS s = ws.get(p);
            Location l = p.body.getLocation();
            String what = "idle";
            if (s != null && j.kind == Kind.BUILD && s.entry >= 0) {
                Block b = at(j, s.entry);
                what = "entry " + b.getX() + " " + b.getY() + " " + b.getZ() + " (" + b.getType().name().toLowerCase(Locale.ROOT) + ", "
                        + Math.round(Math.sqrt(b.getLocation().distanceSquared(l))) + " away)";
            } else if (s != null && s.target != null) {
                Block b = s.target;
                what = "target " + b.getX() + " " + b.getY() + " " + b.getZ() + " (" + Math.round(Math.sqrt(b.getLocation().distanceSquared(l))) + " away)";
            }
            plugin.getLogger().info("[workers]   " + p.body.getName() + " at " + l.getBlockX() + " " + l.getBlockY() + " " + l.getBlockZ()
                    + " in " + l.getWorld().getName() + ": " + what
                    + (s == null ? "" : ", path " + (s.path == null ? "none" : s.pi + "/" + s.path.size()) + ", fails " + s.fails + ", stuck " + s.stuck));
        }
    }

    private int freeSlots(UUID owner) {
        int n = 0;
        for (Block b : chests(owner)) if (b.getState(false) instanceof Container con)
            for (ItemStack it : con.getInventory().getStorageContents()) if (it == null || it.getType().isAir()) n++;
        return n;
    }

    private void follow(NullRod.Pair p, Player o, int i, int n) {
        if (o == null) return;
        double a = i * Math.PI * 2 / Math.max(1, n) + ticks * 0.004;
        double r = 2.2 + n * 0.12;
        Location goal = o.getLocation().add(Math.cos(a) * r, 0, Math.sin(a) * r);
        WS s = ws.computeIfAbsent(p, k -> new WS());
        if (go(p, s, null, goal, 1.6, null, false, walk() * 1.15) && ticks % 5 == 0) {
            Location l = p.body.getLocation();
            face(l, o.getEyeLocation().toVector());
            p.body.setRotation(l.getYaw(), l.getPitch());
        }
        s.giveUp = false;
    }

    private void work(NullRod.Pair p, WS s, Job j, Player o, int i, int n) {
        if (s.target == null) {
            s.target = next(j, p.body.getLocation());
            s.breakT = -1;
            if (s.target == null) { if (j.scanDone) follow(p, o, i, n); return; }
            holdTool(p, toolFor(s.target.getType(), j.kind));
        }
        Block b = s.target;
        if (!stillValid(j, b)) { s.target = null; return; }
        if (!go(p, s, b, null, 0, j, false, walk())) {
            if (s.giveUp) { s.giveUp = false; s.target = null; j.skipped++; }
            return;
        }
        if (!mine(p, s, b, toolFor(b.getType(), j.kind))) return;
        s.target = null;
        if (!stillValid(j, b)) return;
        List<ItemStack> drops = brk(j, b, p);
        j.broken++;
        store(j, drops);
    }

    /** Loot into chests; if there is no room, pause the job. */
    private void store(Job j, List<ItemStack> drops) {
        // builds keep everything in the linked chests, so the workers can count and use it
        List<ItemStack> left = deposit(j.owner, drops, j.kind != Kind.BUILD);
        if (!left.isEmpty() && j.kind == Kind.BUILD && free(j.owner)) {
            // free blocks: a build never stops for full chests - what doesn't fit is thrown away
            if (!j.voidNote) { j.voidNote = true; tell(j.owner, "Your chests are full - with free blocks on, the extra blocks from clearing are thrown away so the build keeps going."); }
            return;
        }
        if (!left.isEmpty()) {
            j.pending.addAll(left);
            if (!j.paused) {
                j.paused = true;
                tell(j.owner, "Your Worker Nulls have nowhere to put items! Empty the chests or link more: look at a chest, /worker chest");
            }
        }
    }

    private void collect(NullRod.Pair p, WS s, Job j) {
        if (s.item == null || !s.item.isValid()) {
            if (s.item != null) j.claimedItems.remove(s.item.getUniqueId());
            s.item = null;
            double best = Double.MAX_VALUE;
            Location me = p.body.getLocation();
            for (Item it : j.items) {
                if (!it.isValid() || j.claimedItems.contains(it.getUniqueId()) || !it.getWorld().equals(me.getWorld())) continue;
                double d = it.getLocation().distanceSquared(me);
                if (d < best) { best = d; s.item = it; }
            }
            if (s.item == null) return;
            j.claimedItems.add(s.item.getUniqueId());
        }
        Location at = s.item.getLocation();
        if (!go(p, s, null, at.clone(), 1.2, null, false, walk())) {
            if (s.giveUp) { s.giveUp = false; j.claimedItems.remove(s.item.getUniqueId()); s.item = null; }
            return;
        }
        p.body.swingMainHand();
        List<ItemStack> left = deposit(j.owner, List.of(s.item.getItemStack()));
        j.claimedItems.remove(s.item.getUniqueId());
        at.getWorld().playSound(at, Sound.ENTITY_ITEM_PICKUP, 0.5f, 1.4f);
        if (left.isEmpty()) s.item.remove();
        else {
            s.item.setItemStack(left.get(0));
            if (!j.paused) { j.paused = true; tell(j.owner, "Your Worker Nulls' chests are full! Empty them or link more: /worker chest"); }
        }
        s.item = null;
        j.broken++;
    }

    /** Old movement: fly straight there. Only used by builders when no spot within reach can be walked to (high walls). */
    private boolean fly(NullRod.Pair p, Location goal, Vector look, double speed) {
        Location cur = p.body.getLocation();
        if (!cur.getWorld().equals(goal.getWorld()) || cur.distanceSquared(goal) > 80 * 80) {
            cur.getWorld().spawnParticle(Particle.PORTAL, cur.clone().add(0, 1, 0), 30, 0.3, 0.8, 0.3, 0.5);
            Location g = goal.clone();
            face(g, look);
            p.body.teleport(g);
            return true;
        }
        Vector d = goal.toVector().subtract(cur.toVector());
        double len = d.length();
        Location nx = len <= speed ? goal.clone() : cur.clone().add(d.multiply(speed / len));
        face(nx, look);
        p.body.teleport(nx);
        return len <= speed + 0.01;
    }

    private static void face(Location l, Vector look) {
        Vector dir = look.clone().subtract(l.toVector().add(new Vector(0, 1.6, 0)));
        if (dir.lengthSquared() > 0.0001) l.setDirection(dir);
    }

    // ================================================================ walking like a player (path finding)

    private int searches; // path searches this tick (spread out, so 50 workers don't lag)
    private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private double walk() { return c().getDouble("walk-speed", 0.25); }
    private double reach() { return c().getDouble("reach", 4.5); }

    private static long pk(int x, int y, int z) { return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF); }
    private static int px(long k) { return (int) (k >> 38); }
    private static int pz(long k) { return (int) ((k << 26) >> 38); }
    private static int py(long k) { return (int) ((k << 52) >> 52); }

    /** Air-like: you can walk through it (no lava, fire, cobwebs, berry bushes, powder snow). */
    private static boolean open(Block b) {
        Material m = b.getType();
        if (m == Material.LAVA || m == Material.FIRE || m == Material.SOUL_FIRE || m == Material.COBWEB
                || m == Material.SWEET_BERRY_BUSH || m == Material.POWDER_SNOW || m == Material.WITHER_ROSE) return false;
        return b.isPassable();
    }

    /** You can stand here: feet and head free, something solid under you (or in water / on a ladder). */
    private static boolean standable(World w, int x, int y, int z) {
        Block feet = w.getBlockAt(x, y, z);
        if (feet.getType() == Material.WATER || Tag.CLIMBABLE.isTagged(feet.getType())) return true;
        Block floor = w.getBlockAt(x, y - 1, z);
        Material f = floor.getType();
        if (floor.isPassable() || f == Material.LAVA || f == Material.MAGMA_BLOCK || f == Material.CACTUS || f == Material.CAMPFIRE) return false;
        return !Tag.FENCES.isTagged(f) && !Tag.WALLS.isTagged(f) && !Tag.FENCE_GATES.isTagged(f);
    }

    private static boolean natural(Block b) {
        Material m = b.getType();
        return Tag.BASE_STONE_OVERWORLD.isTagged(m) || Tag.BASE_STONE_NETHER.isTagged(m) || Tag.DIRT.isTagged(m) || Tag.SAND.isTagged(m)
                || m == Material.GRAVEL || m == Material.CLAY || m == Material.SANDSTONE || m == Material.RED_SANDSTONE
                || m == Material.END_STONE || m == Material.SNOW_BLOCK || m == Material.ICE || m.name().endsWith("_ORE")
                || Tag.TERRACOTTA.isTagged(m) || m == Material.GRASS_BLOCK || m == Material.MYCELIUM || m == Material.PODZOL;
    }

    private static boolean nearLiquid(Block b) {
        for (BlockFace f : new BlockFace[]{BlockFace.UP, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.DOWN})
            if (b.getRelative(f).isLiquid()) return true;
        return false;
    }

    private final Map<UUID, Job> travelJobs = new HashMap<>();

    /** A pretend job for walking: dig only natural blocks (stone, dirt, leaves...) when there is no other way. */
    private Job travel(UUID owner, World w) {
        Job j = travelJobs.get(owner);
        if (j == null || j.world != w) {
            j = new Job(owner, Kind.COLLECT, w, 0, 0, 0, 0, 0, 0, 0, null, 0);
            j.travel = true;
            travelJobs.put(owner, j);
        }
        return j;
    }

    /** May a worker on this job dig through this block on its way (like a player tunnelling)? */
    private boolean digAllowed(Job j, Block b) {
        if (j == null || !breakable(b) || b.isLiquid() || nearLiquid(b)) return false;
        if (j.travel) return natural(b) || Tag.LEAVES.isTagged(b.getType());
        int x = b.getX(), y = b.getY(), z = b.getZ();
        boolean inBox = x >= j.x1 && x <= j.x2 && y >= j.y1 && y <= j.y2 && z >= j.z1 && z <= j.z2;
        return switch (j.kind) {
            case DIG -> inBox;
            case TRENCH -> inBox && (x < j.x1 + j.edge || x > j.x2 - j.edge || z < j.z1 + j.edge || z > j.z2 - j.edge);
            case MINE -> natural(b) && (inBox || j.want.contains(b.getType()));
            case CHOP -> Tag.LEAVES.isTagged(b.getType());
            case BUILD -> natural(b); // gathering materials for a build
            case FARM, COLLECT -> false;
        };
    }

    /** 0 = free, more = it has to be broken first, -1 = can't go there. */
    private double cellCost(World w, int x, int y, int z, Job dig) {
        if (!w.isChunkLoaded(x >> 4, z >> 4) || y < w.getMinHeight() || y >= w.getMaxHeight()) return -1;
        Block b = w.getBlockAt(x, y, z);
        if (open(b)) return 0;
        if (dig == null || !digAllowed(dig, b)) return -1;
        return 2 + 1.0 / perTick(b, toolFor(b.getType(), Kind.DIG)) / 4.0;
    }

    /** Standing with feet in this cell, can the worker work on the target (or is it close enough to the point)? */
    private boolean atGoal(World w, int x, int y, int z, Block t, Location point, double radius) {
        if (t != null) {
            int tx = t.getX(), ty = t.getY(), tz = t.getZ();
            if (tx == x && tz == z && (ty == y || ty == y + 1)) return false; // can't stand inside it
            int dFeet = Math.abs(tx - x) + Math.abs(ty - y) + Math.abs(tz - z), dHead = Math.abs(tx - x) + Math.abs(ty - y - 1) + Math.abs(tz - z);
            if (dFeet == 1 || dHead == 1) return true; // right next to it
            Location eye = new Location(w, x + 0.5, y + 1.62, z + 0.5);
            Location c = t.getLocation().add(0.5, 0.5, 0.5);
            double d = eye.distance(c);
            if (d > reach()) return false;
            if (!open(w.getBlockAt(x, y, z)) || !open(w.getBlockAt(x, y + 1, z))) return false;
            RayTraceResult r = w.rayTraceBlocks(eye, c.toVector().subtract(eye.toVector()).normalize(), d + 0.6, FluidCollisionMode.NEVER, true);
            if (t.isPassable()) return r == null || r.getHitPosition().distance(eye.toVector()) > d - 0.4;
            return r != null && t.equals(r.getHitBlock());
        }
        double dx = x + 0.5 - point.getX(), dz = z + 0.5 - point.getZ();
        return dx * dx + dz * dz <= radius * radius && Math.abs(y - point.getY()) <= 2;
    }

    private double heur(int x, int y, int z, Block t, Location point, double radius) {
        if (t != null) {
            double dx = x + 0.5 - (t.getX() + 0.5), dy = y + 1.6 - (t.getY() + 0.5), dz = z + 0.5 - (t.getZ() + 0.5);
            return Math.max(0, Math.sqrt(dx * dx + dy * dy + dz * dz) - reach());
        }
        double dx = x + 0.5 - point.getX(), dz = z + 0.5 - point.getZ();
        return Math.max(0, Math.sqrt(dx * dx + dz * dz) - radius) + Math.abs(y - point.getY()) * 0.5;
    }

    private record Node(long k, double f) { }

    /** A* over block cells: walk, step up 1, drop up to 3, and (on dig jobs) tunnel through blocks. Null = no way. */
    private List<Long> search(World w, int sx, int sy, int sz, Block t, Location point, double radius, Job dig) {
        int limit = c().getInt("path-max-nodes", 2500);
        long start = pk(sx, sy, sz);
        Map<Long, Long> from = new HashMap<>();
        Map<Long, Double> g = new HashMap<>();
        java.util.PriorityQueue<Node> open = new java.util.PriorityQueue<>(Comparator.comparingDouble(Node::f));
        g.put(start, 0.0);
        open.add(new Node(start, heur(sx, sy, sz, t, point, radius)));
        long best = start;
        double bestH = heur(sx, sy, sz, t, point, radius), startH = bestH;
        int n = 0;
        while (!open.isEmpty() && n++ < limit) {
            Node cur = open.poll();
            long k = cur.k();
            int x = px(k), y = py(k), z = pz(k);
            double gk = g.get(k);
            if (cur.f() > gk + heur(x, y, z, t, point, radius) + 1e-6) continue; // old entry
            if (atGoal(w, x, y, z, t, point, radius)) return trace(from, k);
            double h0 = heur(x, y, z, t, point, radius);
            if (h0 < bestH) { bestH = h0; best = k; }
            for (int[] d : DIRS) for (int dy = 1; dy >= -3; dy--) {
                int nx = x + d[0], nz = z + d[1], ny = y + dy;
                if (!standable(w, nx, ny, nz)) continue;
                Job dg = dy >= -1 ? dig : null;
                double cost = dy == 1 ? 1.6 : dy == 0 ? 1.0 : 1.0 + 0.3 * -dy;
                boolean ok = true;
                for (int yy = ny; yy <= Math.max(ny + 1, y + 1) && ok; yy++) { double cc = cellCost(w, nx, yy, nz, dg); if (cc < 0) ok = false; else cost += cc; }
                if (ok && dy == 1) { double cc = cellCost(w, x, y + 2, z, dg); if (cc < 0) ok = false; else cost += cc; }
                if (ok) relax(open, from, g, k, pk(nx, ny, nz), gk + cost, t, point, radius);
            }
            if (dig != null && standable(w, x, y - 1, z)) { // dig straight down
                double cc = cellCost(w, x, y - 1, z, dig);
                if (cc > 0) relax(open, from, g, k, pk(x, y - 1, z), gk + 1 + cc, t, point, radius);
            }
        }
        if (best != start && bestH < startH - 1.5) return trace(from, best); // not all the way: get closer, then look again
        return null;
    }

    private void relax(java.util.PriorityQueue<Node> open, Map<Long, Long> from, Map<Long, Double> g, long k, long nk, double ng, Block t, Location point, double radius) {
        Double old = g.get(nk);
        if (old != null && old <= ng) return;
        g.put(nk, ng);
        from.put(nk, k);
        open.add(new Node(nk, ng + heur(px(nk), py(nk), pz(nk), t, point, radius)));
    }

    private static List<Long> trace(Map<Long, Long> from, long k) {
        ArrayList<Long> out = new ArrayList<>();
        Long c = k;
        while (c != null && from.containsKey(c)) { out.add(c); c = from.get(c); }
        java.util.Collections.reverse(out);
        return out;
    }

    /** A free cell near ref where the goal is met (for pearls and long teleports). */
    private Location findStand(World w, Location ref, Block t, Location point, double radius, int r) {
        int bx = ref.getBlockX(), by = ref.getBlockY(), bz = ref.getBlockZ();
        Location best = null;
        double bd = Double.MAX_VALUE;
        for (int x = -r; x <= r; x++) for (int y = -r; y <= r; y++) for (int z = -r; z <= r; z++) {
            int cx = bx + x, cy = by + y, cz = bz + z;
            if (!w.isChunkLoaded(cx >> 4, cz >> 4) || !standable(w, cx, cy, cz) || !open(w.getBlockAt(cx, cy, cz)) || !open(w.getBlockAt(cx, cy + 1, cz))) continue;
            if (!atGoal(w, cx, cy, cz, t, point, radius)) continue;
            double d = x * x + y * y + z * z;
            if (d < bd) { bd = d; best = new Location(w, cx + 0.5, cy, cz + 0.5); }
        }
        return best;
    }

    private boolean physics() { return plugin.getConfig().getBoolean("survival.physics", true); }

    private void holdTool(NullRod.Pair p, ItemStack tool) {
        if (rod.survival != null && physics()) rod.survival.hold(p, tool);
        else if (p.body.getEquipment().getItemInMainHand().getType() != tool.getType()) p.body.getEquipment().setItemInMainHand(tool.clone());
    }

    /** Throw a real ender pearl at a spot (false = no pearls left). */
    private boolean throwPearl(NullRod.Pair p, WS s, Location to) {
        if (rod.survival != null && !rod.survival.take(p, "pearl")) return false;
        rod.legs.throwPearl(p, to);
        s.delay = 30; // wait for it to land
        s.path = null;
        return true;
    }

    private void pearlTo(NullRod.Pair p, Location to, Vector look) {
        Location from = p.body.getLocation();
        from.getWorld().playSound(from, Sound.ENTITY_ENDER_PEARL_THROW, 0.8f, 0.8f);
        from.getWorld().spawnParticle(Particle.PORTAL, from.clone().add(0, 1, 0), 25, 0.3, 0.8, 0.3, 0.5);
        p.body.swingMainHand();
        face(to, look);
        p.body.teleport(to);
        to.getWorld().spawnParticle(Particle.PORTAL, to.clone().add(0, 1, 0), 25, 0.3, 0.8, 0.3, 0.5);
        to.getWorld().playSound(to, Sound.ENTITY_ENDERMAN_TELEPORT, 0.7f, 1.2f);
    }

    /** Not on the ground: fall (like gravity). true = falling this tick. */
    private boolean fall(NullRod.Pair p) {
        if (physics()) return !p.body.isOnGround() && !p.body.isInWater() && !Tag.CLIMBABLE.isTagged(p.body.getLocation().getBlock().getType());
        Location l = p.body.getLocation();
        World w = l.getWorld();
        Block feet = l.getBlock();
        if (feet.isLiquid() || Tag.CLIMBABLE.isTagged(feet.getType())) return false;
        Block below = l.clone().add(0, -0.05, 0).getBlock();
        if (!below.isPassable() || below.isLiquid()) return false;
        int gy = below.getY();
        while (gy > w.getMinHeight() && w.getBlockAt(l.getBlockX(), gy, l.getBlockZ()).isPassable() && !w.getBlockAt(l.getBlockX(), gy, l.getBlockZ()).isLiquid()) gy--;
        l.setY(Math.max(gy + 1, l.getY() - 0.6));
        p.body.teleport(l);
        return true;
    }

    /**
     * Walk to the target block (until it is in reach, 4.5 blocks, and in sight) or to a point.
     * Dig jobs tunnel through blocks like a player. true = in place, ready to work.
     * If there is no way: pearl to a free spot near it, builders fly, otherwise s.giveUp after 3 tries.
     */
    private boolean go(NullRod.Pair p, WS s, Block t, Location point, double radius, Job dig, boolean flyFallback, double speed) {
        Location cur = p.body.getLocation();
        World w = cur.getWorld();
        Location ref = t != null ? t.getLocation().add(0.5, 0.5, 0.5) : point;
        Vector look = t != null ? ref.toVector() : point.toVector().add(new Vector(0, 1.6, 0));
        if (!w.equals(ref.getWorld()) || cur.distanceSquared(ref) > 80 * 80) { // very far: teleport like before
            Location to = findStand(ref.getWorld(), ref, t, point, radius, 5);
            if (to == null) to = Legs.safeSpot(ref, 12); // never into the stone around the ore
            if (to == null) to = ref.getWorld().getHighestBlockAt(ref).getLocation().add(0.5, 1, 0.5);
            pearlTo(p, to, look);
            s.path = null;
            return false;
        }
        long gk = t != null ? pk(t.getX(), t.getY(), t.getZ()) : Long.MAX_VALUE;
        if (gk != s.goalKey || (t == null && (s.goalPoint == null || s.goalPoint.distanceSquared(point) > 4))) {
            s.goalKey = gk;
            s.goalPoint = point == null ? null : point.clone();
            s.path = null;
            s.fails = 0;
        }
        int fx = cur.getBlockX(), fy = (int) Math.floor(cur.getY() + 0.01), fz = cur.getBlockZ();
        boolean walking = s.path != null && s.pi < s.path.size();
        if (!walking && !s.pillar.isEmpty() && (t == null || t.getY() < fy - 1)) { // done up there: take the dirt pillar down
            Block top = s.pillar.peek();
            if (top.getType() != Material.DIRT) s.pillar.pop();
            else if (top.getX() == fx && top.getZ() == fz && top.getY() == fy - 1) {
                if (mine(p, s, top, SHOVEL)) { top.setType(Material.AIR, true); s.pillar.pop(); }
                return false;
            } else s.pillar.clear(); // walked off it: it stays, like a player's
        }
        if (!walking) {
            if (fall(p)) return false;
            if (atGoal(w, fx, fy, fz, t, point, radius)) {
                s.path = null;
                s.fails = 0;
                if (physics()) rod.legs.brake(p);
                if (t != null && ticks % 4 == 0) { Location l = p.body.getLocation(); face(l, look); p.body.setRotation(l.getYaw(), l.getPitch()); }
                return true;
            }
            if (searches >= c().getInt("path-searches-per-tick", 4)) return false; // wait a tick, spread the work
            searches++;
            List<Long> path = search(w, fx, fy, fz, t, point, radius, dig);
            s.tunnel = false;
            if ((path == null || path.isEmpty()) && physics() && c().getBoolean("dig-to-reach", true)) { // no way around: dig through natural blocks
                searches++;
                List<Long> tp = search(w, fx, fy, fz, t, point, radius, travel(p.owner, w));
                if (tp != null && !tp.isEmpty()) { path = tp; s.tunnel = true; }
            }
            if (path == null || path.isEmpty()) {
                Location to = findStand(w, ref, t, point, radius, 4);
                if (t != null && (dig != null || (flyFallback && physics())) && t.getY() > fy + 2) { // too high: get under it, then pillar up with dirt
                    double hx = t.getX() + 0.5 - cur.getX(), hz = t.getZ() + 0.5 - cur.getZ();
                    if (hx * hx + hz * hz <= 9) { if (physics() && rod.legs.windClimb(p, t.getLocation().add(0.5, 0, 0.5))) return false; if (pillarUp(p, s)) return false; }
                    else {
                        List<Long> near = search(w, fx, fy, fz, null, new Location(w, t.getX() + 0.5, fy, t.getZ() + 0.5), 2.5, null);
                        if (near != null && !near.isEmpty()) { s.path = near; s.pi = 0; s.pathAge = 0; return false; }
                    }
                }
                if (physics()) {
                    if (to != null && (t != null || cur.distanceSquared(to) > 36) && cur.distanceSquared(to) < 40 * 40 && s.delay <= 0 && throwPearl(p, s, to)) return false;
                    if (s.delay > 0) { s.delay--; return false; }
                } else {
                    if (to != null && (t != null || cur.distanceSquared(to) > 36)) { pearlTo(p, to, look); return false; }
                    if (flyFallback && t != null) return fly(p, t.getLocation().add(0.5, 1, 0.5), look, speed);
                }
                if (++s.fails >= 3) s.giveUp = true;
                return false;
            }
            s.path = path;
            s.pi = 0;
            s.pathAge = 0;
        }
        if (++s.pathAge > 300) { s.path = null; return false; } // look again now and then
        long nk = s.path.get(s.pi);
        int nx = px(nk), ny = py(nk), nz = pz(nk);
        // break what is in the way first (only on dig jobs)
        Job stepDig = s.tunnel ? travel(p.owner, w) : dig;
        for (int yy = ny; yy <= Math.max(ny + 1, fy + 1); yy++) if (!clearStep(p, s, w.getBlockAt(nx, yy, nz), stepDig)) return false;
        if (ny > fy && !clearStep(p, s, w.getBlockAt(fx, fy + 2, fz), stepDig)) return false;
        // walk the step
        Location to = new Location(w, nx + 0.5, ny, nz + 0.5);
        if (physics()) {
            double ddx = to.getX() - cur.getX(), ddz = to.getZ() - cur.getZ(), dist = Math.sqrt(ddx * ddx + ddz * ddz);
            if (dist < 0.35 && Math.abs(cur.getY() - ny) < 0.6) {
                s.pi++; s.stuck = 0; s.bestD = Double.MAX_VALUE;
                if (s.pi >= s.path.size()) { s.path = null; rod.legs.brake(p); }
                return false;
            }
            double dd = dist + Math.abs(cur.getY() - ny);
            if (dd < s.bestD - 0.05) { s.bestD = dd; s.stuck = 0; }
            else if (++s.stuck > 40) { s.path = null; s.stuck = 0; s.bestD = Double.MAX_VALUE; s.fails++; if (s.fails >= 4) s.giveUp = true; return false; }
            rod.legs.steer(p, to.getX(), ny, to.getZ(), rod.legs.speed(p, speed > walk() * 1.1));
            return false;
        }
        double dx = to.getX() - cur.getX(), dz = to.getZ() - cur.getZ(), hd = Math.sqrt(dx * dx + dz * dz);
        double y = cur.getY();
        if (ny > y + 0.01) y = Math.min(ny, y + 0.42);                       // jump up a block
        else if (ny < y - 0.01 && hd < 0.45) y = Math.max(ny, y - 0.6);      // step off the edge, then fall
        double step = Math.min(hd, speed);
        Location nl = cur.clone();
        if (hd > 0.001) nl.add(dx / hd * step, 0, dz / hd * step);
        nl.setY(y);
        if (hd > 0.05) face(nl, nl.toVector().add(new Vector(dx, 0, dz).normalize().multiply(4)).add(new Vector(0, 1.5, 0)));
        p.body.teleport(nl);
        if (hd <= speed + 0.001 && Math.abs(y - ny) < 0.01) { s.pi++; if (s.pi >= s.path.size()) s.path = null; }
        return false;
    }

    /** Jump and put a dirt block under your feet (a player's "nerd pole"). true = did a step. */
    private boolean pillarUp(NullRod.Pair p, WS s) {
        Location l = p.body.getLocation();
        World w = l.getWorld();
        int x = l.getBlockX(), y = (int) Math.floor(l.getY() + 0.01), z = l.getBlockZ();
        Block feet = w.getBlockAt(x, y, z);
        if (!open(feet) || feet.isLiquid() || !open(w.getBlockAt(x, y + 1, z)) || !open(w.getBlockAt(x, y + 2, z)) || !standable(w, x, y, z)) return false;
        if (s.delay > 0) { s.delay--; return true; }
        if (physics()) {
            if (!p.body.isOnGround()) return true;
            if (rod.survival != null && !rod.survival.take(p, "block")) return false; // no blocks left
            if (p.body.getEquipment().getItemInMainHand().getType() != Material.DIRT) p.body.getEquipment().setItemInMainHand(new ItemStack(Material.DIRT));
            rod.legs.vel(p, new Vector(0, 0.42, 0));
            p.body.setRotation(p.body.getLocation().getYaw(), 90f);
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (!p.body.isValid() || !open(feet) || p.body.getLocation().getY() < feet.getY() + 1.0) return;
                p.body.swingMainHand();
                feet.setType(Material.DIRT, true);
                s.pillar.push(feet);
                w.playSound(feet.getLocation(), Sound.BLOCK_GRAVEL_PLACE, 1f, 0.8f);
            }, 5L);
            s.delay = 8;
            s.fails = 0;
            return true;
        }
        if (p.body.getEquipment().getItemInMainHand().getType() != Material.DIRT) p.body.getEquipment().setItemInMainHand(new ItemStack(Material.DIRT));
        p.body.swingMainHand();
        l.setY(y + 1);
        p.body.teleport(l);
        feet.setType(Material.DIRT, true);
        s.pillar.push(feet);
        w.playSound(feet.getLocation(), Sound.BLOCK_GRAVEL_PLACE, 1f, 0.8f);
        s.delay = 4;
        s.fails = 0;
        return true;
    }

    /** One block on the walking path: free = true; solid = break it (dig jobs) or give up the path. */
    private boolean clearStep(NullRod.Pair p, WS s, Block b, Job dig) {
        if (open(b)) return true;
        if (dig == null || !digAllowed(dig, b)) { s.path = null; return false; }
        if (mine(p, s, b, toolFor(b.getType(), Kind.DIG))) {
            List<ItemStack> drops = new ArrayList<>(b.getDrops(toolFor(b.getType(), Kind.DIG), p.body));
            BlockData bd = b.getBlockData();
            Location fx = b.getLocation().add(0.5, 0.5, 0.5);
            b.getWorld().spawnParticle(Particle.BLOCK, fx, 14, 0.3, 0.3, 0.3, bd);
            b.getWorld().playSound(fx, bd.getSoundGroup().getBreakSound(), 0.8f, 1f);
            b.setType(Material.AIR, true);
            Job into = dig.travel ? jobs.get(dig.owner) : dig;
            if (into != null && !into.travel) store(into, drops);
            else for (ItemStack it : drops) b.getWorld().dropItemNaturally(fx, it);
            return true;
        }
        return false;
    }

    // ================================================================ breaking like a player

    /** How much of the block one tick of mining does (1.0 = broken), like a player with this tool. */
    private double perTick(Block b, ItemStack tool) {
        float h = b.getType().getHardness();
        if (h <= 0) return 1;
        double speed;
        try { speed = b.getDestroySpeed(tool, false); }
        catch (Throwable e) { speed = b.isPreferredTool(tool) ? 9 : 1; }
        int eff = c().getInt("tool-efficiency", 0);
        if (speed > 1 && eff > 0) speed += eff * eff + 1;
        boolean harvest = !b.getBlockData().requiresCorrectToolForDrops() || b.isPreferredTool(tool);
        return speed / h / (harvest ? 30.0 : 100.0) * c().getDouble("break-speed", 1.0);
    }

    /** Hit the block once this tick: arm swings, hit sounds, cracks grow. true = broken now (caller removes it). */
    private boolean mine(NullRod.Pair p, WS s, Block b, ItemStack tool) {
        s.minedTick = ticks;
        if (s.delay > 0) { s.delay--; return false; }
        if (!b.equals(s.mining)) {
            if (s.mining != null) crack(p, s.mining, 0f);
            s.mining = b;
            s.prog = 0;
            s.mineT = 0;
            holdTool(p, tool);
            Location l = p.body.getLocation();
            face(l, b.getLocation().add(0.5, 0.5, 0.5).toVector());
            p.body.setRotation(l.getYaw(), l.getPitch());
        }
        ItemStack inHand = p.body.getEquipment().getItemInMainHand(); // a broken tool = mining by hand (slow)
        s.prog += perTick(b, physics() ? (inHand == null || inHand.getType().isAir() ? new ItemStack(Material.STICK) : inHand) : tool);
        if (s.mineT++ % 4 == 0) {
            p.body.swingMainHand();
            Location fx = b.getLocation().add(0.5, 0.5, 0.5);
            b.getWorld().playSound(fx, b.getBlockData().getSoundGroup().getHitSound(), 0.25f, 0.5f);
        }
        if (s.prog >= 1) {
            crack(p, b, 0f);
            s.mining = null;
            s.prog = 0;
            s.delay = c().getInt("break-delay-ticks", 5); // players wait 5 ticks between blocks too
            if (rod.survival != null) { rod.survival.exhaust(p, 0.005); rod.survival.wear(p, org.bukkit.inventory.EquipmentSlot.HAND, 1); }
            return true;
        }
        crack(p, b, (float) Math.min(0.99, s.prog));
        return false;
    }

    /** Show the breaking cracks to everyone near (0 = remove them). */
    private static void crack(NullRod.Pair p, Block b, float prog) {
        Location l = b.getLocation();
        for (Player pl : l.getWorld().getPlayers()) {
            if (pl.getLocation().distanceSquared(l) > 48 * 48) continue;
            try { pl.sendBlockDamage(l, prog, p.body.getEntityId()); } catch (Throwable ignored) { }
        }
    }
    // ================================================================ finding blocks

    private static long key(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | (y & 0xFFFL);
    }

    private void advance(Job j) {
        if (++j.cx > j.x2) {
            j.cx = j.x1;
            if (++j.cz > j.z2) {
                j.cz = j.z1;
                if (--j.cy < j.y1) { j.scanDone = true; return; }
            }
        }
        // trench: jump over the middle of each row
        if (j.kind == Kind.TRENCH && j.cz >= j.z1 + j.edge && j.cz <= j.z2 - j.edge && j.cx == j.x1 + j.edge && j.x2 - j.edge + 1 > j.cx)
            j.cx = j.x2 - j.edge + 1;
    }

    /**
     * The next block for this worker: the closest one still to do (top layer first on dig jobs), so 100+ workers
     * each take the block next to them instead of all running across the area for the next one in the list.
     */
    private Block next(Job j, Location near) {
        if (j.scanTick != ticks) { j.scanTick = ticks; j.scanLeft = c().getInt("scan-per-tick", 6000); }
        int want = Math.max(16, c().getInt("lookahead-blocks", 600));
        while (j.queue.size() < want && !j.scanDone && j.scanLeft > 0) {
            Block b = scanOne(j);
            if (b == null) break;
            j.queue.add(b);
        }
        boolean topFirst = j.kind == Kind.DIG || j.kind == Kind.TRENCH;
        int top = Integer.MIN_VALUE;
        if (topFirst) for (Block b : j.queue) top = Math.max(top, b.getY());
        Block best = null;
        double bd = Double.MAX_VALUE;
        for (var it = j.queue.iterator(); it.hasNext(); ) {
            Block b = it.next();
            if (!stillValid(j, b)) { it.remove(); continue; }
            double dx = b.getX() + 0.5 - near.getX(), dy = b.getY() + 0.5 - near.getY(), dz = b.getZ() + 0.5 - near.getZ();
            double d = dx * dx + dy * dy * 0.5 + dz * dz;
            if (topFirst) d += (top - b.getY()) * 400.0; // finish the layer above first (nothing falls on anyone)
            if (d < bd) { bd = d; best = b; }
        }
        if (best != null) j.queue.remove(best);
        return best;
    }

    /** Scan on through the job area for one more block to do (null = nothing found this tick). */
    private Block scanOne(Job j) {
        if (j.spiral) return scanSpiral(j);
        boolean liquids = c().getBoolean("remove-liquids", true);
        while (!j.scanDone && j.scanLeft-- > 0) {
            int x = j.cx, y = j.cy, z = j.cz;
            if (!j.world.isChunkLoaded(x >> 4, z >> 4)) { j.world.getChunkAtAsync(x >> 4, z >> 4); return null; }
            advance(j);
            if (j.queued.contains(key(x, y, z))) continue;
            Block b = j.world.getBlockAt(x, y, z);
            Material m = b.getType();
            if (m.isAir()) continue;
            if ((j.kind == Kind.DIG || j.kind == Kind.TRENCH) && b.isLiquid()) {
                if (liquids) b.setType(Material.AIR, false);
                continue;
            }
            if (!isTarget(j, b)) continue;
            if (j.kind == Kind.MINE || j.kind == Kind.CHOP) { vein(j, b); if (!j.queue.isEmpty()) return j.queue.poll(); }
            return b;
        }
        return null;
    }

    /** Next chunk in the rings around the start (ring 0 = the start chunk, ring r = the 8r chunks around it). */
    private void nextChunk(Job j) {
        j.chunkOk = false;
        j.ringPos++;
        if (j.ring == 0 || j.ringPos >= 8 * j.ring) {
            if (j.ring > 0 && !j.ringHadLand) { j.scanDone = true; return; } // a whole ring of never-visited land: the explored world ends
            j.ring++;
            j.ringPos = 0;
            j.ringHadLand = false;
            if (j.maxRing >= 0 && j.ring > j.maxRing) { j.scanDone = true; return; }
        }
        int r = j.ring, side = j.ringPos / (2 * r), off = j.ringPos % (2 * r);
        switch (side) {
            case 0 -> { j.dx = -r + off; j.dz = -r; }
            case 1 -> { j.dx = r; j.dz = -r + off; }
            case 2 -> { j.dx = r - off; j.dz = r; }
            default -> { j.dx = -r; j.dz = r - off; }
        }
    }

    /** Does this chunk have any of the wanted blocks? (a quick look at the chunk's block list) */
    private static boolean chunkHas(org.bukkit.Chunk ch, Set<Material> want) {
        for (Material m : want) {
            try {
                org.bukkit.block.data.BlockData bd = m.createBlockData();
                if (ch.contains(bd)) return true;
                if (bd instanceof org.bukkit.block.data.Lightable l) { l.setLit(!l.isLit()); if (ch.contains(l)) return true; }
            } catch (Throwable ex) { return true; } // can't tell: search it
        }
        return false;
    }

    /** Mining with no limit: search chunk after chunk outward from where the job started. */
    private Block scanSpiral(Job j) {
        World w = j.world;
        int top = w.getEnvironment() == World.Environment.NETHER ? Math.min(126, w.getMaxHeight() - 1) : w.getMaxHeight() - 1;
        int bottom = w.getMinHeight() + 1;
        boolean newLand = c().getBoolean("mine-new-chunks", false);
        while (!j.scanDone && j.scanLeft > 0) {
            int cx = j.c0x + j.dx, cz = j.c0z + j.dz;
            if (!j.chunkOk) {
                j.scanLeft -= 50;
                if (!newLand && !w.isChunkGenerated(cx, cz)) { j.chunksSearched++; nextChunk(j); continue; }
                j.ringHadLand = true;
                if (!w.isChunkLoaded(cx, cz)) { w.getChunkAtAsync(cx, cz, newLand); return null; }
                j.chunksSearched++;
                if (!chunkHas(w.getChunkAt(cx, cz), j.want)) { nextChunk(j); continue; }
                j.chunkOk = true;
                j.lx = 0; j.lz = 0; j.ly = top;
            }
            if (!w.isChunkLoaded(cx, cz)) { w.getChunkAtAsync(cx, cz, newLand); return null; }
            int x = (cx << 4) + j.lx, y = j.ly, z = (cz << 4) + j.lz;
            j.scanLeft--;
            if (++j.lx > 15) { j.lx = 0; if (++j.lz > 15) { j.lz = 0; if (--j.ly < bottom) nextChunk(j); } }
            if (j.queued.contains(key(x, y, z))) continue;
            Block b = w.getBlockAt(x, y, z);
            if (!isTarget(j, b)) continue;
            vein(j, b);
            if (!j.queue.isEmpty()) return j.queue.poll();
        }
        return null;
    }

    /** Ore veins and whole trees: find every connected block and queue it, so they finish it together. */
    private void vein(Job j, Block start) {
        ArrayDeque<Block> todo = new ArrayDeque<>();
        todo.add(start);
        j.queued.add(key(start.getX(), start.getY(), start.getZ()));
        int limit = j.kind == Kind.CHOP ? 400 : 128;
        while (!todo.isEmpty() && limit-- > 0) {
            Block b = todo.poll();
            j.queue.add(b);
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dy == 0 && dz == 0) continue;
                Block n = b.getRelative(dx, dy, dz);
                long k = key(n.getX(), n.getY(), n.getZ());
                if (j.queued.contains(k) || !n.getWorld().isChunkLoaded(n.getX() >> 4, n.getZ() >> 4)) continue;
                if (!stillValid(j, n)) continue;
                j.queued.add(k);
                todo.add(n);
            }
        }
        // top first for trees, so nothing floats
        if (j.kind == Kind.CHOP) {
            List<Block> l = new ArrayList<>(j.queue);
            l.sort((a, b) -> Integer.compare(b.getY(), a.getY()));
            j.queue.clear();
            j.queue.addAll(l);
        }
    }

    /** First check when the scan finds a block. */
    private boolean isTarget(Job j, Block b) {
        Material m = b.getType();
        return switch (j.kind) {
            case DIG, TRENCH -> breakable(b);
            case MINE -> j.want.contains(m);
            case CHOP -> isLog(m) && isTree(b);
            case FARM -> ripe(b);
            case COLLECT, BUILD -> false;
        };
    }

    /** Re-check right before breaking (the world may have changed). */
    private boolean stillValid(Job j, Block b) {
        Material m = b.getType();
        if (m.isAir()) return false;
        return switch (j.kind) {
            case DIG, TRENCH -> !b.isLiquid() && breakable(b);
            case MINE -> j.want.contains(m);
            case CHOP -> isLog(m);
            case FARM -> ripe(b);
            case COLLECT, BUILD -> false;
        };
    }

    private static boolean breakable(Block b) {
        Material m = b.getType();
        if (m.isAir() || NEVER.contains(m) || m.getHardness() < 0) return false;
        try { BlockState st = b.getState(false); if (st instanceof InventoryHolder) return false; } // never break chests, hoppers, furnaces...
        catch (Throwable ignored) { }
        return true;
    }

    private static boolean isLog(Material m) {
        return Tag.LOGS.isTagged(m) && !m.name().startsWith("STRIPPED_");
    }

    /** A real tree has natural (non-player) leaves near the top of its trunk. Log houses are safe. */
    private static boolean isTree(Block b) {
        Block top = b;
        for (int i = 0; i < 40 && isLog(top.getRelative(BlockFace.UP).getType()); i++) top = top.getRelative(BlockFace.UP);
        for (int dx = -3; dx <= 3; dx++) for (int dy = -2; dy <= 3; dy++) for (int dz = -3; dz <= 3; dz++) {
            Block l = top.getRelative(dx, dy, dz);
            if (Tag.LEAVES.isTagged(l.getType()) && l.getBlockData() instanceof Leaves lv && !lv.isPersistent()) return true;
            if (l.getType() == Material.NETHER_WART_BLOCK || l.getType() == Material.WARPED_WART_BLOCK) return true;
        }
        return false;
    }

    private static boolean ripe(Block b) {
        Material m = b.getType();
        BlockData d = b.getBlockData();
        if (SEEDS.containsKey(m) && d instanceof Ageable a) return a.getAge() >= a.getMaximumAge();
        if (m == Material.MELON || m == Material.PUMPKIN) {
            for (BlockFace f : new BlockFace[]{BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST}) {
                Material s = b.getRelative(f).getType();
                if (s == Material.ATTACHED_MELON_STEM || s == Material.ATTACHED_PUMPKIN_STEM) return true;
            }
            return false;
        }
        if (m == Material.SUGAR_CANE || m == Material.CACTUS || m == Material.BAMBOO)
            return b.getRelative(BlockFace.DOWN).getType() == m; // keep the bottom one so it grows back
        return false;
    }

    private static ItemStack toolFor(Material m, Kind k) {
        if (k == Kind.FARM) return HOE;
        if (Tag.MINEABLE_AXE.isTagged(m)) return AXE;
        if (Tag.MINEABLE_SHOVEL.isTagged(m)) return SHOVEL;
        if (Tag.MINEABLE_HOE.isTagged(m)) return HOE;
        return PICK;
    }

    private List<ItemStack> brk(Job j, Block b, NullRod.Pair p) {
        Material m = b.getType();
        BlockData bd = b.getBlockData();
        List<ItemStack> drops = new ArrayList<>(b.getDrops(toolFor(m, j.kind), p.body));
        Location fx = b.getLocation().add(0.5, 0.5, 0.5);
        b.getWorld().spawnParticle(Particle.BLOCK, fx, 18, 0.3, 0.3, 0.3, bd);
        b.getWorld().playSound(fx, bd.getSoundGroup().getBreakSound(), 0.8f, 1f);
        if (j.kind == Kind.FARM && bd instanceof Ageable a && SEEDS.containsKey(m)) {
            removeOne(drops, SEEDS.get(m)); // the seed goes back in the ground
            a.setAge(0);
            b.setBlockData(a, true);
            return drops;
        }
        boolean replant = j.kind == Kind.CHOP && c().getBoolean("replant-trees", true)
                && Tag.DIRT.isTagged(b.getRelative(BlockFace.DOWN).getType());
        b.setType(Material.AIR, true);
        if (replant) replant(b, m, drops);
        return drops;
    }

    private static void replant(Block b, Material log, List<ItemStack> drops) {
        Material sap = log == Material.MANGROVE_LOG ? Material.MANGROVE_PROPAGULE
                : log.name().endsWith("_LOG") ? Material.getMaterial(log.name().replace("_LOG", "_SAPLING")) : null;
        if (sap != null && sap.isBlock()) { b.setType(sap, true); removeOne(drops, sap); }
    }

    private static void removeOne(List<ItemStack> drops, Material m) {
        for (ItemStack it : drops) if (it != null && it.getType() == m && it.getAmount() > 0) { it.setAmount(it.getAmount() - 1); return; }
    }

    // ================================================================ building schematics

    private Block at(Job j, int e) { return j.world.getBlockAt(j.ox + j.plan.x[e], j.oy + j.plan.y[e], j.oz + j.plan.z[e]); }

    private static boolean clearable(Material m) { return !NEVER.contains(m) && m.getHardness() >= 0; }

    /** Does this spot still need work in this phase? */
    private boolean needs(Job j, int e, int phase) {
        Block b = at(j, e);
        BlockData d = j.plan.pal.get(j.plan.p[e]);
        Material cur = b.getType();
        if (phase == 0) {
            if (cur.isAir() || cur == d.getMaterial()) return false;
            return b.isLiquid() || clearable(cur);
        }
        if (d.getMaterial().isAir()) return false;
        return !b.getBlockData().equals(d);
    }

    /** The next spot in build order that still needs work (or -1 for now). */
    private int nextInOrder(Job j) {
        while (!j.bq.isEmpty()) {
            int e = j.bq.poll();
            if (needs(j, e, j.phase)) return e;
        }
        int budget = c().getInt("scan-per-tick", 6000);
        while (budget-- > 0) {
            if (j.ord >= j.order.length) {
                if (j.phase == 0 && j.inFlight == 0 && j.pool.isEmpty()) { j.phase = 1; j.ord = 0; continue; }
                return -1;
            }
            int e = (int) (j.phase == 0 ? j.order[j.order.length - 1 - j.ord] : j.order[j.ord]);
            int wx = j.ox + j.plan.x[e], wz = j.oz + j.plan.z[e];
            if (!j.world.isChunkLoaded(wx >> 4, wz >> 4)) { j.world.getChunkAtAsync(wx >> 4, wz >> 4); return -1; }
            j.ord++;
            if (needs(j, e, j.phase)) return e;
        }
        return -1;
    }

    /**
     * Nearest work first: a small pool of the next spots in build order is kept, and each worker takes the one
     * closest to where it stands (so 100 workers don't all walk across the whole build).
     */
    private int nextBuild(Job j, NullRod.Pair p, int crew) {
        int want = Math.max(16, crew * Math.max(1, c().getInt("nearest-pool-per-worker", 6)));
        if (!c().getBoolean("nearest-first", true)) want = 1;
        int guard = want * 2;
        while (j.pool.size() < want && guard-- > 0) {
            int e = nextInOrder(j);
            if (e < 0) break;
            j.pool.add(e);
        }
        Location l = p.body.getLocation();
        double lx = l.getX() - j.ox, ly = l.getY() - j.oy, lz = l.getZ() - j.oz;
        while (!j.pool.isEmpty()) {
            int best = -1;
            double bd = Double.MAX_VALUE;
            for (int k = 0; k < j.pool.size(); k++) {
                int e = j.pool.get(k);
                double dx = j.plan.x[e] - lx, dy = (j.plan.y[e] - ly) * 1.5, dz = j.plan.z[e] - lz; // other floors count a bit more
                double d = dx * dx + dy * dy + dz * dz;
                if (d < bd) { bd = d; best = k; }
            }
            int e = j.pool.get(best);
            j.pool.set(best, j.pool.get(j.pool.size() - 1));
            j.pool.remove(j.pool.size() - 1);
            if (needs(j, e, j.phase)) return e;
        }
        return -1;
    }

    private void build(NullRod.Pair p, WS s, Job j, Player o, int i, int n) {
        if (s.entry < 0) {
            s.breakT = -1;
            s.entry = nextBuild(j, p, n);
            s.entryAge = 0;
            if (s.entry < 0) { if (j.phase == 1 && j.ord >= j.order.length) follow(p, o, i, n); return; }
            j.inFlight++;
            s.phase = j.phase;
            ItemStack show = s.phase == 0 ? toolFor(at(j, s.entry).getType(), Kind.DIG) : null;
            if (show == null) { Material m = need(j.plan.pal.get(j.plan.p[s.entry])); if (m != null) show = new ItemStack(m); }
            if (show != null && p.body.getEquipment().getItemInMainHand().getType() != show.getType()) p.body.getEquipment().setItemInMainHand(show);
        }
        Block b = at(j, s.entry);
        double far = c().getDouble("build-reach", 8);
        boolean near = p.body.getEyeLocation().distanceSquared(b.getLocation().add(0.5, 0.5, 0.5)) <= far * far;
        if (near) { if (s.path != null) { s.path = null; if (physics()) rod.legs.brake(p); } }
        else if (++s.entryAge > c().getInt("unstuck-seconds", 10) * 20) { // walking 10 s and still not there: hop next to it
            s.entryAge = 0;
            Location to = findStand(j.world, b.getLocation().add(0.5, 0.5, 0.5), b, null, 0, 5);
            if (to == null) to = Legs.safeSpot(b.getLocation().add(0.5, 1, 0.5), 6);
            if (to != null) { pearlTo(p, to, b.getLocation().add(0.5, 0.5, 0.5).toVector()); s.path = null; s.fails = 0; s.giveUp = false; }
            return;
        }
        else if (!go(p, s, b, null, 0, null, true, walk())) {
            if (!s.giveUp) return;
            s.giveUp = false; s.fails = 0; s.path = null; // no way to get there: do it from where it stands, don't stay stuck
        }
        if (s.phase == 0) {
            if (!b.isLiquid() && !b.getType().isAir() && !mine(p, s, b, toolFor(b.getType(), Kind.DIG))) return; // break it like a player
        } else {
            if (s.breakT < 0) s.breakT = Math.max(1, c().getInt("place-ticks", 4));
            if (s.breakT % 2 == 0) p.body.swingMainHand();
            if (--s.breakT > 0) return;
        }
        int e = s.entry;
        s.entry = -1;
        j.inFlight--;
        if (!needs(j, e, s.phase)) return;
        if (s.phase == 0) clearBlock(j, b, p);
        else placeAt(j, e, b, p);
    }

    /** Break whatever is in the way; chest contents and the block itself go to your chests. */
    private void clearBlock(Job j, Block b, NullRod.Pair p) {
        if (b.isLiquid()) { b.setType(Material.AIR, false); return; }
        List<ItemStack> drops = new ArrayList<>();
        BlockState st = b.getState(false);
        if (st instanceof org.bukkit.block.ShulkerBox sb) {
            ItemStack it = new ItemStack(b.getType());
            if (it.getItemMeta() instanceof org.bukkit.inventory.meta.BlockStateMeta bm) { bm.setBlockState(sb); it.setItemMeta(bm); }
            drops.add(it);
        } else {
            if (st instanceof InventoryHolder h) {
                for (ItemStack it : h.getInventory().getContents()) if (it != null && !it.getType().isAir()) drops.add(it.clone());
                h.getInventory().clear();
            }
            drops.addAll(b.getDrops(toolFor(b.getType(), Kind.DIG), p.body));
        }
        BlockData bd = b.getBlockData();
        Location fx = b.getLocation().add(0.5, 0.5, 0.5);
        b.getWorld().spawnParticle(Particle.BLOCK, fx, 14, 0.3, 0.3, 0.3, bd);
        b.getWorld().playSound(fx, bd.getSoundGroup().getBreakSound(), 0.7f, 1f);
        b.setType(Material.AIR, true);
        j.broken++;
        store(j, drops);
    }

    private void placeAt(Job j, int e, Block b, NullRod.Pair p) {
        BlockData d = j.plan.pal.get(j.plan.p[e]);
        Material cur = b.getType();
        if (cur == d.getMaterial()) { b.setBlockData(d, false); return; } // right block, wrong direction: just turn it
        if (!cur.isAir() && !b.isLiquid()) {
            if (!clearable(cur)) { j.skipped++; return; }
            clearBlock(j, b, p);
        }
        Material m = need(d);
        int cnt = d instanceof org.bukkit.block.data.type.Slab sl && sl.getType() == org.bukkit.block.data.type.Slab.Type.DOUBLE ? 2 : 1;
        if (m != null && !take(j.owner, m, cnt) && !free(j.owner)) {
            j.waiting.add(e);
            j.missing.merge(m, cnt, Integer::sum);
            return;
        }
        b.setBlockData(d, false);
        j.placed++;
        b.getWorld().playSound(b.getLocation().add(0.5, 0.5, 0.5), d.getSoundGroup().getPlaceSound(), 0.7f, 1f);
    }

    /** The item a block costs (null = free: air, water, lava, top half of doors/flowers, bed heads...). */
    static Material need(BlockData d) {
        Material m = d.getMaterial();
        if (m.isAir() || m == Material.WATER || m == Material.LAVA || m == Material.BUBBLE_COLUMN
                || m == Material.PISTON_HEAD || m == Material.MOVING_PISTON || m == Material.FIRE || m == Material.SOUL_FIRE
                || m == Material.NETHER_PORTAL || m == Material.END_PORTAL || m == Material.END_GATEWAY) return null;
        if (d instanceof org.bukkit.block.data.Bisected bi && bi.getHalf() == org.bukkit.block.data.Bisected.Half.TOP
                && !(d instanceof org.bukkit.block.data.type.Stairs) && !(d instanceof org.bukkit.block.data.type.TrapDoor)) return null;
        if (d instanceof org.bukkit.block.data.type.Bed bed && bed.getPart() == org.bukkit.block.data.type.Bed.Part.HEAD) return null;
        Material item;
        try { item = d.getPlacementMaterial(); } catch (Throwable ex) { item = m; }
        return item == null || item.isAir() || !item.isItem() ? null : item;
    }

    /** Free blocks on: a build takes what it can from the linked chests and makes the rest out of nothing. */
    private boolean free(UUID owner) { return c().getBoolean("free-blocks." + owner, false); }

    private int have(UUID owner, Material m) {
        int n = 0;
        for (Block b : chests(owner)) if (b.getState(false) instanceof Container con)
            for (ItemStack it : con.getInventory().getContents()) if (it != null && it.getType() == m) n += it.getAmount();
        return n;
    }

    private boolean take(UUID owner, Material m, int cnt) {
        if (have(owner, m) < cnt) return false;
        int left = cnt;
        for (Block b : chests(owner)) {
            if (!(b.getState(false) instanceof Container con)) continue;
            var inv = con.getInventory();
            for (int i = 0; i < inv.getSize() && left > 0; i++) {
                ItemStack it = inv.getItem(i);
                if (it == null || it.getType() != m) continue;
                int t = Math.min(left, it.getAmount());
                it.setAmount(it.getAmount() - t);
                inv.setItem(i, it.getAmount() > 0 ? it : null);
                left -= t;
            }
            if (left == 0) return true;
        }
        return left == 0;
    }

    private String missingText(Job j) {
        List<Map.Entry<Material, Integer>> l = new ArrayList<>(j.missing.entrySet());
        l.sort((a, b) -> b.getValue() - a.getValue());
        StringBuilder sb = new StringBuilder("Need more materials to finish " + j.plan.name + ": ");
        for (int i = 0; i < Math.min(12, l.size()); i++) sb.append(i > 0 ? ", " : "").append(l.get(i).getValue()).append(' ').append(l.get(i).getKey().name().toLowerCase(Locale.ROOT));
        if (l.size() > 12) sb.append(" and ").append(l.size() - 12).append(" more");
        return sb.append(". Put them in a linked chest - the workers continue by themselves.").toString();
    }

    // ---------------------------------------------------------------- out of materials: craft + gather

    /** Every 5 seconds while a build waits: craft what we can, then send gatherers for the rest. */
    private void needMatsTick(Job j) {
        UUID o = j.owner;
        if (free(o)) { resume(j, "Free blocks are on - finishing the build."); return; }
        Set<Material> vis = new HashSet<>();
        for (var e : new ArrayList<>(j.missing.entrySet())) make(o, e.getKey(), e.getValue(), 0, vis);
        boolean all = true, any = false;
        for (var e : j.missing.entrySet()) {
            int h = have(o, e.getKey());
            if (h < e.getValue()) all = false;
            if (h > 0) any = true;
        }
        if (all) { resume(j, "All materials ready - building again."); return; }
        Map<Material, Integer> avail = chestTotals(o), raw = new LinkedHashMap<>(), cant = new LinkedHashMap<>();
        for (var e : j.missing.entrySet()) Crafter.plan(e.getKey(), e.getValue(), avail, raw, cant, 0, new HashSet<>(), new int[]{4000});
        if (j.gathering) j.gatherTicks += 100;
        if (j.gatherTicks > c().getInt("gather.timeout-minutes", 30) * 1200) { for (var e : raw.entrySet()) cant.merge(e.getKey(), e.getValue(), Integer::sum); raw.clear(); }
        j.raw = raw;
        j.cant = cant;
        j.sources = Crafter.sourcesFor(raw.keySet());
        boolean on = c().getBoolean("gather.enabled", true) && !raw.isEmpty();
        if (on && !j.gathering) { j.gathering = true; summonGatherers(j); }
        if (!on && j.gathering) {
            j.gathering = false;
            dismissGatherers(j);
            if (any) { resume(j, "Gatherers are done - building again."); return; }
        }
        if (!on && any) { resume(j, "Got new materials - building again."); return; }
        String key = raw.keySet() + "|" + cant.keySet();
        if (!key.equals(j.lastNote)) {
            j.lastNote = key;
            if (on) tell(o, "Gatherers are collecting: " + list(raw) + ". (Crafting and smelting happen by themselves in your chests.)");
            if (!cant.isEmpty()) tell(o, "They can't get these - add them to a linked chest yourself: " + list(cant));
        }
    }

    private void resume(Job j, String msg) {
        j.bq.addAll(j.waiting);
        j.waiting.clear();
        j.missing.clear();
        j.needMats = false;
        j.gathering = false;
        j.gq.clear();
        j.gqueued.clear();
        j.gatherTicks = 0;
        j.lastNote = null;
        dismissGatherers(j);
        forgetPrey(j);
        for (var en : ws.entrySet()) if (en.getKey().owner.equals(j.owner)) { en.getValue().target = null; en.getValue().prey = null; }
        tell(j.owner, msg);
    }

    private static String list(Map<Material, Integer> m) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (var e : m.entrySet()) {
            if (i++ == 10) { sb.append(" and ").append(m.size() - 10).append(" more"); break; }
            sb.append(i > 1 ? ", " : "").append(e.getValue()).append(' ').append(e.getKey().name().toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }

    private Map<Material, Integer> chestTotals(UUID owner) {
        Map<Material, Integer> out = new HashMap<>();
        for (Block b : chests(owner)) if (b.getState(false) instanceof Container con)
            for (ItemStack it : con.getInventory().getContents()) if (it != null && !it.getType().isAir()) out.merge(it.getType(), it.getAmount(), Integer::sum);
        return out;
    }

    private Material best(UUID owner, List<Material> opts) {
        Material best = opts.get(0);
        int bh = -1;
        for (Material m : opts) { int h = have(owner, m); if (h > bh) { bh = h; best = m; } }
        return best;
    }

    /** Craft / cut / smelt `m` from what is in the linked chests (magic workshop, no fuel needed). */
    private void make(UUID owner, Material m, int amount, int depth, Set<Material> visiting) {
        if (depth >= 5 || have(owner, m) >= amount || !visiting.add(m)) return;
        try {
            for (Crafter.R r : Crafter.recipes(m)) {
                int need = amount - have(owner, m);
                if (need <= 0) return;
                int crafts = (need + r.amount() - 1) / r.amount();
                Map<Material, Integer> per = new LinkedHashMap<>(); // ingredient -> how many per craft
                for (Crafter.Ing ing : r.ings()) {
                    Material b = best(owner, ing.options());
                    if (have(owner, b) < ing.count() * crafts) {
                        for (Material opt : ing.options()) {
                            if (Crafter.recipes(opt).isEmpty()) continue;
                            make(owner, opt, ing.count() * crafts, depth + 1, visiting);
                            if (have(owner, opt) >= ing.count() * crafts) break;
                        }
                        b = best(owner, ing.options());
                    }
                    per.merge(b, ing.count(), Integer::sum);
                }
                int possible = crafts;
                for (var e : per.entrySet()) possible = Math.min(possible, have(owner, e.getKey()) / e.getValue());
                if (possible <= 0) continue;
                boolean ok = true;
                for (var e : per.entrySet()) ok &= take(owner, e.getKey(), e.getValue() * possible);
                if (!ok) return; // should not happen: we counted first
                putChests(owner, new ItemStack(m, possible * r.amount()));
            }
        } finally { visiting.remove(m); }
    }

    private void putChests(UUID owner, ItemStack it) {
        List<ItemStack> left = new ArrayList<>();
        left.add(it);
        Block last = null;
        for (Block b : chests(owner)) {
            if (left.isEmpty()) return;
            if (!(b.getState(false) instanceof Container con)) continue;
            last = b;
            left = new ArrayList<>(con.getInventory().addItem(left.toArray(new ItemStack[0])).values());
        }
        if (last != null) for (ItemStack x : left) last.getWorld().dropItemNaturally(last.getLocation().add(0.5, 1, 0.5), x);
    }

    private void summonGatherers(Job j) {
        Player o = Bukkit.getPlayer(j.owner);
        int n = c().getInt("gather.extra-workers", 8);
        if (o == null || n <= 0) return;
        int x = (j.x1 + j.x2) / 2, z = (j.z1 + j.z2) / 2;
        Location base = new Location(j.world, x + 0.5, j.world.getHighestBlockYAt(x, z) + 1, z + 0.5);
        for (int i = 0; i < n; i++) {
            ThreadLocalRandom r = ThreadLocalRandom.current();
            Location l = base.clone().add(r.nextDouble(-3, 3), 0, r.nextDouble(-3, 3));
            l.getWorld().spawnParticle(Particle.PORTAL, l.clone().add(0, 1, 0), 40, 0.3, 0.8, 0.3, 0.6);
            j.temps.add(rod.spawnWorker(o, l));
        }
        base.getWorld().playSound(base, Sound.BLOCK_BEACON_ACTIVATE, 1.5f, 1.4f);
        tell(j.owner, "Out of materials! Summoned " + n + " extra Worker Nulls to gather them.");
    }

    private void dismissGatherers(Job j) {
        for (NullRod.Pair p : j.temps) if (p.body.isValid()) rod.removePair(p);
        j.temps.clear();
    }

    private void forgetPrey(Job j) {
        hunted.values().removeIf(x -> x == j);
        j.pq.clear();
        j.pqueued.clear();
    }

    /** Look down random columns around the build for natural blocks that give what we need. */
    private void gatherSearch(Job j) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        int rad = c().getInt("gather.radius", 96), cx = (j.x1 + j.x2) / 2, cz = (j.z1 + j.z2) / 2;
        if (j.age % 40 == 0 && j.pq.size() < 32 && c().getBoolean("gather.hunt-mobs", true) && Crafter.anyMob(j.raw.keySet())) {
            Location mid = new Location(j.world, cx + 0.5, (j.world.getMinHeight() + j.world.getMaxHeight()) / 2.0, cz + 0.5);
            double h = (j.world.getMaxHeight() - j.world.getMinHeight()) / 2.0 + 1;
            for (org.bukkit.entity.LivingEntity le : j.world.getNearbyLivingEntities(mid, rad, h, rad)) {
                if (j.pq.size() >= 32) break;
                if (j.pqueued.contains(le.getUniqueId()) || hunted.containsKey(le.getUniqueId())) continue;
                if (!Crafter.wanted(le, j.raw.keySet()) || !safeToKill(j, le)) continue;
                j.pq.add(le.getUniqueId());
                j.pqueued.add(le.getUniqueId());
            }
            if (j.age % 1200 == 0) j.pqueued.clear(); // look at skipped mobs again now and then
        }
        if (j.sources.isEmpty()) return;
        boolean overworld = j.world.getEnvironment() == World.Environment.NORMAL;
        for (int k = 0; k < c().getInt("gather.columns-per-tick", 8); k++) {
            int x = cx + r.nextInt(-rad, rad + 1), z = cz + r.nextInt(-rad, rad + 1);
            if (x >= j.x1 - 4 && x <= j.x2 + 4 && z >= j.z1 - 4 && z <= j.z2 + 4) continue; // never dig under the build
            if (!j.world.isChunkLoaded(x >> 4, z >> 4)) { j.world.getChunkAtAsync(x >> 4, z >> 4, true); continue; }
            int top = j.world.getHighestBlockYAt(x, z), found = 0;
            for (int y = top + 1; y > j.world.getMinHeight() && found < 6; y--) { // +1: flowers sit on top
                Block b = j.world.getBlockAt(x, y, z);
                Material m = b.getType();
                if (!j.sources.contains(m)) continue;
                long key = key(x, y, z);
                if (j.gqueued.contains(key)) continue;
                boolean log = Crafter.isLog(m);
                if ((m == Material.SUGAR_CANE || m == Material.CACTUS || m == Material.BAMBOO || m == Material.KELP_PLANT || m == Material.KELP)
                        && b.getRelative(BlockFace.DOWN).getType() != m && !(m == Material.KELP && b.getRelative(BlockFace.DOWN).getType() == Material.KELP_PLANT))
                    continue; // leave the bottom piece so it grows back
                if (log) { if (!isTree(b)) continue; }
                else if (overworld && y > top - 4 && !Crafter.SURFACE_OK.contains(Crafter.itemFrom(m, j.raw.keySet()))) continue; // leave the surface alone
                if (nearPlayerStuff(j, b)) continue;
                if (log) { tree(j, b); found = 6; }
                else { j.gq.add(b); j.gqueued.add(key); found++; }
                if (j.gq.size() >= 128) return;
            }
        }
    }

    /** Skip anything within 8 blocks of chests, furnaces, beds, signs... (someone's base). */
    private boolean nearPlayerStuff(Job j, Block b) {
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
            int ccx = (b.getX() >> 4) + dx, ccz = (b.getZ() >> 4) + dz;
            if (!j.world.isChunkLoaded(ccx, ccz)) continue;
            long ck = ((long) ccx << 32) | (ccz & 0xFFFFFFFFL);
            int[] t = j.tiles.get(ck);
            if (t == null) {
                var states = j.world.getChunkAt(ccx, ccz).getTileEntities(false);
                t = new int[states.length * 3];
                for (int i = 0; i < states.length; i++) { t[i * 3] = states[i].getX(); t[i * 3 + 1] = states[i].getY(); t[i * 3 + 2] = states[i].getZ(); }
                j.tiles.put(ck, t);
            }
            for (int i = 0; i < t.length; i += 3)
                if (Math.abs(t[i] - b.getX()) <= 8 && Math.abs(t[i + 1] - b.getY()) <= 8 && Math.abs(t[i + 2] - b.getZ()) <= 8) return true;
        }
        return false;
    }

    private void tree(Job j, Block start) {
        ArrayDeque<Block> todo = new ArrayDeque<>();
        List<Block> logs = new ArrayList<>();
        todo.add(start);
        j.gqueued.add(key(start.getX(), start.getY(), start.getZ()));
        while (!todo.isEmpty() && logs.size() < 300) {
            Block b = todo.poll();
            logs.add(b);
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
                Block n = b.getRelative(dx, dy, dz);
                long k = key(n.getX(), n.getY(), n.getZ());
                if (j.gqueued.contains(k) || !Crafter.isLog(n.getType())) continue;
                j.gqueued.add(k);
                todo.add(n);
            }
        }
        logs.sort((a, b) -> Integer.compare(b.getY(), a.getY()));
        j.gq.addAll(logs);
    }

    /** Never kill pets, named mobs, babies, leashed or penned animals, or the last 2 of a kind nearby. */
    private boolean safeToKill(Job j, org.bukkit.entity.LivingEntity e) {
        if (e instanceof Player || !e.isValid() || e.isDead() || e.isInvulnerable() || e.customName() != null) return false;
        if (rod.pairOfBody(e.getUniqueId()) != null) return false;
        if (e instanceof org.bukkit.entity.Tameable t && t.isTamed()) return false;
        if (e.isLeashed() || e.isInsideVehicle() || !e.getPassengers().isEmpty()) return false;
        if (e instanceof org.bukkit.entity.Ageable a && !a.isAdult()) return false;
        if (e instanceof org.bukkit.entity.Monster || e instanceof org.bukkit.entity.Slime || e instanceof org.bukkit.entity.Ghast
                || e instanceof org.bukkit.entity.Phantom || e instanceof org.bukkit.entity.Shulker) return true; // hostile: fine
        Block feet = e.getLocation().getBlock();
        if (feet.getX() >= j.x1 - 4 && feet.getX() <= j.x2 + 4 && feet.getZ() >= j.z1 - 4 && feet.getZ() <= j.z2 + 4) return false;
        if (nearPlayerStuff(j, feet)) return false;
        for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++) for (int dy = -1; dy <= 1; dy++) {
            Material m = feet.getRelative(dx, dy, dz).getType();
            if (Tag.FENCES.isTagged(m) || Tag.FENCE_GATES.isTagged(m) || Tag.WALLS.isTagged(m)) return false; // someone's pen
        }
        int same = 0;
        for (org.bukkit.entity.LivingEntity o : e.getLocation().getNearbyLivingEntities(16))
            if (o.getType() == e.getType() && !(o instanceof org.bukkit.entity.Ageable a && !a.isAdult()) && !hunted.containsKey(o.getUniqueId())) same++;
        return same > 2; // leave 2 so they can breed
    }

    private boolean pickPrey(Job j, WS s, NullRod.Pair p) {
        while (!j.pq.isEmpty()) {
            UUID id = j.pq.poll();
            if (hunted.containsKey(id)) continue;
            if (!(Bukkit.getEntity(id) instanceof org.bukkit.entity.LivingEntity le) || !le.getWorld().equals(j.world)) continue;
            if (!Crafter.wanted(le, j.raw.keySet()) || !safeToKill(j, le)) continue;
            s.prey = le;
            s.chase = 0;
            hunted.put(id, j);
            ItemStack sword = new ItemStack(Material.NETHERITE_SWORD);
            if (p.body.getEquipment().getItemInMainHand().getType() != Material.NETHERITE_SWORD) p.body.getEquipment().setItemInMainHand(sword);
            return true;
        }
        return false;
    }

    private void hunt(NullRod.Pair p, WS s, Job j) {
        org.bukkit.entity.LivingEntity e = s.prey;
        if (e == null || !e.isValid() || e.isDead() || !e.getWorld().equals(j.world) || ++s.chase > 20 * 45 || !Crafter.wanted(e, j.raw.keySet())) {
            if (e != null && e.isValid() && !e.isDead()) hunted.remove(e.getUniqueId());
            s.prey = null;
            return;
        }
        long ck = ((long) (e.getLocation().getBlockX() >> 4) << 32) | ((e.getLocation().getBlockZ() >> 4) & 0xFFFFFFFFL);
        if (j.chunks.add(ck)) j.world.addPluginChunkTicket((int) (ck >> 32), (int) ck, plugin);
        Location el = e.getLocation();
        Vector side = p.body.getLocation().toVector().subtract(el.toVector()).setY(0);
        if (side.lengthSquared() < 0.01) side = new Vector(1, 0, 0);
        Location goal = el.clone().add(side.normalize().multiply(1.5));
        go(p, s, null, goal, 1.8, null, false, walk() * 1.3);
        if (s.giveUp) { s.giveUp = false; hunted.remove(e.getUniqueId()); s.prey = null; return; }
        if (p.body.getLocation().distanceSquared(el) > 3.5 * 3.5 || s.chase % 8 != 0) return;
        p.body.swingMainHand();
        e.damage(c().getDouble("gather.mob-damage", 20.0), p.body);
    }

    /** A hunted mob died: its drops go straight to the linked chests. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onPreyDeath(org.bukkit.event.entity.EntityDeathEvent e) {
        Job j = hunted.remove(e.getEntity().getUniqueId());
        if (j == null || jobs.get(j.owner) != j) return;
        org.bukkit.entity.Entity killer = e.getDamageSource().getCausingEntity();
        if (killer == null || rod.pairOfBody(killer.getUniqueId()) == null) return; // someone else killed it: normal drops
        List<ItemStack> drops = new ArrayList<>(e.getDrops());
        e.getDrops().clear();
        gathered(j, drops);
        store(j, drops);
    }

    private void gathered(Job j, List<ItemStack> drops) {
        for (ItemStack it : drops) {
            Integer left = j.raw.get(it.getType());
            if (left == null) continue;
            if (left - it.getAmount() <= 0) j.raw.remove(it.getType()); else j.raw.put(it.getType(), left - it.getAmount());
        }
        j.sources = Crafter.sourcesFor(j.raw.keySet());
    }

    private void gather(NullRod.Pair p, WS s, Job j, Player o, int i, int n) {
        if (s.prey != null || (s.target == null && pickPrey(j, s, p))) { hunt(p, s, j); return; }
        if (s.target == null) {
            s.breakT = -1;
            while (!j.gq.isEmpty()) { Block b = j.gq.poll(); if (j.sources.contains(b.getType())) { s.target = b; break; } }
            if (s.target == null) { follow(p, o, i, n); return; }
            long ck = ((long) (s.target.getX() >> 4) << 32) | ((s.target.getZ() >> 4) & 0xFFFFFFFFL);
            if (j.chunks.add(ck)) j.world.addPluginChunkTicket(s.target.getX() >> 4, s.target.getZ() >> 4, plugin);
            ItemStack t = toolFor(s.target.getType(), Kind.DIG);
            holdTool(p, t);
        }
        Block b = s.target;
        if (!j.sources.contains(b.getType())) { s.target = null; return; }
        if (!go(p, s, b, null, 0, j, false, walk())) {
            if (s.giveUp) { s.giveUp = false; s.target = null; }
            return;
        }
        if (!mine(p, s, b, toolFor(b.getType(), Kind.DIG))) return;
        s.target = null;
        Material bt = b.getType();
        if (!j.sources.contains(bt)) return;
        List<ItemStack> drops = new ArrayList<>(b.getDrops(toolFor(bt, Kind.DIG), p.body));
        BlockData bd = b.getBlockData();
        Location fx = b.getLocation().add(0.5, 0.5, 0.5);
        b.getWorld().spawnParticle(Particle.BLOCK, fx, 14, 0.3, 0.3, 0.3, bd);
        b.getWorld().playSound(fx, bd.getSoundGroup().getBreakSound(), 0.7f, 1f);
        boolean replant = Crafter.isLog(bt) && c().getBoolean("replant-trees", true) && Tag.DIRT.isTagged(b.getRelative(BlockFace.DOWN).getType());
        b.setType(Material.AIR, true);
        if (replant) replant(b, bt, drops);
        gathered(j, drops);
        j.broken++;
        store(j, drops);
    }

    // ---------------------------------------------------------------- files

    private File mcFolder() {
        String s = c().getString("litematica-folder", "");
        File f = s == null || s.isBlank() ? new File(System.getProperty("user.home"), "AppData/Roaming/.minecraft") : new File(s);
        return f.isDirectory() ? f : null;
    }

    private List<File> folders() {
        List<File> out = new ArrayList<>();
        File own = new File(plugin.getDataFolder(), "schematics");
        own.mkdirs();
        out.add(own);
        out.add(new File(plugin.getDataFolder().getParentFile(), "WorldEdit/schematics"));
        File mc = mcFolder();
        if (mc != null) out.add(new File(mc, "schematics"));
        return out;
    }

    private Map<String, File> files() {
        Map<String, File> out = new LinkedHashMap<>();
        for (File dir : folders()) {
            if (!dir.isDirectory()) continue;
            try (var st = java.nio.file.Files.walk(dir.toPath(), 4)) {
                st.map(java.nio.file.Path::toFile).filter(File::isFile).forEach(f -> {
                    String n = f.getName().toLowerCase(Locale.ROOT);
                    if (n.endsWith(".litematic") || n.endsWith(".schem") || n.endsWith(".nbt")) out.putIfAbsent(n, f);
                });
            } catch (Exception ignored) { }
        }
        return out;
    }

    private File findFile(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.contains("/") || n.contains("\\") || n.contains("..")) return null;
        Map<String, File> all = files();
        for (String ext : new String[]{"", ".litematic", ".schem", ".nbt"}) if (all.containsKey(n + ext)) return all.get(n + ext);
        return null;
    }

    /** Read the file off the main thread, then turn it into blocks on the main thread. */
    private void loadThen(Player p, File f, java.util.function.Consumer<Schematics.Raw> then) {
        p.sendMessage("§7Loading " + f.getName() + "...");
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            Map<String, Object> root;
            try { root = Schematics.readNbt(f); }
            catch (Exception ex) { Bukkit.getScheduler().runTask(plugin, () -> p.sendMessage("§cCan't read " + f.getName() + ": " + ex.getMessage())); return; }
            Bukkit.getScheduler().runTask(plugin, () -> {
                try {
                    Schematics.Raw raw = Schematics.parse(f.getName(), root);
                    long cap = c().getLong("max-build-blocks", 0); // 0 = no limit
                    if (cap > 0 && raw.blocks() > cap) { p.sendMessage("§cThat build is too big (more than " + cap + " blocks)."); return; }
                    if (p.isOnline()) then.accept(raw);
                } catch (Exception ex) { p.sendMessage("§cCan't read " + f.getName() + ": " + ex.getMessage()); }
            });
        });
    }

    private static StructureRotation facingRot(Player p) {
        return switch (p.getFacing()) {
            case WEST -> StructureRotation.CLOCKWISE_90;
            case NORTH -> StructureRotation.CLOCKWISE_180;
            case EAST -> StructureRotation.COUNTERCLOCKWISE_90;
            default -> StructureRotation.NONE;
        };
    }

    private void showPreview(Player p, Preview v) {
        previews.put(p.getUniqueId(), v);
        Schematics.Plan pl = v.plan;
        p.sendMessage("§b" + v.name + "§7: " + (pl.maxX - pl.minX + 1) + " x " + (pl.maxZ - pl.minZ + 1) + " wide, "
                + (pl.maxY - pl.minY + 1) + " tall, " + pl.n + " spots. Corner at " + (v.ox + pl.minX) + " " + (v.oy + pl.minY) + " " + (v.oz + pl.minZ) + ".");
        p.sendMessage("§7The glowing box shows where it goes. §b/worker build confirm §7to start"
                + (v.litematica ? "" : ", §b/worker build rotate§7, §b/worker build move <x> <y> <z>§7") + ", §b/worker build materials§7, §b/worker build cancel");
    }

    private void previewInFront(Player p, Schematics.Raw raw) {
        Preview v = new Preview();
        v.raw = raw;
        v.name = raw.file;
        v.world = p.getWorld();
        v.rot = facingRot(p);
        v.plan = Schematics.place(raw, raw.file, v.rot, v.mir, null);
        if (v.plan.n == 0) { p.sendMessage("§cThat file has no blocks this server knows."); return; }
        Vector fwd = p.getFacing().getDirection();
        int depth = Math.abs(fwd.getBlockZ()) > 0 ? v.plan.maxZ - v.plan.minZ + 1 : v.plan.maxX - v.plan.minX + 1;
        Location l = p.getLocation();
        int cx = l.getBlockX() + fwd.getBlockX() * (depth / 2 + 2), cz = l.getBlockZ() + fwd.getBlockZ() * (depth / 2 + 2);
        v.ox = cx - (v.plan.minX + v.plan.maxX) / 2;
        v.oz = cz - (v.plan.minZ + v.plan.maxZ) / 2;
        v.oy = l.getBlockY() - v.plan.minY;
        showPreview(p, v);
    }

    /** Find the ghost you placed with the Litematica mod (it's saved on this PC when you leave the server). */
    private void litematica(Player p, String want) {
        File mc = mcFolder();
        File dir = mc == null ? null : new File(mc, "config/litematica");
        if (dir == null || !dir.isDirectory()) { p.sendMessage("§cCan't find Litematica on the server PC. It only works for the player who plays on that PC."); return; }
        String dim = p.getWorld().getKey().toString().replace(':', '_');
        File[] cands = dir.listFiles((d, n) -> n.startsWith("litematica_") && n.endsWith("_dim_" + dim + ".json"));
        if (cands == null) cands = new File[0];
        java.util.Arrays.sort(cands, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File f : cands) {
            com.google.gson.JsonArray arr;
            try {
                var root = com.google.gson.JsonParser.parseString(java.nio.file.Files.readString(f.toPath())).getAsJsonObject();
                if (!root.has("placements") || !root.get("placements").isJsonObject()) continue;
                arr = root.getAsJsonObject("placements").getAsJsonArray("placements");
            } catch (Exception ex) { continue; }
            if (arr == null || arr.isEmpty()) continue;
            List<com.google.gson.JsonObject> list = new ArrayList<>();
            for (var el : arr) {
                var o = el.getAsJsonObject();
                if (o.has("enabled") && !o.get("enabled").getAsBoolean()) continue;
                if (want == null || str(o, "name").toLowerCase(Locale.ROOT).contains(want.toLowerCase(Locale.ROOT))) list.add(o);
            }
            if (list.isEmpty()) continue;
            if (list.size() > 1) {
                p.sendMessage("§bYou have " + list.size() + " Litematica placements. Pick one:");
                for (var o : list) p.sendMessage("§b/worker build litematica " + str(o, "name").replace(' ', '_'));
                return;
            }
            var pl = list.get(0);
            var org = pl.getAsJsonArray("origin");
            File schem = new File(str(pl, "schematic"));
            String low = schem.getName().toLowerCase(Locale.ROOT);
            if (!schem.isFile()) { p.sendMessage("§cThe schematic file is missing: " + schem.getName()); return; }
            if (!low.endsWith(".litematic") && !low.endsWith(".schem") && !low.endsWith(".nbt")) { p.sendMessage("§cThat file type can't be built: " + schem.getName() + " §7(.litematic, .schem and .nbt work)"); return; }
            Map<String, Schematics.RegionOverride> ov = new HashMap<>();
            if (pl.has("placements") && pl.get("placements").isJsonArray()) for (var el : pl.getAsJsonArray("placements")) {
                var o = el.getAsJsonObject();
                if (!o.has("placement")) continue;
                var sp = o.getAsJsonObject("placement");
                var pos = sp.getAsJsonArray("pos");
                ov.put(str(o, "name"), new Schematics.RegionOverride(pos.get(0).getAsInt(), pos.get(1).getAsInt(), pos.get(2).getAsInt(),
                        rot(str(sp, "rotation")), mir(str(sp, "mirror")), !sp.has("enabled") || sp.get("enabled").getAsBoolean()));
            }
            long mins = (System.currentTimeMillis() - f.lastModified()) / 60000;
            String pname = str(pl, "name");
            loadThen(p, schem, raw -> {
                Preview v = new Preview();
                v.raw = raw;
                v.name = pname.isBlank() ? raw.file : pname;
                v.world = p.getWorld();
                v.rot = rot(str(pl, "rotation"));
                v.mir = mir(str(pl, "mirror"));
                // a .schem/.nbt has one part; Litematica gives it its own name, so match them up
                Map<String, Schematics.RegionOverride> ov1 = raw.regions.size() == 1 && ov.size() == 1 ? Map.of(raw.regions.get(0).name, ov.values().iterator().next()) : ov;
                v.ov = ov1;
                v.litematica = true;
                v.src = schem;
                v.ox = org.get(0).getAsInt();
                v.oy = org.get(1).getAsInt();
                v.oz = org.get(2).getAsInt();
                v.plan = Schematics.place(raw, v.name, v.rot, v.mir, ov1);
                if (v.plan.n == 0) { p.sendMessage("§cThat schematic has no blocks this server knows."); return; }
                p.sendMessage("§bFound your Litematica ghost §f" + v.name + "§b (saved " + mins + " min ago). It should line up with your ghost.");
                showPreview(p, v);
            });
            return;
        }
        p.sendMessage("§cNo Litematica ghost found for this world. Litematica only saves it when you leave the server:");
        p.sendMessage("§7place your ghost, leave and rejoin, then §b/worker build litematica §7again.");
    }

    private static String str(com.google.gson.JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private static StructureRotation rot(String s) {
        try { return StructureRotation.valueOf(s.toUpperCase(Locale.ROOT)); } catch (Exception ex) { return StructureRotation.NONE; }
    }

    private static Mirror mir(String s) {
        try { return Mirror.valueOf(s.toUpperCase(Locale.ROOT)); } catch (Exception ex) { return Mirror.NONE; }
    }

    private void buildCmd(Player p, String[] a) {
        UUID me = p.getUniqueId();
        String sub = a.length > 1 ? a[1].toLowerCase(Locale.ROOT) : "list";
        Preview v = previews.get(me);
        switch (sub) {
            case "list" -> {
                Map<String, File> all = files();
                p.sendMessage("§bSchematics (" + all.size() + "): §f" + (all.isEmpty() ? "none" : String.join(", ", all.values().stream().map(File::getName).toList())));
                p.sendMessage("§7Add files: upload them on the map website, or put them in plugins/OrbitalWolves/schematics. Build one: §b/worker build <name>§7, or your Litematica ghost: §b/worker build litematica");
            }
            case "litematica" -> litematica(p, a.length > 2 ? a[2].replace('_', ' ') : null);
            case "copy" -> {
                if (!p.hasPermission("orbitalwolves.nullrod")) { p.sendMessage("§cOnly the owner can do that."); return; }
                Location l1 = pos1.get(me), l2 = pos2.get(me);
                if (l1 == null || l2 == null || !l1.getWorld().equals(l2.getWorld())) {
                    p.sendMessage("§cFirst mark 2 corners of the building: look at one corner, §b/worker pos1§c, then the opposite corner (higher up), §b/worker pos2§c. Then §b/worker build copy"); return;
                }
                World w = l1.getWorld();
                int x1 = Math.min(l1.getBlockX(), l2.getBlockX()), x2 = Math.max(l1.getBlockX(), l2.getBlockX());
                int y1 = Math.min(l1.getBlockY(), l2.getBlockY()), y2 = Math.max(l1.getBlockY(), l2.getBlockY());
                int z1 = Math.min(l1.getBlockZ(), l2.getBlockZ()), z2 = Math.max(l1.getBlockZ(), l2.getBlockZ());
                Schematics.Raw raw = new Schematics.Raw("copy " + x1 + "," + y1 + "," + z1);
                Schematics.Region reg = new Schematics.Region("copy", 0, 0, 0);
                Map<String, Integer> idx = new HashMap<>();
                List<BlockData> pal = new ArrayList<>();
                long solid = 0;
                for (int y = y1; y <= y2; y++) for (int z = z1; z <= z2; z++) for (int x = x1; x <= x2; x++) {
                    BlockData d = w.getBlockAt(x, y, z).getBlockData();
                    if (!d.getMaterial().isAir()) solid++;
                    if (d.getMaterial() == Material.CAVE_AIR || d.getMaterial() == Material.VOID_AIR) d = Material.AIR.createBlockData();
                    Integer k = idx.get(d.getAsString());
                    if (k == null) { k = pal.size(); pal.add(d); idx.put(d.getAsString(), k); }
                    reg.add(x - x1, y - y1, z - z1, k);
                }
                if (solid == 0) { p.sendMessage("§cThere are no blocks between your two corners."); return; }
                reg.pal = pal.toArray(new BlockData[0]);
                raw.regions.add(reg);
                p.sendMessage("§bCopied §f" + solid + "§b blocks (" + (x2 - x1 + 1) + " x " + (z2 - z1 + 1) + ", " + (y2 - y1 + 1) + " tall). Walk to where the copy should go and look that way:");
                previewInFront(p, raw);
            }
            case "rotate" -> {
                if (v == null) { p.sendMessage("§cNothing to rotate - load a build first."); return; }
                int cx = v.ox + (v.plan.minX + v.plan.maxX) / 2, cz = v.oz + (v.plan.minZ + v.plan.maxZ) / 2;
                v.rot = switch (v.rot) {
                    case NONE -> StructureRotation.CLOCKWISE_90;
                    case CLOCKWISE_90 -> StructureRotation.CLOCKWISE_180;
                    case CLOCKWISE_180 -> StructureRotation.COUNTERCLOCKWISE_90;
                    default -> StructureRotation.NONE;
                };
                v.plan = Schematics.place(v.raw, v.name, v.rot, v.mir, v.ov);
                v.ox = cx - (v.plan.minX + v.plan.maxX) / 2;
                v.oz = cz - (v.plan.minZ + v.plan.maxZ) / 2;
                v.age = 0;
                p.sendMessage("§bTurned 90 degrees.");
            }
            case "move" -> {
                if (v == null) { p.sendMessage("§cNothing to move - load a build first."); return; }
                try {
                    v.ox += Integer.parseInt(a[2]); v.oy += Integer.parseInt(a[3]); v.oz += Integer.parseInt(a[4]);
                    v.age = 0;
                    p.sendMessage("§bMoved. Corner now at " + (v.ox + v.plan.minX) + " " + (v.oy + v.plan.minY) + " " + (v.oz + v.plan.minZ));
                } catch (Exception ex) { p.sendMessage("§cUse: /worker build move <x> <y> <z>  (example: /worker build move 0 -1 0)"); }
            }
            case "cancel" -> { previews.remove(me); p.sendMessage("§7Build preview removed."); }
            case "free", "spawn" -> {
                if (!p.hasPermission("orbitalwolves.nullrod")) { p.sendMessage("§cOnly the owner can do that."); return; }
                boolean on = a.length > 2 ? a[2].equalsIgnoreCase("on") || a[2].equalsIgnoreCase("true") : !free(me);
                c().set("free-blocks." + me, on);
                plugin.saveConfig();
                p.sendMessage(on ? "§bFree blocks §aON§b: your builders take what they can from the linked chests and make the rest out of nothing."
                        : "§bFree blocks §cOFF§b: builders use only blocks from your linked chests again.");
                Job j = jobs.get(me);
                if (on && j != null && j.kind == Kind.BUILD && j.needMats) resume(j, "Free blocks are on - finishing the build.");
            }
            case "materials" -> {
                Schematics.Plan pl = v != null ? v.plan : (jobs.get(me) != null && jobs.get(me).plan != null ? jobs.get(me).plan : null);
                if (pl == null) { p.sendMessage("§cLoad a build first."); return; }
                Map<Material, Integer> need = new HashMap<>();
                for (int i = 0; i < pl.n; i++) {
                    BlockData d = pl.pal.get(pl.p[i]);
                    Material m = need(d);
                    if (m != null) need.merge(m, d instanceof org.bukkit.block.data.type.Slab sl && sl.getType() == org.bukkit.block.data.type.Slab.Type.DOUBLE ? 2 : 1, Integer::sum);
                }
                List<Map.Entry<Material, Integer>> l = new ArrayList<>(need.entrySet());
                Map<Material, Integer> haveMap = new HashMap<>();
                for (var e : l) haveMap.put(e.getKey(), have(me, e.getKey()));
                l.sort((x, y) -> (y.getValue() - haveMap.get(y.getKey())) - (x.getValue() - haveMap.get(x.getKey())));
                int total = 0, short_ = 0;
                for (var e : l) { total += e.getValue(); short_ += Math.max(0, e.getValue() - haveMap.get(e.getKey())); }
                p.sendMessage("§bMaterials for " + pl.name + ": §f" + total + " items, " + l.size() + " kinds. §7In your linked chests now, still missing: §f" + short_);
                for (int i = 0; i < Math.min(15, l.size()); i++) {
                    var e = l.get(i);
                    int h = haveMap.get(e.getKey());
                    p.sendMessage((h >= e.getValue() ? "§a" : "§c") + e.getKey().name().toLowerCase(Locale.ROOT) + "§7: need " + e.getValue() + ", have " + h);
                }
                if (l.size() > 15) p.sendMessage("§7... and " + (l.size() - 15) + " more kinds.");
                p.sendMessage("§7(Blocks already in the right place in the world are not taken from the chests.)");
            }
            case "confirm" -> {
                if (v == null) { p.sendMessage("§cNothing to build - load a build first: §b/worker build <name>§c or §b/worker build litematica"); return; }
                if (!v.world.equals(p.getWorld())) { p.sendMessage("§cGo to the world the build is in first."); return; }
                Job j = buildJob(me, v.world, v.plan, v.ox, v.oy, v.oz);
                j.src = v.src; j.srcName = v.name; j.rot = v.rot; j.mir = v.mir; j.ov = v.ov;
                previews.remove(me);
                startJob(p, j);
                saveState();
                p.sendMessage("§bWorker Nulls: building §f" + j.plan.name + "§b. First they clear the spot (top-down, loot to your chests), then build bottom-up with blocks from your linked chests.");
            }
            default -> {
                File f = findFile(a[1]);
                if (f == null) { p.sendMessage("§cNo file called " + a[1] + ". See §b/worker build list"); return; }
                loadThen(p, f, raw -> { previewInFront(p, raw); Preview pv = previews.get(me); if (pv != null) pv.src = f; });
            }
        }
    }

    private void box(Player p, int x1, int y1, int z1, int x2, int y2, int z2) {
        double step = Math.max(0.5, ((x2 - x1) + (y2 - y1) + (z2 - z1)) * 4 / 400.0);
        for (double x = x1; x <= x2; x += step) for (int y : new int[]{y1, y2}) for (int z : new int[]{z1, z2}) dust(p, x, y, z);
        for (double y = y1; y <= y2; y += step) for (int x : new int[]{x1, x2}) for (int z : new int[]{z1, z2}) dust(p, x, y, z);
        for (double z = z1; z <= z2; z += step) for (int x : new int[]{x1, x2}) for (int y : new int[]{y1, y2}) dust(p, x, y, z);
    }

    // ================================================================ chests

    private List<Block> chests(UUID owner) {
        List<Block> out = new ArrayList<>();
        for (String s : c().getStringList("chests." + owner)) {
            String[] a = s.split(",");
            if (a.length != 4) continue;
            World w = Bukkit.getWorld(a[0]);
            if (w == null) continue;
            try { out.add(w.getBlockAt(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]))); }
            catch (NumberFormatException ignored) { }
        }
        return out;
    }

    private static String str(Block b) { return b.getWorld().getName() + "," + b.getX() + "," + b.getY() + "," + b.getZ(); }

    /** Put items into linked chests, then the owner's inventory. Returns what didn't fit. */
    private List<ItemStack> deposit(UUID owner, Collection<ItemStack> items) { return deposit(owner, items, true); }

    private List<ItemStack> deposit(UUID owner, Collection<ItemStack> items, boolean allowOwner) {
        Set<String> trash = new HashSet<>();
        for (String t : c().getStringList("trash")) trash.add(t.toUpperCase(Locale.ROOT));
        List<ItemStack> left = new ArrayList<>();
        for (ItemStack it : items) if (it != null && it.getAmount() > 0 && !trash.contains(it.getType().name())) left.add(it.clone());
        for (Block b : chests(owner)) {
            if (left.isEmpty()) return left;
            if (!(b.getState(false) instanceof Container con)) continue;
            left = new ArrayList<>(con.getInventory().addItem(left.toArray(new ItemStack[0])).values());
        }
        Player o = Bukkit.getPlayer(owner);
        if (allowOwner && !left.isEmpty() && o != null && c().getBoolean("owner-inventory-fallback", true))
            left = new ArrayList<>(o.getInventory().addItem(left.toArray(new ItemStack[0])).values());
        return left;
    }

    private boolean hasRoom(UUID owner) {
        for (Block b : chests(owner)) if (b.getState(false) instanceof Container con && con.getInventory().firstEmpty() >= 0) return true;
        Player o = Bukkit.getPlayer(owner);
        return o != null && c().getBoolean("owner-inventory-fallback", true) && o.getInventory().firstEmpty() >= 0;
    }

    // ================================================================ jobs

    private void startJob(Player p, Job j) {
        startJob(p.getUniqueId(), j);
        if (rod.workersOf(p.getUniqueId()).isEmpty())
            p.sendMessage("§bYou have no Worker Nulls yet - right-click a Worker Null Rod to call some.");
        if (chests(p.getUniqueId()).isEmpty() && j.kind != Kind.FARM)
            p.sendMessage("§7Tip: link chests for the loot - look at a chest and type §b/worker chest§7. Until then it goes in your inventory.");
    }

    private void stopJob(UUID owner, String msg) {
        Job j = jobs.remove(owner);
        if (j == null) return;
        dismissGatherers(j);
        Set<Long> near = workerChunks.getOrDefault(j.world.getUID(), Set.of());
        for (long k : j.chunks) if (!near.contains(k)) j.world.removePluginChunkTicket((int) (k >> 32), (int) k, plugin);
        if (reAddOtherTickets != null) reAddOtherTickets.run(); // /chunkload areas keep their tickets
        forgetPrey(j);
        for (var en : ws.entrySet()) if (en.getKey().owner.equals(owner)) { en.getValue().target = null; en.getValue().item = null; en.getValue().entry = -1; en.getValue().prey = null; }
        if (!j.pending.isEmpty()) {
            Player o = Bukkit.getPlayer(owner);
            if (o != null) for (ItemStack it : j.pending) o.getWorld().dropItemNaturally(o.getLocation(), it);
        }
        if (msg != null) tell(owner, msg);
    }

    private void startJob(UUID owner, Job j) {
        stopJob(owner, null);
        int cx1 = j.x1 >> 4, cx2 = j.x2 >> 4, cz1 = j.z1 >> 4, cz2 = j.z2 >> 4;
        if (!j.spiral) // (no-limit mining doesn't hold the whole area loaded: the workers load the chunks they are in)
            for (int x = cx1; x <= cx2; x++) for (int z = cz1; z <= cz2; z++) j.chunks.add(((long) x << 32) | (z & 0xFFFFFFFFL));
        for (Block b : chests(owner)) if (b.getWorld().equals(j.world)) j.chunks.add(((long) (b.getX() >> 4) << 32) | ((b.getZ() >> 4) & 0xFFFFFFFFL));
        for (long k : j.chunks) j.world.addPluginChunkTicket((int) (k >> 32), (int) k, plugin);
        jobs.put(owner, j);
    }

    private Job buildJob(UUID owner, World w, Schematics.Plan pl, int ox, int oy, int oz) {
        Job j = new Job(owner, Kind.BUILD, w, ox + pl.minX, oy + pl.minY, oz + pl.minZ, ox + pl.maxX, oy + pl.maxY, oz + pl.maxZ, 1, null, 0);
        j.plan = pl;
        j.ox = ox; j.oy = oy; j.oz = oz;
        j.order = new long[pl.n];
        for (int i = 0; i < pl.n; i++) j.order[i] = ((long) (pl.y[i] + 4096) << 32) | i;
        java.util.Arrays.sort(j.order);
        j.total = pl.n;
        return j;
    }

    // ================================================================ cobblestone they put down to reach spots (taken away after a build)

    private final Map<UUID, Set<String>> scaffold = new HashMap<>();
    private final ArrayDeque<Block> cleaning = new ArrayDeque<>();

    /** Legs tells us about every pillar/bridge block; Worker Nulls on a build remember theirs. */
    void notePlaced(NullRod.Pair p, Block b) {
        if (!p.worker || !c().getBoolean("clear-scaffold", true)) return;
        Job j = jobs.get(p.owner);
        if (j == null || j.kind != Kind.BUILD) return;
        scaffold.computeIfAbsent(p.owner, k -> new HashSet<>()).add(str(b));
        stateDirty = true;
    }

    /** Queue the owner's leftover cobblestone for removal (blocks the build itself wants there stay). Returns how many. */
    private int clearScaffold(UUID owner, Job j) {
        Set<String> set = scaffold.remove(owner);
        if (set == null || set.isEmpty()) return 0;
        Set<String> keep = new HashSet<>();
        if (j != null && j.plan != null) {
            Schematics.Plan pl = j.plan;
            String wn = j.world.getName();
            for (int i = 0; i < pl.n; i++) {
                String k = wn + "," + (j.ox + pl.x[i]) + "," + (j.oy + pl.y[i]) + "," + (j.oz + pl.z[i]);
                if (set.contains(k) && !pl.pal.get(pl.p[i]).getMaterial().isAir()) keep.add(k);
            }
        }
        int n = 0;
        for (String s : set) {
            if (keep.contains(s)) continue;
            String[] a = s.split(",");
            World w = Bukkit.getWorld(a[0]);
            if (w == null) continue;
            try { cleaning.add(w.getBlockAt(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]))); n++; }
            catch (NumberFormatException ignored) { }
        }
        stateDirty = true;
        return n;
    }

    private void cleaningTick() {
        int per = Math.max(1, c().getInt("scaffold-clear-per-tick", 6));
        for (int i = 0; i < per && !cleaning.isEmpty(); i++) {
            Block b = cleaning.poll();
            Material m = b.getType();
            if (m != Material.COBBLESTONE && m != Material.NETHERRACK) continue; // someone already changed it
            b.getWorld().spawnParticle(Particle.BLOCK, b.getLocation().add(0.5, 0.5, 0.5), 12, 0.3, 0.3, 0.3, b.getBlockData());
            b.getWorld().playSound(b.getLocation(), Sound.BLOCK_STONE_BREAK, 0.6f, 1f);
            b.setType(Material.AIR);
        }
    }

    // ================================================================ remembering workers and jobs across restarts

    private File stateFile() { return new File(plugin.getDataFolder(), "workers-state.yml"); }
    private boolean stateDirty, restored;
    private final Map<UUID, org.bukkit.configuration.ConfigurationSection> waitingRestore = new HashMap<>();

    void saveState() {
        if (!restored) return; // never overwrite the saved state before it was read back
        org.bukkit.configuration.file.YamlConfiguration y = new org.bukkit.configuration.file.YamlConfiguration();
        Set<UUID> owners = new HashSet<>();
        for (NullRod.Pair p : rod.workersOfAll()) owners.add(p.owner);
        owners.addAll(jobs.keySet());
        owners.addAll(scaffold.keySet());
        owners.addAll(waitingRestore.keySet());
        for (UUID u : owners) {
            if (waitingRestore.containsKey(u)) { y.set(u.toString(), waitingRestore.get(u)); continue; } // not back yet: keep it as it was
            String k = u.toString();
            List<NullRod.Pair> crew = rod.workersOf(u);
            if (!crew.isEmpty()) {
                y.set(k + ".count", crew.size());
                List<String> at = new ArrayList<>();
                for (NullRod.Pair p : crew) { Location l = p.body.getLocation(); at.add(l.getWorld().getName() + "," + l.getBlockX() + "," + l.getBlockY() + "," + l.getBlockZ()); }
                y.set(k + ".at", at);
            }
            Set<String> sc = scaffold.get(u);
            if (sc != null && !sc.isEmpty()) y.set(k + ".scaffold", new ArrayList<>(sc));
            Job j = jobs.get(u);
            if (j == null || j.travel) continue;
            String b = k + ".job.";
            y.set(b + "kind", j.kind.name());
            y.set(b + "world", j.world.getName());
            y.set(b + "box", List.of(j.x1, j.y1, j.z1, j.x2, j.y2, j.z2));
            y.set(b + "edge", j.edge);
            y.set(b + "radius", j.radius);
            y.set(b + "paused", j.pausedByOwner);
            if (j.center != null) y.set(b + "center", List.of(j.center.getX(), j.center.getY(), j.center.getZ()));
            if (!j.want.isEmpty()) y.set(b + "want", j.want.stream().map(Material::name).toList());
            if (j.spiral) { y.set(b + "spiral", true); y.set(b + "c0", List.of(j.c0x, j.c0z, j.maxRing)); }
            if (j.kind == Kind.BUILD) {
                if (j.src == null) { y.set(b + "kind", null); continue; } // can't find the file again: nothing to keep
                y.set(b + "src", j.src.getAbsolutePath());
                y.set(b + "name", j.srcName);
                y.set(b + "rot", j.rot.name());
                y.set(b + "mir", j.mir.name());
                y.set(b + "origin", List.of(j.ox, j.oy, j.oz));
                y.set(b + "phase", j.phase);
                y.set(b + "ord", j.ord);
                y.set(b + "placed", j.placed);
                y.set(b + "skipped", j.skipped);
                if (j.ov != null) for (var en : j.ov.entrySet()) {
                    Schematics.RegionOverride o = en.getValue();
                    y.set(b + "ov." + en.getKey().replace('.', '_') + ".name", en.getKey());
                    y.set(b + "ov." + en.getKey().replace('.', '_') + ".v", List.of(o.x(), o.y(), o.z(), o.rot().name(), o.mir().name(), o.enabled()));
                }
                List<Integer> wait = new ArrayList<>(j.waiting);
                wait.addAll(j.bq);
                wait.addAll(j.pool);
                for (var en : ws.entrySet()) if (en.getKey().owner.equals(u) && en.getValue().entry >= 0) wait.add(en.getValue().entry);
                if (!wait.isEmpty() && wait.size() < 200_000) y.set(b + "waiting", wait);
            }
        }
        try { y.save(stateFile()); stateDirty = false; }
        catch (IOException ex) { plugin.getLogger().warning("[workers] could not save workers-state.yml: " + ex.getMessage()); }
    }

    /** Read the saved state; every owner's crew and job come back (now if online, else when they join). */
    void restoreState() {
        restored = true;
        File f = stateFile();
        if (!f.isFile() || !c().getBoolean("remember-after-restart", true)) return;
        org.bukkit.configuration.file.YamlConfiguration y = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(f);
        for (String k : y.getKeys(false)) {
            try { waitingRestore.put(UUID.fromString(k), y.getConfigurationSection(k)); } catch (IllegalArgumentException ignored) { }
        }
        for (Player p : Bukkit.getOnlinePlayers()) restoreFor(p);
    }

    @EventHandler
    public void onJoinRestore(org.bukkit.event.player.PlayerJoinEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) restoreFor(p); }, 60L);
    }

    private void restoreFor(Player owner) {
        ConfigurationSection s = waitingRestore.remove(owner.getUniqueId());
        if (s == null) return;
        UUID me = owner.getUniqueId();
        List<String> sc = s.getStringList("scaffold");
        if (!sc.isEmpty()) scaffold.computeIfAbsent(me, k -> new HashSet<>()).addAll(sc);
        int count = s.getInt("count", 0);
        List<String> at = s.getStringList("at");
        int made = 0;
        for (int i = 0; i < count; i++) {
            Location l = null;
            if (!at.isEmpty()) {
                String[] a = at.get(i % at.size()).split(",");
                World w = Bukkit.getWorld(a[0]);
                if (w != null) try { l = new Location(w, Integer.parseInt(a[1]) + 0.5, Integer.parseInt(a[2]), Integer.parseInt(a[3]) + 0.5); } catch (NumberFormatException ignored) { }
            }
            if (l == null) l = owner.getLocation();
            l.getChunk().load();
            if (rod.spawnWorker(owner, l) != null) made++;
        }
        ConfigurationSection js = s.getConfigurationSection("job");
        String kind = js == null ? null : js.getString("kind");
        if (kind != null) {
            World w = Bukkit.getWorld(js.getString("world", ""));
            List<Integer> bx = js.getIntegerList("box");
            if (w != null && bx.size() == 6) {
                Kind k = Kind.valueOf(kind);
                if (k == Kind.BUILD) restoreBuild(owner, js, w);
                else {
                    List<Double> cc = js.getDoubleList("center");
                    Location center = cc.size() == 3 ? new Location(w, cc.get(0), cc.get(1), cc.get(2)) : null;
                    Job j = new Job(me, k, w, bx.get(0), bx.get(1), bx.get(2), bx.get(3), bx.get(4), bx.get(5), js.getInt("edge", 1), center, js.getInt("radius", 0));
                    for (String m : js.getStringList("want")) { Material mm = Material.getMaterial(m); if (mm != null) j.want.add(mm); }
                    if (js.getBoolean("spiral")) {
                        List<Integer> c0 = js.getIntegerList("c0");
                        j.spiral = true;
                        if (c0.size() == 3) { j.c0x = c0.get(0); j.c0z = c0.get(1); j.maxRing = c0.get(2); }
                    }
                    j.pausedByOwner = js.getBoolean("paused");
                    j.paused = j.pausedByOwner;
                    startJob(me, j);
                    tell(me, "Back after the restart: " + made + " Worker Nulls, still on their " + k.name().toLowerCase(Locale.ROOT) + " job.");
                }
            }
        } else if (made > 0) tell(me, "Back after the restart: " + made + " Worker Nulls.");
        stateDirty = true;
    }

    private void restoreBuild(Player owner, ConfigurationSection js, World w) {
        UUID me = owner.getUniqueId();
        File f = new File(js.getString("src", ""));
        if (!f.isFile()) { tell(me, "Couldn't pick the build back up: the file " + f.getName() + " is gone."); return; }
        Map<String, Schematics.RegionOverride> ov = new HashMap<>();
        ConfigurationSection os = js.getConfigurationSection("ov");
        if (os != null) for (String key : os.getKeys(false)) {
            List<?> v = os.getList(key + ".v");
            if (v == null || v.size() != 6) continue;
            ov.put(os.getString(key + ".name", key), new Schematics.RegionOverride(((Number) v.get(0)).intValue(), ((Number) v.get(1)).intValue(),
                    ((Number) v.get(2)).intValue(), rot(String.valueOf(v.get(3))), mir(String.valueOf(v.get(4))), Boolean.parseBoolean(String.valueOf(v.get(5)))));
        }
        String name = js.getString("name", f.getName());
        StructureRotation r = rot(js.getString("rot", "NONE"));
        Mirror m = mir(js.getString("mir", "NONE"));
        List<Integer> o = js.getIntegerList("origin");
        int phase = js.getInt("phase"), ord = js.getInt("ord"), placed = js.getInt("placed"), skipped = js.getInt("skipped");
        List<Integer> wait = js.getIntegerList("waiting");
        boolean paused = js.getBoolean("paused");
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            Map<String, Object> root;
            try { root = Schematics.readNbt(f); } catch (Exception ex) { return; }
            Bukkit.getScheduler().runTask(plugin, () -> {
                try {
                    Schematics.Raw raw = Schematics.parse(f.getName(), root);
                    Schematics.Plan pl = Schematics.place(raw, name, r, m, ov.isEmpty() ? null : ov);
                    if (pl.n == 0 || o.size() != 3) return;
                    Job j = buildJob(me, w, pl, o.get(0), o.get(1), o.get(2));
                    j.src = f; j.srcName = name; j.rot = r; j.mir = m; j.ov = ov.isEmpty() ? null : ov;
                    j.phase = phase; j.ord = Math.min(ord, j.order.length); j.placed = placed; j.skipped = skipped;
                    for (int e : wait) if (e >= 0 && e < pl.n) j.bq.add(e);
                    j.pausedByOwner = paused; j.paused = paused;
                    startJob(me, j);
                    tell(me, "Back after the restart: building " + name + " again from " + (j.ord * 100L / Math.max(1, j.order.length)) + "% ("
                            + (phase == 0 ? "clearing" : "building") + ").");
                } catch (Exception ex) { plugin.getLogger().warning("[workers] could not restore build: " + ex); }
            });
        });
    }

    // ================================================================ progress bar, lag guard, full-chest warning

    private final Map<UUID, org.bukkit.boss.BossBar> barOf = new HashMap<>();
    private final Map<UUID, long[]> rate = new HashMap<>(); // owner -> {time ms, ord} a while ago

    private void bars() {
        boolean on = c().getBoolean("boss-bar", true);
        for (var it = barOf.entrySet().iterator(); it.hasNext(); ) {
            var en = it.next();
            if (!on || !jobs.containsKey(en.getKey()) || jobs.get(en.getKey()).travel) { en.getValue().removeAll(); it.remove(); rate.remove(en.getKey()); }
        }
        if (!on) return;
        for (Job j : jobs.values()) {
            if (j.travel) continue;
            Player o = Bukkit.getPlayer(j.owner);
            org.bukkit.boss.BossBar bar = barOf.computeIfAbsent(j.owner, k -> Bukkit.createBossBar("", org.bukkit.boss.BarColor.BLUE, org.bukkit.boss.BarStyle.SEGMENTED_20));
            if (o == null) { bar.removeAll(); continue; }
            if (!bar.getPlayers().contains(o)) bar.addPlayer(o);
            double prog;
            String text;
            if (j.kind == Kind.BUILD && j.order != null) {
                long len = Math.max(1, j.order.length);
                prog = (j.phase == 0 ? 0 : 0.5) + 0.5 * Math.min(1.0, j.ord / (double) len);
                long now = System.currentTimeMillis();
                long[] r = rate.get(j.owner);
                long doneNow = (long) j.phase * len + j.ord;
                String eta = "";
                if (r == null || doneNow < r[1]) rate.put(j.owner, new long[]{now, doneNow});
                else if (now - r[0] > 60_000) {
                    double perMs = (doneNow - r[1]) / (double) (now - r[0]);
                    if (perMs > 0) {
                        long left = (long) ((2 * len - doneNow) / perMs / 60_000);
                        eta = " - about " + (left >= 120 ? left / 60 + " h " + left % 60 + " min" : left + " min") + " left";
                    }
                    if (now - r[0] > 600_000) rate.put(j.owner, new long[]{now - 300_000, r[1] + (doneNow - r[1]) / 2}); // keep the window ~5-10 min
                }
                text = j.srcName != null ? j.srcName : j.plan.name;
                text += j.pausedByOwner ? ": PAUSED" : j.needMats ? ": waiting for blocks" : j.phase == 0 ? ": clearing " + Math.round(Math.min(1.0, j.ord / (double) len) * 100) + "%"
                        : ": building " + Math.round(Math.min(1.0, j.ord / (double) len) * 100) + "%, " + j.placed + " placed";
                text += eta;
                bar.setColor(j.needMats || j.pausedByOwner ? org.bukkit.boss.BarColor.RED : j.phase == 0 ? org.bukkit.boss.BarColor.YELLOW : org.bukkit.boss.BarColor.GREEN);
            } else if (j.spiral) {
                prog = 1.0;
                text = "Mining: " + j.broken + " blocks, " + j.chunksSearched + " chunks searched" + (j.pausedByOwner ? " (PAUSED)" : "");
                bar.setColor(org.bukkit.boss.BarColor.BLUE);
            } else {
                prog = j.total > 0 ? Math.min(1.0, j.done() / (double) j.total) : 1.0;
                text = j.kind.name().charAt(0) + j.kind.name().substring(1).toLowerCase(Locale.ROOT) + ": " + j.broken + " blocks"
                        + (j.kind == Kind.DIG || j.kind == Kind.TRENCH ? " (" + Math.round(prog * 100) + "%)" : "") + (j.pausedByOwner ? " - PAUSED" : "");
                bar.setColor(org.bukkit.boss.BarColor.BLUE);
            }
            bar.setTitle("Workers - " + text);
            bar.setProgress(Math.max(0, Math.min(1, prog)));
        }
    }

    private final Map<UUID, Integer> rested = new HashMap<>();
    private int smooth;

    /** When the server lags, send a few workers to rest; bring them back once it runs smooth again. */
    private void lagCheck() {
        if (!c().getBoolean("lag-guard.enabled", true)) return;
        double tps;
        try { tps = Bukkit.getTPS()[0]; } catch (Throwable ex) { return; }
        int keep = c().getInt("lag-guard.min-workers", 20);
        if (tps < c().getDouble("lag-guard.low-tps", 15.0)) {
            smooth = 0;
            List<NullRod.Pair> all = rod.workersOfAll();
            if (all.size() <= keep) return;
            int cut = Math.max(1, (int) (all.size() * c().getDouble("lag-guard.rest-share", 0.15)));
            all.sort(java.util.Comparator.comparingInt(x -> { WS st = ws.get(x); return st != null && (st.entry >= 0 || st.target != null) ? 1 : 0; }));
            for (int i = 0; i < cut && i < all.size() - keep; i++) { NullRod.Pair x = all.get(i); rested.merge(x.owner, 1, Integer::sum); rod.removePair(x); }
            plugin.getLogger().info("[workers] server is slow (TPS " + String.format(Locale.ROOT, "%.1f", tps) + "): " + cut + " workers resting");
            for (UUID u : rested.keySet()) { Player o = Bukkit.getPlayer(u); if (o != null) o.sendActionBar(Component.text("Server is slow - some Worker Nulls are resting.", NamedTextColor.GOLD)); }
        } else if (tps >= c().getDouble("lag-guard.good-tps", 19.3) && !rested.isEmpty() && ++smooth >= 3) {
            smooth = 0;
            for (var it = rested.entrySet().iterator(); it.hasNext(); ) {
                var en = it.next();
                List<NullRod.Pair> crew = rod.workersOf(en.getKey());
                Player o = Bukkit.getPlayer(en.getKey());
                Location at = !crew.isEmpty() ? crew.get(0).body.getLocation() : o != null ? o.getLocation() : null;
                if (at == null) continue;
                int back = Math.min(en.getValue(), Math.max(1, en.getValue() / 2));
                for (int i = 0; i < back; i++) rod.spawnWorker(Bukkit.getOfflinePlayer(en.getKey()), at);
                if (en.getValue() - back <= 0) it.remove(); else en.setValue(en.getValue() - back);
            }
        }
    }

    private final Map<UUID, Long> warned = new HashMap<>();

    private void chestWarn(Job j) {
        if (j.kind == Kind.BUILD && free(j.owner)) return;
        List<Block> cs = chests(j.owner);
        if (cs.isEmpty()) return;
        int left = freeSlots(j.owner), warnAt = c().getInt("chest-warn-slots", 27);
        long now = System.currentTimeMillis();
        if (left > warnAt || now < warned.getOrDefault(j.owner, 0L)) return;
        warned.put(j.owner, now + 5 * 60_000L);
        tell(j.owner, left == 0 ? "Your linked chests are FULL. Add a chest: look at it and type /worker chest"
                : "Your linked chests are almost full (" + left + " free slots). Add one: look at a chest and type /worker chest");
    }

    /** One line for the talking Commander: how many workers, what they do, how far along. */
    String summary(UUID owner) {
        int n = rod.workersOf(owner).size();
        Job j = jobs.get(owner);
        if (n == 0 && j == null) return null;
        if (j == null || j.travel) return n + " workers, no job (they follow their master)";
        String what;
        if (j.kind == Kind.BUILD && j.order != null) {
            long pc = j.ord * 100L / Math.max(1, j.order.length);
            what = "building " + (j.srcName != null ? j.srcName : j.plan.name) + ": " + (j.phase == 0 ? "clearing the spot " + pc + "%" : pc + "% built, " + j.placed + " blocks placed")
                    + (j.needMats ? ", waiting for blocks" : "");
        } else if (j.spiral) what = "mining " + (j.want.isEmpty() ? "all ores" : j.want.toString().toLowerCase(Locale.ROOT)) + ", " + j.broken + " blocks so far";
        else what = j.kind.name().toLowerCase(Locale.ROOT) + ", " + j.broken + " blocks so far";
        return n + " workers, " + what + (j.pausedByOwner ? " (paused)" : "");
    }

    void cleanup() {        for (var b : barOf.values()) b.removeAll();
        barOf.clear();
        saveState();
        for (UUID u : new ArrayList<>(jobs.keySet())) stopJob(u, null);
    }

    private void tell(UUID owner, String msg) {
        Player o = Bukkit.getPlayer(owner);
        if (o != null) o.sendMessage(Component.text("[Workers] ", NamedTextColor.AQUA).append(Component.text(msg, NamedTextColor.WHITE)));
    }

    private Component statusLine(Job j) {
        String what = j.kind.name().toLowerCase(Locale.ROOT);
        String prog = switch (j.kind) {
            case DIG, TRENCH -> (j.total > 0 ? (j.done() * 100 / j.total) : 100) + "% scanned, " + j.broken + " blocks dug";
            case MINE -> j.broken + " ores mined" + (j.scanDone ? "" : j.spiral
                    ? ", searched " + j.chunksSearched + " chunks, now ~" + (j.ring * 16) + " blocks out" + (j.maxRing < 0 ? " (no limit)" : " of " + (j.maxRing * 16))
                    : ", searching " + (j.done() * 100 / Math.max(1, j.total)) + "%");
            case CHOP -> j.broken + " logs chopped";
            case FARM -> j.broken + " crops harvested";
            case COLLECT -> j.broken + " item stacks collected";
            case BUILD -> j.plan.name + (free(j.owner) ? " [free blocks]" : "") + " - " + (j.needMats && j.gathering ? "GATHERING: " + list(j.raw)
                    : j.needMats ? "WAITING FOR MATERIALS (/worker build materials)"
                    : j.phase == 0 ? "clearing " + (j.ord * 100L / Math.max(1, j.order.length)) + "%"
                    : "building " + (j.ord * 100L / Math.max(1, j.order.length)) + "%, " + j.placed + " placed");
        };
        return Component.text("Workers: " + what + " - " + prog + (j.paused ? " (PAUSED: no room)" : ""), NamedTextColor.AQUA);
    }

    // ================================================================ /worker

    private static final List<String> SUBS = List.of("pos1", "pos2", "dig", "trench", "mine", "chop", "farm", "collect",
            "build", "stop", "pause", "resume", "summon", "dismiss", "cleanup", "chest", "trash", "status", "rod", "help");

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        String sub = a.length > 0 ? a[0].toLowerCase(Locale.ROOT) : "help";
        if (sub.equals("rod")) {
            if (!s.hasPermission("orbitalwolves.nullrod")) { s.sendMessage("§cNo permission."); return true; }
            String size = a.length > 1 && (sizes().containsKey(a[1].toLowerCase(Locale.ROOT)) || a[1].equalsIgnoreCase("all")) ? a[1].toLowerCase(Locale.ROOT) : "medium";
            int pi = a.length > 1 && (sizes().containsKey(a[1].toLowerCase(Locale.ROOT)) || a[1].equalsIgnoreCase("all")) ? 2 : 1;
            Player t = a.length > pi ? Bukkit.getPlayerExact(a[pi]) : (s instanceof Player pl ? pl : null);
            if (t == null) { s.sendMessage("§cPlayer not found."); return true; }
            if (size.equals("all")) for (String z : sizes().keySet()) t.getInventory().addItem(rodItem(z));
            else t.getInventory().addItem(rodItem(size));
            s.sendMessage("§bGave Worker Null Rod (" + size + ") to " + t.getName() + ".");
            return true;
        }
        if (sub.equals("test") && s.hasPermission("orbitalwolves.nullrod")) { // check that schematic files read correctly
            Map<String, File> all = files();
            s.sendMessage("[workers] " + all.size() + " schematic file(s) found in " + folders().size() + " folder(s)");
            for (File f : all.values()) {
                try {
                    long t = System.currentTimeMillis();
                    Schematics.Raw raw = Schematics.load(f);
                    Schematics.Plan pl = Schematics.place(raw, f.getName(), StructureRotation.NONE, Mirror.NONE, null);
                    int solid = 0;
                    for (int i = 0; i < pl.n; i++) if (!pl.pal.get(pl.p[i]).getMaterial().isAir()) solid++;
                    s.sendMessage("[workers] OK " + f.getName() + ": " + raw.regions.size() + " region(s), "
                            + (pl.maxX - pl.minX + 1) + "x" + (pl.maxY - pl.minY + 1) + "x" + (pl.maxZ - pl.minZ + 1)
                            + ", " + solid + " blocks, " + pl.pal.size() + " block types, " + (System.currentTimeMillis() - t) + " ms");
                } catch (Exception ex) { s.sendMessage("[workers] FAIL " + f.getName() + ": " + ex); }
            }
            for (String t : new String[]{"STONE_BRICKS:64", "GLASS:32", "OAK_STAIRS:20", "TORCH:16", "IRON_BLOCK:2",
                    "LANTERN:4", "WHITE_WOOL:10", "RED_WOOL:16", "BLUE_WOOL:8", "YELLOW_CONCRETE:20", "SLIME_BLOCK:2",
                    "BOOKSHELF:3", "TNT:2", "RED_BED:1", "PRISMARINE_BRICKS:8", "SEA_LANTERN:2", "GLOWSTONE:4", "CYAN_STAINED_GLASS:16"}) {
                String[] q = t.split(":");
                Map<Material, Integer> raw = new LinkedHashMap<>(), cant = new LinkedHashMap<>();
                Crafter.plan(Material.valueOf(q[0]), Integer.parseInt(q[1]), new HashMap<>(), raw, cant, 0, new HashSet<>(), new int[]{20000});
                s.sendMessage("[workers] plan " + q[1] + " " + q[0].toLowerCase(Locale.ROOT) + " -> gather: " + list(raw) + (cant.isEmpty() ? "" : " | can't: " + list(cant)));
            }
            return true;
        }
        if (!(s instanceof Player p)) { s.sendMessage("Players only."); return true; }
        UUID me = p.getUniqueId();
        int maxR = c().getInt("max-radius", 64);
        switch (sub) {
            case "pos1", "pos2" -> {
                Block tb = p.getTargetBlockExact(100, FluidCollisionMode.NEVER);
                Location l = tb != null ? tb.getLocation() : p.getLocation().getBlock().getLocation();
                (sub.equals("pos1") ? pos1 : pos2).put(me, l);
                p.sendMessage("§b" + sub + " set to " + l.getBlockX() + " " + l.getBlockY() + " " + l.getBlockZ()
                        + (tb != null ? " §7(the block you look at)" : " §7(your feet)"));
                Location o = (sub.equals("pos1") ? pos2 : pos1).get(me);
                if (o != null && o.getWorld().equals(l.getWorld())) {
                    p.sendMessage("§7Area: " + (Math.abs(o.getBlockX() - l.getBlockX()) + 1) + " x " + (Math.abs(o.getBlockZ() - l.getBlockZ()) + 1)
                            + " wide, " + (Math.abs(o.getBlockY() - l.getBlockY()) + 1) + " deep. Now: §b/worker dig§7, §b/worker dig deep§7, §b/worker trench§7 or §b/worker trench deep");
                    outline(p, o, l);
                }
            }
            case "dig", "trench" -> {
                Location l1 = pos1.get(me), l2 = pos2.get(me);
                if (l1 == null || l2 == null) { p.sendMessage("§cFirst mark 2 corners: look at a block, §b/worker pos1§c, then the other corner, §b/worker pos2"); return true; }
                if (!l1.getWorld().equals(l2.getWorld())) { p.sendMessage("§cThe corners are in different worlds."); return true; }
                int max = c().getInt("max-side", 256);
                if (Math.abs(l1.getBlockX() - l2.getBlockX()) >= max || Math.abs(l1.getBlockZ() - l2.getBlockZ()) >= max) {
                    p.sendMessage("§cToo big - each side can be at most " + max + " blocks."); return true;
                }
                boolean deep = a.length > 1 && a[1].equalsIgnoreCase("deep");
                World w = l1.getWorld();
                int top = Math.max(l1.getBlockY(), l2.getBlockY());
                int bottom = deep ? w.getMinHeight() + 1 : Math.min(l1.getBlockY(), l2.getBlockY()); // leave the bedrock floor
                int width = 1;
                if (sub.equals("trench")) for (String x : a) try { width = Math.max(1, Math.min(8, Integer.parseInt(x))); } catch (NumberFormatException ignored) { }
                Kind k = sub.equals("dig") ? Kind.DIG : Kind.TRENCH;
                Job j = new Job(me, k, w, l1.getBlockX(), bottom, l1.getBlockZ(), l2.getBlockX(), top, l2.getBlockZ(), width, null, 0);
                startJob(p, j);
                p.sendMessage("§bWorker Nulls: " + (k == Kind.DIG ? "digging out the whole area" : "digging the edge (" + width + " wide)")
                        + " from Y " + top + " down to Y " + bottom + (deep ? " (bedrock)" : "") + ". §7" + j.total + " blocks max.");
            }
            case "mine" -> {
                int r = -1; // no number = no limit: they keep going outward until /worker stop
                List<String> names = new ArrayList<>();
                for (int i = 1; i < a.length; i++) {
                    try { r = Math.max(4, Integer.parseInt(a[i])); } catch (NumberFormatException ex) {
                        if (!a[i].equalsIgnoreCase("far") && !a[i].equalsIgnoreCase("nolimit")) names.add(a[i]);
                    }
                }
                Set<Material> want = EnumSet.noneOf(Material.class);
                for (String n : names) {
                    Material m = Material.matchMaterial(n);
                    if (m != null && m.isBlock()) { want.add(m); continue; }
                    String u = n.toUpperCase(Locale.ROOT);
                    for (Material x : Material.values()) if (x.isBlock() && !x.isLegacy() && x.name().endsWith("_ORE") && x.name().contains(u)) want.add(x);
                    if (u.contains("DEBRIS") || u.contains("NETHERITE")) want.add(Material.ANCIENT_DEBRIS);
                }
                if (names.isEmpty()) {
                    for (Material x : Material.values()) if (x.isBlock() && !x.isLegacy() && x.name().endsWith("_ORE")) want.add(x);
                    want.add(Material.ANCIENT_DEBRIS);
                }
                if (want.isEmpty()) { p.sendMessage("§cDon't know that block. Example: §b/worker mine 32 diamond"); return true; }
                Location l = p.getLocation();
                World w = l.getWorld();
                int box = r < 0 ? (int) Math.min(29_000_000, w.getWorldBorder().getSize() / 2 + 64) : r;
                int bx = r < 0 ? (int) w.getWorldBorder().getCenter().getX() : l.getBlockX(), bz = r < 0 ? (int) w.getWorldBorder().getCenter().getZ() : l.getBlockZ();
                Job j = new Job(me, Kind.MINE, w, bx - box, w.getMinHeight() + 1, bz - box, bx + box, w.getMaxHeight() - 1, bz + box, 1, l, Math.max(r, 0));
                j.want.addAll(want);
                j.spiral = true;
                j.c0x = l.getBlockX() >> 4; j.c0z = l.getBlockZ() >> 4;
                j.maxRing = r < 0 ? -1 : (r + 15) / 16;
                startJob(p, j);
                p.sendMessage("§bWorker Nulls: mining " + (names.isEmpty() ? "all ores" : String.join(", ", names)) + ", whole veins, closest first, "
                        + (r < 0 ? "§fwith no limit§b - they keep going further out until §f/worker stop§b." : "within " + r + " blocks of you."));
            }
            case "chop", "farm", "collect" -> {
                int r = sub.equals("collect") ? 16 : c().getInt("default-radius", 24);
                if (a.length > 1) try { r = Math.max(2, Math.min(maxR, Integer.parseInt(a[1]))); } catch (NumberFormatException ignored) { }
                Location l = p.getLocation();
                World w = l.getWorld();
                Kind k = Kind.valueOf(sub.toUpperCase(Locale.ROOT));
                int down = k == Kind.CHOP ? 12 : 8, up = k == Kind.CHOP ? 48 : 8;
                Job j = new Job(me, k, w, l.getBlockX() - r, Math.max(w.getMinHeight(), l.getBlockY() - down), l.getBlockZ() - r,
                        l.getBlockX() + r, Math.min(w.getMaxHeight() - 1, l.getBlockY() + up), l.getBlockZ() + r, 1, l, r);
                startJob(p, j);
                p.sendMessage("§bWorker Nulls: " + switch (k) {
                    case CHOP -> "chopping every tree within " + r + " blocks (and planting saplings back). Log houses are safe.";
                    case FARM -> "harvesting ripe crops within " + r + " blocks and replanting - they keep doing it until §b/worker stop§b.";
                    default -> "picking up every dropped item within " + r + " blocks - until §b/worker stop§b.";
                });
            }
            case "build" -> buildCmd(p, a);
            case "pause", "resume" -> {
                Job j = jobs.get(me);
                if (j == null) { p.sendMessage("§7They have no job right now."); return true; }
                boolean pause = sub.equals("pause");
                j.pausedByOwner = pause;
                j.paused = pause;
                stateDirty = true;
                p.sendMessage(pause ? "§bPaused. The Worker Nulls follow you; the job waits. §f/worker resume §bto go on." : "§bBack to work!");
            }
            case "summon", "call" -> {
                if (!p.hasPermission("orbitalwolves.nullrod")) { p.sendMessage("§cOnly the owner can do that. Use a Worker Null Rod."); return true; }
                int n;
                try { n = Integer.parseInt(a[1]); } catch (Exception ex) { p.sendMessage("§cUse: §b/worker summon <number>"); return true; }
                int cap = c().getInt("max-alive", 0);
                if (cap > 0) n = Math.min(n, Math.max(0, cap - rod.workersOf(me).size()));
                n = Math.min(n, c().getInt("summon-max", 200));
                if (n <= 0) { p.sendMessage("§cYou already have the max Worker Nulls."); return true; }
                callWorkers(p, n);
            }
            case "cleanup" -> {
                int n = clearScaffold(me, jobs.get(me));
                p.sendMessage(n > 0 ? "§bTaking away " + n + " cobblestone blocks your Worker Nulls put down." : "§7No leftover cobblestone to take away.");
            }
            case "dismiss" -> {
                List<NullRod.Pair> mine = new ArrayList<>(rod.workersOf(me));
                if (mine.isEmpty()) { p.sendMessage("§7You have no Worker Nulls."); return true; }
                String arg = a.length > 1 ? a[1].toLowerCase(Locale.ROOT) : "half";
                int n;
                if (arg.equals("all")) n = mine.size();
                else if (arg.equals("half")) n = mine.size() / 2;
                else try { n = Math.max(0, Math.min(mine.size(), Integer.parseInt(arg))); }
                catch (NumberFormatException ex) { p.sendMessage("§cUse: §b/worker dismiss <number|half|all>"); return true; }
                // the ones with nothing in their hands go first, then the farthest from you
                Location at = p.getLocation();
                mine.sort(java.util.Comparator.<NullRod.Pair>comparingInt(x -> { WS st = ws.get(x); return st != null && (st.entry >= 0 || st.target != null) ? 1 : 0; })
                        .thenComparingDouble(x -> x.body.getWorld().equals(at.getWorld()) ? -x.body.getLocation().distanceSquared(at) : -1e18));
                for (int i = 0; i < n; i++) rod.removePair(mine.get(i)); // a block they were busy with goes back on the list
                if (n >= mine.size()) stopJob(me, null);
                p.sendMessage("§bSent away §f" + n + "§b Worker Null(s). §f" + (mine.size() - n) + "§b left" + (jobs.containsKey(me) ? " - they keep working." : "."));
            }
            case "stop" -> {
                if (!jobs.containsKey(me)) { p.sendMessage("§7They have no job. They follow you."); return true; }
                stopJob(me, "Stopped. The Worker Nulls follow you now.");
            }
            case "chest" -> {
                Block tb = p.getTargetBlockExact(8, FluidCollisionMode.NEVER);
                if (tb == null || !(tb.getState(false) instanceof Container)) { p.sendMessage("§cLook at a chest, barrel or shulker box (close to it)."); return true; }
                List<String> list = new ArrayList<>(c().getStringList("chests." + me));
                String id = str(tb);
                if (list.remove(id)) p.sendMessage("§7Unlinked that chest. (" + list.size() + " linked)");
                else { list.add(id); p.sendMessage("§bLinked! Worker Nulls will put their loot here. (" + list.size() + " linked)"); }
                c().set("chests." + me, list);
                plugin.saveConfig();
            }
            case "trash" -> {
                if (a.length < 2) { p.sendMessage("§7Thrown away (never stored): §f" + c().getStringList("trash") + "§7. Toggle with §b/worker trash cobblestone"); return true; }
                Material m = Material.matchMaterial(a[1]);
                if (m == null) { p.sendMessage("§cUnknown item."); return true; }
                List<String> list = new ArrayList<>(c().getStringList("trash"));
                if (list.remove(m.name())) p.sendMessage("§b" + m.name().toLowerCase(Locale.ROOT) + " §7will be kept again.");
                else { list.add(m.name()); p.sendMessage("§b" + m.name().toLowerCase(Locale.ROOT) + " §7will be thrown away from now on."); }
                c().set("trash", list);
                plugin.saveConfig();
            }
            case "status" -> {
                p.sendMessage("§bWorker Nulls: §f" + rod.workersOf(me).size() + " §7(" + (c().getInt("max-alive", 0) <= 0 ? "no limit" : "max " + c().getInt("max-alive", 0)) + ")");
                Job j = jobs.get(me);
                p.sendMessage(j == null ? Component.text("No job - following you.", NamedTextColor.GRAY) : statusLine(j));
                List<Block> ch = chests(me);
                p.sendMessage("§7Linked chests: §f" + ch.size() + (ch.isEmpty() ? "" : " §7(" + str(ch.get(0)) + (ch.size() > 1 ? ", ..." : "") + ")"));
            }
            default -> help(p);
        }
        return true;
    }

    private void help(CommandSender s) {
        s.sendMessage("§b§lWorker Nulls §7- call them with a Worker Null Rod");
        s.sendMessage("§b/worker pos1 §7/ §bpos2 §7- mark 2 corners (the block you look at)");
        s.sendMessage("§b/worker dig [deep] §7- dig out the area (deep = to bedrock)");
        s.sendMessage("§b/worker trench [deep] [width] §7- dig only the edge of the area");
        s.sendMessage("§b/worker mine [radius] [ore...] §7- mine ores, closest first; no radius = no limit. e.g. §b/worker mine quartz");
        s.sendMessage("§b/worker chop [radius] §7- chop trees and replant");
        s.sendMessage("§b/worker farm [radius] §7- harvest + replant crops, forever");
        s.sendMessage("§b/worker collect [radius] §7- pick up dropped items, forever");
        s.sendMessage("§b/worker build litematica §7- build your Litematica ghost, exactly where it is");
        if (s.hasPermission("orbitalwolves.nullrod")) s.sendMessage("§b/worker build free [on|off] §7- builders make missing blocks out of nothing");
        s.sendMessage("§b/worker build <file> §7- build a .litematic/.schem/.nbt in front of you (§b/worker build list§7)");
        s.sendMessage("§b/worker chest §7- link/unlink the chest you look at (loot goes there)");
        s.sendMessage("§b/worker trash <item> §7- throw that item away instead of storing it");
        s.sendMessage("§b/worker dismiss <number|half|all> §7- send some Worker Nulls away");
        s.sendMessage("§b/worker pause §7| §b/worker resume §7- stop the job for a while, then go on");
        s.sendMessage("§b/worker cleanup §7- take away the cobblestone they put down to reach spots");
        if (s.hasPermission("orbitalwolves.nullrod")) s.sendMessage("§b/worker build copy §7- copy the building between §b/worker pos1§7 and §b/worker pos2§7, then build it again where you look");
        if (s.hasPermission("orbitalwolves.nullrod")) s.sendMessage("§b/worker summon <number> §7- call that many Worker Nulls where you look");
        s.sendMessage("§b/worker stop §7| §b/worker status");
        if (s.hasPermission("orbitalwolves.nullrod")) s.sendMessage("§b/worker rod [small|medium|large|mega|all] [player] §7- give the rod");
    }

    private void outline(Player p, Location a, Location b) {
        int x1 = Math.min(a.getBlockX(), b.getBlockX()), x2 = Math.max(a.getBlockX(), b.getBlockX()) + 1;
        int z1 = Math.min(a.getBlockZ(), b.getBlockZ()), z2 = Math.max(a.getBlockZ(), b.getBlockZ()) + 1;
        double y = Math.max(a.getBlockY(), b.getBlockY()) + 1.1;
        double step = Math.max(0.5, (x2 - x1 + z2 - z1) / 200.0);
        for (int t = 0; t < 6; t++) Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline()) return;
            for (double x = x1; x <= x2; x += step) { dust(p, x, y, z1); dust(p, x, y, z2); }
            for (double z = z1; z <= z2; z += step) { dust(p, x1, y, z); dust(p, x2, y, z); }
        }, t * 20L);
    }

    private static void dust(Player p, double x, double y, double z) {
        p.spawnParticle(Particle.END_ROD, x, y, z, 1, 0, 0, 0, 0);
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) out.addAll(SUBS);
        else if (a.length == 2) switch (a[0].toLowerCase(Locale.ROOT)) {
            case "dig", "trench" -> out.add("deep");
            case "mine" -> out.addAll(List.of("24", "32", "48", "diamond", "iron", "gold", "coal", "emerald", "netherite", "copper", "redstone", "lapis", "quartz"));
            case "chop", "farm", "collect" -> out.addAll(List.of("8", "16", "24", "32", "48"));
            case "dismiss" -> out.addAll(List.of("half", "all", "10", "25", "50"));
            case "summon", "call" -> out.addAll(List.of("10", "25", "50", "100"));
            case "rod" -> { out.addAll(sizes().keySet()); out.add("all"); }
            case "build" -> {
                out.addAll(List.of("litematica", "list", "confirm", "rotate", "move", "materials", "cancel", "free", "copy"));
                for (File f : files().values()) { String n = f.getName(); out.add(n.substring(0, n.lastIndexOf('.'))); }
            }
            case "trash" -> out.addAll(List.of("cobblestone", "cobbled_deepslate", "dirt", "gravel", "netherrack", "tuff", "diorite", "andesite", "granite"));
            default -> { }
        }
        else if (a.length == 3 && a[0].equalsIgnoreCase("rod")) for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
        String last = a[a.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(x -> !x.toLowerCase(Locale.ROOT).startsWith(last));
        return out;
    }
}
