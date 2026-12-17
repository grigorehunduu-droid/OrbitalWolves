package winter.orbitalwolves;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Bat;
import org.bukkit.entity.Chicken;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Snowball;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

/** The owner's secret weapons. Every one is right-click, except the Yeet Stick (hit with it). */
final class SecretWeapons implements Listener, CommandExecutor, TabCompleter {

    private record Kind(String id, Material mat, String name, NamedTextColor color, String... lore) { }

    private static final Map<String, Kind> KINDS = new LinkedHashMap<>();
    private static void kind(String id, Material m, String n, NamedTextColor c, String... lore) { KINDS.put(id, new Kind(id, m, n, c, lore)); }
    static {
        kind("blackhole", Material.ECHO_SHARD, "Black Hole Rod", NamedTextColor.DARK_PURPLE,
                "Right-click: open a black hole where you look.", "Pulls everything in for 10s, then explodes.");
        kind("freeze", Material.PRISMARINE_SHARD, "Freeze Ray", NamedTextColor.AQUA,
                "Right-click who you look at:", "frozen in ice for 5s. Can't move or hit.");
        kind("mirror", Material.AMETHYST_SHARD, "Mirror Rod", NamedTextColor.LIGHT_PURPLE,
                "Right-click who you look at:", "their own copy (skin + gear) hunts them.");
        kind("storm", Material.BLAZE_ROD, "Storm Rod", NamedTextColor.YELLOW,
                "Right-click: lightning keeps hitting", "where you look for 10s.");
        kind("trapdoor", Material.FLINT, "Trapdoor Rod", NamedTextColor.DARK_GRAY,
                "Right-click who you look at:", "the ground opens down to the void, then closes.");
        kind("chicken", Material.FEATHER, "Chicken Curse", NamedTextColor.WHITE,
                "Right-click who you look at:", "they become a chicken for 30s.");
        kind("ghost", Material.PHANTOM_MEMBRANE, "Ghost Cloak", NamedTextColor.GRAY,
                "Right-click: fully invisible + silent", "until you hit someone. Right-click again to show.");
        kind("yeet", Material.STICK, "Yeet Stick", NamedTextColor.GOLD,
                "Hit someone: they fly 100 blocks up.");
        kind("magnet", Material.COMPASS, "Item Magnet", NamedTextColor.RED,
                "Right-click: pulls every dropped item", "within 50 blocks into your inventory.");
        kind("homing", Material.FIRE_CHARGE, "Homing Swarm", NamedTextColor.GOLD,
                "Right-click: 20 arrows that chase", "the enemy you look at (or the closest one).");
        kind("batbomb", Material.SNOWBALL, "Null Swarm Bomb", NamedTextColor.DARK_PURPLE,
                "Right-click: throw it. Bursts into bats", "and every bat becomes a Null when it lands.");
        kind("swap", Material.POPPED_CHORUS_FRUIT, "Swap Rod", NamedTextColor.DARK_AQUA,
                "Right-click who you look at:", "you instantly swap places.");
        kind("spy", Material.SPYGLASS, "Spy Glass", NamedTextColor.DARK_GRAY,
                "Right-click a player: you turn invisible", "and silently follow them. Right-click again to stop.");
        kind("weather", Material.HEART_OF_THE_SEA, "Weather Rod", NamedTextColor.BLUE,
                "Right-click: sun -> snow/rain -> storm.", "Sneak + right-click: day / night.");
        kind("timefreeze", Material.CLOCK, "Time Freeze", NamedTextColor.GOLD,
                "Right-click: everything within 20 blocks", "stops for 5s - except you and your Nulls.");    }

    private final OrbitalWolves plugin;
    private final NullRod nulls;
    private final NamespacedKey key, projKey;
    private final Map<String, Long> cooldowns = new HashMap<>();

    // state that must be undone
    private final Map<UUID, Frozen> frozen = new HashMap<>();
    private final Map<UUID, Curse> cursed = new HashMap<>();
    private final Set<UUID> ghosts = new HashSet<>();
    private final List<List<BlockState>> holes = new ArrayList<>();
    private final Set<UUID> tempEntities = new HashSet<>();

    private record Frozen(Location at, List<BlockState> ice, long until) { }
    private record Curse(Chicken chicken, double oldScale, long until) { }

    SecretWeapons(OrbitalWolves plugin, NullRod nulls) {
        this.plugin = plugin;
        this.nulls = nulls;
        this.key = new NamespacedKey(plugin, "secret_weapon");
        this.projKey = new NamespacedKey(plugin, "secret_projectile");
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    private ConfigurationSection cfg() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("weapons");
        return c != null ? c : plugin.getConfig().createSection("weapons");
    }

    // ================================================================ items

    ItemStack item(Kind k) {
        ItemStack it = new ItemStack(k.mat());
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text(k.name(), k.color(), TextDecoration.BOLD).decoration(TextDecoration.ITALIC, false));
        List<Component> lore = new ArrayList<>();
        for (String l : k.lore()) lore.add(Component.text(l, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        m.lore(lore);
        m.setEnchantmentGlintOverride(true);
        m.setMaxStackSize(1);
        m.getPersistentDataContainer().set(key, PersistentDataType.STRING, k.id());
        it.setItemMeta(m);
        return it;
    }

    private String weaponOf(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        return it.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING);
    }

