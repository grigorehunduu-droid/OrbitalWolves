package winter.orbitalwolves;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;

/**
 * The survival side of every fake player: hunger (food, saturation, eating, natural healing, starving),
 * a limited inventory of pearls / golden apples / food / blocks / rockets / cobwebs that gets refilled when
 * they come back to their owner, picking up items (useful ones they keep, the rest they bring to the owner),
 * gear that wears out and breaks, a place in the Tab list, real death messages and the odd line in chat.
 */
final class Survival implements Listener {

    static final class K {
        String type;
        double food = 20, sat = 5, exh;
        int healT, starveT, eating, hurtSaid;
        final Map<String, Integer> items = new LinkedHashMap<>(), max = new LinkedHashMap<>();
        final List<ItemStack> bag = new ArrayList<>();
        final Map<Material, Integer> dmg = new HashMap<>();
        final Set<Material> broken = EnumSet.noneOf(Material.class);
        final Map<EquipmentSlot, ItemStack> tpl = new HashMap<>();
        int totemsMax;
        final UUID tabId = UUID.randomUUID();
        String tabName;
        boolean noTab; // Realm Guards stay out of the Tab list (there can be hundreds)
    }

    private static final EquipmentSlot[] ARMOR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
    private final OrbitalWolves plugin;
    private final NullRod rod;
    private final Map<UUID, K> kits = new HashMap<>(); // by body id
    private int ticks;
    private long chatReady;

