package winter.orbitalwolves;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.potion.PotionType;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

/**
 * The brain of normal Nulls and Royal Guards ("soldiers").
 *
 * Every legion has jobs: swordsmen (crit jumps timed to the enemy's damage frames), shield blockers (stand
 * between the enemy and you, block hits from the front), archers (keep their distance and shoot), medics
 * (heal hurt soldiers) and the mace Commander (leads, leap-smashes). In a fight they surround the enemy in a
 * ring: only the closest few fight, the rest wait in an outer ring and swap in, so nobody runs into anybody.
 * Hurt soldiers step back, eat a golden apple and a fresh one takes their place. When there is no fight they
 * walk behind you in rows. Orders: left-click a target with the rod, sneak + left-click to switch
 * follow / guard / stay, or /nullrod follow|stay|guard|attack <player>|calm.
 * They pillar up to enemies on towers, dig down to enemies in holes and break through walls.
 * Workers that get hit fight back and call a mini legion, which leaves when the attacker is dead.
 */
final class SquadAI implements Listener {

    enum Role { SWORD, SHIELD, ARCHER, MEDIC, COMMANDER }
    enum Order { FOLLOW, STAY, GUARD }

    static final List<String> ORDERS = List.of("follow", "stay", "guard", "attack", "calm", "trust", "untrust", "trusted");

    static final class S {
        Role role;
        int idx;
        boolean bodyguard, critPending, retreating, leaping, wasAir, elite, windJump, windAir;
        int windCd = 40, windJumpCd = 60;
        ItemStack mace;
        int hitCd, critT, waitHit, wtap, gappleCd, pearlCd = 60, shootCd, healCd, leapCd = 80, workCd, stuck, strafeDir = 1, strafeT;
        long retreatUntil, shieldDownUntil;
        double lastD = 999, peak;
        ItemStack sword, bow;
    }

    static final class Army {
        Order order = Order.FOLLOW;
        Location post;
        LivingEntity focus;
        long focusUntil, weakUntil;
    }

    private final OrbitalWolves plugin;
    private final NullRod rod;
    private final NamespacedKey pearlKey;
    private final Map<NullRod.Pair, S> all = new HashMap<>();
    private final Map<String, Army> armies = new HashMap<>();
    private final Map<UUID, Long> backupCd = new HashMap<>();
    private int ticks;