    private boolean ready(Player p, String id) {
        String k = p.getUniqueId() + ":" + id;
        long now = System.currentTimeMillis(), until = cooldowns.getOrDefault(k, 0L);
        if (now < until) {
            p.sendActionBar(Component.text("Recharging: " + ((until - now) / 1000 + 1) + "s", NamedTextColor.RED));
            return false;
        }
        cooldowns.put(k, now + (long) (cfg().getDouble("cooldowns." + id, 5) * 1000));
        return true;
    }

    // ================================================================ aiming

    private Location aimBlock(Player p, int range) {
        Block b = p.getTargetBlockExact(range, FluidCollisionMode.NEVER);
        return b == null ? null : b.getLocation().add(0.5, 1, 0.5);
    }

    private LivingEntity aimEntity(Player p, int range) {
        RayTraceResult r = p.getWorld().rayTrace(p.getEyeLocation(), p.getEyeLocation().getDirection(), range,
                FluidCollisionMode.NEVER, true, 0.8,
                e -> e instanceof LivingEntity && !e.equals(p) && !nulls.isFriendly(p.getUniqueId(), e)
                        && !(e instanceof Player pl && pl.getGameMode() == GameMode.SPECTATOR));
        return r != null && r.getHitEntity() instanceof LivingEntity le ? le : null;
    }

    private void beam(Location from, Location to, Particle part) {
        Vector d = to.toVector().subtract(from.toVector());
        double len = d.length();
        if (len < 0.1) return;
        d.normalize();
        for (double t = 0; t < len; t += 0.6)
            from.getWorld().spawnParticle(part, from.clone().add(d.clone().multiply(t)), 1, 0, 0, 0, 0);
    }

    private boolean enemy(Player owner, Entity e) {
        if (!(e instanceof LivingEntity) || nulls.isFriendly(owner.getUniqueId(), e)) return false;
        if (e instanceof Player pl) return pl.getGameMode() != GameMode.CREATIVE && pl.getGameMode() != GameMode.SPECTATOR;
        return e instanceof Enemy;
    }

    // ================================================================ use

