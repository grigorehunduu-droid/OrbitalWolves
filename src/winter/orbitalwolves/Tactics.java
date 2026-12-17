package winter.orbitalwolves;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.event.player.PlayerAnimationType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;

/**
 * PvP tricks every fighting bot shares: switch to an axe to knock down a raised shield, dodge a swing,
 * cobweb an enemy's feet, and know who is a friend (same realm or allied realms on the map).
 */
final class Tactics implements Listener {

    private final OrbitalWolves plugin;
    private final NullRod rod;
    private final Map<UUID, Integer> dodgeReady = new HashMap<>(); // body id -> server tick it can dodge again
    private final Map<Block, Long> webs = new HashMap<>();          // cobwebs placed -> when to clear them

    Tactics(OrbitalWolves plugin, NullRod rod) {
        this.plugin = plugin;
        this.rod = rod;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, () -> clearWebs(false), 20L, 10L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::grudgeTick, 40L, 20L);
    }

    private ConfigurationSection cmd() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("commander-ai");
        return c != null ? c : plugin.getConfig().createSection("commander-ai");
    }

    // ================================================================ the Commander plays like a real PvP player

    private static final class C { int totems = -1, heals = -1, potReady, fireReady, healReady, webReady, pearlReady, noFallUntil; }
    private final Map<UUID, C> cs = new HashMap<>();

    private C c(NullRod.Pair p) {
        C c = cs.computeIfAbsent(p.body.getUniqueId(), k -> new C());
        if (c.totems < 0) { c.totems = cmd().getInt("totems", 2); c.heals = cmd().getInt("heal-potions", 6); }
        return c;
    }

    void forget(NullRod.Pair p) { cs.remove(p.body.getUniqueId()); dodgeReady.remove(p.body.getUniqueId()); }

    /** Every fight tick for a Commander: potions, cobweb + mace combo, pearl away when nearly dead. */
    void commander(NullRod.Pair p, LivingEntity t, double d) {
        if (!cmd().getBoolean("enabled", true)) return;
        C c = c(p);
        int now = Bukkit.getCurrentTick();
        LivingEntity me = p.body;
        double max = SupremeAI.maxHp(p), hp = me.getHealth();
        // pot up at the start of a fight (Speed II + Strength II), like players drink before they engage
        if (cmd().getBoolean("potions", true) && now >= c.potReady && !me.hasPotionEffect(PotionEffectType.SPEED)) {
            c.potReady = now + 20 * 90;
            me.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, 20 * 90, 1, false, true));
            me.addPotionEffect(new PotionEffect(PotionEffectType.STRENGTH, 20 * 90, 1, false, true));
            drink(me);
        }
        // on fire (fire aspect, lava): drink Fire Resistance
        if (cmd().getBoolean("potions", true) && me.getFireTicks() > 0 && now >= c.fireReady && !me.hasPotionEffect(PotionEffectType.FIRE_RESISTANCE)) {
            c.fireReady = now + 20 * 60;
            me.setFireTicks(0);
            me.addPotionEffect(new PotionEffect(PotionEffectType.FIRE_RESISTANCE, 20 * 180, 0, false, true));
            drink(me);
        }
        // hurt: splash a healing potion at the feet (Instant Health II)
        if (c.heals > 0 && hp < max * 0.5 && now >= c.healReady) {
            c.heals--;
            c.healReady = now + 20 * 3;
            me.setHealth(Math.min(max, hp + 8));
            Location l = me.getLocation();
            l.getWorld().playSound(l, Sound.ENTITY_SPLASH_POTION_BREAK, 1f, 1f);
            try { l.getWorld().spawnParticle(Particle.INSTANT_EFFECT, l.clone().add(0, 0.5, 0), 25, 0.4, 0.3, 0.4, 0.5); } catch (Throwable ignored) { }
            p.body.swingMainHand();
        }
        // nearly dead and the totems are gone: pearl away to heal, like a player escaping
        if (hp < max * 0.25 && c.totems <= 0 && now >= c.pearlReady && cmd().getBoolean("pearl-escape", true)) {
            Vector away = me.getLocation().toVector().subtract(t.getLocation().toVector()).setY(0);
            if (away.lengthSquared() > 0.01) {
                c.pearlReady = now + 20 * 15;
                rod.legs.throwPearl(p, me.getLocation().add(away.normalize().multiply(14)));
                return;
            }
        }
        // cobweb the enemy's feet, then the mace comes down on them
        if (cmd().getBoolean("web-combo", true) && d < 3.5 && now >= c.webReady && !inWeb(t) && placeWeb(p, t)) c.webReady = now + 20 * 8;
    }

    private static void drink(LivingEntity me) {
        me.getWorld().playSound(me.getLocation(), Sound.ENTITY_GENERIC_DRINK, 1f, 1f);
        me.getWorld().playSound(me.getLocation(), Sound.ENTITY_PLAYER_BURP, 0.6f, 1f);
    }

    /** The Commander is leaping for a smash: no fall damage on landing (a mace hit cancels it, like in vanilla). */
    void leaping(NullRod.Pair p) { c(p).noFallUntil = Bukkit.getCurrentTick() + 60; }

    /** Real mace damage bonus for falling: +4 per block for the first 3, +2 for the next 5, +1 after that. */
    static double maceBonus(double fall) {
        if (fall <= 1.5) return 0;
        double a = Math.min(3, fall), b = Math.max(0, Math.min(5, fall - 3)), r = Math.max(0, fall - 8);
        return a * 4 + b * 2 + r;
    }

    /** Totem of Undying: a hit that would kill the Commander pops a totem instead. No fall damage after a leap. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommanderHurt(EntityDamageEvent e) {
        NullRod.Pair p = rod.pairOfBody(e.getEntity().getUniqueId());
        if (p == null || !p.commander || p.supreme || !cmd().getBoolean("enabled", true)) return; // the Supreme has his own totems
        C c = c(p);
        if (e.getCause() == EntityDamageEvent.DamageCause.FALL && Bukkit.getCurrentTick() < c.noFallUntil) { e.setCancelled(true); return; }
        if (c.totems <= 0 || e.getFinalDamage() < p.body.getHealth()) return;
        e.setCancelled(true);
        c.totems--;
        LivingEntity me = p.body;
        me.setHealth(Math.min(SupremeAI.maxHp(p), 2));
        me.setFireTicks(0);
        me.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 20 * 45, 1));
        me.addPotionEffect(new PotionEffect(PotionEffectType.ABSORPTION, 20 * 5, 1));
        me.addPotionEffect(new PotionEffect(PotionEffectType.FIRE_RESISTANCE, 20 * 40, 0));
        try { me.playEffect(org.bukkit.EntityEffect.valueOf("PROTECTED_FROM_DEATH")); }
        catch (Throwable ex) { try { me.playEffect(org.bukkit.EntityEffect.valueOf("TOTEM_RESURRECT")); } catch (Throwable ignored) { } }
        me.getWorld().playSound(me.getLocation(), Sound.ITEM_TOTEM_USE, 1f, 1f);
        me.getWorld().spawnParticle(Particle.TOTEM_OF_UNDYING, me.getLocation().add(0, 1, 0), 60, 0.4, 0.8, 0.4, 0.5);
        if (rod.voice != null) rod.voice.event(p, "totem");
    }

    /** The enemy pearls away: the Commander pearls right after them. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPearl(PlayerTeleportEvent e) {
        if (e.getCause() != PlayerTeleportEvent.TeleportCause.ENDER_PEARL || !cmd().getBoolean("pearl-chase", true)) return;
        Player pl = e.getPlayer();
        Location to = e.getTo();
        int now = Bukkit.getCurrentTick();
        for (NullRod.Pair p : rod.pairs()) {
            if (!p.commander || p.supreme || p.brain.getTarget() != pl || !p.body.getWorld().equals(to.getWorld())) continue;
            double d = p.body.getLocation().distance(to);
            C c = c(p);
            if (d < 6 || d > 45 || now < c.pearlReady) continue;
            c.pearlReady = now + 20 * 6;
            Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.body.isValid()) rod.legs.throwPearl(p, to); }, 8L);
        }
    }

    // ================================================================ memory: who attacked you or your owner

    private final Map<UUID, Map<UUID, Long>> grudges = new HashMap<>(); // owner -> attacker -> until (ms)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHurt(EntityDamageByEntityEvent e) {
        Entity src = e.getDamager() instanceof org.bukkit.entity.Projectile pr && pr.getShooter() instanceof Entity s ? s : e.getDamager();
        if (!(src instanceof Player attacker)) return;
        UUID owner = null;
        NullRod.Pair hit = rod.pairOfBody(e.getEntity().getUniqueId());
        if (hit != null && !hit.worker && hit.realm == null) owner = hit.owner;
        else if (e.getEntity() instanceof Player victim) {
            for (NullRod.Pair p : rod.pairs()) if (p.owner.equals(victim.getUniqueId()) && !p.worker && p.realm == null) { owner = p.owner; break; }
        }
        if (owner == null || owner.equals(attacker.getUniqueId())) return;
        grudges.computeIfAbsent(owner, k -> new HashMap<>()).put(attacker.getUniqueId(), System.currentTimeMillis() + cfg().getInt("remember-seconds", 600) * 1000L);
    }

    private final Map<UUID, Long> grudgeWarned = new HashMap<>();

    /** Idle Nulls that see someone who hurt them or their owner lately go after them again. */
    private void grudgeTick() {
        if (grudges.isEmpty()) return;
        long now = System.currentTimeMillis();
        grudges.values().forEach(m -> m.values().removeIf(u -> u < now));
        grudges.values().removeIf(Map::isEmpty);
        if (cfg().getBoolean("grudge-warning", true)) for (var en : grudges.entrySet()) { // tell the owner when an enemy comes close
            Player o = Bukkit.getPlayer(en.getKey());
            if (o == null) continue;
            for (UUID id : en.getValue().keySet()) {
                Player pl = Bukkit.getPlayer(id);
                if (pl == null || !pl.getWorld().equals(o.getWorld()) || pl.getLocation().distanceSquared(o.getLocation()) > 48 * 48) continue;
                String k = en.getKey() + ":" + id;
                if (now < grudgeWarned.getOrDefault(UUID.nameUUIDFromBytes(k.getBytes()), 0L)) continue;
                grudgeWarned.put(UUID.nameUUIDFromBytes(k.getBytes()), now + 120_000);
                o.sendMessage("§5[Nulls] §f" + pl.getName() + " §7(who attacked you) is close - " + Math.round(pl.getLocation().distance(o.getLocation())) + " blocks away.");
            }
        }        for (NullRod.Pair p : rod.pairs()) {
            if (p.worker || p.realm != null || p.brain.getTarget() != null) continue;
            Map<UUID, Long> g = grudges.get(p.owner);
            if (g == null) continue;
            for (UUID id : g.keySet()) {
                Player pl = Bukkit.getPlayer(id);
                if (pl == null || pl.isDead() || !pl.getWorld().equals(p.body.getWorld()) || pl.getGameMode() == org.bukkit.GameMode.CREATIVE
                        || pl.getGameMode() == org.bukkit.GameMode.SPECTATOR) continue;
                if (pl.getLocation().distanceSquared(p.body.getLocation()) > 20 * 20 || !p.body.hasLineOfSight(pl)) continue;
                p.brain.setTarget(pl);
                break;
            }
        }
    }

    private ConfigurationSection cfg() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("survival.smart");
        return c != null ? c : plugin.getConfig().createSection("survival.smart");
    }

    private static ThreadLocalRandom R() { return ThreadLocalRandom.current(); }

    // ---------------------------------------------------------------- axe vs shield

    /** A player holding a shield up toward this spot. */
    static boolean shieldUp(LivingEntity t, Entity from) {
        if (!(t instanceof Player pl) || !pl.isBlocking()) return false;
        Vector look = pl.getLocation().getDirection().setY(0), to = from.getLocation().toVector().subtract(pl.getLocation().toVector()).setY(0);
        return look.lengthSquared() < 1e-4 || to.lengthSquared() < 1e-4 || look.normalize().dot(to.normalize()) > 0;
    }

    /** Like a PvP player: the enemy blocks, so switch to an axe and knock the shield down (5 s), then the hit goes in. */
    boolean axeBreak(NullRod.Pair p, LivingEntity t) {
        if (!cfg().getBoolean("axe-vs-shield", true) || !shieldUp(t, p.body)) return false;
        Player pl = (Player) t;
        ItemStack before = p.body.getEquipment().getItemInMainHand();
        ItemStack keep = before == null ? null : before.clone();
        ItemStack axe = new ItemStack(Material.NETHERITE_AXE);
        axe.addUnsafeEnchantment(Enchantment.SHARPNESS, 5);
        p.body.getEquipment().setItemInMainHand(axe);
        p.body.swingMainHand();
        pl.setCooldown(Material.SHIELD, 100);
        pl.clearActiveItem();
        pl.getWorld().playSound(pl.getLocation(), Sound.ITEM_SHIELD_BREAK, 1f, 1f);
        pl.sendActionBar(Component.text("Your shield was knocked down with an axe!", NamedTextColor.RED));
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.body.isValid()) return;
            ItemStack now = p.body.getEquipment().getItemInMainHand();
            if (now != null && now.getType() == Material.NETHERITE_AXE) p.body.getEquipment().setItemInMainHand(keep);
        }, 8L);
        return true;
    }

    // ---------------------------------------------------------------- dodging

    /** A player swings at a bot that is fighting them: sometimes it side-steps or backs off, like a player strafing. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwing(PlayerAnimationEvent e) {
        if (e.getAnimationType() != PlayerAnimationType.ARM_SWING || !plugin.getConfig().getBoolean("survival.physics", true)) return;
        Player pl = e.getPlayer();
        double chance = cfg().getDouble("dodge-chance", 0.3);
        if (chance <= 0) return;
        Vector look = pl.getEyeLocation().getDirection();
        int tick = Bukkit.getCurrentTick();
        for (NullRod.Pair p : rod.pairs()) {
            if (p.worker || p.brain.getTarget() != pl || !p.body.isOnGround() || p.body.isGliding()) continue;
            if (!p.body.getWorld().equals(pl.getWorld())) continue;
            Vector to = p.body.getLocation().add(0, 1, 0).toVector().subtract(pl.getEyeLocation().toVector());
            double d = to.length();
            if (d > 4.5 || d < 0.3 || look.dot(to.clone().multiply(1 / d)) < 0.8) continue; // not aimed at this one
            if (dodgeReady.getOrDefault(p.body.getUniqueId(), 0) > tick || R().nextDouble() > chance) continue;
            dodgeReady.put(p.body.getUniqueId(), tick + 25);
            Vector away = to.setY(0);
            if (away.lengthSquared() < 1e-4) continue;
            away.normalize();
            Vector side = new Vector(-away.getZ(), 0, away.getX()).multiply(R().nextBoolean() ? 1 : -1);
            rod.legs.vel(p, side.multiply(0.42).add(away.multiply(0.18)).setY(0.12));
        }
    }

    // ---------------------------------------------------------------- dodging arrows and explosions

    /** An arrow / trident / fireball flies at a bot: sometimes it jumps sideways out of the way. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onShot(org.bukkit.event.entity.ProjectileLaunchEvent e) {
        double chance = cfg().getDouble("arrow-dodge-chance", 0.35);
        if (chance <= 0 || !plugin.getConfig().getBoolean("survival.physics", true)) return;
        org.bukkit.entity.Projectile pr = e.getEntity();
        Entity shooter = pr.getShooter() instanceof Entity s ? s : null;
        Bukkit.getScheduler().runTask(plugin, () -> { // velocity is set after the event
            if (!pr.isValid()) return;
            Vector v = pr.getVelocity();
            if (v.lengthSquared() < 0.04) return;
            Vector dir = v.clone().normalize();
            int tick = Bukkit.getCurrentTick();
            for (Entity n : pr.getNearbyEntities(40, 20, 40)) {
                NullRod.Pair p = rod.pairOfBody(n.getUniqueId());
                if (p == null || p.worker || (shooter != null && rod.isFriendly(p.owner, shooter)) || !p.body.isOnGround()) continue;
                Vector to = p.body.getLocation().add(0, 1, 0).toVector().subtract(pr.getLocation().toVector());
                double along = to.dot(dir);
                if (along < 2 || to.clone().subtract(dir.clone().multiply(along)).lengthSquared() > 1.5 * 1.5) continue; // not coming at this one
                if (dodgeReady.getOrDefault(p.body.getUniqueId(), 0) > tick || R().nextDouble() > chance) continue;
                dodgeReady.put(p.body.getUniqueId(), tick + 30);
                Vector side = new Vector(-dir.getZ(), 0, dir.getX());
                if (side.lengthSquared() < 1e-4) continue;
                side.normalize().multiply(R().nextBoolean() ? 0.55 : -0.55);
                long delay = Math.max(0, Math.min(10, (long) (along / Math.max(0.5, v.length())) - 4));
                Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.body.isValid()) rod.legs.vel(p, side.clone().setY(0.2)); }, delay);
            }
        });
    }

    /** TNT about to blow / a creeper hissing: bots close by jump away. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPrime(org.bukkit.event.entity.ExplosionPrimeEvent e) { flee(e.getEntity().getLocation(), 7); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpawnTnt(org.bukkit.event.entity.EntitySpawnEvent e) {
        if (e.getEntity() instanceof org.bukkit.entity.TNTPrimed) flee(e.getLocation(), 7);
    }

    private void flee(Location at, double r) {
        if (!cfg().getBoolean("dodge-explosions", true) || !plugin.getConfig().getBoolean("survival.physics", true)) return;
        for (Entity n : at.getWorld().getNearbyEntities(at, r, r, r)) {
            NullRod.Pair p = rod.pairOfBody(n.getUniqueId());
            if (p == null) continue;
            Vector away = p.body.getLocation().toVector().subtract(at.toVector()).setY(0);
            if (away.lengthSquared() < 0.01) away = new Vector(R().nextDouble() - 0.5, 0, R().nextDouble() - 0.5);
            rod.legs.vel(p, away.normalize().multiply(0.9).setY(0.45));
        }
    }

    // ---------------------------------------------------------------- cobwebs
    static boolean inWeb(LivingEntity t) {
        Block b = t.getLocation().getBlock();
        return b.getType() == Material.COBWEB || b.getRelative(0, 1, 0).getType() == Material.COBWEB;
    }

    /** Throw a cobweb at the enemy's feet (it goes away after a few seconds). */
    boolean placeWeb(NullRod.Pair p, LivingEntity t) {
        if (!cfg().getBoolean("webs", true)) return false;
        Block b = t.getLocation().getBlock();
        if (!b.getType().isAir() || inWeb(t)) return false;
        b.setType(Material.COBWEB);
        webs.put(b, System.currentTimeMillis() + cfg().getInt("web-seconds", 5) * 1000L);
        p.body.swingOffHand();
        b.getWorld().playSound(b.getLocation(), Sound.BLOCK_WOOL_PLACE, 1f, 0.8f);
        return true;
    }

    void clearWebs(boolean all) {
        long now = System.currentTimeMillis();
        webs.entrySet().removeIf(en -> {
            if (!all && en.getValue() > now) return false;
            if (en.getKey().getType() == Material.COBWEB) en.getKey().setType(Material.AIR);
            return true;
        });
    }

    // ---------------------------------------------------------------- friends

    /** The owner and this player share a realm, or their realms are allies (from the map). */
    boolean friends(UUID owner, Entity e) {
        if (!(e instanceof Player pl) || rod.guards == null || !cfg().getBoolean("spare-friends", true)) return false;
        OfflinePlayer o = Bukkit.getOfflinePlayer(owner);
        return o.getName() != null && rod.guards.friendly(o.getName(), pl.getName());
    }
}