    SquadAI(OrbitalWolves plugin, NullRod rod) {
        this.plugin = plugin;
        this.rod = rod;
        this.pearlKey = new NamespacedKey(plugin, "squad_pearl");
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 2L, 1L);
    }

    ConfigurationSection cfg() {
        ConfigurationSection c = rod.cfg().getConfigurationSection("squad");
        return c != null ? c : rod.cfg().createSection("squad");
    }

    private static ThreadLocalRandom R() { return ThreadLocalRandom.current(); }

    private static String key(NullRod.Pair p) { return p.realm != null ? p.owner + ":g:" + p.realm : p.owner + (p.royal ? ":r" : ":n"); }

    /** The job shown under the name (Shield, Archer, Medic, Elite...) or null. */
    String job(NullRod.Pair p) {
        S s = all.get(p);
        if (s == null) return null;
        if (s.elite) return "Elite";
        return switch (s.role) { case SHIELD -> "Shield"; case ARCHER -> "Archer"; case MEDIC -> "Medic"; default -> null; };
    }

    /** Totem of NULL right-click: follow -> guard -> stay. */
    void cycleOrder(Player o) {
        Army a = armies.computeIfAbsent(o.getUniqueId() + ":n", x -> new Army());
        a.order = switch (a.order) { case FOLLOW -> Order.GUARD; case GUARD -> Order.STAY; case STAY -> Order.FOLLOW; };
        if (a.order == Order.STAY) a.post = o.getLocation().clone();
        o.sendActionBar(Component.text("NULL: " + orderText(a.order), NamedTextColor.DARK_PURPLE));
    }

    private Army army(NullRod.Pair p) { return armies.computeIfAbsent(key(p), k -> new Army()); }

    private List<NullRod.Pair> members(String key) {
        List<NullRod.Pair> out = new ArrayList<>();
        for (NullRod.Pair p : all.keySet()) if (key(p).equals(key) && p.body.isValid()) out.add(p);
        return out;
    }

    // ---------------------------------------------------------------- joining: pick a job and its gear

    void add(NullRod.Pair p) {
        if (!cfg().getBoolean("enabled", true)) return;
        S s = new S();
        List<NullRod.Pair> army = members(key(p));
        s.idx = army.size();
        int[] n = new int[Role.values().length];
        int commanders = 0, guards = 0;
        for (NullRod.Pair o : army) {
            S x = all.get(o);
            n[x.role.ordinal()]++;
            if (o.commander) commanders++;
            if (x.bodyguard) guards++;
        }
        if (p.commander) s.role = Role.COMMANDER;
        else {
            int size = army.size() + 1 - commanders;
            if (cfg().getBoolean("medic", true) && army.size() >= 3 && n[Role.MEDIC.ordinal()] < Math.max(1, commanders)) s.role = Role.MEDIC;
            else {
                double ws = cfg().getDouble("roles.sword", 0.6), wsh = cfg().getDouble("roles.shield", 0.15), wa = cfg().getDouble("roles.archer", 0.2);
                double dS = ws * size - n[Role.SWORD.ordinal()], dSh = wsh * size - n[Role.SHIELD.ordinal()], dA = wa * size - n[Role.ARCHER.ordinal()];
                s.role = dS >= dSh && dS >= dA ? Role.SWORD : dA >= dSh ? Role.ARCHER : Role.SHIELD;
            }
        }
        if (p.royal && !p.commander && (s.role == Role.SWORD || s.role == Role.SHIELD) && guards < cfg().getInt("bodyguards", 3)) s.bodyguard = true;
        // Elite Nulls: wind charges + a mace for wind-jump smashes
        if (!p.royal && !p.commander && s.role == Role.SWORD && R().nextDouble() < cfg().getDouble("elite-chance", 0.15)) {
            s.elite = true;
            p.elite = true;
            s.mace = gear(Material.MACE, Enchantment.DENSITY, 5, Enchantment.BREACH, 4, Enchantment.WIND_BURST, 3, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1);
        }
        var eq = p.body.getEquipment();
        s.sword = eq.getItemInMainHand() == null ? null : eq.getItemInMainHand().clone();
        switch (s.role) {
            case SHIELD -> eq.setItemInOffHand(gear(Material.SHIELD, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1));
            case ARCHER -> {
                s.bow = gear(Material.BOW, Enchantment.POWER, 5, Enchantment.FLAME, 1, Enchantment.INFINITY, 1, Enchantment.UNBREAKING, 3);
                eq.setItemInMainHand(s.bow.clone());
            }
            case MEDIC -> {
                ItemStack pot = new ItemStack(Material.SPLASH_POTION);
                if (pot.getItemMeta() instanceof PotionMeta pm) { pm.setBasePotionType(PotionType.STRONG_HEALING); pot.setItemMeta(pm); }
                eq.setItemInMainHand(pot);
            }
            default -> { }
        }
        try { eq.setDropChance(EquipmentSlot.OFF_HAND, 0f); } catch (Throwable ignored) { }
        try {
            String job = s.elite ? "Elite" : switch (s.role) {
                case SWORD -> s.bodyguard ? "Bodyguard" : null;
                case SHIELD -> s.bodyguard ? "Bodyguard" : "Shield";
                case ARCHER -> "Archer";
                case MEDIC -> "Medic";
                case COMMANDER -> null;
            };
            if (job != null && !p.royal) p.body.setDescription(Component.text(job, s.elite ? NamedTextColor.DARK_PURPLE : NamedTextColor.GRAY));
            else if (job != null) p.body.setDescription(Component.text("Royal " + job, NamedTextColor.GOLD));
        } catch (Throwable ignored) { }
        s.leapCd = 40 + R().nextInt(60);
        p.noBite = true; // this brain does the hitting
        all.put(p, s);
    }

    private static ItemStack gear(Material m, Object... enchLevels) {
        ItemStack it = new ItemStack(m);
        for (int i = 0; i + 1 < enchLevels.length; i += 2) it.addUnsafeEnchantment((Enchantment) enchLevels[i], (Integer) enchLevels[i + 1]);
        return it;
    }

    private void hold(NullRod.Pair p, ItemStack it) {
        if (it != null && rod.survival != null && rod.survival.cfg().getBoolean("gear-breaks", true)) { rod.survival.hold(p, it); return; }
        if (it == null) return;
        if (p.body.getEquipment().getItemInMainHand().getType() != it.getType()) p.body.getEquipment().setItemInMainHand(it.clone());
    }

    // ---------------------------------------------------------------- main loop

    private void tick() {
        ticks++;
        long now = System.currentTimeMillis();
        // formation order per army: Commanders first, then by number
        Map<String, List<NullRod.Pair>> rows = new HashMap<>();
        for (var it = all.entrySet().iterator(); it.hasNext(); ) {
            var en = it.next();
            if (!en.getKey().body.isValid() || !en.getKey().brain.isValid()) { it.remove(); continue; }
            if (!en.getValue().bodyguard) rows.computeIfAbsent(key(en.getKey()), k -> new ArrayList<>()).add(en.getKey());
        }
        for (List<NullRod.Pair> l : rows.values())
            l.sort(Comparator.comparing((NullRod.Pair x) -> !x.commander).thenComparingInt(x -> all.get(x).idx));

        for (Map.Entry<NullRod.Pair, S> en : new ArrayList<>(all.entrySet())) {
            NullRod.Pair p = en.getKey();
            S s = en.getValue();
            if (s.hitCd > 0) s.hitCd--;
            if (s.gappleCd > 0) s.gappleCd--;
            if (s.pearlCd > 0) s.pearlCd--;
            if (s.shootCd > 0) s.shootCd--;
            if (s.healCd > 0) s.healCd--;
            if (s.leapCd > 0) s.leapCd--;
            if (s.workCd > 0) s.workCd--;
            if (s.windCd > 0) s.windCd--;
            if (s.windJumpCd > 0) s.windJumpCd--;
            Army a = army(p);
            if (a.focus != null && (!a.focus.isValid() || a.focus.isDead() || now > a.focusUntil)) a.focus = null;
            // backup Nulls leave when the Worker's attacker is dead or gone
            if (p.backupFor != null) {
                Entity b = Bukkit.getEntity(p.backupFor);
                if (!(b instanceof LivingEntity le) || le.isDead() || !le.getWorld().equals(p.body.getWorld())
                        || le.getLocation().distanceSquared(p.body.getLocation()) > 96 * 96) { rod.removePair(p); continue; }
                if (p.brain.getTarget() != le) p.brain.setTarget(le);
            }
            Player owner = Bukkit.getPlayer(p.owner);
            try {
                LivingEntity t = target(p, s, a, owner);
                if (t == null) idle(p, s, a, owner, rows.get(key(p)));
                else fight(p, s, a, t, owner, now);
            } catch (Throwable ex) {
                plugin.getLogger().warning("[squad] AI error: " + ex);
                p.manual = false;
            }
        }
        if (physics() || ticks % 5 == 0) workerDefense(now);
    }

    // ---------------------------------------------------------------- who to fight

    private boolean valid(NullRod.Pair p, Entity e, double range) {
        if (!(e instanceof LivingEntity t) || !t.isValid() || t.isDead() || !t.getWorld().equals(p.body.getWorld())) return false;
        if (p.realm != null && rod.guards != null) { if (!rod.guards.validTarget(p, t)) return false; } // guards: enemies of their realm only
        else if (rod.friendlyTo(p, t)) return false;
        if (t instanceof Player pl && (pl.getGameMode() == GameMode.CREATIVE || pl.getGameMode() == GameMode.SPECTATOR)) return false;
        return range <= 0 || t.getLocation().distanceSquared(p.body.getLocation()) < range * range;
    }

    private LivingEntity target(NullRod.Pair p, S s, Army a, Player owner) {
        LivingEntity t = valid(p, p.brain.getTarget(), 96) ? (LivingEntity) p.brain.getTarget() : null;
        if (p.realm != null) { // Realm Guard: whoever is at war with the realm (or hostile) inside it
            if (t == null && (ticks + s.idx) % 10 == 0 && rod.guards != null) {
                t = rod.guards.findEnemy(p);
                if (t == null) t = callForHelp(p);
            }
            if (t != null && p.brain.getTarget() != t) p.brain.setTarget(t);
            if (t == null && p.brain.getTarget() != null && !valid(p, p.brain.getTarget(), 96)) p.brain.setTarget(null);
            return t;
        }
        if (a.focus != null && valid(p, a.focus, 0)) t = a.focus;                          // your order comes first
        if (t == null && (ticks + s.idx) % 10 == 0) {
            LivingEntity g = rod.supremeAI.generalTarget(p.owner);                       // the general's target
            if (valid(p, g, 48)) t = g;
            if (t == null) t = callForHelp(p);                                          // a packmate's fight
            if (t == null) t = postIntruder(p, a);                                      // a stranger at your guard post
            if (t == null && a.order == Order.GUARD && owner != null && owner.getWorld().equals(p.body.getWorld())) {
                double best = 12 * 12;                                                  // guard: hostile mobs near you
                for (Entity e : owner.getNearbyEntities(12, 6, 12))
                    if (e instanceof Enemy && valid(p, e, 0) && e.getLocation().distanceSquared(owner.getLocation()) < best) {
                        best = e.getLocation().distanceSquared(owner.getLocation());
                        t = (LivingEntity) e;
                    }
            }
        }
        if (s.bodyguard && t != null && owner != null && owner.getWorld().equals(t.getWorld())
                && t.getLocation().distanceSquared(owner.getLocation()) > 10 * 10) t = null; // bodyguards never leave you
        if (t != null && p.brain.getTarget() != t) p.brain.setTarget(t);
        if (t == null && p.brain.getTarget() != null && !valid(p, p.brain.getTarget(), 96)) p.brain.setTarget(null);
        return t;
    }

    /** One soldier is fighting: everyone of the same owner close by joins on the same enemy. */
    private LivingEntity callForHelp(NullRod.Pair p) {
        double r = cfg().getDouble("help-radius", 24);
        LivingEntity best = null;
        double bd = r * r;
        for (NullRod.Pair o : all.keySet()) {
            if (o == p || !o.owner.equals(p.owner) || !o.body.getWorld().equals(p.body.getWorld())) continue;
            if ((o.realm == null) != (p.realm == null)) continue; // guards help guards, your army helps your army
            double d = o.body.getLocation().distanceSquared(p.body.getLocation());
            if (d >= bd) continue;
            Entity t = o.brain.getTarget();
            if (valid(p, t, 40)) { bd = d; best = (LivingEntity) t; }
        }
        return best;
    }

    // ---------------------------------------------------------------- no fight: formation

    private void idle(NullRod.Pair p, S s, Army a, Player owner, List<NullRod.Pair> row) {
        p.manual = true;
        s.retreating = false;
        if (s.role == Role.ARCHER || s.role == Role.SWORD || s.role == Role.SHIELD) hold(p, s.role == Role.ARCHER ? s.bow : s.sword);
        if (p.realm != null) { // Realm Guard: patrol, owner or not
            Location slot = rod.guards == null ? null : rod.guards.patrolSlot(p, row);
            if (slot == null || !slot.getWorld().equals(p.body.getWorld())) { if (physics()) rod.legs.brake(p); return; }
            Vector face = slot.getDirection().setY(0);
            if (face.lengthSquared() < 0.01) face = new Vector(0, 0, 1);
            if (physics()) {
                double d = slot.distance(p.body.getLocation());
                boolean lead = rod.guards.isLeader(p, row);
                if (rod.legs.walkTo(p, slot, lead ? 1.5 : 0.6, rod.legs.speed(p, !lead && d > 4))) Legs.face(p, face);
            } else walk(p, s, slot, face, 0.3);
            return;
        }
        Location base;
        Vector fwd;
        if (a.order == Order.STAY && a.post != null) {
            base = a.post;
            fwd = a.post.getDirection().setY(0);
        } else {
            if (owner == null) return; // owner offline: wait where they are
            base = owner.getLocation();
            fwd = base.getDirection().setY(0);
        }
        if (!base.getWorld().equals(p.body.getWorld())) {
            if (owner != null && a.order != Order.STAY) { Location l = base.clone(); p.body.teleport(l); p.brain.teleport(l); }
            return;
        }
        if (fwd.lengthSquared() < 0.01) fwd = new Vector(0, 0, 1);
        fwd.normalize();
        Vector right = new Vector(-fwd.getZ(), 0, fwd.getX());
        Location slot;
        Vector face = fwd.clone();
        if (s.bodyguard) { // right next to you
            int g = s.idx % 3;
            slot = g == 0 ? base.clone().add(right.clone().multiply(1.6)) : g == 1 ? base.clone().add(right.clone().multiply(-1.6))
                    : base.clone().subtract(fwd.clone().multiply(1.6));
        } else {
            int i = row == null ? 0 : Math.max(0, row.indexOf(p));
            int total = row == null ? 1 : row.size();
            if (a.order == Order.GUARD) { // ring around you, facing out
                double rad = 3 + total / 10.0;
                double ang = i * Math.PI * 2 / Math.max(1, total);
                Vector out = new Vector(Math.cos(ang), 0, Math.sin(ang));
                slot = base.clone().add(out.clone().multiply(rad));
                face = out;
            } else { // rows behind you (or the post), Commander in front
                int w = Math.max(1, cfg().getInt("formation-width", 4));
                double sp = cfg().getDouble("formation-spacing", 1.7);
                int r = i / w, c = i % w;
                int inRow = Math.min(w, total - r * w);
                slot = base.clone().subtract(fwd.clone().multiply(2.8 + r * sp)).add(right.clone().multiply((c - (inRow - 1) / 2.0) * sp));
            }
        }
        walk(p, s, slot, face, 0.5, true);
    }

    /** Walk the body over the ground toward a spot; teleport if very far. */
    private void walk(NullRod.Pair p, S s, Location slot, Vector face, double maxSpeed) { walk(p, s, slot, face, maxSpeed, false); }

    private void walk(NullRod.Pair p, S s, Location slot, Vector face, double maxSpeed, boolean tp) {
        Location me = p.body.getLocation();
        Vector to = slot.toVector().subtract(me.toVector()).setY(0);
        double d = to.length();
        if (physics() && !(tp && d > 64)) {
            if (rod.legs.walkTo(p, slot, 0.45, rod.legs.speed(p, d > 6 || maxSpeed > 0.45))) Legs.face(p, face);
            return;
        }
        if (tp && (d > 28 || Math.abs(slot.getY() - me.getY()) > 12)) {
            Location g = SupremeAI.ground(slot.clone(), slot.getY());
            Location safe = Legs.safeSpot(SupremeAI.free(g) ? g : slot, 6); // never inside a wall
            if (safe != null) g = safe; else if (!SupremeAI.free(g)) g = slot.clone();
            SupremeAI.face(g, face);
            p.body.teleport(g);
            p.body.getWorld().spawnParticle(Particle.PORTAL, g.clone().add(0, 1, 0), 15, 0.3, 0.8, 0.3, 0.3);
            return;
        }
        if (d < 0.35) {
            Location f = me.clone();
            SupremeAI.face(f, face);
            if (Math.abs(f.getYaw() - me.getYaw()) > 3) p.body.teleport(f);
            settle(p);
            return;
        }
        double speed = Math.min(maxSpeed, Math.max(0.12, d * 0.25));
        Location g = SupremeAI.step(me.clone().add(to.multiply(speed / d)), me.getY());
        if (g == null) {
            Location up = me.clone().add(0, 1.1, 0);
            if (SupremeAI.free(up) && ++s.stuck < 40) g = up;
            else if (tp) { s.stuck = 0; g = SupremeAI.ground(slot.clone(), slot.getY()); }
            else return;
        } else s.stuck = 0;
        SupremeAI.face(g, d > 1.5 ? to : face);
        p.body.teleport(g);
    }

    /** Standing still: drop to the ground if floating. */
    private void settle(NullRod.Pair p) {
        if (physics()) return; // gravity does it
        Location me = p.body.getLocation();
        if (me.clone().add(0, -0.1, 0).getBlock().isPassable()) {
            Location g = SupremeAI.step(me, me.getY());
            if (g != null && g.getY() < me.getY()) p.body.teleport(g);
        }
    }

    // ---------------------------------------------------------------- fight

    private void fight(NullRod.Pair p, S s, Army a, LivingEntity t, Player owner, long now) {
        Location me = p.body.getLocation(), tl = t.getLocation();
        Vector flat = tl.toVector().subtract(me.toVector()).setY(0);
        double d = flat.length(), dy = tl.getY() - me.getY();
        Vector dir = d > 0.01 ? flat.clone().multiply(1 / d) : new Vector(1, 0, 0);
        double max = SupremeAI.maxHp(p);

        // Hurt: step back, eat, let a fresh one take the spot.
        if (!s.retreating && p.body.getHealth() < max * cfg().getDouble("retreat-below", 0.3) && s.role != Role.COMMANDER) {
            s.retreating = true;
            s.retreatUntil = now + 8000;
            if (s.gappleCd <= 0) { s.gappleCd = cfg().getInt("gapple-cooldown-seconds", 30) * 20; eat(p); }
        }
        if (s.retreating) {
            if (p.body.getHealth() > max * 0.7 || now > s.retreatUntil) s.retreating = false;
            else {
                p.manual = true;
                NullRod.Pair medic = null;
                double md = 24 * 24;
                for (var en : all.entrySet()) {
                    NullRod.Pair o = en.getKey();
                    if (en.getValue().role != Role.MEDIC || !o.owner.equals(p.owner) || !o.body.getWorld().equals(me.getWorld())) continue;
                    double dd = o.body.getLocation().distanceSquared(me);
                    if (dd < md) { md = dd; medic = o; }
                }
                if (medic != null && medic.body.getLocation().distanceSquared(tl) > 36) { walk(p, s, medic.body.getLocation(), dir, 0.4); return; } // run to the medic
                Vector away = me.toVector().subtract(tl.toVector()).setY(0);
                if (away.lengthSquared() < 0.01) away = dir.clone().multiply(-1);
                walk(p, s, tl.clone().add(away.normalize().multiply(9)), dir, 0.4);
                return;
            }
        }
        if (s.role == Role.COMMANDER && p.body.getHealth() < max * 0.35 && s.gappleCd <= 0) {
            s.gappleCd = cfg().getInt("gapple-cooldown-seconds", 30) * 20;
            eat(p);
        }
        if (s.role == Role.COMMANDER && rod.tactics != null) rod.tactics.commander(p, t, d); // potions, totems, webs, pearls

        // Far away: pearl in.
        if (d > cfg().getDouble("pearl-distance", 20) && s.pearlCd <= 0 && s.role != Role.ARCHER && s.role != Role.MEDIC) {
            s.pearlCd = cfg().getInt("pearl-cooldown-seconds", 10) * 20;
            throwPearl(p, t);
        }

        if (s.elite && elite(p, s, t, d, dy, dir)) return;

        switch (s.role) {
            case ARCHER -> { archer(p, s, t, d, dir); return; }
            case MEDIC -> { medic(p, s, t, d, dir, owner); return; }
            default -> { }
        }

        // Enemy up on a pillar / down in a hole / behind a wall: build, dig, break.
        int rank = rank(p, t);
        if (dy > 2.5 && d < 8 && physics() && rod.legs.windClimb(p, tl)) return; // wind charge up to them
        if (rank < 2 && dy > 2.5 && d < 5 && cfg().getBoolean("build-up", true)) { pillar(p, s, t, d, dir); return; }
        if (rank < 2 && dy < -2.5 && d < 5 && cfg().getBoolean("dig-down", true)) { dig(p, s, t, d, dir); return; }
        if (rank < 3 && d < 10 && cfg().getBoolean("break-walls", true)) {
            if (d > s.lastD - 0.05 && d > 2.5) s.stuck++; else s.stuck = Math.max(0, s.stuck - 2);
            s.lastD = d;
            if (s.stuck > 40 && !p.body.hasLineOfSight(t)) { breach(p, s, t); return; }
        }

        boolean front = s.role == Role.COMMANDER || rank < cfg().getInt("max-close", 6);
        if (!front) { // outer ring: walk around the fight, ready to swap in
            p.manual = true;
            hold(p, s.sword);
            double ang = s.idx * 2.4 + ticks * 0.01;
            Location slot = tl.clone().add(Math.cos(ang) * cfg().getDouble("outer-ring", 5.5), 0, Math.sin(ang) * cfg().getDouble("outer-ring", 5.5));
            walk(p, s, slot, dir, 0.35);
            return;
        }
        p.manual = false;
        hold(p, s.sword);

        // Commander: leap and smash the ground (mace).
        if (s.role == Role.COMMANDER) {
            if (s.leaping) {
                if (!grounded(p)) { s.wasAir = true; s.peak = Math.max(s.peak, p.body.getLocation().getY()); }
                else if (s.wasAir) {
                    p.body.setFallDistance(0);
                    double bonus = Math.min(plugin.getConfig().getDouble("commander-ai.max-smash-bonus", 16), Tactics.maceBonus(s.peak - p.body.getLocation().getY()));
                    smash(p, t, bonus);
                    s.leaping = false; s.wasAir = false;
                }
                else if (s.leapCd < cfg().getInt("leap-cooldown-seconds", 7) * 20 - 30) s.leaping = false; // never took off
            } else if (s.leapCd <= 0 && d > 3.5 && d < 12 && Math.abs(dy) < 4 && grounded(p)) {
                s.leaping = true;
                s.wasAir = false;
                s.leapCd = cfg().getInt("leap-cooldown-seconds", 7) * 20;
                s.peak = me.getY();
                if (rod.tactics != null) rod.tactics.leaping(p);
                p.body.swingOffHand(); // wind charge at the feet
                p.body.getWorld().spawnParticle(Particle.GUST_EMITTER_SMALL, me, 1);
                bvel(p, dir.clone().multiply(Math.min(1.2, d * 0.12)).setY(plugin.getConfig().getDouble("commander-ai.leap-power", 1.1)));
                p.body.getWorld().playSound(me, Sound.ENTITY_WIND_CHARGE_WIND_BURST, 1f, 0.8f);
            }
        }

        // Spot in the ring. Shields stand between the enemy and you; the Supreme diving = make room.
        if (d < 8) {
            double ringR = cfg().getDouble("ring", 2.3) * (rod.supremeAI.divingOn(p.owner, t) ? 1.6 : 1.0);
            double ang;
            if (s.role == Role.SHIELD && p.realm == null && owner != null && owner.getWorld().equals(tl.getWorld()))
                ang = Math.atan2(owner.getLocation().getZ() - tl.getZ(), owner.getLocation().getX() - tl.getX()) + ((s.idx % 3) - 1) * 0.6;
            else {
                if (--s.strafeT <= 0) { s.strafeDir = -s.strafeDir; s.strafeT = 20 + R().nextInt(30); }
                ang = s.idx * (Math.PI * 2 / Math.max(1, cfg().getInt("max-close", 6))) + ticks * 0.025 * s.strafeDir;
                if (cfg().getBoolean("flank", true) && s.idx % 3 != 0) { // most go round the back, where the enemy can't see them
                    Vector look = tl.getDirection().setY(0);
                    if (look.lengthSquared() > 0.01) ang = Math.atan2(-look.getZ(), -look.getX()) + ((s.idx % 5) - 2) * 0.45 + Math.sin(ticks * 0.03 + s.idx) * 0.25;
                }
            }
            Vector slot = tl.toVector().add(new Vector(Math.cos(ang), 0, Math.sin(ang)).multiply(ringR));
            Vector want = slot.subtract(me.toVector()).setY(0);
            Vector push = new Vector();
            for (NullRod.Pair o : all.keySet()) {
                if (o == p || !o.body.getWorld().equals(me.getWorld())) continue;
                Vector away = me.toVector().subtract(o.body.getLocation().toVector()).setY(0);
                double l = away.length();
                if (l > 0.01 && l < 1.3) push.add(away.multiply((1.3 - l) / l));
            }
            if (want.lengthSquared() > 0.04) want.normalize().multiply(0.1);
            if (s.wtap > 0) { s.wtap--; want = dir.clone().multiply(-0.12); } // W-tap: step back after a hit
            Vector v = cvel(p);
            bvel(p, new Vector(v.getX() + want.getX() + push.getX() * 0.09, v.getY(), v.getZ() + want.getZ() + push.getZ() * 0.09));
        }

        // Crit: jump, then hit on the way down - timed for when the enemy can take damage.
        if (d < 3.3 && Math.abs(dy) < 2.2 && !s.critPending && s.hitCd <= 0 && SupremeAI.hittable(t)) {
            s.critPending = true;
            s.critT = 6;
            if (grounded(p)) bvel(p, cvel(p).setY(0.42));
        }
        if (s.critPending && --s.critT <= 0) {
            if (!SupremeAI.hittable(t) && ++s.waitHit < 6) { s.critT = 1; return; }
            s.critPending = false;
            s.waitHit = 0;
            if (p.body.getLocation().distance(tl) < 3.6) {
                hit(p, t);
                int cd = cfg().getInt("hit-cooldown-ticks", 12) + (s.role == Role.SHIELD ? 4 : 0) + (now < a.weakUntil ? 8 : 0);
                s.hitCd = cd;
                s.wtap = 4;
            }
        }
    }

    /** Elite Null: throws wind charges from range, wind-jumps up close and smashes down with a mace. true = handled this tick. */
    private boolean elite(NullRod.Pair p, S s, LivingEntity t, double d, double dy, Vector dir) {
        World w = p.body.getWorld();
        if (s.windJump) { // in the air after a wind jump: mace out, smash on landing
            p.manual = true;
            hold(p, s.mace);
            if (!grounded(p)) { s.windAir = true; Vector v = cvel(p); bvel(p, new Vector(v.getX() * 0.9 + dir.getX() * 0.04, v.getY(), v.getZ() * 0.9 + dir.getZ() * 0.04)); return true; }
            if (s.windAir) {
                p.body.setFallDistance(0);
                if (d < 4) smash(p, t);
            }
            s.windJump = false; s.windAir = false;
            hold(p, s.sword);
            return false;
        }
        boolean limited = rod.survival == null || rod.survival.useLimited(p, "wind");
        if (d < 4.5 && Math.abs(dy) < 2 && s.windJumpCd <= 0 && grounded(p) && limited) {
            s.windJumpCd = cfg().getInt("elite-jump-cooldown-ticks", 120);
            s.windJump = true; s.windAir = false;
            bvel(p, dir.clone().multiply(0.25).setY(cfg().getDouble("elite-jump-power", 1.25)));
            w.playSound(p.body.getLocation(), Sound.ENTITY_WIND_CHARGE_WIND_BURST, 1f, 1f);
            w.spawnParticle(Particle.GUST_EMITTER_SMALL, p.body.getLocation(), 1);
            p.body.swingOffHand();
            return true;
        }
        if (d > 4 && d < 16 && s.windCd <= 0 && p.body.hasLineOfSight(t)) {
            if (rod.survival != null && !rod.survival.useLimited(p, "wind")) return false;
            s.windCd = cfg().getInt("elite-wind-cooldown-ticks", 70);
            Location eye = p.body.getEyeLocation();
            Vector aim = t.getLocation().add(0, 0.4, 0).toVector().subtract(eye.toVector()).normalize().multiply(1.5);
            try {
                org.bukkit.entity.WindCharge wc = p.body.launchProjectile(org.bukkit.entity.WindCharge.class, aim);
                wc.setPersistent(false);
            } catch (Throwable ignored) { }
            w.playSound(eye, Sound.ENTITY_WIND_CHARGE_THROW, 1f, 1f);
            p.body.swingOffHand();
        }
        return false;
    }

    /** Terrain: a hit near lava / a big drop / deep water pushes the enemy that way. */
    private Vector hazardPush(LivingEntity t) {
        if (!cfg().getBoolean("use-terrain", true)) return null;
        Block feet = t.getLocation().getBlock();
        Vector best = null;
        for (int dx = -3; dx <= 3; dx++) for (int dz = -3; dz <= 3; dz++) {
            if (dx == 0 && dz == 0) continue;
            Block b = feet.getRelative(dx, 0, dz), below = b.getRelative(0, -1, 0);
            boolean lava = b.getType() == Material.LAVA || below.getType() == Material.LAVA;
            boolean drop = b.isPassable() && below.isPassable() && below.getRelative(0, -1, 0).isPassable() && below.getRelative(0, -2, 0).isPassable()
                    && below.getRelative(0, -3, 0).isPassable();
            if (!lava && !drop) continue;
            Vector v = new Vector(dx, 0, dz);
            if (best == null || v.lengthSquared() < best.lengthSquared()) best = v;
        }
        return best == null ? null : best.normalize();
    }

    private void hit(NullRod.Pair p, LivingEntity t) {        if (rod.tactics != null) rod.tactics.axeBreak(p, t); // shield up: axe it down first
        double dmg = (p.damage >= 0 ? p.damage : rod.cfg().getDouble("damage", 17.0)) * cfg().getDouble("crit-multiplier", 1.0) * Survival.handFactor(p)
                * (p.body.hasPotionEffect(org.bukkit.potion.PotionEffectType.STRENGTH) ? 1.2 : 1.0);
        p.body.swingMainHand();
        t.damage(dmg, DamageSource.builder(DamageType.MOB_ATTACK).withCausingEntity(p.body).withDirectEntity(p.body).build());
        t.setFireTicks(Math.max(t.getFireTicks(), 160));
        Vector kb = t.getLocation().toVector().subtract(p.body.getLocation().toVector()).setY(0);
        Vector haz = hazardPush(t);
        if (haz != null) t.setVelocity(t.getVelocity().add(haz.multiply(0.75).setY(0.32))); // into the lava / off the edge
        else if (kb.lengthSquared() > 0.001) t.setVelocity(t.getVelocity().add(kb.normalize().multiply(0.45).setY(0.3)));
        World w = t.getWorld();
        w.spawnParticle(Particle.CRIT, t.getLocation().add(0, 1, 0), 12, 0.3, 0.5, 0.3, 0.3);
        w.playSound(t.getLocation(), Sound.ENTITY_PLAYER_ATTACK_CRIT, 0.8f, 1f);
        if (p.commander) {
            w.playSound(t.getLocation(), Sound.ITEM_MACE_SMASH_GROUND, 1.2f, 1f);
            t.setVelocity(t.getVelocity().add(new Vector(0, 0.6, 0)));
        }
    }

    /** Commander lands a leap: shockwave hits the enemy and hostile mobs around. */
    private void smash(NullRod.Pair p, LivingEntity t) { smash(p, t, 0); }

    /** bonus = extra damage from how far it fell (mace). */
    private void smash(NullRod.Pair p, LivingEntity t, double bonus) {
        Location at = p.body.getLocation();
        World w = at.getWorld();
        w.playSound(at, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, 2f, 0.8f);
        w.spawnParticle(Particle.EXPLOSION, at.clone().add(0, 0.3, 0), 4, 1, 0.2, 1, 0);
        double dmg = cfg().getDouble("smash-damage", 14.0) + bonus;
        for (Entity e : w.getNearbyEntities(at, 3.5, 2.5, 3.5)) {
            if (!(e instanceof LivingEntity le) || (e != t && !(e instanceof Enemy)) || !valid(p, le, 0)) continue;
            le.damage(dmg, DamageSource.builder(DamageType.MOB_ATTACK).withCausingEntity(p.body).withDirectEntity(p.body).build());
            Vector kb = le.getLocation().toVector().subtract(at.toVector()).setY(0);
            le.setVelocity(le.getVelocity().add((kb.lengthSquared() > 0.01 ? kb.normalize().multiply(0.6) : new Vector()).setY(0.8)));
        }
    }

    /** How many soldiers of this owner on the same enemy are closer to it. */
    private int rank(NullRod.Pair p, LivingEntity t) {
        double mine = p.body.getLocation().distanceSquared(t.getLocation());
        int n = 0;
        for (Map.Entry<NullRod.Pair, S> en : all.entrySet()) {
            NullRod.Pair o = en.getKey();
            S x = en.getValue();
            if (o == p || x.retreating || x.role == Role.ARCHER || x.role == Role.MEDIC || o.brain.getTarget() != t) continue;
            if (o.body.getWorld().equals(t.getWorld()) && o.body.getLocation().distanceSquared(t.getLocation()) < mine) n++;
        }
        return n;
    }

    // ---------------------------------------------------------------- archer and medic

    private void archer(NullRod.Pair p, S s, LivingEntity t, double d, Vector dir) {
        p.manual = true;
        if (d < 3) { // too close: sword and step back
            hold(p, s.sword);
            if (s.hitCd <= 0 && SupremeAI.hittable(t)) { hit(p, t); s.hitCd = 14; }
            walk(p, s, t.getLocation().clone().subtract(dir.clone().multiply(6)), dir, 0.35);
            return;
        }
        hold(p, s.bow);
        double ang = s.idx * 2.1 + ticks * 0.008, rad = 10;
        Location slot = t.getLocation().clone().add(Math.cos(ang) * rad, 0, Math.sin(ang) * rad);
        if (d > 7 && d < 16) {
            Vector look = t.getEyeLocation().toVector().subtract(p.body.getEyeLocation().toVector());
            if (physics()) { rod.legs.brake(p); Legs.face(p, look); }
            else { Location f = p.body.getLocation(); SupremeAI.face(f, look); p.body.teleport(f); settle(p); }
        }
        else walk(p, s, slot, dir, 0.35);
        if (s.shootCd <= 0 && d < 40 && p.body.hasLineOfSight(t) && (rod.survival == null || rod.survival.take(p, "arrow"))) {
            s.shootCd = cfg().getInt("shoot-cooldown-ticks", 28);
            Location eye = p.body.getEyeLocation();
            double dist = eye.distance(t.getEyeLocation());
            Vector aim = t.getLocation().add(0, t.getHeight() * 0.6, 0).add(t.getVelocity().clone().setY(0).multiply(dist / 2.6))
                    .toVector().subtract(eye.toVector());
            Vector v = aim.normalize().multiply(2.8).add(new Vector(0, dist / 140.0, 0));
            Arrow ar = p.body.launchProjectile(Arrow.class, v);
            ar.setCritical(true);
            ar.setDamage(cfg().getDouble("arrow-damage", 6.0));
            ar.setFireTicks(100);
            ar.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
            ar.setPersistent(false);
            p.body.getWorld().playSound(eye, Sound.ENTITY_ARROW_SHOOT, 1f, 1f);
            Bukkit.getScheduler().runTaskLater(plugin, () -> { if (ar.isValid()) ar.remove(); }, 100L);
        }
    }

    private void medic(NullRod.Pair p, S s, LivingEntity t, double d, Vector dir, Player owner) {
        p.manual = true;
        if (d < 2.5 && s.hitCd <= 0 && SupremeAI.hittable(t)) {
            p.body.swingMainHand();
            t.damage(5, DamageSource.builder(DamageType.MOB_ATTACK).withCausingEntity(p.body).withDirectEntity(p.body).build());
            s.hitCd = 16;
        }
        // stand behind the fight, on your side
        Vector back = owner != null && owner.getWorld().equals(t.getWorld())
                ? owner.getLocation().toVector().subtract(t.getLocation().toVector()).setY(0) : dir.clone().multiply(-1);
        if (back.lengthSquared() < 0.01) back = dir.clone().multiply(-1);
        walk(p, s, t.getLocation().clone().add(back.normalize().multiply(7)), dir, 0.35);
        if (s.healCd > 0) return;
        // heal the most hurt soldier (or you) within 16 blocks
        LivingEntity best = null;
        double worst = 0.95;
        for (NullRod.Pair o : all.keySet()) {
            if (!o.owner.equals(p.owner) || !o.body.getWorld().equals(p.body.getWorld()) || o.body.getLocation().distanceSquared(p.body.getLocation()) > 16 * 16) continue;
            double f = o.body.getHealth() / SupremeAI.maxHp(o);
            if (f < worst) { worst = f; best = o.body; }
        }
        if (owner != null && owner.getWorld().equals(p.body.getWorld()) && owner.getLocation().distanceSquared(p.body.getLocation()) < 16 * 16) {
            var mh = owner.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
            double f = owner.getHealth() / (mh != null ? mh.getValue() : 20);
            if (f < 0.6 && f < worst + 0.2) best = owner;
        }
        if (best == null) return;
        s.healCd = cfg().getInt("heal-cooldown-ticks", 60);
        var mh = best.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
        double amount = best instanceof Player ? cfg().getDouble("heal-amount", 8.0) / 2 : cfg().getDouble("heal-amount", 8.0);
        best.setHealth(Math.min(mh != null ? mh.getValue() : 20, best.getHealth() + amount));
        p.body.swingMainHand();
        Location bl = best.getLocation().add(0, 1, 0);
        best.getWorld().spawnParticle(Particle.HEART, bl, 6, 0.4, 0.5, 0.4, 0);
        best.getWorld().spawnParticle(Particle.SPLASH, bl, 25, 0.4, 0.5, 0.4, 0.1);
        best.getWorld().playSound(bl, Sound.ENTITY_SPLASH_POTION_BREAK, 1f, 1.2f);
    }

    // ---------------------------------------------------------------- reaching enemies: pillar, dig, breach

    private Material buildBlock(World w) {
        Material m = Material.matchMaterial(cfg().getString("build-block", "COBBLESTONE"));
        if (w.getEnvironment() == World.Environment.NETHER) return Material.NETHERRACK;
        return m != null && m.isBlock() && m.isSolid() ? m : Material.COBBLESTONE;
    }

    private static boolean breakable(Block b) {
        Material m = b.getType();
        if (m.isAir() || b.isLiquid()) return false;
        float h = m.getHardness();
        return h >= 0 && h < 50;
    }

    /** Enemy on a tower: stand next to it and pillar up block by block. */
    private void pillar(NullRod.Pair p, S s, LivingEntity t, double d, Vector dir) {
        p.manual = true;
        hold(p, s.sword);
        Location me = p.body.getLocation();
        if (d > 1.8) { // get next to the tower
            Location next = t.getLocation().getBlock().getLocation().add(0.5, 0, 0.5).subtract(dir.clone().multiply(1.0));
            next.setY(me.getY());
            walk(p, s, next, dir, 0.35);
            return;
        }
        if (s.workCd > 0) return;
        s.workCd = 6;
        Block feet = me.getBlock();
        Location up = feet.getLocation().add(0.5, 1, 0.5);
        if (!feet.isPassable() || !SupremeAI.free(up)) { // ceiling: break it
            Block head = feet.getRelative(BlockFace.UP, 2);
            if (breakable(head)) head.breakNaturally();
            return;
        }
        if (physics()) {
            if (!p.body.isOnGround()) { s.workCd = 1; return; }
            if (rod.survival != null && !rod.survival.take(p, "block")) return; // out of blocks
            rod.legs.vel(p, new Vector(0, 0.42, 0)); // jump...
            Legs.face(p, new Vector(dir.getX(), -3, dir.getZ()));
            Bukkit.getScheduler().runTaskLater(plugin, () -> { // ...and place the block under the feet at the top
                if (!p.body.isValid() || !feet.isPassable() || !p.body.getLocation().getBlock().getRelative(BlockFace.UP).isPassable()) return;
                if (p.body.getLocation().getY() < feet.getY() + 1.0) return;
                p.body.swingMainHand();
                feet.setType(buildBlock(feet.getWorld()));
                feet.getWorld().playSound(feet.getLocation(), Sound.BLOCK_STONE_PLACE, 1f, 1f);
            }, 5L);
            return;
        }
        p.body.swingMainHand();
        feet.setType(buildBlock(me.getWorld()));
        me.getWorld().playSound(me, Sound.BLOCK_STONE_PLACE, 1f, 1f);
        SupremeAI.face(up, dir);
        p.body.teleport(up);
    }

    /** Enemy in a hole: dig straight down next to them (or drop in). */
    private void dig(NullRod.Pair p, S s, LivingEntity t, double d, Vector dir) {
        p.manual = true;
        hold(p, s.sword);
        Location me = p.body.getLocation();
        if (d > 1.8) {
            Location next = t.getLocation().getBlock().getLocation().add(0.5, 0, 0.5).subtract(dir.clone().multiply(1.0));
            next.setY(me.getY());
            walk(p, s, next, dir, 0.35);
            return;
        }
        if (s.workCd > 0) return;
        s.workCd = 8;
        Block below = me.getBlock().getRelative(BlockFace.DOWN);
        if (below.isPassable()) { if (!physics()) p.body.teleport(me.clone().add(0, -1, 0)); return; }
        if (!breakable(below)) return;
        p.body.swingMainHand();
        below.getWorld().playSound(below.getLocation(), Sound.BLOCK_STONE_BREAK, 1f, 1f);
        below.breakNaturally(new ItemStack(Material.NETHERITE_PICKAXE));
        if (!physics()) p.body.teleport(me.clone().add(0, -1, 0));
    }

    /** Can't get through: break the first block between them and the enemy. */
    private void breach(NullRod.Pair p, S s, LivingEntity t) {
        p.manual = true;
        hold(p, s.sword);
        if (s.workCd > 0) return;
        s.workCd = 10;
        Location eye = p.body.getEyeLocation();
        Vector to = t.getEyeLocation().toVector().subtract(eye.toVector());
        RayTraceResult r = eye.getWorld().rayTraceBlocks(eye, to.clone().normalize(), to.length(), FluidCollisionMode.NEVER, true);
        Block b = r != null ? r.getHitBlock() : null;
        if (b == null) { s.stuck = 0; p.manual = false; return; }
        if (!breakable(b)) { s.stuck = 0; return; }
        p.body.swingMainHand();
        b.getWorld().playSound(b.getLocation(), Sound.BLOCK_STONE_BREAK, 1f, 1f);
        b.breakNaturally(new ItemStack(Material.NETHERITE_PICKAXE));
        Block below = b.getRelative(BlockFace.DOWN);
        if (breakable(below) && Math.abs(below.getY() - p.body.getLocation().getBlockY()) < 1) below.breakNaturally(new ItemStack(Material.NETHERITE_PICKAXE));
        if (s.stuck > 200) s.stuck = 0;
    }

    // ---------------------------------------------------------------- tricks

    /** Weapons this soldier carries (dropped on death). */
    List<ItemStack> carried(NullRod.Pair p) {
        S s = all.get(p);
        List<ItemStack> out = new ArrayList<>();
        if (s == null) return out;
        if (s.sword != null) out.add(s.sword);
        if (s.bow != null) out.add(s.bow);
        return out;
    }

    private boolean physics() { return plugin.getConfig().getBoolean("survival.physics", true); }
    private void bvel(NullRod.Pair p, Vector v) { if (!physics()) bvel(p, v); else if (!Legs.hurt(p)) rod.legs.vel(p, v); }
    private Vector cvel(NullRod.Pair p) { return physics() ? p.body.getVelocity() : cvel(p); }
    private boolean grounded(NullRod.Pair p) { return physics() ? p.body.isOnGround() : grounded(p); }

    private void eat(NullRod.Pair p) {
        if (rod.survival != null && !rod.survival.gapple(p)) return; // none left
        World w = p.body.getWorld();
        for (int i = 0; i < 4; i++)
            Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.body.isValid()) w.playSound(p.body.getLocation(), Sound.ENTITY_GENERIC_EAT, 1f, 1f); }, i * 4L);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.body.isValid()) return;
            p.body.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 100, 1));
            p.body.addPotionEffect(new PotionEffect(PotionEffectType.ABSORPTION, 2400, 0));
            w.playSound(p.body.getLocation(), Sound.ENTITY_PLAYER_BURP, 1f, 1f);
        }, 16L);
    }

    private void throwPearl(NullRod.Pair p, LivingEntity t) {
        if (rod.survival != null && !rod.survival.take(p, "pearl")) return; // out of pearls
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
        Location l = pearl.getLocation();
        if (e.getHitBlock() != null && e.getHitBlockFace() != null) l = e.getHitBlock().getRelative(e.getHitBlockFace()).getLocation().add(0.5, 0, 0.5);
        if (!SupremeAI.free(l)) return;
        l.setYaw(p.body.getLocation().getYaw());
        p.brain.teleport(l);
        p.body.teleport(l);
        l.getWorld().spawnParticle(Particle.PORTAL, l.clone().add(0, 1, 0), 50, 0.3, 0.8, 0.3, 0.6);
        l.getWorld().playSound(l, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 0.7f);
        if (physics()) { p.body.setFallDistance(0); p.body.damage(5, DamageSource.builder(DamageType.FALL).build()); }
    }

    /** Side-step arrows shot by the enemy they are fighting (shields just block instead). */
    @EventHandler(ignoreCancelled = true)
    public void onShot(ProjectileLaunchEvent e) {
        if (!(e.getEntity() instanceof AbstractArrow) || !(e.getEntity().getShooter() instanceof LivingEntity shooter)) return;
        if (rod.pairOfBody(shooter.getUniqueId()) != null) return;
        for (Map.Entry<NullRod.Pair, S> en : all.entrySet()) {
            NullRod.Pair p = en.getKey();
            if (p.manual || en.getValue().role == Role.SHIELD || p.brain.getTarget() != shooter || !grounded(p) || R().nextDouble() > 0.6) continue;
            Vector to = p.body.getLocation().toVector().subtract(shooter.getLocation().toVector()).setY(0);
            if (to.lengthSquared() < 0.01) continue;
            to.normalize();
            int side = R().nextBoolean() ? 1 : -1;
            bvel(p, new Vector(-to.getZ() * side, 0, to.getX() * side).multiply(0.7).setY(0.3));
        }
    }

    // ---------------------------------------------------------------- damage rules: shields, bodyguards, friendly arrows

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        Entity src = e.getDamager() instanceof Projectile pr && pr.getShooter() instanceof Entity sh ? sh : e.getDamager();

        // Your own soldiers' arrows never hurt you.
        if (e.getDamager() instanceof Projectile) {
            NullRod.Pair shooter = rod.pairOfBody(src.getUniqueId());
            if (shooter != null && rod.friendlyTo(shooter, e.getEntity())) { e.setCancelled(true); return; }
        }

        // Shield blockers block hits from the front (an axe knocks the shield down for 5 s).
        NullRod.Pair v = rod.pairOfBody(e.getEntity().getUniqueId());
        S vs = v == null ? null : all.get(v);
        if (vs != null && vs.role == Role.SHIELD && !rod.friendlyTo(v, src)) {
            long now = System.currentTimeMillis();
            Vector look = v.body.getLocation().getDirection().setY(0);
            Vector toA = src.getLocation().toVector().subtract(v.body.getLocation().toVector()).setY(0);
            // the shield blocks everything except hits from straight behind (and axes)
            boolean front = look.lengthSquared() < 0.01 || toA.lengthSquared() < 0.01 || look.normalize().dot(toA.normalize()) > cfg().getDouble("shield-cover", -0.5);
            if (front && now > vs.shieldDownUntil) {
                boolean axe = !(e.getDamager() instanceof Projectile) && src instanceof LivingEntity la && la.getEquipment() != null
                        && la.getEquipment().getItemInMainHand().getType().name().endsWith("_AXE");
                if (axe) {
                    vs.shieldDownUntil = now + 5000;
                    v.body.getWorld().playSound(v.body.getLocation(), Sound.ITEM_SHIELD_BREAK, 1f, 1f);
                } else if (R().nextDouble() < cfg().getDouble("shield-block-chance", 1.0)) {
                    e.setCancelled(true);
                    v.body.getWorld().playSound(v.body.getLocation(), Sound.ITEM_SHIELD_BLOCK, 1f, 1f);
                    if (src instanceof LivingEntity la && !(src instanceof Player pl && pl.getGameMode() == GameMode.CREATIVE)) v.brain.setTarget(la);
                    if (e.getDamager() instanceof Projectile pr) pr.remove();
                    return;
                }
            }
        }

        // Bodyguards jump in front of hits aimed at you.
        if (e.getEntity() instanceof Player owner && !(e.getDamager() instanceof Projectile) && src instanceof LivingEntity attacker
                && !rod.isFriendly(owner.getUniqueId(), attacker)) {
            for (Map.Entry<NullRod.Pair, S> en : all.entrySet()) {
                NullRod.Pair g = en.getKey();
                if (!en.getValue().bodyguard || !g.owner.equals(owner.getUniqueId()) || !g.body.getWorld().equals(owner.getWorld())
                        || g.body.getLocation().distanceSquared(owner.getLocation()) > 3.5 * 3.5) continue;
                g.brain.setTarget(attacker);
                if (R().nextDouble() < cfg().getDouble("bodyguard-intercept-chance", 0.4)) {
                    e.setCancelled(true);
                    double dmg = e.getDamage();
                    Bukkit.getScheduler().runTask(plugin, () -> { if (g.body.isValid()) g.body.damage(dmg, attacker); });
                    g.body.swingOffHand();
                    owner.getWorld().playSound(owner.getLocation(), Sound.ITEM_SHIELD_BLOCK, 1f, 0.8f);
                    owner.sendActionBar(Component.text("Your bodyguard took the hit!", NamedTextColor.GOLD));
                    return;
                }
            }
        }
    }

    /** Owner hits something holding a Null/Royal rod: the whole army focuses it. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onOwnerStrike(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player o) || !(e.getEntity() instanceof LivingEntity t)) return;
        if (rod.isFriendly(o.getUniqueId(), t)) return; // you hit one of your own: the army doesn't turn on it
        ItemStack h = o.getInventory().getItemInMainHand();
        boolean royal = rod.isRoyalRod(h);
        if (!royal && !rod.isRod(h)) return;
        focus(o, t, royal);
    }

    /** Left-click with the rod: order an attack on what you look at. Sneak + left-click: follow / guard / stay. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onLeftClick(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.LEFT_CLICK_AIR && e.getAction() != Action.LEFT_CLICK_BLOCK) return;
        Player o = e.getPlayer();
        ItemStack h = o.getInventory().getItemInMainHand();
        boolean royal = rod.isRoyalRod(h);
        boolean totem = rod.isTotem(h);
        if (!royal && !totem && !rod.isRod(h)) return;
        if (e.getAction() == Action.LEFT_CLICK_BLOCK) e.setCancelled(true);
        String k = o.getUniqueId() + (royal ? ":r" : ":n");
        Army a = armies.computeIfAbsent(k, x -> new Army());
        if (o.isSneaking() && !totem) {
            a.order = switch (a.order) { case FOLLOW -> Order.GUARD; case GUARD -> Order.STAY; case STAY -> Order.FOLLOW; };
            if (a.order == Order.STAY) a.post = o.getLocation().clone();
            o.sendActionBar(Component.text((royal ? "Royal Guards: " : "Nulls: ") + orderText(a.order), royal ? NamedTextColor.GOLD : NamedTextColor.LIGHT_PURPLE));
            return;
        }
        RayTraceResult r = o.getWorld().rayTraceEntities(o.getEyeLocation(), o.getEyeLocation().getDirection(), 120, 0.8,
                x -> x instanceof LivingEntity && !x.equals(o) && !rod.isFriendly(o.getUniqueId(), x)
                        && !(x instanceof Player pl && (pl.getGameMode() == GameMode.SPECTATOR || pl.getGameMode() == GameMode.CREATIVE)));
        if (r != null && r.getHitEntity() instanceof LivingEntity t) {
            Block wall = o.getTargetBlockExact(120, FluidCollisionMode.NEVER);
            if (wall != null && wall.getLocation().add(0.5, 0.5, 0.5).distanceSquared(o.getEyeLocation()) < t.getLocation().distanceSquared(o.getEyeLocation()) - 4) return;
            focus(o, t, royal);
        }
    }

    private void focus(Player o, LivingEntity t, boolean royal) {
        Army a = armies.computeIfAbsent(o.getUniqueId() + (royal ? ":r" : ":n"), x -> new Army());
        if (a.focus == t) return;
        a.focus = t;
        a.focusUntil = System.currentTimeMillis() + 5 * 60_000L;
        int n = 0;
        for (NullRod.Pair p : all.keySet())
            if (p.owner.equals(o.getUniqueId()) && p.royal == royal && p.realm == null && !all.get(p).bodyguard) { p.brain.setTarget(t); n++; }
        o.sendActionBar(Component.text((royal ? "Royal Guards" : "Nulls") + " (" + n + ") attack: " + t.getName(), royal ? NamedTextColor.GOLD : NamedTextColor.LIGHT_PURPLE));
        t.getWorld().spawnParticle(Particle.ANGRY_VILLAGER, t.getLocation().add(0, t.getHeight() + 0.3, 0), 3, 0.2, 0.1, 0.2, 0);
    }

    private static String orderText(Order o) {
        return switch (o) {
            case FOLLOW -> "FOLLOW - they walk behind you in rows";
            case GUARD -> "GUARD - a ring around you, they attack hostile mobs that come close";
            case STAY -> "STAY - they hold this spot";
        };
    }

    /** /nullrod follow | stay | guard | attack <player> | calm  (both your Nulls and your Royal Guards). */
    void order(Player o, String[] a) {
        String sub = a[0].toLowerCase();
        if (sub.equals("trust") || sub.equals("untrust") || sub.equals("trusted")) {
            List<String> list = new ArrayList<>(cfg().getStringList("trusted." + o.getUniqueId()));
            if (sub.equals("trusted")) { o.sendMessage("§5Trusted at your guard posts: §f" + (list.isEmpty() ? "nobody yet" : String.join(", ", list))); return; }
            if (a.length < 2) { o.sendMessage("§cUse: /nullrod " + sub + " <player>"); return; }
            list.removeIf(x -> x.equalsIgnoreCase(a[1]));
            if (sub.equals("trust")) list.add(a[1]);
            cfg().set("trusted." + o.getUniqueId(), list);
            plugin.saveConfig();
            o.sendMessage(sub.equals("trust") ? "§5Your guard posts let §f" + a[1] + "§5 in now." : "§5Your guard posts attack §f" + a[1] + "§5 again.");
            return;
        }
        for (boolean royal : new boolean[]{false, true}) {
            Army ar = armies.computeIfAbsent(o.getUniqueId() + (royal ? ":r" : ":n"), x -> new Army());
            switch (sub) {
                case "follow" -> ar.order = Order.FOLLOW;
                case "guard" -> ar.order = Order.GUARD;
                case "stay" -> { ar.order = Order.STAY; ar.post = o.getLocation().clone(); }
                case "calm" -> {
                    ar.focus = null;
                    for (NullRod.Pair p : all.keySet()) if (p.owner.equals(o.getUniqueId())) p.brain.setTarget(null);
                }
                default -> { }
            }
        }
        switch (sub) {
            case "follow", "guard", "stay" -> o.sendMessage("§5Your Nulls and Royal Guards: §f" + orderText(Order.valueOf(sub.toUpperCase())));
            case "calm" -> o.sendMessage("§5Your Nulls stopped fighting.");
            case "attack" -> {
                if (a.length < 2) { o.sendMessage("§cUse: /nullrod attack <player>"); return; }
                Player v = Bukkit.getPlayerExact(a[1]);
                if (v == null || v.equals(o)) { o.sendMessage("§c" + a[1] + " is not online."); return; }
                if (v.getGameMode() == GameMode.CREATIVE || v.getGameMode() == GameMode.SPECTATOR) { o.sendMessage("§c" + v.getName() + " can't be hurt (creative/spectator)."); return; }
                focus(o, v, false);
                focus(o, v, true);
                o.sendMessage("§5Your Nulls are going after §f" + v.getName() + "§5.");
            }
            default -> { }
        }
    }

    // ---------------------------------------------------------------- ranks: Nulls that win fights level up

    private static final String[] RANK = {"", "Veteran", "Elite", "Champion"};

    @EventHandler(priority = EventPriority.MONITOR)
    public void onKillRank(EntityDeathEvent e) {
        if (!cfg().getBoolean("ranks.enabled", true)) return;
        if (!(e.getEntity().getLastDamageCause() instanceof EntityDamageByEntityEvent by)) return;
        Entity src = by.getDamager() instanceof Projectile pr && pr.getShooter() instanceof Entity sh ? sh : by.getDamager();
        NullRod.Pair p = rod.pairOfBody(src.getUniqueId());
        if (p == null) { NullRod.Pair b = rod.pairOfBrain(src.getUniqueId()); p = b; }
        if (p == null || p.worker || !p.body.isValid()) return;
        p.kills += e.getEntity() instanceof Player ? 3 : 1; // a player counts as 3
        int[] need = {0, cfg().getInt("ranks.veteran", 3), cfg().getInt("ranks.elite", 10), cfg().getInt("ranks.champion", 25)};
        int r = 0;
        for (int i = 1; i < need.length; i++) if (p.kills >= need[i]) r = i;
        if (r <= p.rank) return;
        p.rank = r;
        var maxHp = p.body.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
        if (maxHp != null) {
            double base = maxHp.getBaseValue() / (1 + 0.25 * (r - 1));
            maxHp.setBaseValue(base * (1 + 0.25 * r));
            p.body.setHealth(Math.min(maxHp.getValue(), p.body.getHealth() + 10));
        }
        double dmg = p.damage >= 0 ? p.damage : plugin.getConfig().getDouble("null-rod.damage", 17.0);
        p.damage = dmg + cfg().getDouble("ranks.damage-per-rank", 2.0);
        try {
            Component name = p.body.customName();
            String plain = name == null ? "" : net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(name);
            if (cfg().getBoolean("ranks.show-in-name", true) && !plain.isEmpty() && !p.wraith && !p.assassin)
                p.body.customName(Component.text("[" + RANK[r] + "] ", r == 3 ? NamedTextColor.GOLD : r == 2 ? NamedTextColor.LIGHT_PURPLE : NamedTextColor.GRAY)
                        .append(name == null ? Component.empty() : name));
        } catch (Throwable ignored) { }
        Location l = p.body.getLocation().add(0, 2.2, 0);
        l.getWorld().spawnParticle(Particle.TOTEM_OF_UNDYING, l, 30, 0.3, 0.3, 0.3, 0.2);
        l.getWorld().playSound(l, Sound.ENTITY_PLAYER_LEVELUP, 1f, 0.8f);
        Player o = Bukkit.getPlayer(p.owner);
        if (o != null) o.sendActionBar(Component.text("A Null became " + RANK[r] + "! (" + p.kills + " kills)", NamedTextColor.GOLD));
    }

    /** After a restart: give a Null back its kills and the rank they earned (quietly). */
    void restoreRank(NullRod.Pair p, int kills) {
        p.kills = kills;
        if (!cfg().getBoolean("ranks.enabled", true)) return;
        int[] need = {0, cfg().getInt("ranks.veteran", 3), cfg().getInt("ranks.elite", 10), cfg().getInt("ranks.champion", 25)};
        int r = 0;
        for (int i = 1; i < need.length; i++) if (kills >= need[i]) r = i;
        if (r == 0) return;
        p.rank = r;
        var maxHp = p.body.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
        if (maxHp != null) { maxHp.setBaseValue(maxHp.getBaseValue() * (1 + 0.25 * r)); p.body.setHealth(maxHp.getValue()); }
        double dmg = p.damage >= 0 ? p.damage : plugin.getConfig().getDouble("null-rod.damage", 17.0);
        p.damage = dmg + cfg().getDouble("ranks.damage-per-rank", 2.0) * r;
        try {
            Component name = p.body.customName();
            if (cfg().getBoolean("ranks.show-in-name", true) && name != null && !p.wraith && !p.assassin)
                p.body.customName(Component.text("[" + RANK[r] + "] ", r == 3 ? NamedTextColor.GOLD : r == 2 ? NamedTextColor.LIGHT_PURPLE : NamedTextColor.GRAY).append(name));
        } catch (Throwable ignored) { }
    }

    // ---------------------------------------------------------------- guard posts: Nulls on STAY attack strangers

    private final Map<UUID, Long> postWarn = new HashMap<>();

    boolean trusted(UUID owner, Player pl) {
        if (pl.getUniqueId().equals(owner)) return true;
        for (String n : cfg().getStringList("trusted." + owner)) if (n.equalsIgnoreCase(pl.getName())) return true;
        return false;
    }

    private LivingEntity postIntruder(NullRod.Pair p, Army a) {
        if (a.order != Order.STAY || a.post == null || !cfg().getBoolean("post.attack-strangers", true)) return null;
        if (!a.post.getWorld().equals(p.body.getWorld())) return null;
        double r = cfg().getDouble("post.radius", 16);
        LivingEntity best = null;
        double bd = r * r;
        for (Player pl : a.post.getWorld().getPlayers()) {
            if (trusted(p.owner, pl) || !valid(p, pl, 0)) continue;
            double d = pl.getLocation().distanceSquared(a.post);
            if (d < bd) { bd = d; best = pl; }
        }
        if (best == null && cfg().getBoolean("post.attack-monsters", true))
            for (Entity e : a.post.getWorld().getNearbyEntities(a.post, r, 8, r))
                if (e instanceof Enemy && valid(p, e, 0)) { double d = e.getLocation().distanceSquared(a.post); if (d < bd) { bd = d; best = (LivingEntity) e; } }
        if (best instanceof Player pl) {
            long now = System.currentTimeMillis();
            Player o = Bukkit.getPlayer(p.owner);
            if (o != null && now > postWarn.getOrDefault(pl.getUniqueId(), 0L)) {
                postWarn.put(pl.getUniqueId(), now + 30_000);
                o.sendMessage("§5[Post] §f" + pl.getName() + " §7came to your guard post - your Nulls attack. §8(/nullrod trust " + pl.getName() + " to let them in)");
            }
        }
        return best;
    }

    // ---------------------------------------------------------------- Commander death, Workers fighting back
    @EventHandler
    public void onSoldierDeath(EntityDeathEvent e) {
        NullRod.Pair p = rod.pairOfBody(e.getEntity().getUniqueId());
        if (p == null || !p.commander || !all.containsKey(p) || p.backupFor != null || p.realm != null) return;
        Army a = army(p);
        a.weakUntil = System.currentTimeMillis() + cfg().getInt("commander-death-weak-seconds", 10) * 1000L;
        Player o = Bukkit.getPlayer(p.owner);
        if (o != null) o.sendActionBar(Component.text((p.royal ? "Your Royal Guard Captain" : "A Null Commander") + " has fallen! The legion is shaken.", NamedTextColor.RED));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorkerHit(EntityDamageByEntityEvent e) {
        NullRod.Pair w = rod.pairOfBody(e.getEntity().getUniqueId());
        if (w == null || !w.worker || !cfg().getBoolean("worker-defense", true)) return;
        Entity src = e.getDamager() instanceof Projectile pr && pr.getShooter() instanceof Entity sh ? sh : e.getDamager();
        if (!(src instanceof LivingEntity attacker) || rod.isFriendly(w.owner, attacker)) return;
        if (attacker instanceof Player pl && (pl.getGameMode() == GameMode.CREATIVE || pl.getGameMode() == GameMode.SPECTATOR)) return;
        long now = System.currentTimeMillis();
        for (NullRod.Pair o : rod.workersOf(w.owner)) {
            double r = cfg().getDouble("worker-defense-radius", 6);
            if (!o.body.getWorld().equals(w.body.getWorld()) || o.body.getLocation().distanceSquared(w.body.getLocation()) > r * r) continue;
            o.defendUntil = now + cfg().getInt("worker-defense-seconds", 8) * 1000L;
            o.defendTarget = attacker.getUniqueId();
        }
        Player owner = Bukkit.getPlayer(w.owner);
        if (owner == null || !cfg().getBoolean("backup.enabled", true)) return;
        if (!(attacker instanceof Player) && cfg().getBoolean("backup.players-only", true)) return; // a zombie is not worth a legion
        if (now < backupCd.getOrDefault(w.owner, 0L)) return;
        for (NullRod.Pair p : all.keySet()) if (attacker.getUniqueId().equals(p.backupFor)) return; // already coming
        backupCd.put(w.owner, now + cfg().getInt("backup.cooldown-seconds", 30) * 1000L);
        rod.rainBackup(owner, attacker, cfg().getInt("backup.nulls", 12), cfg().getBoolean("backup.commander", true));
        owner.sendMessage("§b[Workers] §f" + attacker.getName() + " §7attacked your Worker Nulls - backup is on the way!");
    }

    private void workerDefense(long now) {
        for (NullRod.Pair w : rod.workersOfAll()) {
            if (w.defendUntil == 0) continue;
            Entity e = w.defendTarget == null ? null : Bukkit.getEntity(w.defendTarget);
            if (now > w.defendUntil || !(e instanceof LivingEntity t) || t.isDead() || !t.getWorld().equals(w.body.getWorld())
                    || t.getLocation().distanceSquared(w.body.getLocation()) > 12 * 12) { // ran off: back to work
                w.defendUntil = 0; w.defendTarget = null; // back to work
                continue;
            }
            Location me = w.body.getLocation(), tl = t.getLocation();
            Vector to = tl.toVector().subtract(me.toVector()).setY(0);
            double d = to.length();
            if (physics()) {
                if (d > 2.2) rod.legs.chase(w, t, 2.0, true);
                else {
                    rod.legs.brake(w);
                    Legs.face(w, to);
                    if (SupremeAI.hittable(t)) {
                        w.body.swingMainHand();
                        t.damage(cfg().getDouble("worker-damage", 7.0) * Survival.handFactor(w), DamageSource.builder(DamageType.MOB_ATTACK).withCausingEntity(w.body).withDirectEntity(w.body).build());
                    }
                }
                continue;
            }
            if (d > 2.2) {
                for (int i = 0; i < 5 && d > 2.2; i++) { // 5 ticks of walking at once (runs every 5 ticks)
                    Location g = SupremeAI.step(me.clone().add(to.clone().multiply(Math.min(0.4, d) / d)), me.getY());
                    if (g == null) break;
                    SupremeAI.face(g, to);
                    me = g;
                    d = tl.toVector().subtract(me.toVector()).setY(0).length();
                }
                w.body.teleport(me);
            } else if (SupremeAI.hittable(t)) {
                w.body.swingMainHand();
                t.damage(cfg().getDouble("worker-damage", 7.0), DamageSource.builder(DamageType.MOB_ATTACK).withCausingEntity(w.body).withDirectEntity(w.body).build());
            }
        }
    }
}