    @EventHandler(priority = EventPriority.HIGH)
    public void onUse(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        String id = weaponOf(p.getInventory().getItemInMainHand());
        if (id == null) return;
        e.setCancelled(true);
        e.setUseItemInHand(Event.Result.DENY);
        e.setUseInteractedBlock(Event.Result.DENY);
        if (id.equals("yeet")) return;
        if (id.equals("ghost")) { toggleGhost(p); return; }
        if (id.equals("spy")) { spy(p); return; }
        if (id.equals("weather")) { if (ready(p, id)) weather(p); return; }
        if (id.equals("timefreeze")) { if (ready(p, id)) timeFreeze(p); return; }
        switch (id) {
            case "blackhole" -> { Location l = aimBlock(p, 300); if (l == null) { miss(p); return; } if (ready(p, id)) blackHole(p, l); }
            case "storm" -> { Location l = aimBlock(p, 300); if (l == null) { miss(p); return; } if (ready(p, id)) storm(p, l); }
            case "magnet" -> { if (ready(p, id)) magnet(p); }
            case "homing" -> { if (ready(p, id)) homing(p); }
            case "batbomb" -> { if (ready(p, id)) batBomb(p); }
            default -> {
                LivingEntity t = aimEntity(p, 100);
                if (t == null) { miss(p); return; }
                if (!ready(p, id)) return;
                beam(p.getEyeLocation(), t.getLocation().add(0, 1, 0), Particle.ENCHANTED_HIT);
                switch (id) {
                    case "freeze" -> freeze(p, t);
                    case "mirror" -> mirror(p, t);
                    case "trapdoor" -> trapdoor(p, t);
                    case "chicken" -> { if (t instanceof Player tp) chicken(tp); else p.sendActionBar(Component.text("Only works on players.", NamedTextColor.RED)); }
                    case "swap" -> swap(p, t);
                    default -> { }
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onUseEntity(PlayerInteractEntityEvent e) {
        if (e.getHand() == EquipmentSlot.HAND && weaponOf(e.getPlayer().getInventory().getItemInMainHand()) != null) e.setCancelled(true);
    }

    private void miss(Player p) { p.sendActionBar(Component.text("Nothing there to aim at.", NamedTextColor.RED)); }

    /**
     * The Supreme Commander fires a secret weapon (on behalf of his owner) from `user` at `t`.
     * Returns false if that weapon doesn't work here.
     */
    boolean npcUse(String id, Player owner, LivingEntity user, LivingEntity t) {
        switch (id) {
            case "blackhole" -> blackHole(owner, t.getLocation());
            case "storm" -> storm(owner, t.getLocation());
            case "freeze" -> freeze(owner, t);
            case "mirror" -> mirror(owner, t);
            case "trapdoor" -> trapdoor(owner, t);
            case "chicken" -> { if (!(t instanceof Player tp) || cursed.containsKey(tp.getUniqueId())) return false; chicken(tp); }
            case "yeet" -> yeet(t);
            case "batbomb" -> {
                Vector dir = t.getLocation().add(0, 1, 0).toVector().subtract(user.getEyeLocation().toVector());
                if (dir.lengthSquared() < 0.01) return false;
                Snowball s = user.launchProjectile(Snowball.class, dir.normalize().multiply(2.0));
                s.setItem(new ItemStack(Material.ECHO_SHARD));
                s.getPersistentDataContainer().set(projKey, PersistentDataType.STRING, "batbomb:" + owner.getUniqueId());
                user.getWorld().playSound(user.getLocation(), Sound.ENTITY_SNOWBALL_THROW, 1f, 0.5f);
                return true;
            }
            default -> { return false; }
        }
        beam(user.getEyeLocation(), t.getLocation().add(0, 1, 0), Particle.ENCHANTED_HIT);
        return true;
    }

    // ================================================================ 1. black hole

    private void blackHole(Player owner, Location c) {
        World w = c.getWorld();
        int secs = cfg().getInt("blackhole.seconds", 10);
        double radius = cfg().getDouble("blackhole.radius", 16), pull = cfg().getDouble("blackhole.pull", 0.35);
        float boom = (float) cfg().getDouble("blackhole.explosion-power", 6);
        Location center = c.clone().add(0, 2, 0);
        w.playSound(center, Sound.BLOCK_PORTAL_TRIGGER, 3f, 0.5f);
        final int[] t = {0};
        Bukkit.getScheduler().runTaskTimer(plugin, task -> {
            if (++t[0] > secs * 20) {
                task.cancel();
                w.createExplosion(center, boom, false, true, owner);
                w.spawnParticle(Particle.SONIC_BOOM, center, 10, 2, 2, 2, 0);
                return;
            }
            w.spawnParticle(Particle.SQUID_INK, center, 25, 0.6, 0.6, 0.6, 0.02);
            w.spawnParticle(Particle.REVERSE_PORTAL, center, 40, radius / 3, radius / 3, radius / 3, 0.2);
            if (t[0] % 20 == 0) w.playSound(center, Sound.ENTITY_WARDEN_HEARTBEAT, 3f, 0.5f);
            for (Entity e : w.getNearbyEntities(center, radius, radius, radius)) {
                if (e.equals(owner) || nulls.isFriendly(owner.getUniqueId(), e)) continue;
                if (e instanceof Player pl && (pl.getGameMode() == GameMode.CREATIVE || pl.getGameMode() == GameMode.SPECTATOR)) continue;
                if (!(e instanceof LivingEntity || e instanceof Item || e instanceof Projectile)) continue;
                Vector to = center.toVector().subtract(e.getLocation().toVector());
                double d = to.length();
                if (d < 0.5) continue;
                e.setVelocity(e.getVelocity().multiply(0.6).add(to.normalize().multiply(pull * Math.min(2, 8 / Math.max(d, 1)))));
                if (d < 2.5 && t[0] % 10 == 0 && e instanceof LivingEntity le) le.damage(4, owner);
            }
        }, 1L, 1L);
    }

    // ================================================================ 2. freeze

    private void freeze(Player owner, LivingEntity t) {
        if (frozen.containsKey(t.getUniqueId())) return;
        int secs = cfg().getInt("freeze.seconds", 5);
        Location at = t.getLocation();
        List<BlockState> ice = new ArrayList<>();
        Block feet = at.getBlock();
        for (int dy = -1; dy <= 2; dy++)
            for (int dx = -1; dx <= 1; dx++)
                for (int dz = -1; dz <= 1; dz++) {
                    boolean inside = dx == 0 && dz == 0 && (dy == 0 || dy == 1);
                    if (inside) continue;
                    Block b = feet.getRelative(dx, dy, dz);
                    if (!b.getType().isAir()) continue;
                    ice.add(b.getState());
                    b.setType(Material.ICE, false);
                }
        t.setFreezeTicks(Math.max(t.getFreezeTicks(), 140 + secs * 20));
        t.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, secs * 20, 255, false, false));
        t.addPotionEffect(new PotionEffect(PotionEffectType.MINING_FATIGUE, secs * 20, 255, false, false));
        frozen.put(t.getUniqueId(), new Frozen(at, ice, System.currentTimeMillis() + secs * 1000L));
        t.getWorld().playSound(at, Sound.BLOCK_GLASS_PLACE, 2f, 0.6f);
        t.getWorld().spawnParticle(Particle.SNOWFLAKE, at.clone().add(0, 1, 0), 80, 0.6, 1, 0.6, 0.05);
    }

    private void unfreeze(UUID id) {
        Frozen f = frozen.remove(id);
        if (f == null) return;
        for (BlockState s : f.ice()) if (s.getBlock().getType() == Material.ICE) s.update(true, false);
        f.at().getWorld().playSound(f.at(), Sound.BLOCK_GLASS_BREAK, 2f, 0.8f);
    }

    // ================================================================ 3. mirror

    private void mirror(Player owner, LivingEntity t) {
        Location l = t.getLocation().add(t.getLocation().getDirection().setY(0).normalize().multiply(2));
        if (!l.getBlock().isPassable()) l = t.getLocation();
        nulls.mirror(owner, t, l, cfg().getInt("mirror.seconds", 60), cfg().getDouble("mirror.damage", 12));
        t.getWorld().playSound(l, Sound.ENTITY_ILLUSIONER_MIRROR_MOVE, 2f, 0.8f);
        t.getWorld().spawnParticle(Particle.WITCH, l.clone().add(0, 1, 0), 60, 0.3, 0.9, 0.3, 0.1);
    }

    // ================================================================ 4. storm

    private void storm(Player owner, Location c) {
        World w = c.getWorld();
        int secs = cfg().getInt("storm.seconds", 10);
        double spread = cfg().getDouble("storm.radius", 6);
        int every = Math.max(1, cfg().getInt("storm.ticks-between-strikes", 8));
        final int[] t = {0};
        Bukkit.getScheduler().runTaskTimer(plugin, task -> {
            if ((t[0] += every) > secs * 20) { task.cancel(); return; }
            ThreadLocalRandom r = ThreadLocalRandom.current();
            Location at = c.clone().add(r.nextDouble(-spread, spread), 0, r.nextDouble(-spread, spread));
            at.setY(w.getHighestBlockYAt(at) + 1);
            w.strikeLightning(at);
        }, 0L, every);
    }

    // ================================================================ 5. trapdoor

    private void trapdoor(Player owner, LivingEntity t) {
        Location at = t.getLocation();
        World w = at.getWorld();
        int bx = at.getBlockX(), bz = at.getBlockZ(), top = at.getBlockY() - 1;
        List<BlockState> saved = new ArrayList<>();
        for (int y = top; y >= w.getMinHeight(); y--)
            for (int dx = -1; dx <= 1; dx++)
                for (int dz = -1; dz <= 1; dz++) {
                    Block b = w.getBlockAt(bx + dx, y, bz + dz);
                    if (b.getType().isAir()) continue;
                    saved.add(b.getState());
                    b.setType(Material.AIR, false);
                }
        holes.add(saved);
        w.playSound(at, Sound.BLOCK_RESPAWN_ANCHOR_DEPLETE, 2f, 0.5f);
        w.spawnParticle(Particle.LARGE_SMOKE, at, 60, 1, 0.3, 1, 0.05);
        Bukkit.getScheduler().runTaskLater(plugin, () -> closeHole(saved), cfg().getInt("trapdoor.close-after-seconds", 8) * 20L);
    }

    private void closeHole(List<BlockState> saved) {
        if (!holes.remove(saved)) return;
        for (int i = saved.size() - 1; i >= 0; i--) saved.get(i).update(true, false);
    }

    // ================================================================ 6. chicken

    private void chicken(Player t) {
        if (cursed.containsKey(t.getUniqueId())) return;
        int secs = cfg().getInt("chicken.seconds", 30);
        AttributeInstance scale = t.getAttribute(Attribute.SCALE);
        double old = scale != null ? scale.getBaseValue() : 1.0;
        if (scale != null) scale.setBaseValue(0.4);
        Chicken c = t.getWorld().spawn(t.getLocation(), Chicken.class, ch -> {
            ch.setAI(false);
            ch.setPersistent(false);
            ch.customName(Component.text(t.getName()));
            ch.setCustomNameVisible(true);
        });
        tempEntities.add(c.getUniqueId());
        for (Player o : Bukkit.getOnlinePlayers()) if (!o.equals(t)) o.hidePlayer(plugin, t);
        t.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, secs * 20, 1, false, false));
        t.addPotionEffect(new PotionEffect(PotionEffectType.WEAKNESS, secs * 20, 255, false, false));
        cursed.put(t.getUniqueId(), new Curse(c, old, System.currentTimeMillis() + secs * 1000L));
        t.getWorld().playSound(t.getLocation(), Sound.ENTITY_CHICKEN_HURT, 2f, 0.8f);
        t.getWorld().spawnParticle(Particle.CLOUD, t.getLocation().add(0, 0.5, 0), 40, 0.4, 0.4, 0.4, 0.05);
        t.sendActionBar(Component.text("You are a chicken!", NamedTextColor.YELLOW));
    }

