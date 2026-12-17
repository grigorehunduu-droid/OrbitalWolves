package winter.orbitalwolves;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Bukkit;
import org.bukkit.EntityEffect;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

/**
 * The Supreme Null Commander's PvP brain.
 *
 * Ground fight: chases with the wolf brain, circle-strafes, crit-hops (jump then hit for 1.5x),
 * knocks back, side-steps arrows, eats a golden apple when low, pearls after targets who run far.
 * Air fight: rockets up, swaps chestplate for an elytra, dives at where the target WILL be,
 * and lands a mace smash that grows with the fall height (Density). Wind Burst bounces him back up
 * for combo dives. Totems give him extra lives.
 * He only fights whoever hits his owner, whoever his owner hits, or whoever hits him.
 */
final class SupremeAI implements Listener {

    enum Mode { FIGHT, ASCEND, DIVE, INBOUND, LUNGE, RIPTIDE }

    static final class St {
        Mode mode = Mode.FIGHT;
        // Wraiths
        boolean wraith;
        int idx, spearCd = 40, riptideCd = 60, throwCd = 40, waitHit;
        Vector dash;
        ItemStack mace, spear, trident;
        java.util.UUID contract;   // assassin mode: the player he must kill
        String contractName;
        long contractEnd;
        int t, diveCd = 40, hitCd, pearlCd = 60, gappleCd, strafeT, critT, combo;
        int strafeDir = 1;
        boolean critPending;
        double apexY;
        ItemStack chest;
    }

    private final OrbitalWolves plugin;
    private final NullRod rod;
    private final NamespacedKey pearlKey;
    private final Map<NullRod.Pair, St> all = new HashMap<>();

