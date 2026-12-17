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

    enum Mode { FIGHT, ASCEND, DIVE, INBOUND }

    static final class St {
        Mode mode = Mode.FIGHT;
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

    private ConfigurationSection c() {
        ConfigurationSection s = plugin.getConfig().getConfigurationSection("null-rod.supreme");
        return s != null ? s : plugin.getConfig().createSection("null-rod.supreme");
    }

    void add(NullRod.Pair p) { all.put(p, new St()); }

    private static final ThreadLocalRandom R() { return ThreadLocalRandom.current(); }

    // ---------------------------------------------------------------- main loop

    private void tick() {
        for (Map.Entry<NullRod.Pair, St> en : new ArrayList<>(all.entrySet())) {
            NullRod.Pair p = en.getKey();
            St s = en.getValue();
            if (!p.body.isValid() || !p.brain.isValid()) {
                all.remove(p);
                if (s.contract != null) tellOwner(p, "§4Your assassin was defeated by §f" + s.contractName + "§4.");
                continue;
            }
            if (s.contract != null) {
                Player v = Bukkit.getPlayer(s.contract);
                if (System.currentTimeMillis() > s.contractEnd) {
                    tellOwner(p, "§4The assassin gave up on §f" + s.contractName + "§4 (took too long).");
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
                    "__________ smashed " + t.getName() + " from " + (int) h + " blocks: " + (int) dmg + " damage",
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

    // ---------------------------------------------------------------- assassin (/scommander kill <player>)

    private static boolean huntable(Player v) {
        return v.isOnline() && v.getGameMode() != GameMode.CREATIVE && v.getGameMode() != GameMode.SPECTATOR;
    }

    private ConfigurationSection a() {
        ConfigurationSection s = c().getConfigurationSection("assassin");
        return s != null ? s : c().createSection("assassin");
    }

    private void tellOwner(NullRod.Pair p, String msg) {
        Player o = p.owner == null ? null : Bukkit.getPlayer(p.owner);
        if (o != null) o.sendMessage(msg);
        else plugin.getLogger().info(msg.replaceAll("§.", ""));
    }

    /** Give the Supreme Commander a contract. Summons him first if needed. */
    String contract(Player owner, Player victim) {
        NullRod.Pair p = null;
        for (NullRod.Pair x : all.keySet()) if (x.body.isValid() && x.owner.equals(owner.getUniqueId())) { p = x; break; }
        if (p == null) {
            p = rod.summonSupremeAt(owner, spot(victim));
            if (p == null) return "§cCould not summon the Supreme Commander.";
        }
        St s = all.get(p);
        if (s == null) { s = new St(); all.put(p, s); }
        s.contract = victim.getUniqueId();
        s.contractName = victim.getName();
        s.contractEnd = System.currentTimeMillis() + a().getLong("give-up-minutes", 10) * 60_000L;
        s.combo = 0;
        approach(p, s, victim);
        return "§4The Supreme Commander accepted the contract on §f" + victim.getName() + "§4. He is coming in from "
                + a().getInt("distance", 100) + " blocks away...";
    }

    int cancel(java.util.UUID owner) {
        int n = 0;
        for (Map.Entry<NullRod.Pair, St> en : new ArrayList<>(all.entrySet())) {
            if (en.getValue().contract == null || !en.getKey().owner.equals(owner)) continue;
            endFlight(en.getKey(), en.getValue());
            all.remove(en.getKey());
            rod.removePair(en.getKey());
            n++;
        }
        return n;
    }

    List<String> contracts(java.util.UUID owner) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<NullRod.Pair, St> en : all.entrySet())
            if (en.getValue().contract != null && en.getKey().owner.equals(owner)) {
                Player v = Bukkit.getPlayer(en.getValue().contract);
                String where = v == null ? "offline - waiting" : !v.getWorld().equals(en.getKey().body.getWorld()) ? "in another world"
                        : (int) v.getLocation().distance(en.getKey().body.getLocation()) + " blocks away";
                out.add(en.getValue().contractName + " (" + where + ", " + en.getKey().totems + " totems left, " + en.getValue().mode.name().toLowerCase() + ")");
            }
        return out;
    }

    /** A spot `distance` blocks from the victim, high in the sky. */
    private Location spot(Player v) {
        double ang = R().nextDouble() * Math.PI * 2, d = a().getDouble("distance", 100);
        Location l = v.getLocation().clone().add(Math.cos(ang) * d, 0, Math.sin(ang) * d);
        World w = l.getWorld();
        w.getChunkAt(l.getBlockX() >> 4, l.getBlockZ() >> 4); // make sure it is loaded
        double y = Math.max(v.getLocation().getY() + a().getDouble("height", 30), w.getHighestBlockYAt(l) + 12);
        l.setY(Math.min(y, w.getMaxHeight() - 3));
        face(l, v.getLocation().toVector().subtract(l.toVector()));
        return l;
    }

    /** Teleport 100 blocks out, put on the elytra and start flying in. */
    private void approach(NullRod.Pair p, St s, Player v) {
        endFlight(p, s);
        Location start = spot(v);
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
        start.getWorld().strikeLightningEffect(start);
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

    @EventHandler
    public void onVictimDeath(org.bukkit.event.entity.PlayerDeathEvent e) {
        for (Map.Entry<NullRod.Pair, St> en : new ArrayList<>(all.entrySet())) {
            St s = en.getValue();
            if (s.contract == null || !s.contract.equals(e.getPlayer().getUniqueId())) continue;
            NullRod.Pair p = en.getKey();
            tellOwner(p, "§4Contract complete: §f" + s.contractName + " §4is dead.");
            s.contract = null;
            if (a().getBoolean("leave-after-kill", true)) {
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (!p.body.isValid()) return;
                    endFlight(p, s);
                    all.remove(p);
                    p.body.getWorld().strikeLightningEffect(p.body.getLocation());
                    rod.removePair(p);
                }, 40L);
            }
        }
    }

    // ---------------------------------------------------------------- totems

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onHurt(EntityDamageEvent e) {
        NullRod.Pair p = rod.pairOfBody(e.getEntity().getUniqueId());
        if (p == null || !p.supreme || p.totems <= 0) return;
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