    private void uncurse(UUID id) {
        Curse c = cursed.remove(id);
        if (c == null) return;
        tempEntities.remove(c.chicken().getUniqueId());
        if (c.chicken().isValid()) c.chicken().remove();
        Player t = Bukkit.getPlayer(id);
        if (t == null) return;
        AttributeInstance scale = t.getAttribute(Attribute.SCALE);
        if (scale != null) scale.setBaseValue(c.oldScale());
        t.removePotionEffect(PotionEffectType.SLOWNESS);
        t.removePotionEffect(PotionEffectType.WEAKNESS);
        if (!ghosts.contains(id)) for (Player o : Bukkit.getOnlinePlayers()) o.showPlayer(plugin, t);
        t.getWorld().spawnParticle(Particle.CLOUD, t.getLocation().add(0, 1, 0), 30, 0.4, 0.6, 0.4, 0.05);
    }

    private Curse curseOf(Entity chicken) {
        for (Curse c : cursed.values()) if (c.chicken().equals(chicken)) return c;
        return null;
    }

    // ================================================================ 7. ghost

    private void toggleGhost(Player p) {
        if (ghosts.contains(p.getUniqueId())) { unghost(p); return; }
        ghosts.add(p.getUniqueId());
        for (Player o : Bukkit.getOnlinePlayers()) if (!o.equals(p)) o.hidePlayer(plugin, p);
        p.setSilent(true);
        p.addPotionEffect(new PotionEffect(PotionEffectType.INVISIBILITY, PotionEffect.INFINITE_DURATION, 0, false, false));
        p.sendActionBar(Component.text("Ghost Cloak ON: nobody can see you.", NamedTextColor.GRAY));
        p.getWorld().spawnParticle(Particle.LARGE_SMOKE, p.getLocation().add(0, 1, 0), 30, 0.3, 0.6, 0.3, 0.02);
    }