    Survival(OrbitalWolves plugin, NullRod rod) {
        this.plugin = plugin;
        this.rod = rod;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 3L, 1L);
        initTab();
    }

    ConfigurationSection cfg() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("survival");
        return c != null ? c : plugin.getConfig().createSection("survival");
    }

    private static ThreadLocalRandom R() { return ThreadLocalRandom.current(); }

    static String type(NullRod.Pair p) {
        if (p.worker) return "worker";
        if (p.supreme) return "supreme";
        if (p.wraith) return "wraith";
        if (p.assassin) return "assassin";
        if (p.commander) return "commander";
        return p.royal ? "royal" : "null";
    }

    private static final Map<String, Map<String, Integer>> DEFAULT_KITS = Map.of(
            "null", Map.of("food", 16, "gapple", 2, "pearl", 4, "block", 32, "arrow", 64),
            "royal", Map.of("food", 16, "gapple", 2, "pearl", 4, "block", 32, "arrow", 64),
            "commander", Map.of("food", 16, "gapple", 4, "pearl", 8, "block", 32),
            "supreme", Map.of("food", 32, "gapple", 8, "pearl", 16, "rocket", 64, "block", 32),
            "wraith", Map.of("food", 16, "gapple", 4, "pearl", 8, "rocket", 32),
            "assassin", Map.of("food", 16, "gapple", 4, "pearl", 8, "web", 16, "block", 16),
            "worker", Map.of("food", 32, "pearl", 4, "block", 64, "tools", 3));

    K kit(NullRod.Pair p) {
        K k = kits.get(p.body.getUniqueId());
        if (k != null) return k;
        k = new K();
        k.type = type(p);
        ConfigurationSection kc = cfg().getConfigurationSection("kits." + k.type);
        Map<String, Integer> def = DEFAULT_KITS.getOrDefault(k.type, DEFAULT_KITS.get("null"));
        if (kc != null) for (String key : kc.getKeys(false)) k.max.put(key, kc.getInt(key));
        else k.max.putAll(def);
        k.items.putAll(k.max);
        k.totemsMax = p.totems;
        EntityEquipment eq = p.body.getEquipment();
        for (EquipmentSlot s : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET, EquipmentSlot.HAND, EquipmentSlot.OFF_HAND}) {
            ItemStack it = eq.getItem(s);
            if (it != null && !it.getType().isAir()) k.tpl.put(s, it.clone());
        }
        k.tabName = tabName(p);
        k.noTab = p.realm != null && !plugin.getConfig().getBoolean("realm-guards.tab-list", false);
        kits.put(p.body.getUniqueId(), k);
        tabAdd(List.of(k), Bukkit.getOnlinePlayers());
        if (R().nextDouble() < cfg().getDouble("chat.hello-chance", 0.03)) Bukkit.getScheduler().runTaskLater(plugin, () -> say(p, "hello"), 20L + R().nextInt(60));
        return k;
    }

    void gone(NullRod.Pair p) {
        K k = kits.remove(p.body.getUniqueId());
        if (k != null) tabRemove(List.of(k.tabId));
    }

    // ---------------------------------------------------------------- items

    int count(NullRod.Pair p, String item) { return kit(p).items.getOrDefault(item, 0); }
    boolean has(NullRod.Pair p, String item) { return !cfg().getBoolean("limited-items", true) || count(p, item) > 0; }

    /** Use one (pearl, gapple, rocket, block, web, food). false = they have none left. */
    boolean take(NullRod.Pair p, String item) {
        if (!cfg().getBoolean("limited-items", true)) return true;
        K k = kit(p);
        int n = k.items.getOrDefault(item, 0);
        if (n <= 0) return false;
        k.items.put(item, n - 1);
        return true;
    }

    /** Eat a golden apple if they have one: true = eaten (the caller adds the effects). */
    boolean gapple(NullRod.Pair p) {
        if (!take(p, "gapple")) return false;
        K k = kit(p);
        k.food = Math.min(20, k.food + 4);
        k.sat = Math.min(k.food, k.sat + 9.6);
        return true;
    }

    boolean canSprint(NullRod.Pair p) { return !cfg().getBoolean("hunger", true) || kit(p).food > 6; }

    void exhaust(NullRod.Pair p, double amount) { if (cfg().getBoolean("hunger", true)) kit(p).exh += amount; }

    /** No weapon left (it broke): punches do much less. */
    static double handFactor(NullRod.Pair p) {
        ItemStack h = p.body.getEquipment().getItemInMainHand();
        return h == null || h.getType().isAir() ? 0.25 : 1.0;
    }

    // ---------------------------------------------------------------- gear durability

    /** A copy of this item with the wear it already has (null = theirs is broken until they restock). */
    ItemStack prepare(NullRod.Pair p, ItemStack template) {
        if (template == null) return null;
        if (!cfg().getBoolean("gear-breaks", true)) return template.clone();
        K k = kit(p);
        if (k.broken.contains(template.getType())) return null;
        ItemStack it = template.clone();
        Integer d = k.dmg.get(it.getType());
        if (d != null && it.getItemMeta() instanceof Damageable dm) { dm.setDamage(d); it.setItemMeta(dm); }
        return it;
    }

    /** Hold this item in the main hand (with its wear); a broken one leaves the hand empty. */
    void hold(NullRod.Pair p, ItemStack template) {
        if (template == null) return;
        EntityEquipment eq = p.body.getEquipment();
        ItemStack cur = eq.getItemInMainHand();
        if (cur != null && cur.getType() == template.getType()) return;
        ItemStack it = prepare(p, template);
        if (it == null) { if (cur != null && !cur.getType().isAir()) eq.setItemInMainHand(null); return; }
        eq.setItemInMainHand(it);
    }

    /** Note how worn an item is (taken off, like the elytra after a flight). */
    void remember(NullRod.Pair p, ItemStack it) {
        if (it != null && it.getItemMeta() instanceof Damageable d && d.getDamage() > 0) kit(p).dmg.put(it.getType(), d.getDamage());
    }

    void wear(NullRod.Pair p, EquipmentSlot slot, int amount) {
        if (!cfg().getBoolean("gear-breaks", true) || amount <= 0 || !p.body.isValid()) return;
        EntityEquipment eq = p.body.getEquipment();
        ItemStack it = eq.getItem(slot);
        if (it == null || it.getType().isAir() || it.getType().getMaxDurability() <= 0 || !(it.getItemMeta() instanceof Damageable d) || d.isUnbreakable()) return;
        int u = it.getEnchantmentLevel(Enchantment.UNBREAKING);
        boolean armor = slot == EquipmentSlot.HEAD || slot == EquipmentSlot.CHEST || slot == EquipmentSlot.LEGS || slot == EquipmentSlot.FEET;
        int real = 0;
        for (int i = 0; i < amount; i++) if (R().nextDouble() < (armor ? 0.6 + 0.4 / (u + 1) : 1.0 / (u + 1))) real++;
        if (real == 0) return;
        K k = kit(p);
        int nd = d.getDamage() + real;
        if (nd >= it.getType().getMaxDurability()) {
            Location l = p.body.getLocation().add(0, 1, 0);
            l.getWorld().playSound(l, Sound.ENTITY_ITEM_BREAK, 1f, 1f);
            l.getWorld().spawnParticle(Particle.ITEM, l, 12, 0.2, 0.3, 0.2, 0.05, it);
            k.dmg.remove(it.getType());
            if (k.type.equals("worker") && slot == EquipmentSlot.HAND && take(p, "tools")) { // a spare tool
                ItemStack fresh = it.clone();
                Damageable fd = (Damageable) fresh.getItemMeta();
                fd.setDamage(0);
                fresh.setItemMeta(fd);
                eq.setItem(slot, fresh);
                return;
            }
            k.broken.add(it.getType());
            eq.setItem(slot, null);
            return;
        }
        d.setDamage(nd);
        it.setItemMeta(d);
        eq.setItem(slot, it);
        k.dmg.put(it.getType(), nd);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHurt(EntityDamageEvent e) {
        NullRod.Pair p = rod.pairOfBody(e.getEntity().getUniqueId());
        if (p == null) return;
        exhaust(p, 0.1);
        switch (e.getCause()) {
            case ENTITY_ATTACK, ENTITY_SWEEP_ATTACK, PROJECTILE, ENTITY_EXPLOSION, BLOCK_EXPLOSION, CONTACT, LAVA, FIRE, HOT_FLOOR, FALLING_BLOCK, THORNS -> {
                int a = Math.max(1, (int) (e.getDamage() / 4));
                for (EquipmentSlot s : ARMOR) wear(p, s, a);
            }
            default -> { }
        }
        double after = p.body.getHealth() - e.getFinalDamage();
        if (after > 0 && after < SupremeAI.maxHp(p) * 0.25 && R().nextDouble() < 0.12) say(p, "hurt");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        NullRod.Pair p = rod.pairOfBody(e.getDamager().getUniqueId());
        if (p == null || e.getEntity().equals(p.brain)) return;
        exhaust(p, 0.1);
        wear(p, EquipmentSlot.HAND, 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onShoot(ProjectileLaunchEvent e) {
        if (!(e.getEntity().getShooter() instanceof Entity sh)) return;
        NullRod.Pair p = rod.pairOfBody(sh.getUniqueId());
        if (p == null || !(e.getEntity() instanceof AbstractArrow)) return;
        wear(p, EquipmentSlot.HAND, 1);
    }

    // ---------------------------------------------------------------- every tick: hunger, eating, pickups, restocking

    private void tick() {
        ticks++;
        boolean hunger = cfg().getBoolean("hunger", true);
        for (NullRod.Pair p : new ArrayList<>(rod.pairs())) {
            if (!p.body.isValid()) continue;
            K k = kit(p);
            if (hunger) hunger(p, k);
            if (ticks % 5 == (p.body.getEntityId() & 3)) pickup(p, k);
            if (ticks % 20 == (p.body.getEntityId() % 20)) {
                restock(p, k);
                if (p.body.isGliding()) wear(p, EquipmentSlot.CHEST, 1); // elytra wears while flying
            }
        }
        if (ticks % 6000 == 3000 && R().nextDouble() < cfg().getDouble("chat.idle-chance", 0.3)) {
            List<NullRod.Pair> idle = new ArrayList<>();
            for (NullRod.Pair p : rod.pairs()) if (p.brain.getTarget() == null) idle.add(p);
            if (!idle.isEmpty()) say(idle.get(R().nextInt(idle.size())), "idle");
        }
    }

    private void hunger(NullRod.Pair p, K k) {
        while (k.exh >= 4) { k.exh -= 4; if (k.sat > 0) k.sat = Math.max(0, k.sat - 1); else k.food = Math.max(0, k.food - 1); }
        double max = SupremeAI.maxHp(p), hp = p.body.getHealth();
        // natural healing, like a player with a full hunger bar
        if (hp < max && k.food >= 18) {
            int every = k.food >= 20 && k.sat > 0 ? 10 : 80;
            if (++k.healT >= every) { k.healT = 0; p.body.setHealth(Math.min(max, hp + 1)); k.exh += 6; }
        } else k.healT = 0;
        // starving
        if (k.food <= 0) {
            if (++k.starveT >= 80) {
                k.starveT = 0;
                Difficulty d = p.body.getWorld().getDifficulty();
                boolean can = d == Difficulty.HARD || (d == Difficulty.NORMAL && hp > 1) || (d == Difficulty.EASY && hp > 10);
                if (can) p.body.damage(1, DamageSource.builder(DamageType.STARVE).build());
            }
        } else k.starveT = 0;
        // eat when hungry (in a fight only when they can't sprint any more)
        if (k.eating > 0) {
            if (--k.eating % 4 == 0) p.body.getWorld().playSound(p.body.getLocation(), Sound.ENTITY_GENERIC_EAT, 0.6f, 0.9f + (float) R().nextDouble() * 0.2f);
            if (k.eating == 0) {
                k.food = Math.min(20, k.food + 8);
                k.sat = Math.min(k.food, k.sat + 12.8);
                p.body.getWorld().playSound(p.body.getLocation(), Sound.ENTITY_PLAYER_BURP, 0.5f, 1f);
            }
            return;
        }
        boolean fighting = p.brain.getTarget() != null;
        if (k.food <= (fighting ? 6 : 14) && take(p, "food")) k.eating = 32;
    }

    private static boolean isFood(Material m) {
        return m.isEdible() && m != Material.GOLDEN_APPLE && m != Material.ENCHANTED_GOLDEN_APPLE && m != Material.ROTTEN_FLESH
                && m != Material.SPIDER_EYE && m != Material.POISONOUS_POTATO && m != Material.PUFFERFISH && m != Material.CHORUS_FRUIT;
    }

    private static String kitKey(Material m) {
        if (isFood(m)) return "food";
        return switch (m) {
            case ENDER_PEARL -> "pearl";
            case GOLDEN_APPLE, ENCHANTED_GOLDEN_APPLE -> "gapple";
            case FIREWORK_ROCKET -> "rocket";
            case COBWEB -> "web";
            case COBBLESTONE, DIRT, NETHERRACK, COBBLED_DEEPSLATE, STONE, DEEPSLATE, ANDESITE, DIORITE, GRANITE -> "block";
            case ARROW -> "arrow";
            default -> null;
        };
    }

    private static int tier(Material m) {
        String n = m.name();
        if (n.startsWith("NETHERITE_")) return 6;
        if (n.startsWith("DIAMOND_")) return 5;
        if (n.startsWith("IRON_")) return 4;
        if (n.startsWith("CHAINMAIL_")) return 3;
        if (n.startsWith("GOLDEN_")) return 2;
        if (n.startsWith("LEATHER_")) return 1;
        if (n.equals("TURTLE_HELMET")) return 4;
        return 0;
    }

    /** Walking over items picks them up, like a player. */
    private void pickup(NullRod.Pair p, K k) {
        if (!cfg().getBoolean("pick-up-items", true) || p.worker || p.realm != null) return; // guards leave loot for the realm's people; // workers collect into your chests (their own job)
        for (Entity e : p.body.getNearbyEntities(1.0, 0.6, 1.0)) {
            if (!(e instanceof Item item) || !item.isValid() || item.getPickupDelay() > 0) continue;
            ItemStack st = item.getItemStack();
            Material m = st.getType();
            int amount = st.getAmount();
            String key = kitKey(m);
            boolean took = false;
            if (key != null && k.max.containsKey(key) && k.items.getOrDefault(key, 0) < k.max.get(key) * 2) {
                k.items.merge(key, amount, Integer::sum);
                took = true;
            } else if (m == Material.TOTEM_OF_UNDYING && k.totemsMax > 0) {
                p.totems += amount;
                took = true;
            } else if (equipBetter(p, k, st)) {
                took = true;
            } else if (bagRoom(k, st)) {
                addToBag(k, st);
                took = true;
            }
            if (!took) continue;
            try { p.body.playPickupItemAnimation(item, amount); } catch (Throwable ignored) { }
            p.body.getWorld().playSound(p.body.getLocation(), Sound.ENTITY_ITEM_PICKUP, 0.3f, 1.4f + (float) R().nextDouble() * 0.4f);
            item.remove();
        }
    }

    private boolean equipBetter(NullRod.Pair p, K k, ItemStack st) {
        EquipmentSlot slot;
        try { slot = st.getType().getEquipmentSlot(); } catch (Throwable e) { return false; }
        if (slot != EquipmentSlot.HEAD && slot != EquipmentSlot.CHEST && slot != EquipmentSlot.LEGS && slot != EquipmentSlot.FEET) return false;
        if (st.getType() == Material.ELYTRA) return false;
        EntityEquipment eq = p.body.getEquipment();
        ItemStack cur = eq.getItem(slot);
        if (cur != null && !cur.getType().isAir() && tier(cur.getType()) >= tier(st.getType())) return false;
        if (cur != null && !cur.getType().isAir()) addToBag(k, cur);
        eq.setItem(slot, st.clone());
        k.broken.remove(st.getType());
        p.body.getWorld().playSound(p.body.getLocation(), Sound.ITEM_ARMOR_EQUIP_GENERIC, 0.6f, 1f);
        return true;
    }

    private static boolean bagRoom(K k, ItemStack st) {
        if (k.bag.size() < 27) return true;
        for (ItemStack b : k.bag) if (b.isSimilar(st) && b.getAmount() + st.getAmount() <= b.getMaxStackSize()) return true;
        return false;
    }

    private static void addToBag(K k, ItemStack st) {
        int left = st.getAmount();
        for (ItemStack b : k.bag) {
            if (left <= 0) break;
            if (!b.isSimilar(st)) continue;
            int room = b.getMaxStackSize() - b.getAmount();
            int n = Math.min(room, left);
            b.setAmount(b.getAmount() + n);
            left -= n;
        }
        if (left > 0) { ItemStack c = st.clone(); c.setAmount(left); k.bag.add(c); }
    }

    /** Back next to the owner and not fighting: hand over what they found, restock items, replace broken gear. */
    private void restock(NullRod.Pair p, K k) {
        Player o = Bukkit.getPlayer(p.owner);
        double d2;
        if (p.realm != null) { // Realm Guards restock from their realm's stores once a minute while on patrol
            if (p.brain.getTarget() != null || ticks % 1200 >= 20) return;
            o = null;
            d2 = 0;
        } else {
        if (o == null || !o.getWorld().equals(p.body.getWorld()) || p.brain.getTarget() != null) return;
        d2 = o.getLocation().distanceSquared(p.body.getLocation());
        }
        if (o != null && !k.bag.isEmpty() && d2 < 4.5 * 4.5) {
            int n = 0;
            for (ItemStack it : k.bag) n += it.getAmount();
            for (ItemStack left : o.getInventory().addItem(k.bag.toArray(new ItemStack[0])).values()) o.getWorld().dropItemNaturally(o.getLocation(), left);
            k.bag.clear();
            p.body.swingMainHand();
            o.playSound(o.getLocation(), Sound.ENTITY_ITEM_PICKUP, 0.6f, 1f);
            o.sendActionBar(Component.text(name(p) + " gave you " + n + " item(s) they found", NamedTextColor.GRAY));
        }
        if (d2 > cfg().getDouble("restock-distance", 8) * cfg().getDouble("restock-distance", 8)) return;
        boolean any = false;
        for (Map.Entry<String, Integer> en : k.max.entrySet())
            if (k.items.getOrDefault(en.getKey(), 0) < en.getValue()) { k.items.put(en.getKey(), en.getValue()); any = true; }
        if (p.totems < k.totemsMax) { p.totems = k.totemsMax; any = true; }
        if (!k.broken.isEmpty() || !k.dmg.isEmpty()) {
            k.broken.clear();
            k.dmg.clear();
            EntityEquipment eq = p.body.getEquipment();
            for (Map.Entry<EquipmentSlot, ItemStack> t : k.tpl.entrySet()) {
                ItemStack cur = eq.getItem(t.getKey());
                if (t.getKey() == EquipmentSlot.HAND || t.getKey() == EquipmentSlot.OFF_HAND) {
                    if (cur == null || cur.getType().isAir()) eq.setItem(t.getKey(), t.getValue().clone());
                    else if (cur.getItemMeta() instanceof Damageable dm && dm.getDamage() > 0) { dm.setDamage(0); cur.setItemMeta(dm); eq.setItem(t.getKey(), cur); }
                    continue;
                }
                if (cur == null || cur.getType().isAir()) eq.setItem(t.getKey(), t.getValue().clone());
                else if (cur.getItemMeta() instanceof Damageable dm && dm.getDamage() > 0) { dm.setDamage(0); cur.setItemMeta(dm); eq.setItem(t.getKey(), cur); }
            }
            any = true;
        }
        if (any) p.body.getWorld().playSound(p.body.getLocation(), Sound.ITEM_ARMOR_EQUIP_GENERIC, 0.4f, 1.2f);
    }

    // ---------------------------------------------------------------- death

    /** Drop what they carried and tell everyone how they died (the real Minecraft message). */
    void onDeath(NullRod.Pair p, EntityDeathEvent e) {
        K k = kits.get(p.body.getUniqueId());
        if (k != null) {
            e.getDrops().addAll(k.bag);
            k.bag.clear();
            if ((p.dropGear || dropsAll(p)) && cfg().getBoolean("drop-items-on-death", true)) {
                for (Map.Entry<String, Integer> en : k.items.entrySet()) {
                    Material m = switch (en.getKey()) {
                        case "food" -> Material.COOKED_BEEF; case "pearl" -> Material.ENDER_PEARL; case "gapple" -> Material.GOLDEN_APPLE;
                        case "rocket" -> Material.FIREWORK_ROCKET; case "web" -> Material.COBWEB; case "block" -> Material.COBBLESTONE;
                        case "arrow" -> Material.ARROW; default -> null;
                    };
                    int n = en.getValue();
                    while (m != null && n > 0) { int s = Math.min(n, m.getMaxStackSize()); e.getDrops().add(new ItemStack(m, s)); n -= s; }
                }
            }
        }
        if (!cfg().getBoolean("death-messages", true)) return;
        Component msg = vanillaDeathMessage(p);
        if (msg == null) {
            Entity killer = e.getDamageSource().getCausingEntity();
            msg = Component.text(name(p) + (killer != null ? " was slain by " + displayName(killer) : " died"));
        }
        Bukkit.getServer().broadcast(msg);
    }

    /** Drop the whole inventory on death like a real player (not mirrors: their gear is a copy of someone's). */
    boolean dropsAll(NullRod.Pair p) {
        if (p.realm != null) return plugin.getConfig().getBoolean("realm-guards.drop-loot", false); // or guards would be a netherite farm
        return !p.mirror && cfg().getBoolean("drop-everything", true);
    }

    /** Use one of a limited item (true), or true anyway if this kit has no limit for it. */
    boolean useLimited(NullRod.Pair p, String key) {
        K k = kit(p);
        return !k.max.containsKey(key) || take(p, key);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerKilled(PlayerDeathEvent e) {
        Entity killer = e.getDamageSource().getCausingEntity();
        if (killer == null) return;
        NullRod.Pair p = rod.pairOfBody(killer.getUniqueId());
        if (p != null && R().nextDouble() < cfg().getDouble("chat.kill-chance", 0.4))
            Bukkit.getScheduler().runTaskLater(plugin, () -> say(p, "kill"), 15L + R().nextInt(30));
    }

    private Method getHandle, getTracker, getMsg, asAdventure;

    private Component vanillaDeathMessage(NullRod.Pair p) {
        try {
            if (getHandle == null) getHandle = p.body.getClass().getMethod("getHandle");
            Object h = getHandle.invoke(p.body);
            if (getTracker == null) getTracker = h.getClass().getMethod("getCombatTracker");
            Object tr = getTracker.invoke(h);
            if (getMsg == null) getMsg = tr.getClass().getMethod("getDeathMessage");
            Object nms = getMsg.invoke(tr);
            if (asAdventure == null) asAdventure = Class.forName("io.papermc.paper.adventure.PaperAdventure")
                    .getMethod("asAdventure", Class.forName("net.minecraft.network.chat.Component"));
            return (Component) asAdventure.invoke(null, nms);
        } catch (Throwable ex) { return null; }
    }

    // ---------------------------------------------------------------- chat

    static String name(NullRod.Pair p) {
        Component n = p.body.customName();
        return n == null ? "Null" : PlainTextComponentSerializer.plainText().serialize(n);
    }

    private static String displayName(Entity e) {
        if (e instanceof Player pl) return pl.getName();
        Component n = e.customName();
        return n != null ? PlainTextComponentSerializer.plainText().serialize(n) : e.getName();
    }

    /** A short line in chat, like a player would type (rare, never spammy). */
    void say(NullRod.Pair p, String kind) {
        if (!cfg().getBoolean("chat.enabled", true) || p == null || !p.body.isValid()) return;
        long now = System.currentTimeMillis();
        if (now < chatReady) return;
        List<String> lines = cfg().getStringList("chat." + kind);
        if (lines.isEmpty()) lines = switch (kind) {
            case "kill" -> List.of("gg", "ez", "gg ez", "lol", "too easy", "gg wp", "rip");
            case "hurt" -> List.of("bro", "help", "wait", "im low", "ouch", "nah");
            case "hello" -> List.of("hi", "o/", "hello", "yo", "lets go");
            default -> List.of("lol", "anyone wanna fight?", "brb", "nice base", "who wants to duel", "this server is fun", "hmm", "gg");
        };
        chatReady = now + cfg().getInt("chat.cooldown-seconds", 20) * 1000L;
        Bukkit.getServer().broadcast(Component.text("<" + name(p) + "> " + lines.get(R().nextInt(lines.size()))));
    }

    // ---------------------------------------------------------------- Tab list (fake entries, like real players)

    private Constructor<?> entryCtor, addCtor, rmCtor, profileCtor;
    private Object addActions, survivalMode;
    private Method sendMethod;
    private boolean tabOk;

    private void initTab() {
        try {
            Class<?> pkt = Class.forName("net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket");
            Class<?> entry = Class.forName(pkt.getName() + "$Entry");
            @SuppressWarnings({"rawtypes", "unchecked"})
            Class<Enum> action = (Class<Enum>) Class.forName(pkt.getName() + "$Action");
            Class<?> gp = Class.forName("com.mojang.authlib.GameProfile");
            Class<?> gameType = Class.forName("net.minecraft.world.level.GameType");
            entryCtor = entry.getConstructor(UUID.class, gp, boolean.class, int.class, gameType,
                    Class.forName("net.minecraft.network.chat.Component"), boolean.class, int.class,
                    Class.forName("net.minecraft.network.chat.RemoteChatSession$Data"));
            addCtor = pkt.getConstructor(EnumSet.class, List.class);
            rmCtor = Class.forName("net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket").getConstructor(List.class);
            profileCtor = gp.getConstructor(UUID.class, String.class);
            @SuppressWarnings({"rawtypes", "unchecked"})
            EnumSet set = EnumSet.of(Enum.valueOf(action, "ADD_PLAYER"), Enum.valueOf(action, "UPDATE_LISTED"),
                    Enum.valueOf(action, "UPDATE_LATENCY"), Enum.valueOf(action, "UPDATE_GAME_MODE"));
            addActions = set;
            @SuppressWarnings({"rawtypes", "unchecked"})
            Object surv = Enum.valueOf((Class<Enum>) gameType, "SURVIVAL");
            survivalMode = surv;
            tabOk = true;
        } catch (Throwable ex) {
            plugin.getLogger().warning("[survival] Tab list for fake players is off: " + ex);
        }
    }

    private static String tabName(NullRod.Pair p) {
        String n = name(p).replaceAll("[^A-Za-z0-9_]", "");
        if (n.isEmpty()) n = "Null";
        return n.length() > 16 ? n.substring(0, 16) : n;
    }

    private void tabAdd(List<K> ks, java.util.Collection<? extends Player> to) {
        if (!tabOk || ks.isEmpty() || to.isEmpty() || !cfg().getBoolean("tab-list", true)) return;
        ks = ks.stream().filter(k -> !k.noTab).toList();
        if (ks.isEmpty()) return;
        try {
            List<Object> entries = new ArrayList<>();
            for (K k : ks) entries.add(entryCtor.newInstance(k.tabId, profileCtor.newInstance(k.tabId, k.tabName), true,
                    20 + R().nextInt(60), survivalMode, null, true, 0, null));
            Object packet = addCtor.newInstance(addActions, entries);
            for (Player pl : to) send(pl, packet);
        } catch (Throwable ex) {
            tabOk = false;
            plugin.getLogger().warning("[survival] Tab list for fake players is off: " + ex);
        }
    }

    private void tabRemove(List<UUID> ids) {
        if (!tabOk || ids.isEmpty()) return;
        try {
            Object packet = rmCtor.newInstance(ids);
            for (Player pl : Bukkit.getOnlinePlayers()) send(pl, packet);
        } catch (Throwable ignored) { }
    }

    private void send(Player pl, Object packet) throws Exception {
        Object h = pl.getClass().getMethod("getHandle").invoke(pl);
        Object conn = h.getClass().getField("connection").get(h);
        if (sendMethod == null) {
            for (Method m : conn.getClass().getMethods())
                if (m.getName().equals("send") && m.getParameterCount() == 1 && m.getParameterTypes()[0].isAssignableFrom(packet.getClass())) { sendMethod = m; break; }
        }
        sendMethod.invoke(conn, packet);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player pl = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (pl.isOnline()) tabAdd(new ArrayList<>(kits.values()), List.of(pl)); }, 20L);
    }

    void shutdown() {
        List<UUID> ids = new ArrayList<>();
        for (K k : kits.values()) ids.add(k.tabId);
        tabRemove(ids);
    }

    static boolean isProjectile(Entity e) { return e instanceof Projectile; }
}