    SupremeAI(OrbitalWolves plugin, NullRod rod) {
        this.plugin = plugin;
        this.rod = rod;
        this.pearlKey = new NamespacedKey(plugin, "supreme_pearl");
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    /** The config of whoever is being handled right now (Supreme or Wraith). */
    private ConfigurationSection cur;

    private ConfigurationSection sec(String path) {
        ConfigurationSection s = plugin.getConfig().getConfigurationSection(path);
        return s != null ? s : plugin.getConfig().createSection(path);
    }

    private ConfigurationSection c() { return cur != null ? cur : sec("null-rod.supreme"); }

    private void use(NullRod.Pair p) { cur = sec(p.wraith ? "null-rod.wraith" : "null-rod.supreme"); }

    void add(NullRod.Pair p) { all.put(p, new St()); }

    void addWraith(NullRod.Pair p, int idx, ItemStack mace, ItemStack spear, ItemStack trident) {
        St s = new St();
        s.wraith = true;
        s.idx = idx;
        s.mace = mace; s.spear = spear; s.trident = trident;
        s.diveCd = 20 + idx * 7; // don't all take off at once
        all.put(p, s);
    }

    private static final ThreadLocalRandom R() { return ThreadLocalRandom.current(); }

    // ---------------------------------------------------------------- main loop

    private int ticks;

    private void tick() {
        ticks++;
        for (Map.Entry<NullRod.Pair, St> en : new ArrayList<>(all.entrySet())) {
            NullRod.Pair p = en.getKey();
            St s = en.getValue();
            if (!p.body.isValid() || !p.brain.isValid()) { all.remove(p); continue; } // death message: onPairDeath
            use(p);
            if (s.spearCd > 0) s.spearCd--;
            if (s.riptideCd > 0) s.riptideCd--;
            if (s.throwCd > 0) s.throwCd--;
            if (s.wraith && ticks % 4 == s.idx % 4 && s.mode == Mode.FIGHT)
                p.body.getWorld().spawnParticle(Particle.SOUL, p.body.getLocation().add(0, 1, 0), 1, 0.2, 0.4, 0.2, 0.01);
            if (s.contract != null) {
                Player v = Bukkit.getPlayer(s.contract);
                if (System.currentTimeMillis() > s.contractEnd) {
                    tellOwner(p, (s.wraith ? "§3The Wraiths" : "§4The assassin") + " gave up on §f" + s.contractName + "§7 (took too long).");
                    endFlight(p, s);
                    all.remove(p);
                    rod.removePair(p);
                    continue;
                }
                // target far away or in another world: come in again from 100 blocks out
                if (v != null && !v.isDead() && huntable(v) && s.mode != Mode.INBOUND
                        && (!v.getWorld().equals(p.body.getWorld()) || v.getLocation().distanceSquared(p.body.getLocation()) > 150 * 150))
                    approach(p, s, v);
            }
            if (s.diveCd > 0) s.diveCd--;
            if (s.hitCd > 0) s.hitCd--;
            if (s.pearlCd > 0) s.pearlCd--;
            if (s.gappleCd > 0) s.gappleCd--;
            LivingEntity target = target(p);
            try {
                switch (s.mode) {
                    case FIGHT -> fight(p, s, target);
                    case ASCEND -> ascend(p, s, target);
                    case DIVE -> dive(p, s, target);
                    case INBOUND -> inbound(p, s, target);
                    case LUNGE -> lunge(p, s, target);
                    case RIPTIDE -> riptide(p, s, target);
                }
            } catch (Throwable ex) {
                plugin.getLogger().warning("[supreme] AI error: " + ex);
                endFlight(p, s);
            }
        }
    }

    private LivingEntity target(NullRod.Pair p) {
        St st = all.get(p);
        if (st != null && st.contract != null) { // assassin: only the contract, from any distance
            Player v = Bukkit.getPlayer(st.contract);
            if (v == null || v.isDead() || !huntable(v) || !v.getWorld().equals(p.body.getWorld())) return null;
            return v;
        }
        if (!(p.brain.getTarget() instanceof LivingEntity t)) return null;
        if (!t.isValid() || t.isDead() || !t.getWorld().equals(p.body.getWorld())) return null;
        if (rod.isFriendly(p.owner, t)) return null;
        if (t instanceof Player pl && (pl.getGameMode() == GameMode.CREATIVE || pl.getGameMode() == GameMode.SPECTATOR)) return null;
        if (t.getLocation().distanceSquared(p.body.getLocation()) > 80 * 80) return null;
        return t;
    }

    // ---------------------------------------------------------------- ground fight

    private void fight(NullRod.Pair p, St s, LivingEntity t) {
        if (s.wraith) { wraithFight(p, s, t); return; }
        p.manual = false;
        if (t == null) return; // no enemy: just follow the owner like a dog
        if (p.brain.getTarget() != t) p.brain.setTarget(t);
        Location me = p.body.getLocation(), tl = t.getLocation();
        Vector flat = tl.toVector().subtract(me.toVector()).setY(0);
        double d = flat.length();
        double dy = tl.getY() - me.getY();
        Vector dir = d > 0.01 ? flat.clone().multiply(1 / d) : new Vector(1, 0, 0);

        // Low health: eat a golden apple (regen + absorption), backing off while chewing.
        double max = maxHp(p);
        if (p.body.getHealth() < max * c().getDouble("gapple-below", 0.4) && s.gappleCd <= 0) {
            s.gappleCd = c().getInt("gapple-cooldown-seconds", 25) * 20;
            eat(p);
            p.brain.setVelocity(dir.clone().multiply(-0.7).setY(0.3));
            return;
        }

        // Elytra mace dive when the target is far, flying, high up, or just to mix it up.
        boolean flying = t.isGliding() || (t instanceof Player pl && pl.isFlying());
        boolean wantDive = d > c().getDouble("dive-min-distance", 7) || flying || Math.abs(dy) > 4 || (d > 3 && R().nextDouble() < 0.015);
        if (c().getBoolean("elytra-dives", true) && s.diveCd <= 0 && wantDive && d < c().getDouble("dive-max-distance", 60) && headroom(me, 4)) {
            startAscend(p, s, false);
            return;
        }

        // Far away and can't dive yet: throw a pearl at them.
        if (d > c().getDouble("pearl-distance", 22) && s.pearlCd <= 0) {
            s.pearlCd = c().getInt("pearl-cooldown-seconds", 8) * 20;
            throwPearl(p, t);
        }

        // Circle-strafe when close so he is hard to hit.
        if (d < 6) {
            if (--s.strafeT <= 0) { s.strafeDir = -s.strafeDir; s.strafeT = 12 + R().nextInt(28); }
            Vector side = new Vector(-dir.getZ(), 0, dir.getX()).multiply(0.11 * s.strafeDir);
            Vector v = p.brain.getVelocity();
            p.brain.setVelocity(new Vector(v.getX() + side.getX(), v.getY(), v.getZ() + side.getZ()));
        }

        // Crit-hop: jump, then hit on the way down for 1.5x damage.
        if (d < 3.4 && Math.abs(dy) < 2.5) {
            if (!s.critPending && s.hitCd <= 0) {
                s.critPending = true;
                s.critT = 6;
                if (p.brain.isOnGround()) p.brain.setVelocity(p.brain.getVelocity().setY(0.42));
            }
        }
        if (s.critPending && --s.critT <= 0) {
            s.critPending = false;
            if (p.body.getLocation().distance(t.getLocation()) < 3.8) {
                hit(p, t, true);
                s.hitCd = c().getInt("hit-cooldown-ticks", 14);
            }
        }
    }

    private void hit(NullRod.Pair p, LivingEntity t, boolean crit) {
        double dmg = c().getDouble("melee-damage", 16.0) * (crit ? 1.5 : 1.0);
        p.body.swingMainHand();
        t.damage(dmg, DamageSource.builder(DamageType.MOB_ATTACK).withCausingEntity(p.body).withDirectEntity(p.body).build());
        t.setFireTicks(Math.max(t.getFireTicks(), 160));
        Vector kb = t.getLocation().toVector().subtract(p.body.getLocation().toVector()).setY(0);
        if (kb.lengthSquared() > 0.001) t.setVelocity(t.getVelocity().add(kb.normalize().multiply(0.55).setY(0.32)));
        World w = t.getWorld();
        if (crit) {
            w.spawnParticle(Particle.CRIT, t.getLocation().add(0, 1, 0), 20, 0.3, 0.5, 0.3, 0.3);
            w.playSound(t.getLocation(), Sound.ENTITY_PLAYER_ATTACK_CRIT, 1f, 1f);
        }
    }

    private void eat(NullRod.Pair p) {
        World w = p.body.getWorld();
        for (int i = 0; i < 4; i++)
            Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.body.isValid()) w.playSound(p.body.getLocation(), Sound.ENTITY_GENERIC_EAT, 1f, 1f); }, i * 4L);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.body.isValid()) return;
            p.body.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 100, 1));
            p.body.addPotionEffect(new PotionEffect(PotionEffectType.ABSORPTION, 2400, 1));
            w.playSound(p.body.getLocation(), Sound.ENTITY_PLAYER_BURP, 1f, 1f);
        }, 16L);
    }

    private void throwPearl(NullRod.Pair p, LivingEntity t) {
        Location eye = p.body.getLocation().add(0, 1.6, 0);
        Vector to = t.getLocation().add(0, 1, 0).toVector().subtract(eye.toVector());
        double dist = to.length();
        Vector v = to.normalize().multiply(1.6).add(new Vector(0, Math.min(0.6, dist / 60.0), 0));
        p.body.swingMainHand();
        eye.getWorld().playSound(eye, Sound.ENTITY_ENDER_PEARL_THROW, 1f, 0.6f);
        eye.getWorld().spawn(eye.add(v.clone().normalize()), EnderPearl.class, e -> {
            e.setVelocity(v);
            e.getPersistentDataContainer().set(pearlKey, PersistentDataType.STRING, p.body.getUniqueId().toString());
        });
    }

    @EventHandler
    public void onPearl(ProjectileHitEvent e) {
        if (!(e.getEntity() instanceof EnderPearl pearl)) return;
        String id = pearl.getPersistentDataContainer().get(pearlKey, PersistentDataType.STRING);
        if (id == null) return;
        pearl.remove();
        NullRod.Pair p = rod.pairOfBody(UUID.fromString(id));
        if (p == null || !p.body.isValid()) return;
        St s = all.get(p);
        if (s == null || s.mode != Mode.FIGHT) return;
        Location l = pearl.getLocation();
        if (e.getHitBlock() != null && e.getHitBlockFace() != null) l = e.getHitBlock().getRelative(e.getHitBlockFace()).getLocation().add(0.5, 0, 0.5);
        if (!l.getBlock().isPassable() || !l.clone().add(0, 1, 0).getBlock().isPassable()) return;
        l.setYaw(p.body.getLocation().getYaw());
        p.brain.teleport(l);
        p.body.teleport(l);
        l.getWorld().spawnParticle(Particle.PORTAL, l.clone().add(0, 1, 0), 60, 0.3, 0.8, 0.3, 0.6);
        l.getWorld().playSound(l, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 0.6f);
    }

    /** Side-step arrows/tridents shot by his target. */
    @EventHandler(ignoreCancelled = true)
    public void onShot(ProjectileLaunchEvent e) {
        if (!(e.getEntity() instanceof AbstractArrow) || !(e.getEntity().getShooter() instanceof LivingEntity shooter)) return;
        for (Map.Entry<NullRod.Pair, St> en : all.entrySet()) {
            NullRod.Pair p = en.getKey();
            if (en.getValue().mode != Mode.FIGHT || p.brain.getTarget() != shooter || !p.brain.isOnGround()) continue;
            Vector to = p.body.getLocation().toVector().subtract(shooter.getLocation().toVector()).setY(0);
            if (to.lengthSquared() < 0.01) continue;
            to.normalize();
            int side = R().nextBoolean() ? 1 : -1;
            p.brain.setVelocity(new Vector(-to.getZ() * side, 0, to.getX() * side).multiply(0.75).setY(0.3));
        }
    }

    // ---------------------------------------------------------------- elytra mace

    private void startAscend(NullRod.Pair p, St s, boolean bounce) {
        s.mode = Mode.ASCEND;
        s.t = 0;
        p.manual = true;
        EntityEquipment eq = p.body.getEquipment();
        if (s.chest == null) {
            s.chest = eq.getChestplate();
            ItemStack ely = new ItemStack(Material.ELYTRA);
            ely.addUnsafeEnchantment(Enchantment.UNBREAKING, 3);
            ely.addUnsafeEnchantment(Enchantment.MENDING, 1);
            eq.setChestplate(ely);
        }
        World w = p.body.getWorld();
        w.playSound(p.body.getLocation(), bounce ? Sound.ENTITY_WIND_CHARGE_WIND_BURST : Sound.ENTITY_FIREWORK_ROCKET_LAUNCH, 1.5f, 1f);
    }

    private void ascend(NullRod.Pair p, St s, LivingEntity t) {
        if (t == null) { endFlight(p, s); return; }
        s.t++;
        Location me = p.body.getLocation();
        double goalY = Math.min(t.getLocation().getY() + c().getDouble("dive-height", 18), me.getWorld().getMaxHeight() - 3);
        // Climb to a spot above and a bit behind the target, so the dive comes in at an angle.
        Vector away = me.toVector().subtract(t.getLocation().toVector()).setY(0);
        if (away.lengthSquared() < 0.01) away = new Vector(1, 0, 0);
        Vector spot = t.getLocation().toVector().add(away.normalize().multiply(7));
        Vector move = spot.subtract(me.toVector()).setY(0);
        if (move.length() > 0.7) move.normalize().multiply(0.7);
        double up = Math.max(0, Math.min(1.3, goalY - me.getY()));
        Location next = me.clone().add(move.getX(), up, move.getZ());
        if (!free(next)) { startDive(p, s); return; }
        face(next, t.getLocation().toVector().subtract(next.toVector()));
        p.body.teleport(next);
        next.getWorld().spawnParticle(Particle.FIREWORK, next.clone().add(0, 0.5, 0), 3, 0.1, 0.1, 0.1, 0.02);
        if (s.t >= 25 || me.getY() >= goalY - 0.5) startDive(p, s);
    }

    private void startDive(NullRod.Pair p, St s) {
        s.mode = Mode.DIVE;
        s.t = 0;
        s.apexY = p.body.getLocation().getY();
        glide(p, true);
        p.body.getWorld().playSound(p.body.getLocation(), Sound.ITEM_ELYTRA_FLYING, 1.2f, 1.2f);
    }

    private void dive(NullRod.Pair p, St s, LivingEntity t) {
        if (t == null) { endFlight(p, s); return; }
        s.t++;
        Location me = p.body.getLocation();
        Vector aim = t.getLocation().add(0, 0.9, 0).toVector();
        double dist = aim.distance(me.toVector());
        double speed = c().getDouble("dive-speed", 1.9);
        // Lead the target: aim where they will be when he arrives.
        aim.add(t.getVelocity().clone().setY(0).multiply(Math.min(12, dist / speed)));
        Vector dir = aim.subtract(me.toVector());
        if (dir.lengthSquared() < 0.01) { smash(p, s, t); return; }
        dir.normalize();
        Location next = me.clone().add(dir.clone().multiply(speed));
        face(next, dir);
        if (me.distance(t.getLocation().add(0, 0.9, 0)) < 2.2) { smash(p, s, t); return; }
        if (!free(next)) { smash(p, s, t); return; }
        p.body.teleport(next);
        next.getWorld().spawnParticle(Particle.CLOUD, next.clone().add(0, 0.8, 0), 2, 0.1, 0.1, 0.1, 0.01);
        if (s.t > 60) endFlight(p, s);
    }

    /** Mace smash: more fall = more damage (vanilla curve + Density V), plus a shockwave. */
    private void smash(NullRod.Pair p, St s, LivingEntity t) {
        Location at = p.body.getLocation();
        double h = Math.max(0, s.apexY - at.getY());
        double bonus = h <= 3 ? 4 * h : (h <= 8 ? 12 + 2 * (h - 3) : 22 + (h - 8));
        bonus += 0.5 * c().getInt("density-level", 5) * h;
        double dmg = Math.min(c().getDouble("smash-max-damage", 60), c().getDouble("melee-damage", 16.0) + bonus);
        World w = at.getWorld();
        p.body.swingMainHand();
        w.playSound(at, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, 2f, 0.8f);
        w.spawnParticle(Particle.EXPLOSION, at.clone().add(0, 0.5, 0), 4, 0.8, 0.2, 0.8, 0);
        w.spawnParticle(Particle.CLOUD, at.clone().add(0, 0.2, 0), 40, 1.5, 0.1, 1.5, 0.1);
        boolean direct = at.distance(t.getLocation().add(0, 0.9, 0)) < 3.0;
        DamageSource src = DamageSource.builder(DamageType.MOB_ATTACK).withCausingEntity(p.body).withDirectEntity(p.body).build();
        if (direct) {
            t.damage(dmg, src);
            t.setFireTicks(Math.max(t.getFireTicks(), 160));
        }
        // Shockwave: knock back (and hurt a bit) every enemy around the impact.
        double r = c().getDouble("shockwave-radius", 3.5);
        for (Entity e : w.getNearbyEntities(at, r, r, r)) {
            if (!(e instanceof LivingEntity le) || e.equals(p.body) || e.equals(p.brain) || rod.isFriendly(p.owner, e)) continue;
            if (le instanceof Player pl && (pl.getGameMode() == GameMode.CREATIVE || pl.getGameMode() == GameMode.SPECTATOR)) continue;
            if (le != t || !direct) le.damage(dmg * 0.25, src);
            Vector kb = le.getLocation().toVector().subtract(at.toVector()).setY(0);
            if (kb.lengthSquared() < 0.01) kb = new Vector(0.1, 0, 0);
            le.setVelocity(kb.normalize().multiply(0.9).setY(0.6));
        }
        if (direct && p.owner != null) {
            Player o = Bukkit.getPlayer(p.owner);
            if (o != null && h >= 6) o.sendActionBar(net.kyori.adventure.text.Component.text(
                    (p.wraith ? "A Wraith" : "__________") + " smashed " + t.getName() + " from " + (int) h + " blocks: " + (int) dmg + " damage",
                    net.kyori.adventure.text.format.NamedTextColor.DARK_RED));
        }
        // Wind Burst: bounce back up and dive again (combo), or land.
        LivingEntity again = target(p);
        if (again != null && s.combo < c().getInt("max-combo", 2) && R().nextDouble() < c().getDouble("combo-chance", 0.6) && headroom(at, 3)) {
            s.combo++;
            glide(p, false);
            startAscend(p, s, true);
        } else {
            s.combo = 0;
            endFlight(p, s);
        }
    }

    private void endFlight(NullRod.Pair p, St s) {
        glide(p, false);
        if (s.chest != null && p.body.isValid()) p.body.getEquipment().setChestplate(s.chest);
        s.chest = null;
        if (s.mode != Mode.FIGHT) s.diveCd = c().getInt("dive-cooldown-seconds", 6) * 20;
        s.mode = Mode.FIGHT;
        p.manual = false;
        if (p.brain.isValid() && p.body.isValid()) p.brain.teleport(p.body.getLocation());
    }

    // ---------------------------------------------------------------- Wraith pack AI

    /**
     * Each Wraith has a role (by its number in the pack): 0 = mace diver, 1 = spear lancer, 2 = riptide/trident,
     * 3 = brawler. They surround the target in a ring, never get in each other's way, and only swing when the
     * target can actually take damage (no wasted hits on invulnerability frames).
     */
    private void wraithFight(NullRod.Pair p, St s, LivingEntity t) {
        p.manual = false;
        if (t == null) { hold(p, s.mace); return; }
        if (p.brain.getTarget() != t) p.brain.setTarget(t);
        Location me = p.body.getLocation(), tl = t.getLocation();
        Vector flat = tl.toVector().subtract(me.toVector()).setY(0);
        double d = flat.length(), dy = tl.getY() - me.getY();
        Vector dir = d > 0.01 ? flat.clone().multiply(1 / d) : new Vector(1, 0, 0);
        int role = s.idx % 4;
        boolean flying = t.isGliding() || (t instanceof Player pl && pl.isFlying());

        // Low health: back off and eat a golden apple.
        if (p.body.getHealth() < maxHp(p) * c().getDouble("gapple-below", 0.35) && s.gappleCd <= 0) {
            s.gappleCd = c().getInt("gapple-cooldown-seconds", 30) * 20;
            eat(p);
            p.brain.setVelocity(dir.clone().multiply(-0.8).setY(0.35));
            return;
        }

        // Mace dive from the sky (max 3 in the air at once, so the rest keep the target busy).
        boolean wantDive = role == 0 ? (d > 5 || flying || Math.abs(dy) > 4 || R().nextDouble() < 0.03)
                : (flying ? R().nextDouble() < 0.05 : R().nextDouble() < 0.004);
        if (c().getBoolean("elytra-dives", true) && s.diveCd <= 0 && wantDive && d < c().getDouble("dive-max-distance", 60)
                && headroom(me, 4) && inAir(p.owner) < c().getInt("max-in-air", 3)) {
            hold(p, s.mace);
            startAscend(p, s, false);
            return;
        }

        // Riptide: spin through the air at the target with the trident.
        if (c().getBoolean("riptide", true) && s.riptideCd <= 0 && d > 5 && d < 26 && (role == 2 || R().nextDouble() < 0.01) && canRiptide(p)) {
            startRiptide(p, s, t);
            return;
        }

        // Spear lunge: sprint-charge in a straight line.
        if (s.spearCd <= 0 && d > 3.5 && d < 14 && Math.abs(dy) < 3 && (role == 1 || R().nextDouble() < 0.02)) {
            startLunge(p, s, t);
            return;
        }

        // Throw the trident from range (it comes back - loyalty).
        if (s.throwCd <= 0 && d > 9 && d < 40 && (role == 2 || (role == 1 && R().nextDouble() < 0.3))) {
            s.throwCd = c().getInt("trident-cooldown-ticks", 60);
            throwTrident(p, s, t);
        }

        // Very far: pearl in.
        if (d > c().getDouble("pearl-distance", 26) && s.pearlCd <= 0) {
            s.pearlCd = c().getInt("pearl-cooldown-seconds", 10) * 20;
            throwPearl(p, t);
        }

        hold(p, s.mace);
        // Surround: each one takes its own spot in a ring around the target; push away from packmates.
        if (d < 7) {
            double ang = s.idx * (Math.PI * 2 / Math.max(1, c().getInt("pack-size", 12))) + ticks * 0.02;
            Vector slot = tl.toVector().add(new Vector(Math.cos(ang), 0, Math.sin(ang)).multiply(role == 3 ? 1.8 : 2.6));
            Vector want = slot.subtract(me.toVector()).setY(0);
            Vector push = new Vector();
            for (NullRod.Pair o : all.keySet()) {
                if (o == p || !o.wraith || !o.body.getWorld().equals(me.getWorld())) continue;
                Vector away = me.toVector().subtract(o.body.getLocation().toVector()).setY(0);
                double l = away.length();
                if (l > 0.01 && l < 1.4) push.add(away.multiply((1.4 - l) / l));
            }
            Vector v = p.brain.getVelocity();
            if (want.lengthSquared() > 0.04) want.normalize().multiply(0.09);
            p.brain.setVelocity(new Vector(v.getX() + want.getX() + push.getX() * 0.08, v.getY(), v.getZ() + want.getZ() + push.getZ() * 0.08));
        }

        // Crit hop with the mace, timed so the hit lands when the target can take damage.
        if (d < 3.4 && Math.abs(dy) < 2.5 && !s.critPending && s.hitCd <= 0 && hittable(t)) {
            s.critPending = true;
            s.critT = 6;
            if (p.brain.isOnGround()) p.brain.setVelocity(p.brain.getVelocity().setY(0.42));
        }
        if (s.critPending && --s.critT <= 0) {
            if (!hittable(t) && ++s.waitHit < 6) { s.critT = 1; return; } // wait for their i-frames to run out
            s.critPending = false;
            s.waitHit = 0;
            if (p.body.getLocation().distance(tl) < 3.8) {
                hit(p, t, true);
                s.hitCd = c().getInt("hit-cooldown-ticks", 16);
            }
        }
    }

    /** Can the target take damage right now? (Players/mobs ignore weaker hits for half a second after being hit.) */
    private static boolean hittable(LivingEntity t) {
        return t.getNoDamageTicks() <= t.getMaximumNoDamageTicks() / 2;
    }

    private int inAir(java.util.UUID owner) {
        int n = 0;
        for (Map.Entry<NullRod.Pair, St> en : all.entrySet())
            if (en.getValue().wraith && en.getKey().owner.equals(owner) && (en.getValue().mode == Mode.ASCEND || en.getValue().mode == Mode.DIVE)) n++;
        return n;
    }

    private static void hold(NullRod.Pair p, ItemStack it) {
        if (it == null) return;
        if (p.body.getEquipment().getItemInMainHand().getType() != it.getType()) p.body.getEquipment().setItemInMainHand(it.clone());
    }

    private boolean canRiptide(NullRod.Pair p) {
        if (c().getBoolean("riptide-anywhere", true)) return true;
        Location l = p.body.getLocation();
        return l.getBlock().isLiquid() || (l.getWorld().hasStorm() && l.getWorld().getHighestBlockYAt(l) <= l.getBlockY());
    }

    private void startLunge(NullRod.Pair p, St s, LivingEntity t) {
        s.mode = Mode.LUNGE;
        s.t = 0;
        p.manual = true;
        hold(p, s.spear);
        Vector aim = t.getLocation().add(t.getVelocity().clone().setY(0).multiply(4)).toVector().subtract(p.body.getLocation().toVector()).setY(0);
        s.dash = aim.lengthSquared() > 0.01 ? aim.normalize() : new Vector(1, 0, 0);
        World w = p.body.getWorld();
        w.playSound(p.body.getLocation(), Sound.ENTITY_PLAYER_ATTACK_SWEEP, 1f, 0.7f);
        w.playSound(p.body.getLocation(), Sound.ENTITY_WIND_CHARGE_WIND_BURST, 0.6f, 1.6f);
    }

    private void lunge(NullRod.Pair p, St s, LivingEntity t) {
        if (t == null || ++s.t > 12) { endDash(p, s, c().getInt("spear-cooldown-ticks", 70)); return; }
        Location me = p.body.getLocation();
        Vector to = t.getLocation().toVector().subtract(me.toVector()).setY(0);
        if (to.lengthSquared() > 0.01) s.dash = s.dash.clone().multiply(0.75).add(to.normalize().multiply(0.25)).normalize(); // slight steering
        double speed = c().getDouble("lunge-speed", 1.5);
        Location next = me.clone().add(s.dash.clone().multiply(speed));
        if (!free(next)) { endDash(p, s, c().getInt("spear-cooldown-ticks", 70)); return; }
        face(next, s.dash);
        p.body.teleport(next);
        next.getWorld().spawnParticle(Particle.SWEEP_ATTACK, next.clone().add(0, 1, 0), 1, 0, 0, 0, 0);
        if (next.distance(t.getLocation()) < 2.2) {
            double dmg = c().getDouble("spear-damage", 10.0) + speed * c().getDouble("lunge-bonus", 4.0);
            p.body.swingMainHand();
            t.damage(dmg, src(p));
            t.setFireTicks(Math.max(t.getFireTicks(), 120));
            t.setVelocity(t.getVelocity().add(s.dash.clone().multiply(1.1).setY(0.35)));
            next.getWorld().playSound(next, Sound.ENTITY_PLAYER_ATTACK_STRONG, 1f, 0.8f);
            next.getWorld().spawnParticle(Particle.CRIT, t.getLocation().add(0, 1, 0), 25, 0.3, 0.5, 0.3, 0.3);
            endDash(p, s, c().getInt("spear-cooldown-ticks", 70));
        }
    }

    private void startRiptide(NullRod.Pair p, St s, LivingEntity t) {
        s.mode = Mode.RIPTIDE;
        s.t = 0;
        p.manual = true;
        hold(p, s.trident);
        Vector aim = t.getLocation().add(0, 1.2, 0).toVector().subtract(p.body.getLocation().toVector());
        s.dash = aim.lengthSquared() > 0.01 ? aim.normalize().add(new Vector(0, 0.15, 0)).normalize() : new Vector(0, 1, 0);
        try { p.body.setPose(Pose.SPIN_ATTACK, true); } catch (Throwable ignored) { }
        p.body.getWorld().playSound(p.body.getLocation(), Sound.ITEM_TRIDENT_RIPTIDE_3, 1.2f, 1f);
    }

    private void riptide(NullRod.Pair p, St s, LivingEntity t) {
        if (t == null || ++s.t > 14) { endDash(p, s, c().getInt("riptide-cooldown-ticks", 120)); return; }
        Location me = p.body.getLocation();
        Vector to = t.getLocation().add(0, 1, 0).toVector().subtract(me.toVector());
        if (to.lengthSquared() > 0.01) s.dash = s.dash.clone().multiply(0.8).add(to.normalize().multiply(0.2)).normalize();
        double speed = c().getDouble("riptide-speed", 2.2);
        Location next = me.clone().add(s.dash.clone().multiply(speed));
        if (!free(next)) { endDash(p, s, c().getInt("riptide-cooldown-ticks", 120)); return; }
        face(next, s.dash);
        p.body.teleport(next);
        next.getWorld().spawnParticle(Particle.SPLASH, next.clone().add(0, 1, 0), 12, 0.3, 0.3, 0.3, 0.1);
        next.getWorld().spawnParticle(Particle.BUBBLE_POP, next.clone().add(0, 1, 0), 6, 0.3, 0.3, 0.3, 0.05);
        if (next.distance(t.getLocation().add(0, 1, 0)) < 2.3) {
            t.damage(c().getDouble("riptide-damage", 12.0), src(p));
            t.setVelocity(t.getVelocity().add(s.dash.clone().multiply(1.2).setY(0.6)));
            next.getWorld().playSound(next, Sound.ITEM_TRIDENT_HIT, 1.2f, 0.8f);
            endDash(p, s, c().getInt("riptide-cooldown-ticks", 120));
        }
    }

    private void endDash(NullRod.Pair p, St s, int cooldown) {
        if (s.mode == Mode.LUNGE) s.spearCd = cooldown; else s.riptideCd = cooldown;
        try { p.body.setPose(Pose.STANDING, false); } catch (Throwable ignored) { }
        s.mode = Mode.FIGHT;
        p.manual = false;
        hold(p, s.mace);
        if (p.brain.isValid() && p.body.isValid()) p.brain.teleport(p.body.getLocation());
    }

    private void throwTrident(NullRod.Pair p, St s, LivingEntity t) {
        hold(p, s.trident);
        Location eye = p.body.getLocation().add(0, 1.6, 0);
        double dist = eye.distance(t.getLocation());
        Vector aim = t.getLocation().add(0, 1, 0).add(t.getVelocity().clone().setY(0).multiply(dist / 2.5)).toVector().subtract(eye.toVector());
        Vector v = aim.normalize().multiply(2.5).add(new Vector(0, Math.min(0.5, dist / 80.0), 0));
        face(eye, v);
        p.body.swingMainHand();
        eye.getWorld().playSound(eye, Sound.ITEM_TRIDENT_THROW, 1f, 1f);
        org.bukkit.entity.Trident tr = eye.getWorld().spawn(eye.add(v.clone().normalize()), org.bukkit.entity.Trident.class, x -> {
            x.setShooter(p.body);
            x.setVelocity(v);
            x.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
            x.setDamage(c().getDouble("trident-damage", 10.0));
            x.setPersistent(false);
        });
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (tr.isValid()) tr.remove(); }, 50L); // "loyalty": it flies back
    }

    private static DamageSource src(NullRod.Pair p) {
        return DamageSource.builder(DamageType.MOB_ATTACK).withCausingEntity(p.body).withDirectEntity(p.body).build();
    }

    // ---------------------------------------------------------------- assassin (/scommander kill <player>)

    private static boolean huntable(Player v) {
        return v.isOnline() && v.getGameMode() != GameMode.CREATIVE && v.getGameMode() != GameMode.SPECTATOR;
    }

    private ConfigurationSection a() {
        ConfigurationSection s = c().getConfigurationSection("assassin");
        return s != null ? s : c().createSection("assassin");
    }

    private final Map<String, Long> recentMsgs = new HashMap<>();

    /** Message the owner (the same message only once every 3 s, so a pack of 12 doesn't spam). */
    private void tellOwner(NullRod.Pair p, String msg) {
        long now = System.currentTimeMillis();
        Long last = recentMsgs.put(p.owner + msg, now);
        if (last != null && now - last < 3000) return;
        if (recentMsgs.size() > 200) recentMsgs.values().removeIf(t -> now - t > 10000);
        Player o = p.owner == null ? null : Bukkit.getPlayer(p.owner);
        if (o != null) o.sendMessage(msg);
        else plugin.getLogger().info(msg.replaceAll("§.", ""));
    }

    private void sign(NullRod.Pair p, St s, Player victim) {
        use(p);
        s.contract = victim.getUniqueId();
        s.contractName = victim.getName();
        s.contractEnd = System.currentTimeMillis() + a().getLong("give-up-minutes", 10) * 60_000L;
        s.combo = 0;
    }

    /** Give the Supreme Commander a contract. Summons him first if needed. */
    String contract(Player owner, Player victim) {
        cur = sec("null-rod.supreme");
        NullRod.Pair p = null;
        for (NullRod.Pair x : all.keySet()) if (x.supreme && x.body.isValid() && x.owner.equals(owner.getUniqueId())) { p = x; break; }
        if (p == null) {
            p = rod.summonSupremeAt(owner, spot(victim, R().nextDouble() * Math.PI * 2, 0));
            if (p == null) return "§cCould not summon the Supreme Commander.";
        }
        St s = all.get(p);
        if (s == null) { s = new St(); all.put(p, s); }
        sign(p, s, victim);
        approach(p, s, victim, spot(victim, R().nextDouble() * Math.PI * 2, 0));
        return "§4The Supreme Commander accepted the contract on §f" + victim.getName() + "§4. He is coming in from "
                + a().getInt("distance", 100) + " blocks away...";
    }

    /** The whole Wraith pack takes the contract and flies in together from one side, in formation. */
    String wraithContract(Player owner, Player victim) {
        cur = sec("null-rod.wraith");
        List<NullRod.Pair> pack = rod.wraithsOf(owner.getUniqueId());
        double ang = R().nextDouble() * Math.PI * 2;
        if (pack.isEmpty()) {
            int n = c().getInt("pack-size", 12);
            for (int i = 0; i < n; i++) pack.add(rod.spawnWraith(owner, spot(victim, ang, i), i));
        }
        for (NullRod.Pair p : pack) {
            St s = all.get(p);
            if (s == null) continue;
            sign(p, s, victim);
            approach(p, s, victim, spot(victim, ang, s.idx));
        }
        return "§3The Wraith pack (" + pack.size() + ") accepted the contract on §f" + victim.getName() + "§3. They are coming in from "
                + a().getInt("distance", 100) + " blocks away...";
    }

    /** Call off contracts. The Supreme leaves; Wraiths fade away. */
    int cancel(java.util.UUID owner, boolean wraiths) {
        int n = 0;
        for (Map.Entry<NullRod.Pair, St> en : new ArrayList<>(all.entrySet())) {
            NullRod.Pair p = en.getKey();
            if (!p.owner.equals(owner) || p.wraith != wraiths || (!wraiths && en.getValue().contract == null)) continue;
            use(p);
            endFlight(p, en.getValue());
            all.remove(p);
            rod.removePair(p);
            n++;
        }
        return n;
    }

    List<String> contracts(java.util.UUID owner, boolean wraiths) {
        List<String> out = new ArrayList<>();
        int alive = 0;
        for (Map.Entry<NullRod.Pair, St> en : all.entrySet()) {
            NullRod.Pair p = en.getKey();
            if (!p.owner.equals(owner) || p.wraith != wraiths) continue;
            alive++;
            if (en.getValue().contract == null || (wraiths && !out.isEmpty())) continue;
            Player v = Bukkit.getPlayer(en.getValue().contract);
            String where = v == null ? "offline - waiting" : !v.getWorld().equals(p.body.getWorld()) ? "in another world"
                    : (int) v.getLocation().distance(p.body.getLocation()) + " blocks away";
            out.add("Target " + en.getValue().contractName + " (" + where + (wraiths ? "" : ", " + p.totems + " totems left") + ", " + en.getValue().mode.name().toLowerCase() + ")");
        }
        if (wraiths && alive > 0) out.add(0, alive + " Wraith(s) alive");
        return out;
    }

    /** A spot `distance` blocks from the victim, high in the sky. Pack members fly in a wide V. */
    private Location spot(Player v, double ang, int idx) {
        double side = idx == 0 ? 0 : ((idx % 2 == 0 ? 1 : -1) * ((idx + 1) / 2) * 0.05);
        double d = a().getDouble("distance", 100) + (idx + 1) / 2 * 3;
        Location l = v.getLocation().clone().add(Math.cos(ang + side) * d, 0, Math.sin(ang + side) * d);
        World w = l.getWorld();
        w.getChunkAt(l.getBlockX() >> 4, l.getBlockZ() >> 4); // make sure it is loaded
        double y = Math.max(v.getLocation().getY() + a().getDouble("height", 30), w.getHighestBlockYAt(l) + 12) + (idx % 3) * 2;
        l.setY(Math.min(y, w.getMaxHeight() - 3));
        face(l, v.getLocation().toVector().subtract(l.toVector()));
        return l;
    }

    /** Teleport 100 blocks out, put on the elytra and start flying in. */
    private void approach(NullRod.Pair p, St s, Player v) {
        approach(p, s, v, spot(v, R().nextDouble() * Math.PI * 2, s.wraith ? s.idx : 0));
    }

    private void approach(NullRod.Pair p, St s, Player v, Location start) {
        endFlight(p, s);
        if (s.wraith) hold(p, s.mace);
        p.manual = true;
        EntityEquipment eq = p.body.getEquipment();
        if (s.chest == null) {
            s.chest = eq.getChestplate();
            ItemStack ely = new ItemStack(Material.ELYTRA);
            ely.addUnsafeEnchantment(Enchantment.UNBREAKING, 3);
            eq.setChestplate(ely);
        }
        World from = p.body.getWorld();
        from.spawnParticle(Particle.REVERSE_PORTAL, p.body.getLocation().add(0, 1, 0), 60, 0.4, 1, 0.4, 0.1);
        p.body.teleport(start);
        p.brain.teleport(start);
        if (s.wraith) start.getWorld().spawnParticle(Particle.SOUL_FIRE_FLAME, start.clone().add(0, 1, 0), 30, 0.3, 0.8, 0.3, 0.05);
        else start.getWorld().strikeLightningEffect(start);
        glide(p, true);
        s.mode = Mode.INBOUND;
        s.t = 0;
    }

    private void inbound(NullRod.Pair p, St s, LivingEntity t) {
        if (t == null) { endFlight(p, s); return; }
        s.t++;
        Location me = p.body.getLocation();
        Location goal = t.getLocation().add(0, c().getDouble("dive-height", 18), 0);
        Vector to = goal.toVector().subtract(me.toVector());
        double flat = Math.hypot(to.getX(), to.getZ());
        if (flat < 14 || s.t > 20 * 30) { startDive(p, s); return; } // close enough: mace dive
        double speed = a().getDouble("flight-speed", 1.4);
        Vector dir = to.clone().normalize();
        Location next = me.clone().add(dir.clone().multiply(speed));
        if (!free(next)) next = me.clone().add(0, 1.2, 0); // mountain in the way: climb
        face(next, dir);
        p.body.teleport(next);
        next.getWorld().spawnParticle(Particle.CLOUD, next.clone().add(0, 0.8, 0), 2, 0.1, 0.1, 0.1, 0.01);
        if (s.t % 20 == 0) next.getWorld().playSound(next, Sound.ITEM_ELYTRA_FLYING, 0.8f, 1.3f);
    }

    /** Loot waiting for owners who were offline when the job was done. */
    private final Map<java.util.UUID, List<ItemStack>> pendingLoot = new HashMap<>();

    /** Victim died: grab their loot into shulker boxes, fly back to the owner and hand it over. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onVictimDeath(org.bukkit.event.entity.PlayerDeathEvent e) {
        java.util.UUID victim = e.getPlayer().getUniqueId();
        Map<java.util.UUID, List<NullRod.Pair>> crews = new HashMap<>(); // owner -> who did the job
        for (Map.Entry<NullRod.Pair, St> en : all.entrySet())
            if (en.getValue().contract != null && en.getValue().contract.equals(victim))
                crews.computeIfAbsent(en.getKey().owner, k -> new ArrayList<>()).add(en.getKey());
        if (crews.isEmpty()) return;
        // the loot (only once, to the first owner)
        List<ItemStack> loot = new ArrayList<>();
        if (!e.getKeepInventory()) {
            for (ItemStack it : e.getDrops()) if (it != null && !it.getType().isAir()) loot.add(it.clone());
            e.getDrops().clear();
        }
        boolean first = true;
        for (Map.Entry<java.util.UUID, List<NullRod.Pair>> crew : crews.entrySet()) {
            List<NullRod.Pair> team = crew.getValue();
            boolean wraiths = team.get(0).wraith;
            String who = wraiths ? "§3The Wraiths" : "§4The Supreme Commander";
            List<ItemStack> boxes = first ? box(loot, e.getPlayer().getName(), wraiths) : List.of();
            first = false;
            for (NullRod.Pair p : team) { St s = all.get(p); if (s != null) s.contract = null; }
            tellOwner(team.get(0), who + " §7killed §f" + e.getPlayer().getName() + "§7"
                    + (boxes.isEmpty() ? (e.getKeepInventory() ? " (keepInventory is on: no loot)." : ".") : " and is bringing back the loot..."));
            Bukkit.getScheduler().runTaskLater(plugin, () -> returnHome(crew.getKey(), team, boxes, e.getPlayer().getName()), 30L);
        }
    }

    /** Pack items into shulker boxes (27 each). Shulker boxes from the loot are handed over as they are. */
    private static List<ItemStack> box(List<ItemStack> loot, String victim, boolean wraiths) {
        List<ItemStack> out = new ArrayList<>(), rest = new ArrayList<>();
        for (ItemStack it : loot) if (org.bukkit.Tag.SHULKER_BOXES.isTagged(it.getType())) out.add(it); else rest.add(it);
        for (int i = 0; i < rest.size(); i += 27) {
            ItemStack box = new ItemStack(wraiths ? Material.BLUE_SHULKER_BOX : Material.BLACK_SHULKER_BOX);
            org.bukkit.inventory.meta.BlockStateMeta meta = (org.bukkit.inventory.meta.BlockStateMeta) box.getItemMeta();
            org.bukkit.block.ShulkerBox sb = (org.bukkit.block.ShulkerBox) meta.getBlockState();
            sb.getInventory().setContents(rest.subList(i, Math.min(rest.size(), i + 27)).toArray(new ItemStack[0]));
            meta.setBlockState(sb);
            meta.displayName(net.kyori.adventure.text.Component.text("Loot of " + victim, wraiths
                    ? net.kyori.adventure.text.format.NamedTextColor.BLUE : net.kyori.adventure.text.format.NamedTextColor.DARK_RED)
                    .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
            box.setItemMeta(meta);
            out.add(box);
        }
        return out;
    }

    /** Teleport back next to the owner and hand over the loot. They stay with the owner afterwards. */
    private void returnHome(java.util.UUID ownerId, List<NullRod.Pair> team, List<ItemStack> boxes, String victim) {
        Player o = Bukkit.getPlayer(ownerId);
        int i = 0;
        for (NullRod.Pair p : team) {
            if (!p.body.isValid()) continue;
            St s = all.get(p);
            if (s != null) { use(p); if (s.mode == Mode.LUNGE || s.mode == Mode.RIPTIDE) endDash(p, s, 40); endFlight(p, s); }
            if (o == null) continue;
            double a = i++ * Math.PI * 2 / Math.max(1, team.size());
            Location l = o.getLocation().add(Math.cos(a) * 2.5, 0, Math.sin(a) * 2.5);
            if (!free(l)) l = o.getLocation();
            face(l, o.getLocation().toVector().subtract(l.toVector()));
            p.body.getWorld().spawnParticle(Particle.REVERSE_PORTAL, p.body.getLocation().add(0, 1, 0), 40, 0.3, 1, 0.3, 0.1);
            p.body.teleport(l);
            p.brain.teleport(l);
            l.getWorld().spawnParticle(p.wraith ? Particle.SOUL_FIRE_FLAME : Particle.PORTAL, l.clone().add(0, 1, 0), 30, 0.3, 0.8, 0.3, 0.05);
        }
        if (boxes.isEmpty()) return;
        if (o == null) {
            pendingLoot.computeIfAbsent(ownerId, k -> new ArrayList<>()).addAll(boxes);
            return;
        }
        give(o, boxes, victim, team.get(0).wraith);
    }

    private void give(Player o, List<ItemStack> boxes, String victim, boolean wraiths) {
        for (ItemStack left : o.getInventory().addItem(boxes.toArray(new ItemStack[0])).values())
            o.getWorld().dropItemNaturally(o.getLocation(), left);
        o.playSound(o.getLocation(), Sound.BLOCK_SHULKER_BOX_CLOSE, 1f, 1f);
        o.sendMessage((wraiths ? "§3The Wraiths" : "§4The Supreme Commander") + " §7brought you §f" + victim + "§7's loot ("
                + boxes.size() + " shulker box" + (boxes.size() == 1 ? "" : "es") + ").");
    }

    @EventHandler
    public void onOwnerJoin(org.bukkit.event.player.PlayerJoinEvent e) {
        List<ItemStack> boxes = pendingLoot.remove(e.getPlayer().getUniqueId());
        if (boxes != null) Bukkit.getScheduler().runTaskLater(plugin, () -> give(e.getPlayer(), boxes, "your victims", false), 40L);
    }

    /** Tell the owner when the Supreme Commander or a Wraith is killed (after all totems). */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPairDeath(org.bukkit.event.entity.EntityDeathEvent e) {
        NullRod.Pair p = rod.pairOfBody(e.getEntity().getUniqueId());
        if (p == null || !(p.supreme || p.wraith)) return;
        Entity k = e.getDamageSource().getCausingEntity();
        String by = k != null ? (k instanceof Player kp ? kp.getName() : k.getName())
                : e.getDamageSource().getDamageType().getKey().getKey().replace('_', ' ');
        St s = all.get(p);
        String job = s != null && s.contract != null ? " §7(contract on §f" + s.contractName + "§7 failed)" : "";
        if (p.supreme) {
            tellOwner(p, "§4Your Supreme Commander was killed by §f" + by + job + "§4.");
        } else {
            int left = 0;
            for (NullRod.Pair x : rod.wraithsOf(p.owner)) if (x != p && x.body.getHealth() > 0) left++;
            tellOwner(p, left > 0 ? "§3A Wraith was killed by §f" + by + "§3. " + left + " left." + job
                    : "§3Your whole Wraith pack was wiped out by §f" + by + "§3." + job);
        }
    }

    // ---------------------------------------------------------------- totems

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onHurt(EntityDamageEvent e) {
        NullRod.Pair p = rod.pairOfBody(e.getEntity().getUniqueId());
        if (p == null || !(p.supreme || p.wraith) || p.totems <= 0) return;
        if (e.getFinalDamage() < p.body.getHealth()) return;
        e.setCancelled(true);
        p.totems--;
        p.body.setHealth(Math.max(1, maxHp(p) * 0.25));
        try { p.body.playEffect(EntityEffect.valueOf("PROTECTED_FROM_DEATH")); }
        catch (Throwable ex) { try { p.body.playEffect(EntityEffect.valueOf("TOTEM_RESURRECT")); } catch (Throwable ignored) { } }
        World w = p.body.getWorld();
        w.spawnParticle(Particle.TOTEM_OF_UNDYING, p.body.getLocation().add(0, 1, 0), 80, 0.5, 1, 0.5, 0.5);
        w.playSound(p.body.getLocation(), Sound.ITEM_TOTEM_USE, 1f, 1f);
        p.body.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 900, 1));
        p.body.addPotionEffect(new PotionEffect(PotionEffectType.ABSORPTION, 100, 1));
        p.body.addPotionEffect(new PotionEffect(PotionEffectType.FIRE_RESISTANCE, 800, 0));
    }

    // ---------------------------------------------------------------- helpers

    private static double maxHp(NullRod.Pair p) {
        var a = p.body.getAttribute(Attribute.MAX_HEALTH);
        return a != null ? a.getValue() : 20;
    }

    private static boolean free(Location l) {
        return l.getBlock().isPassable() && l.clone().add(0, 1, 0).getBlock().isPassable();
    }

    private static boolean headroom(Location l, int blocks) {
        for (int i = 2; i < 2 + blocks; i++) if (!l.clone().add(0, i, 0).getBlock().isPassable()) return false;
        return true;
    }

    private static void face(Location l, Vector dir) {
        if (dir.lengthSquared() < 0.0001) return;
        l.setDirection(dir);
    }

    private static void glide(NullRod.Pair p, boolean on) {
        try { p.body.setGliding(on); } catch (Throwable ignored) { }
        try { p.body.setPose(on ? Pose.FALL_FLYING : Pose.STANDING, on); } catch (Throwable ignored) { }
    }

    /** Put back his chestplate if the plugin stops mid-flight. */
    void cleanup() {
        for (Map.Entry<NullRod.Pair, St> en : all.entrySet())
            if (en.getValue().chest != null && en.getKey().body.isValid()) en.getKey().body.getEquipment().setChestplate(en.getValue().chest);
        all.clear();
    }
}