    private void unghost(Player p) {
        if (!ghosts.remove(p.getUniqueId())) return;
        p.setSilent(false);
        p.removePotionEffect(PotionEffectType.INVISIBILITY);
        if (!cursed.containsKey(p.getUniqueId())) for (Player o : Bukkit.getOnlinePlayers()) o.showPlayer(plugin, p);
        p.sendActionBar(Component.text("Ghost Cloak OFF: you are visible.", NamedTextColor.GRAY));
    }

    @EventHandler(ignoreCancelled = true)
    public void onTarget(EntityTargetLivingEntityEvent e) {
        if (e.getTarget() != null && ghosts.contains(e.getTarget().getUniqueId())) e.setCancelled(true);
    }

    // ================================================================ 8. yeet

    private void yeet(LivingEntity t) {
        int boostTicks = cfg().getInt("yeet.boost-ticks", 10);
        double v = cfg().getDouble("yeet.speed", 4.0);
        t.getWorld().playSound(t.getLocation(), Sound.ENTITY_PLAYER_ATTACK_KNOCKBACK, 2f, 0.5f);
        final int[] n = {0};
        Bukkit.getScheduler().runTaskTimer(plugin, task -> {
            if (++n[0] > boostTicks || !t.isValid()) { task.cancel(); return; }
            t.setVelocity(new Vector(0, v, 0));
            t.getWorld().spawnParticle(Particle.CLOUD, t.getLocation(), 6, 0.2, 0.2, 0.2, 0.02);
        }, 1L, 1L);
    }

    // ================================================================ 9. magnet

    private void magnet(Player p) {
        double r = cfg().getDouble("magnet.radius", 50);
        int got = 0;
        for (Entity e : p.getWorld().getNearbyEntities(p.getLocation(), r, r, r)) {
            if (!(e instanceof Item item) || !item.isValid()) continue;
            beam(item.getLocation(), p.getLocation().add(0, 1, 0), Particle.END_ROD);
            ItemStack stack = item.getItemStack();
            Map<Integer, ItemStack> left = p.getInventory().addItem(stack.clone());
            int leftover = left.values().stream().mapToInt(ItemStack::getAmount).sum();
            got += stack.getAmount() - leftover;
            if (leftover == 0) item.remove();
            else { stack.setAmount(leftover); item.setItemStack(stack); item.teleport(p.getLocation()); }
        }
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_ITEM_PICKUP, 1.5f, 0.6f);
        p.sendActionBar(Component.text("Magnet grabbed " + got + " item(s).", NamedTextColor.RED));
    }

    // ================================================================ 10. homing

    private void homing(Player p) {
        int count = cfg().getInt("homing.arrows", 20);
        double dmg = cfg().getDouble("homing.damage", 3.0);
        LivingEntity aimed = aimEntity(p, 100);
        for (int i = 0; i < count; i++) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (!p.isOnline()) return;
                ThreadLocalRandom r = ThreadLocalRandom.current();
                Vector dir = p.getEyeLocation().getDirection().add(new Vector(r.nextDouble(-0.4, 0.4), r.nextDouble(0, 0.4), r.nextDouble(-0.4, 0.4)));
                Arrow a = p.launchProjectile(Arrow.class, dir.normalize().multiply(1.6));
                a.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
                a.setDamage(dmg);
                a.getPersistentDataContainer().set(projKey, PersistentDataType.STRING, "homing");
                p.getWorld().playSound(p.getLocation(), Sound.ENTITY_ARROW_SHOOT, 0.6f, 1.4f);
                final LivingEntity[] tgt = {aimed};
                final int[] age = {0};
                Bukkit.getScheduler().runTaskTimer(plugin, task -> {
                    if (!a.isValid() || a.isInBlock() || ++age[0] > 200) { task.cancel(); if (a.isValid()) a.remove(); return; }
                    if (tgt[0] == null || !tgt[0].isValid() || tgt[0].isDead()) tgt[0] = closestEnemy(p, a.getLocation(), 40);
                    if (tgt[0] == null) return;
                    Vector want = tgt[0].getLocation().add(0, tgt[0].getHeight() * 0.6, 0).toVector().subtract(a.getLocation().toVector());
                    if (want.lengthSquared() < 0.01) return;
                    a.setVelocity(a.getVelocity().multiply(0.6).add(want.normalize().multiply(0.9)).normalize().multiply(1.8));
                    a.getWorld().spawnParticle(Particle.CRIT, a.getLocation(), 1, 0, 0, 0, 0);
                }, 2L, 1L);
            }, i / 2);
        }
    }

    private LivingEntity closestEnemy(Player owner, Location from, double r) {
        LivingEntity best = null;
        double bd = r * r;
        for (Entity e : from.getWorld().getNearbyEntities(from, r, r, r)) {
            if (!enemy(owner, e)) continue;
            double d = e.getLocation().distanceSquared(from);
            if (d < bd) { bd = d; best = (LivingEntity) e; }
        }
        return best;
    }

    // ================================================================ 11. bat bomb

    private void batBomb(Player p) {
        Snowball s = p.launchProjectile(Snowball.class, p.getEyeLocation().getDirection().multiply(2.0));
        s.setItem(new ItemStack(Material.ECHO_SHARD));
        s.getPersistentDataContainer().set(projKey, PersistentDataType.STRING, "batbomb:" + p.getUniqueId());
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_SNOWBALL_THROW, 1f, 0.5f);
    }

    @EventHandler
    public void onProjectileHit(ProjectileHitEvent e) {
        String tag = e.getEntity().getPersistentDataContainer().get(projKey, PersistentDataType.STRING);
        if (tag == null || !tag.startsWith("batbomb:")) return;
        Player owner = Bukkit.getPlayer(UUID.fromString(tag.substring(8)));
        Location at = e.getEntity().getLocation();
        e.getEntity().remove();
        if (owner == null) return;
        World w = at.getWorld();
        w.playSound(at, Sound.ENTITY_GENERIC_EXPLODE, 1.5f, 1.4f);
        w.spawnParticle(Particle.LARGE_SMOKE, at, 60, 1, 1, 1, 0.1);
        int bats = cfg().getInt("batbomb.bats", 50);
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int i = 0; i < bats; i++) {
            Bat bat = w.spawn(at.clone().add(0, 1, 0), Bat.class, b -> {
                b.setPersistent(false);
                b.setVelocity(new Vector(r.nextDouble(-0.6, 0.6), r.nextDouble(0.1, 0.6), r.nextDouble(-0.6, 0.6)));
            });
            tempEntities.add(bat.getUniqueId());
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                tempEntities.remove(bat.getUniqueId());
                if (!bat.isValid()) return;
                Location l = bat.getLocation();
                bat.remove();
                Block b = l.getBlock();
                for (int down = 0; down < 40 && b.isPassable() && b.getY() > w.getMinHeight(); down++) b = b.getRelative(0, -1, 0);
                Location land = b.isPassable() ? l : b.getLocation().add(0.5, 1, 0.5);
                w.spawnParticle(Particle.PORTAL, land.clone().add(0, 1, 0), 30, 0.3, 0.8, 0.3, 0.5);
                if (owner.isOnline()) nulls.summonNullAt(owner, land);
            }, 40L + r.nextInt(40));
        }
    }

    // ================================================================ 12. swap

    private void swap(Player p, LivingEntity t) {
        Location a = p.getLocation(), b = t.getLocation();
        Location toP = b.clone(); toP.setYaw(a.getYaw()); toP.setPitch(a.getPitch());
        Location toT = a.clone(); toT.setYaw(b.getYaw()); toT.setPitch(b.getPitch());
        t.teleport(toT);
        p.teleport(toP);
        for (Location l : new Location[]{a, b}) {
            l.getWorld().spawnParticle(Particle.REVERSE_PORTAL, l.clone().add(0, 1, 0), 50, 0.3, 0.8, 0.3, 0.1);
            l.getWorld().playSound(l, Sound.ENTITY_ENDERMAN_TELEPORT, 1.5f, 1.2f);
        }
    }

    // ================================================================ 13. spy glass

    private final Map<UUID, UUID> spying = new HashMap<>(); // spy -> target
    private int spyTick;

    private void spy(Player p) {
        if (spying.remove(p.getUniqueId()) != null) { unghost(p); p.sendActionBar(Component.text("Stopped spying.", NamedTextColor.GRAY)); return; }
        RayTraceResult r = p.getWorld().rayTrace(p.getEyeLocation(), p.getEyeLocation().getDirection(), 200, FluidCollisionMode.NEVER, true, 1.0,
                e -> e instanceof Player && !e.equals(p));
        Player t = r != null && r.getHitEntity() instanceof Player tp ? tp : null;
        if (t == null) { miss(p); return; }
        if (!ghosts.contains(p.getUniqueId())) toggleGhost(p);
        spying.put(p.getUniqueId(), t.getUniqueId());
        p.teleport(behind(t));
        p.sendMessage(Component.text("Spying on " + t.getName() + ". Nobody sees you. Right-click the Spy Glass again to stop.", NamedTextColor.GRAY));
    }

    private static Location behind(Player t) {
        Location l = t.getLocation();
        Vector back = l.getDirection().setY(0);
        if (back.lengthSquared() < 0.01) back = new Vector(0, 0, 1);
        Location at = l.clone().subtract(back.normalize().multiply(6)).add(0, 2, 0);
        at.setDirection(l.toVector().subtract(at.toVector()));
        return at;
    }

    private void spyTick() {
        if (spying.isEmpty() || ++spyTick % 20 != 0) return;
        for (var en : new ArrayList<>(spying.entrySet())) {
            Player p = Bukkit.getPlayer(en.getKey()), t = Bukkit.getPlayer(en.getValue());
            if (p == null) { spying.remove(en.getKey()); continue; }
            if (t == null) { spying.remove(en.getKey()); unghost(p); p.sendActionBar(Component.text("They left - stopped spying.", NamedTextColor.GRAY)); continue; }
            if (!ghosts.contains(p.getUniqueId())) { spying.remove(en.getKey()); continue; } // ghost ended (you hit someone)
            if (!p.getWorld().equals(t.getWorld()) || p.getLocation().distanceSquared(t.getLocation()) > 24 * 24) p.teleport(behind(t));
            ItemStack h = t.getInventory().getItemInMainHand();
            Location l = t.getLocation();
            p.sendActionBar(Component.text(t.getName() + ": " + l.getBlockX() + " " + l.getBlockY() + " " + l.getBlockZ() + " | hp " + Math.round(t.getHealth())
                    + " | holding " + (h.getType().isAir() ? "nothing" : h.getType().name().toLowerCase().replace('_', ' ')), NamedTextColor.GRAY));
        }
    }

    // ================================================================ 14. weather rod

    private void weather(Player p) {
        World w = p.getWorld();
        if (p.isSneaking()) {
            long time = w.getTime();
            boolean night = time >= 12500 && time < 23500;
            w.setTime(night ? 1000 : 13000);
            p.sendActionBar(Component.text(night ? "Good morning!" : "Good night!", NamedTextColor.BLUE));
            w.playSound(p.getLocation(), Sound.BLOCK_BELL_USE, 1f, night ? 1.4f : 0.6f);
            return;
        }
        String now;
        if (w.isThundering()) { w.setStorm(false); w.setThundering(false); w.setClearWeatherDuration(20 * 60 * 15); now = "Sunny"; }
        else if (w.hasStorm()) { w.setThundering(true); w.setThunderDuration(20 * 60 * 10); now = "Storm"; }
        else { w.setStorm(true); w.setWeatherDuration(20 * 60 * 15); now = "Snow / rain"; }
        p.sendActionBar(Component.text("Weather: " + now, NamedTextColor.BLUE));
        w.spawnParticle(Particle.CLOUD, p.getLocation().add(0, 2.5, 0), 40, 1.2, 0.3, 1.2, 0.02);
        w.playSound(p.getLocation(), Sound.ITEM_TRIDENT_THUNDER, 0.6f, 1.5f);
    }

    // ================================================================ 15. time freeze

    private final Map<UUID, Long> aiOff = new HashMap<>();         // mobs whose AI is stopped -> until
    private final Map<UUID, Long> stoppedShots = new HashMap<>();  // projectiles hanging in the air -> until

    private void timeFreeze(Player p) {
        int secs = cfg().getInt("timefreeze.seconds", 5);
        double r = cfg().getDouble("timefreeze.radius", 20);
        long until = System.currentTimeMillis() + secs * 1000L;
        int n = 0;
        for (Entity e : p.getNearbyEntities(r, r, r)) {
            if (e instanceof Projectile pr) {
                pr.setVelocity(new Vector(0, 0, 0)); pr.setGravity(false); stoppedShots.put(pr.getUniqueId(), until); continue;
            }
            if (!(e instanceof LivingEntity le) || nulls.isFriendly(p.getUniqueId(), e)) continue;
            if (e instanceof Player pl) {
                if (pl.getGameMode() == GameMode.CREATIVE || pl.getGameMode() == GameMode.SPECTATOR || frozen.containsKey(pl.getUniqueId())) continue;
                frozen.put(pl.getUniqueId(), new Frozen(pl.getLocation(), new ArrayList<>(), until));
                pl.sendActionBar(Component.text("Time stopped.", NamedTextColor.GOLD));
            } else if (e instanceof org.bukkit.entity.Mob m && m.hasAI()) {
                m.setAI(false); aiOff.put(m.getUniqueId(), until);
            } else continue;
            le.setVelocity(new Vector(0, 0, 0));
            n++;
        }
        World w = p.getWorld();
        w.playSound(p.getLocation(), Sound.BLOCK_BEACON_DEACTIVATE, 2f, 0.5f);
        for (int i = 0; i < 120; i++) {
            Vector v = Vector.getRandom().subtract(new Vector(0.5, 0.5, 0.5)).normalize().multiply(r * 0.6);
            w.spawnParticle(Particle.END_ROD, p.getLocation().add(0, 1, 0).add(v), 1, 0, 0, 0, 0);
        }
        p.sendActionBar(Component.text("Time stopped for " + secs + "s (" + n + " frozen).", NamedTextColor.GOLD));
    }

    private void timeTick() {
        if (aiOff.isEmpty() && stoppedShots.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (var it = aiOff.entrySet().iterator(); it.hasNext(); ) {
            var en = it.next();
            if (now < en.getValue()) continue;
            if (Bukkit.getEntity(en.getKey()) instanceof org.bukkit.entity.Mob m) m.setAI(true);
            it.remove();
        }
        for (var it = stoppedShots.entrySet().iterator(); it.hasNext(); ) {
            var en = it.next();
            Entity e = Bukkit.getEntity(en.getKey());
            if (e == null) { it.remove(); continue; }
            if (now < en.getValue()) { e.setVelocity(new Vector(0, 0, 0)); continue; }
            e.setGravity(true);
            it.remove();
        }
    }

    // ================================================================ shared events
    private void tick() {
        long now = System.currentTimeMillis();
        spyTick();
        timeTick();
        for (Map.Entry<UUID, Frozen> en : new ArrayList<>(frozen.entrySet())) {
            Entity e = Bukkit.getEntity(en.getKey());
            if (e == null || !e.isValid() || now > en.getValue().until()) { unfreeze(en.getKey()); continue; }
            Location keep = en.getValue().at().clone();
            keep.setYaw(e.getLocation().getYaw()); keep.setPitch(e.getLocation().getPitch());
            if (e.getLocation().distanceSquared(keep) > 0.01) e.teleport(keep);
        }
        for (Map.Entry<UUID, Curse> en : new ArrayList<>(cursed.entrySet())) {
            Player t = Bukkit.getPlayer(en.getKey());
            Curse c = en.getValue();
            if (t == null || !t.isValid() || now > c.until() || !c.chicken().isValid()) { uncurse(en.getKey()); continue; }
            c.chicken().teleport(t.getLocation());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        // Chicken body: hits go to the cursed player.
        Curse c = curseOf(e.getEntity());
        if (c != null) {
            e.setCancelled(true);
            if (e instanceof EntityDamageByEntityEvent by) {
                for (Map.Entry<UUID, Curse> en : cursed.entrySet()) {
                    if (en.getValue() != c) continue;
                    Player t = Bukkit.getPlayer(en.getKey());
                    Entity src = by.getDamager() instanceof Projectile pr && pr.getShooter() instanceof Entity sh ? sh : by.getDamager();
                    if (t != null) { if (src instanceof LivingEntity le) t.damage(e.getDamage(), le); else t.damage(e.getDamage()); }
                }
            }
            return;
        }
        if (!(e instanceof EntityDamageByEntityEvent by)) return;
        Entity src = by.getDamager() instanceof Projectile pr && pr.getShooter() instanceof Entity sh ? sh : by.getDamager();
        // Frozen and chickens can't hit.
        if (frozen.containsKey(src.getUniqueId()) || cursed.containsKey(src.getUniqueId())) { e.setCancelled(true); return; }
        // Ghost: hitting someone shows you again.
        if (src instanceof Player gp && ghosts.contains(gp.getUniqueId())) Bukkit.getScheduler().runTask(plugin, () -> unghost(gp));
        // Yeet Stick melee hit.
        if (by.getDamager() instanceof Player hitter && e.getEntity() instanceof LivingEntity victim
                && "yeet".equals(weaponOf(hitter.getInventory().getItemInMainHand()))) {
            Bukkit.getScheduler().runTask(plugin, () -> yeet(victim));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent e) { if (cursed.containsKey(e.getPlayer().getUniqueId())) e.setCancelled(true); }

    @EventHandler(priority = EventPriority.LOW)
    public void onCursedUse(PlayerInteractEvent e) {
        if (cursed.containsKey(e.getPlayer().getUniqueId()) || frozen.containsKey(e.getPlayer().getUniqueId())) {
            e.setCancelled(true);
            e.setUseItemInHand(Event.Result.DENY);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) { if (cursed.containsKey(e.getPlayer().getUniqueId()) || frozen.containsKey(e.getPlayer().getUniqueId())) e.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) { if (cursed.containsKey(e.getPlayer().getUniqueId()) || frozen.containsKey(e.getPlayer().getUniqueId())) e.setCancelled(true); }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        for (UUID id : ghosts) { Player g = Bukkit.getPlayer(id); if (g != null && !g.equals(p)) p.hidePlayer(plugin, g); }
        for (UUID id : cursed.keySet()) { Player c = Bukkit.getPlayer(id); if (c != null && !c.equals(p)) p.hidePlayer(plugin, c); }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        uncurse(id);
        unfreeze(id);
        unghost(e.getPlayer());
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        UUID id = e.getEntity().getUniqueId();
        uncurse(id);
        unfreeze(id);
    }

    /** Undo everything (server stopping). */
    void cleanup() {
        for (UUID id : new ArrayList<>(frozen.keySet())) unfreeze(id);
        for (UUID id : new ArrayList<>(cursed.keySet())) uncurse(id);
        for (UUID id : aiOff.keySet()) if (Bukkit.getEntity(id) instanceof org.bukkit.entity.Mob m) m.setAI(true);
        aiOff.clear();
        for (UUID id : stoppedShots.keySet()) { Entity e = Bukkit.getEntity(id); if (e != null) e.setGravity(true); }
        stoppedShots.clear();
        spying.clear();
        for (UUID id : new ArrayList<>(ghosts)) { Player g = Bukkit.getPlayer(id); if (g != null) unghost(g); else ghosts.remove(id); }
        for (List<BlockState> h : new ArrayList<>(holes)) closeHole(h);
        for (UUID id : tempEntities) { Entity e = Bukkit.getEntity(id); if (e != null) e.remove(); }
        tempEntities.clear();
    }

    // ================================================================ command

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (a.length == 0 || a[0].equalsIgnoreCase("list")) {
            s.sendMessage("§5Secret weapons: §f" + String.join(", ", KINDS.keySet()));
            s.sendMessage("§7/" + label + " give <weapon|all> [player]");
            return true;
        }
        if (!a[0].equalsIgnoreCase("give") || a.length < 2) { s.sendMessage("§c/" + label + " give <weapon|all> [player]"); return true; }
        Player t = a.length > 2 ? Bukkit.getPlayerExact(a[2]) : (s instanceof Player p ? p : null);
        if (t == null) { s.sendMessage("§cPlayer not found."); return true; }
        if (a[1].equalsIgnoreCase("all")) {
            for (Kind k : KINDS.values()) t.getInventory().addItem(item(k));
            s.sendMessage("§5Gave all " + KINDS.size() + " secret weapons to " + t.getName() + ".");
            return true;
        }
        Kind k = KINDS.get(a[1].toLowerCase());
        if (k == null) { s.sendMessage("§cUnknown weapon. Try: " + String.join(", ", KINDS.keySet())); return true; }
        t.getInventory().addItem(item(k));
        s.sendMessage("§5Gave " + k.name() + " to " + t.getName() + ".");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) out.addAll(List.of("give", "list"));
        else if (a.length == 2 && a[0].equalsIgnoreCase("give")) { out.addAll(KINDS.keySet()); out.add("all"); }
        else if (a.length == 3) for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
        String last = a.length == 0 ? "" : a[a.length - 1].toLowerCase();
        out.removeIf(x -> !x.toLowerCase().startsWith(last));
        return out;
    }
}
