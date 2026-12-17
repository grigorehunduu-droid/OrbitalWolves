package winter.orbitalwolves;

import io.papermc.paper.datacomponent.item.ResolvableProfile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.EnderPearl;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.util.Vector;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Wolf;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.ArmorMeta;
import org.bukkit.inventory.meta.trim.ArmorTrim;
import org.bukkit.inventory.meta.trim.TrimMaterial;
import org.bukkit.inventory.meta.trim.TrimPattern;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

/**
 * Orbital Null Rod: right-click summons fake players in max netherite.
 * Each fake player is a Mannequin (the body you see) glued every tick to an
 * invisible tamed wolf (the brain), so it follows you and fights exactly like a dog:
 * it attacks whoever hits you and whoever you hit.
 */
final class NullRod implements Listener, CommandExecutor, TabCompleter {

    static final class Pair {
        final Wolf brain; final Mannequin body; UUID owner; // owner changes when someone takes the Totem of NULL
        boolean dropGear = true;   // mirrors never drop (their gear is a copy)
        boolean mirror;
        boolean commander = false; // the mace-wielding leader of a legion
        boolean royal = false;     // a Royal Guard (king's rod) instead of a Null
        boolean supreme = false;   // the Supreme Null Commander (boss with PvP AI)
        boolean manual = false;    // true = the AI moves the body itself (elytra flight); the brain follows the body
        boolean noBite = false;    // true = the wolf brain's bite does nothing (the AI does the hitting)
        int totems = 0;            // extra lives
        boolean worker = false;    // a Worker Null (digs, mines, farms, collects; never fights)
        boolean wraith = false;    // an invisible Wraith (pack of 12, PvP AI)
        boolean assassin = false;  // a Null Assassin (pack of 35, sword PvP AI)
        double damage = -1;        // -1 = use config damage
        int kills, rank;           // kills -> rank (Veteran / Elite / Champion): more health + damage
        long expireAt = 0;         // 0 = stays until killed
        long defendUntil = 0;      // a Worker fighting back (its job waits)
        UUID defendTarget;
        UUID backupFor;            // a backup Null: leaves when this attacker is dead or gone
        String realm;              // a Realm Guard: id of the kingdom/city/region it patrols
        boolean elite;             // an Elite Null (wind charges + mace)
        Pair(Wolf brain, Mannequin body, UUID owner) { this.brain = brain; this.body = body; this.owner = owner; }
    }

    private final OrbitalWolves plugin;
    private final NamespacedKey rodKey, sizeKey, pearlKey, commanderKey, royalKey, royalGivenKey, supremeKey, wraithKey;
    final SupremeAI supremeAI;
    final SquadAI squad;
    final Legs legs;
    Survival survival;
    RealmGuards guards;
    Tactics tactics;
    Voice voice; // the talking Commander (null without Simple Voice Chat)
    Workers workers;
    Invasion invasion;
    private final NamespacedKey totemKey;
    private int ticks;
    private final Map<UUID, Pair> byBrain = new HashMap<>();
    private final Map<UUID, Pair> byBody = new HashMap<>();
    private final Map<UUID, Long> cooldown = new HashMap<>();

    NullRod(OrbitalWolves plugin) {
        this.plugin = plugin;
        this.rodKey = new NamespacedKey(plugin, "null_rod");
        this.sizeKey = new NamespacedKey(plugin, "null_rod_size");
        this.pearlKey = new NamespacedKey(plugin, "null_pearl");
        this.commanderKey = new NamespacedKey(plugin, "null_commander");
        this.royalKey = new NamespacedKey(plugin, "royal_guard");
        this.royalGivenKey = new NamespacedKey(plugin, "royal_rod_given");
        this.supremeKey = new NamespacedKey(plugin, "supreme_rod");
        this.wraithKey = new NamespacedKey(plugin, "wraith_rod");
        this.totemKey = new NamespacedKey(plugin, "null_totem");
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        this.legs = new Legs(plugin, this);
        this.supremeAI = new SupremeAI(plugin, this);
        this.squad = new SquadAI(plugin, this);
        this.survival = new Survival(plugin, this);
    }

    /** Every fake player alive right now. */
    java.util.Collection<Pair> pairs() { return byBrain.values(); }

    private boolean physics() { return plugin.getConfig().getBoolean("survival.physics", true); }

    Pair pairOfBody(UUID id) { return byBody.get(id); }
    Pair pairOfBrain(UUID id) { return byBrain.get(id); }

    List<Pair> allWorkers() {
        List<Pair> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Pair p : byBrain.values()) if (p.worker && p.defendUntil < now) out.add(p); // fighting workers skip their job
        return out;
    }

    /** Every Worker Null, including ones busy fighting back. */
    List<Pair> workersOfAll() {
        List<Pair> out = new ArrayList<>();
        for (Pair p : byBrain.values()) if (p.worker && p.body.isValid()) out.add(p);
        return out;
    }

    /** This owner's Worker Nulls. */
    List<Pair> workersOf(UUID owner) {
        List<Pair> out = new ArrayList<>();
        for (Pair p : byBrain.values()) if (p.worker && p.owner.equals(owner) && p.body.isValid()) out.add(p);
        return out;
    }

    void removePair(Pair p) {
        p.body.getWorld().spawnParticle(Particle.PORTAL, p.body.getLocation().add(0, 1, 0), 40, 0.3, 0.8, 0.3, 0.5);
        remove(p);
    }

    /** A Worker Null: black, 10-digit name, netherite pickaxe (Efficiency V, Fortune III), no armor, never fights. */
    Pair spawnWorker(org.bukkit.OfflinePlayer owner, Location l) {
        String name = randomName();
        String tex = cfg().getString("skin-texture", "block/black_concrete");
        var profile = ResolvableProfile.resolvableProfile().name(name).uuid(UUID.randomUUID());
        if (tex != null && !tex.isBlank())
            profile.skinPatch(ResolvableProfile.SkinPatch.skinPatch().body(Key.key(tex)).build());
        ItemStack pick = gear(Material.NETHERITE_PICKAXE, Enchantment.EFFICIENCY, 5, Enchantment.FORTUNE, 3,
                Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1);
        Pair p = spawn(owner, l, profile.build(), name, new ItemStack[]{null, null, null, null, pick});
        p.worker = true;
        p.body.setCollidable(false); // workers walk through each other (100+ in one pit would jam)
        p.noBite = true;
        p.manual = true;
        p.dropGear = false;
        try { p.body.setDescription(Component.text("Worker Null", NamedTextColor.GRAY)); } catch (Throwable ignored) { }
        // workers.invulnerable: damage is cancelled in onDamage (not setInvulnerable, so we still see who hits them)
        p.brain.setInvulnerable(true);
        p.brain.setAware(false); // the worker AI moves him, not the wolf brain
        return p;
    }

    /** A Realm Guard: NULL look (black, scrambled name) in the realm's colors, patrols that realm. */
    Pair spawnGuard(org.bukkit.OfflinePlayer owner, Location l, String realmId, String realmName, String hex, boolean captain) {
        ConfigurationSection g = plugin.getConfig().getConfigurationSection("realm-guards");
        String name = randomName();
        String tex = cfg().getString("skin-texture", "block/black_concrete");
        var profile = ResolvableProfile.resolvableProfile().name(name).uuid(UUID.randomUUID());
        if (tex != null && !tex.isBlank())
            profile.skinPatch(ResolvableProfile.SkinPatch.skinPatch().body(Key.key(tex)).build());
        Pair p = spawn(owner, l, profile.build(), name, null);
        p.realm = realmId;
        p.dropGear = g != null && g.getBoolean("drop-loot", false);
        net.kyori.adventure.text.format.TextColor col = net.kyori.adventure.text.format.TextColor.fromHexString(hex == null ? "#ffffff" : hex);
        if (col == null) col = NamedTextColor.WHITE;
        p.body.customName(Component.text(name, col).decorate(TextDecoration.OBFUSCATED));
        if (g != null) p.damage = g.getDouble(captain ? "captain-damage" : "damage", captain ? 24.0 : 17.0);
        double hp = g != null ? g.getDouble(captain ? "captain-health" : "health", captain ? 40.0 : 20.0) : 20.0;
        var maxHp = p.body.getAttribute(Attribute.MAX_HEALTH);
        if (maxHp != null) maxHp.setBaseValue(hp);
        p.body.setHealth(hp);
        if (captain) {
            p.commander = true;
            p.body.getEquipment().setItemInMainHand(gear(Material.MACE, Enchantment.DENSITY, 5, Enchantment.BREACH, 4, Enchantment.WIND_BURST, 3,
                    Enchantment.FIRE_ASPECT, 2, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1));
        }
        // netherite with armor trims in the realm's color
        TrimMaterial mat = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_MATERIAL).get(NamespacedKey.minecraft(RealmGuards.trimFor(hex)));
        TrimPattern pat = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_PATTERN).get(NamespacedKey.minecraft(
                g != null ? g.getString(captain ? "captain-trim-pattern" : "trim-pattern", captain ? "silence" : "sentry") : "sentry"));
        if (mat != null && pat != null) {
            EntityEquipment eq = p.body.getEquipment();
            eq.setHelmet(trim(eq.getHelmet(), mat, pat));
            eq.setChestplate(trim(eq.getChestplate(), mat, pat));
            eq.setLeggings(trim(eq.getLeggings(), mat, pat));
            eq.setBoots(trim(eq.getBoots(), mat, pat));
        }
        squad.add(p);
        EntityEquipment eq = p.body.getEquipment();
        ItemStack off = eq.getItemInOffHand();
        if (off != null && off.getType() == Material.SHIELD && off.getItemMeta() instanceof org.bukkit.inventory.meta.ShieldMeta sm) {
            sm.setBaseColor(RealmGuards.dyeFor(hex));
            off.setItemMeta(sm);
            eq.setItemInOffHand(off);
        }
        String job = squad.job(p);
        try {
            p.body.setDescription(Component.text((captain ? "Captain" : job != null ? job : "Guard") + " of " + realmName.replace('_', ' '), col));
        } catch (Throwable ignored) { }
        return p;
    }

    private ConfigurationSection sup() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("null-rod.supreme");
        return c != null ? c : plugin.getConfig().createSection("null-rod.supreme");
    }

    // ---------------------------------------------------------------- Wraith Rod (pack of 12)

    private ConfigurationSection wr() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("null-rod.wraith");
        return c != null ? c : plugin.getConfig().createSection("null-rod.wraith");
    }

    ItemStack wraithRod() {
        ItemStack it = new ItemStack(Material.FISHING_ROD);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text("Wraith Rod", NamedTextColor.BLUE, TextDecoration.BOLD).decoration(TextDecoration.ITALIC, false));
        m.lore(List.of(
                Component.text("Right-click: a pack of " + wr().getInt("pack-size", 12) + " invisible Wraiths", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("appears where you look.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Maces, spears, riptide tridents, elytras.", NamedTextColor.BLUE).decoration(TextDecoration.ITALIC, false),
                Component.text("Sneak + right-click: send them away", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
        m.setEnchantmentGlintOverride(true);
        m.setUnbreakable(true);
        m.getPersistentDataContainer().set(wraithKey, PersistentDataType.BYTE, (byte) 1);
        it.setItemMeta(m);
        return it;
    }

    private boolean isWraithRod(ItemStack it) {
        return it != null && it.hasItemMeta() && it.getItemMeta().getPersistentDataContainer().has(wraithKey, PersistentDataType.BYTE);
    }

    List<Pair> wraithsOf(UUID owner) {
        List<Pair> out = new ArrayList<>();
        for (Pair p : byBrain.values()) if (p.wraith && p.owner.equals(owner) && p.body.isValid()) out.add(p);
        return out;
    }

    int dismissWraiths(UUID owner) {
        int n = 0;
        for (Pair p : wraithsOf(owner)) { removePair(p); n++; }
        return n;
    }

    private void useWraith(Player p) {
        UUID me = p.getUniqueId();
        if (p.isSneaking()) {
            int n = dismissWraiths(me);
            p.sendActionBar(Component.text(n > 0 ? "The Wraiths fade away." : "No Wraiths to send away.", NamedTextColor.BLUE));
            return;
        }
        if (wr().getBoolean("one-pack-only", false) && !wraithsOf(me).isEmpty()) { p.sendActionBar(Component.text("Your Wraith pack is already here.", NamedTextColor.RED)); return; }
        UUID cdKey = new UUID(me.getMostSignificantBits() ^ 0x5752414954484cL, ~me.getLeastSignificantBits());
        long now = System.currentTimeMillis(), wait = cooldown.getOrDefault(cdKey, 0L) - now;
        if (wait > 0) { p.sendActionBar(Component.text("Wraith Rod recharging: " + (wait / 1000 + 1) + "s", NamedTextColor.RED)); return; }
        cooldown.put(cdKey, now + wr().getInt("cooldown-seconds", 60) * 1000L);
        Block tb = p.getTargetBlockExact(cfg().getInt("target-range", 300), FluidCollisionMode.NEVER);
        Location center = tb != null ? tb.getLocation().add(0.5, 1, 0.5) : p.getLocation();
        int n = wr().getInt("pack-size", 12);
        World w = center.getWorld();
        w.playSound(center, Sound.ENTITY_WARDEN_EMERGE, 1.5f, 1.4f);
        for (int i = 0; i < n; i++) {
            double a = i * Math.PI * 2 / n;
            Location l = center.clone().add(Math.cos(a) * 3.5, 0, Math.sin(a) * 3.5);
            if (!l.getBlock().isPassable()) l = center.clone();
            w.spawnParticle(Particle.SOUL_FIRE_FLAME, l.clone().add(0, 1, 0), 25, 0.25, 0.8, 0.25, 0.03);
            w.spawnParticle(Particle.LARGE_SMOKE, l.clone().add(0, 1, 0), 10, 0.25, 0.8, 0.25, 0.02);
            spawnWraith(p, l, i);
        }
        p.sendActionBar(Component.text("The Wraith pack has arrived.", NamedTextColor.BLUE));
    }

    /** An invisible Wraith: max netherite with lapis rib trims (only the armor and weapon can be seen). */
    Pair spawnWraith(Player owner, Location l, int idx) {
        ConfigurationSection c = wr();
        String name = c.getString("name", "Wraith");
        var profile = ResolvableProfile.resolvableProfile().name(name).uuid(UUID.randomUUID());
        profile.skinPatch(ResolvableProfile.SkinPatch.skinPatch().body(Key.key(cfg().getString("skin-texture", "block/black_concrete"))).build());
        Pair p = spawn(owner, l, profile.build(), name, null);
        p.wraith = true;
        p.noBite = true;
        p.dropGear = false;
        p.totems = c.getInt("totems", 1);
        EntityEquipment eq = p.body.getEquipment();
        eq.setItemInMainHand(gear(Material.MACE, Enchantment.DENSITY, 5, Enchantment.BREACH, 4, Enchantment.WIND_BURST, 3,
                Enchantment.FIRE_ASPECT, 2, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1));
        try { eq.setDropChance(EquipmentSlot.HAND, 0f); } catch (Throwable ignored) { }
        TrimMaterial mat = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_MATERIAL).get(NamespacedKey.minecraft(c.getString("trim-material", "lapis")));
        TrimPattern pat = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_PATTERN).get(NamespacedKey.minecraft(c.getString("trim-pattern", "rib")));
        if (mat != null && pat != null) {
            eq.setHelmet(trim(eq.getHelmet(), mat, pat));
            eq.setChestplate(trim(eq.getChestplate(), mat, pat));
            eq.setLeggings(trim(eq.getLeggings(), mat, pat));
            eq.setBoots(trim(eq.getBoots(), mat, pat));
        }
        p.body.setCustomNameVisible(false);
        p.body.customName(null);
        try { p.body.setDescription(null); } catch (Throwable ignored) { }
        p.body.addPotionEffect(new PotionEffect(PotionEffectType.INVISIBILITY, PotionEffect.INFINITE_DURATION, 0, false, false));
        double hp = c.getDouble("health", 40.0);
        var maxHp = p.body.getAttribute(Attribute.MAX_HEALTH);
        if (maxHp != null) maxHp.setBaseValue(hp);
        p.body.setHealth(hp);
        supremeAI.addWraith(p, idx,
                gear(Material.MACE, Enchantment.DENSITY, 5, Enchantment.BREACH, 4, Enchantment.WIND_BURST, 3, Enchantment.FIRE_ASPECT, 2, Enchantment.UNBREAKING, 3),
                gear(Material.NETHERITE_SPEAR, Enchantment.SHARPNESS, 5, Enchantment.LUNGE, 3, Enchantment.FIRE_ASPECT, 2, Enchantment.UNBREAKING, 3),
                gear(Material.TRIDENT, Enchantment.RIPTIDE, 3, Enchantment.IMPALING, 5, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1));
        return p;
    }

    // ---------------------------------------------------------------- Null Assassin Rod (pack of 35)

    private NamespacedKey assassinKey() { return new NamespacedKey(plugin, "assassin_rod"); }

    private ConfigurationSection asn() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("null-rod.assassin");
        return c != null ? c : plugin.getConfig().createSection("null-rod.assassin");
    }

    ItemStack assassinRod() {
        ItemStack it = new ItemStack(Material.FISHING_ROD);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text("Null Assassin Rod", NamedTextColor.RED, TextDecoration.BOLD).decoration(TextDecoration.ITALIC, false));
        m.lore(List.of(
                Component.text("Right-click: a pack of " + asn().getInt("pack-size", 35) + " Null Assassins", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("comes to you and guards you.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Then /nas kill <player> sends them out.", NamedTextColor.RED).decoration(TextDecoration.ITALIC, false),
                Component.text("Sneak + right-click: send them away", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
        m.setEnchantmentGlintOverride(true);
        m.setUnbreakable(true);
        m.getPersistentDataContainer().set(assassinKey(), PersistentDataType.BYTE, (byte) 1);
        it.setItemMeta(m);
        return it;
    }

    private boolean isAssassinRod(ItemStack it) {
        return it != null && it.hasItemMeta() && it.getItemMeta().getPersistentDataContainer().has(assassinKey(), PersistentDataType.BYTE);
    }

    List<Pair> assassinsOf(UUID owner) {
        List<Pair> out = new ArrayList<>();
        for (Pair p : byBrain.values()) if (p.assassin && p.owner.equals(owner) && p.body.isValid()) out.add(p);
        return out;
    }

    private void useAssassins(Player p) {
        UUID me = p.getUniqueId();
        if (p.isSneaking()) {
            int n = 0;
            for (Pair x : assassinsOf(me)) { removePair(x); n++; }
            p.sendActionBar(Component.text(n > 0 ? "The Null Assassins vanish." : "No Null Assassins to send away.", NamedTextColor.RED));
            return;
        }
        if (asn().getBoolean("one-pack-only", false) && !assassinsOf(me).isEmpty()) { p.sendActionBar(Component.text("Your Null Assassins are already here.", NamedTextColor.RED)); return; }
        UUID cdKey = new UUID(me.getMostSignificantBits() ^ 0x415353415353L, ~me.getLeastSignificantBits() ^ 7);
        long now = System.currentTimeMillis(), wait = cooldown.getOrDefault(cdKey, 0L) - now;
        if (wait > 0) { p.sendActionBar(Component.text("Assassin Rod recharging: " + (wait / 1000 + 1) + "s", NamedTextColor.RED)); return; }
        cooldown.put(cdKey, now + asn().getInt("cooldown-seconds", 60) * 1000L);
        Location center = p.getLocation(); // they come to you first; /nassassin kill sends them out
        int n = asn().getInt("pack-size", 35);
        World w = center.getWorld();
        w.playSound(center, Sound.ENTITY_EVOKER_PREPARE_SUMMON, 2f, 0.6f);
        for (int i = 0; i < n; i++) {
            double a = i * Math.PI * 2 / n, r = 4 + (i % 3) * 1.6;
            Location l = center.clone().add(Math.cos(a) * r, 0, Math.sin(a) * r);
            l.setY(w.getHighestBlockYAt(l) + 1);
            if (Math.abs(l.getY() - center.getY()) > 6) l = center.clone();
            w.spawnParticle(Particle.DUST, l.clone().add(0, 1, 0), 20, 0.3, 0.8, 0.3, 0, new Particle.DustOptions(org.bukkit.Color.RED, 1.4f));
            spawnAssassin(p, l, i);
        }
        p.sendActionBar(Component.text("The Null Assassins are here. Send them with /nas kill <player>", NamedTextColor.RED));
    }

    /** Name like _gapbey7b_ : underscore, 8 random letters/digits, underscore. */
    private static String assassinName() {
        String abc = "abcdefghijklmnopqrstuvwxyz0123456789";
        ThreadLocalRandom r = ThreadLocalRandom.current();
        StringBuilder sb = new StringBuilder("_");
        for (int i = 0; i < 8; i++) sb.append(abc.charAt(r.nextInt(abc.length())));
        return sb.append('_').toString();
    }

    /** A Null Assassin: black skin, max netherite with red (redstone) flow trims, netherite sword, totems. */
    Pair spawnAssassin(Player owner, Location l, int idx) {
        ConfigurationSection c = asn();
        String name = assassinName();
        var profile = ResolvableProfile.resolvableProfile().name(name).uuid(UUID.randomUUID());
        String tex = cfg().getString("skin-texture", "block/black_concrete");
        if (tex != null && !tex.isBlank()) profile.skinPatch(ResolvableProfile.SkinPatch.skinPatch().body(Key.key(tex)).build());
        Pair p = spawn(owner, l, profile.build(), name, null);
        p.assassin = true;
        p.noBite = true;
        p.dropGear = false;
        p.totems = c.getInt("totems", 3);
        EntityEquipment eq = p.body.getEquipment();
        TrimMaterial mat = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_MATERIAL).get(NamespacedKey.minecraft(c.getString("trim-material", "redstone")));
        TrimPattern pat = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_PATTERN).get(NamespacedKey.minecraft(c.getString("trim-pattern", "flow")));
        if (mat != null && pat != null) {
            eq.setHelmet(trim(eq.getHelmet(), mat, pat));
            eq.setChestplate(trim(eq.getChestplate(), mat, pat));
            eq.setLeggings(trim(eq.getLeggings(), mat, pat));
            eq.setBoots(trim(eq.getBoots(), mat, pat));
        }
        if (p.totems > 0) eq.setItemInOffHand(new ItemStack(Material.TOTEM_OF_UNDYING));
        try { eq.setDropChance(EquipmentSlot.OFF_HAND, 0f); } catch (Throwable ignored) { }
        p.body.customName(Component.text(name, NamedTextColor.RED));
        double hp = c.getDouble("health", 20.0);
        var maxHp = p.body.getAttribute(Attribute.MAX_HEALTH);
        if (maxHp != null) maxHp.setBaseValue(hp);
        p.body.setHealth(hp);
        supremeAI.addAssassin(p, idx);
        return p;
    }

    // ---------------------------------------------------------------- Supreme Null Commander Rod

    ItemStack supremeRod() {
        ItemStack it = new ItemStack(Material.FISHING_ROD);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text("Supreme Null Commander Rod", NamedTextColor.DARK_RED, TextDecoration.BOLD).decoration(TextDecoration.ITALIC, false));
        m.lore(List.of(
                Component.text("Right-click: summon the Supreme", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Null Commander where you look.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Elytra mace dives, PvP AI, totems.", NamedTextColor.DARK_RED).decoration(TextDecoration.ITALIC, false),
                Component.text("Sneak + right-click: send him away", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
        m.setEnchantmentGlintOverride(true);
        m.setUnbreakable(true);
        m.getPersistentDataContainer().set(supremeKey, PersistentDataType.BYTE, (byte) 1);
        it.setItemMeta(m);
        return it;
    }

    private boolean isSupremeRod(ItemStack it) {
        return it != null && it.hasItemMeta() && it.getItemMeta().getPersistentDataContainer().has(supremeKey, PersistentDataType.BYTE);
    }

    private void useSupreme(Player p) {
        UUID me = p.getUniqueId();
        if (p.isSneaking()) {
            int n = 0;
            for (Pair x : new ArrayList<>(byBrain.values())) if (x.supreme && x.owner.equals(me)) { remove(x); n++; }
            p.sendActionBar(Component.text(n > 0 ? "The Supreme Commander has left." : "No Supreme Commander to send away.", NamedTextColor.DARK_RED));
            return;
        }
        int alive = 0;
        for (Pair x : byBrain.values()) if (x.supreme && x.owner.equals(me)) alive++;
        if (alive >= sup().getInt("max-alive", 1)) { p.sendActionBar(Component.text("Your Supreme Commander is already here.", NamedTextColor.RED)); return; }
        UUID cdKey = new UUID(~me.getMostSignificantBits(), me.getLeastSignificantBits());
        long now = System.currentTimeMillis(), wait = cooldown.getOrDefault(cdKey, 0L) - now;
        if (wait > 0) { p.sendActionBar(Component.text("Supreme Rod recharging: " + (wait / 1000 + 1) + "s", NamedTextColor.RED)); return; }
        cooldown.put(cdKey, now + sup().getInt("cooldown-seconds", 60) * 1000L);
        Block tb = p.getTargetBlockExact(cfg().getInt("target-range", 300), FluidCollisionMode.NEVER);
        Location center = tb != null ? tb.getLocation().add(0.5, 1, 0.5) : p.getLocation();
        World w = center.getWorld();
        double top = Math.min(center.getY() + cfg().getDouble("pearl-height", 40), w.getMaxHeight() - 2);
        for (double y = center.getY(); y < top; y += 0.8)
            w.spawnParticle(Particle.REVERSE_PORTAL, center.getX(), y, center.getZ(), 10, 0.25, 0.1, 0.25, 0.02);
        w.playSound(center, Sound.ENTITY_WITHER_SPAWN, 1.5f, 0.6f);
        p.sendActionBar(Component.text("The Supreme Null Commander is coming...", NamedTextColor.DARK_RED));
        String owner = me.toString();
        Bukkit.getScheduler().runTaskLater(plugin, () -> w.spawn(new Location(w, center.getX(), top, center.getZ()), EnderPearl.class, pearl -> {
            pearl.setVelocity(new Vector(0, -1.8, 0));
            pearl.getPersistentDataContainer().set(pearlKey, PersistentDataType.STRING, owner);
            pearl.getPersistentDataContainer().set(supremeKey, PersistentDataType.BYTE, (byte) 1);
        }), cfg().getInt("warning-ticks", 20) + 10L);
    }

    /** The boss: name '__________', max netherite + max mace, elytra dives, PvP AI, totems. */
    Pair summonSupremeAt(Player owner, Location l) {
        ConfigurationSection c = sup();
        String name = c.getString("name", "__________");
        String tex = cfg().getString("skin-texture", "block/black_concrete");
        var profile = ResolvableProfile.resolvableProfile().name(name).uuid(UUID.randomUUID());
        if (tex != null && !tex.isBlank())
            profile.skinPatch(ResolvableProfile.SkinPatch.skinPatch().body(Key.key(tex)).build());
        Pair p = spawn(owner, l, profile.build(), name, null);
        p.commander = true;
        p.supreme = true;
        p.noBite = true;
        p.totems = c.getInt("totems", 3);
        p.dropGear = c.getBoolean("drop-gear", false);
        p.body.getEquipment().setItemInMainHand(gear(Material.MACE, Enchantment.DENSITY, 5, Enchantment.BREACH, 4, Enchantment.WIND_BURST, 3,
                Enchantment.FIRE_ASPECT, 2, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1));
        try { p.body.getEquipment().setDropChance(EquipmentSlot.HAND, 0f); } catch (Throwable ignored) { }
        p.body.customName(Component.text(name, NamedTextColor.DARK_RED, TextDecoration.BOLD));
        try { p.body.setDescription(Component.text("Supreme Commander", NamedTextColor.DARK_RED)); } catch (Throwable ignored) { }
        double hp = c.getDouble("health", 100.0);
        var maxHp = p.body.getAttribute(Attribute.MAX_HEALTH);
        if (maxHp != null) maxHp.setBaseValue(hp);
        p.body.setHealth(hp);
        TrimMaterial mat = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_MATERIAL).get(NamespacedKey.minecraft(c.getString("trim-material", "netherite")));
        TrimPattern pat = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_PATTERN).get(NamespacedKey.minecraft(c.getString("trim-pattern", "silence")));
        if (mat != null && pat != null) {
            EntityEquipment eq = p.body.getEquipment();
            eq.setHelmet(trim(eq.getHelmet(), mat, pat));
            eq.setChestplate(trim(eq.getChestplate(), mat, pat));
            eq.setLeggings(trim(eq.getLeggings(), mat, pat));
            eq.setBoots(trim(eq.getBoots(), mat, pat));
        }
        supremeAI.add(p);
        return p;
    }

    ConfigurationSection cfg() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("null-rod");
        return c != null ? c : plugin.getConfig().createSection("null-rod");
    }

    private ConfigurationSection rg() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("royal-guard");
        return c != null ? c : plugin.getConfig().createSection("royal-guard");
    }

    // ---------------------------------------------------------------- the king's Royal Guard Rod

    /** Royal rod sizes from config: name -> how many guards one use calls. */
    Map<String, Integer> royalSizes() {
        Map<String, Integer> out = new LinkedHashMap<>();
        ConfigurationSection s = rg().getConfigurationSection("sizes");
        if (s != null) for (String k : s.getKeys(false)) out.put(k.toLowerCase(), Math.max(1, s.getInt(k)));
        if (out.isEmpty()) { out.put("small", 2); out.put("medium", 4); out.put("large", 8); out.put("mega", 12); }
        return out;
    }

    ItemStack royalRod() { return royalRod(rg().getString("king-size", "medium")); }

    ItemStack royalRod(String size) {
        Map<String, Integer> sizes = royalSizes();
        if (!sizes.containsKey(size)) size = sizes.keySet().iterator().next();
        int n = sizes.get(size);
        String nice = size.substring(0, 1).toUpperCase() + size.substring(1);
        ItemStack it = new ItemStack(Material.FISHING_ROD);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text("Royal Guard Rod", NamedTextColor.GOLD, TextDecoration.BOLD)
                .append(Component.text(" - ", NamedTextColor.GRAY).decoration(TextDecoration.BOLD, false))
                .append(Component.text(nice, NamedTextColor.WHITE).decoration(TextDecoration.BOLD, false))
                .decoration(TextDecoration.ITALIC, false));
        m.getPersistentDataContainer().set(sizeKey, PersistentDataType.STRING, size);
        m.lore(List.of(
                Component.text("Right-click: call " + n + " Royal Guards", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("+1 Captain with a mace.", NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false),
                Component.text("They protect the king: they attack", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("whoever hits you and whoever you hit.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Sneak + right-click: dismiss them", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
        m.setEnchantmentGlintOverride(true);
        m.setUnbreakable(true);
        m.getPersistentDataContainer().set(royalKey, PersistentDataType.BYTE, (byte) 1);
        it.setItemMeta(m);
        return it;
    }

    boolean isRoyalRod(ItemStack it) {
        return it != null && it.hasItemMeta() && it.getItemMeta().getPersistentDataContainer().has(royalKey, PersistentDataType.BYTE);
    }

    /** Kings get the rod once, the first time they are online as king. */
    void giveToKing(Player p) {
        if (!p.hasPermission("orbitalwolves.royalguard.receive")) return;
        if (p.getPersistentDataContainer().has(royalGivenKey, PersistentDataType.BYTE)) return;
        for (ItemStack left : p.getInventory().addItem(royalRod()).values()) p.getWorld().dropItemNaturally(p.getLocation(), left);
        p.getPersistentDataContainer().set(royalGivenKey, PersistentDataType.BYTE, (byte) 1);
        p.sendMessage(Component.text("👑 As king, you received the Royal Guard Rod!", NamedTextColor.GOLD));
        p.playSound(p.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1f);
        plugin.getLogger().info("Gave the Royal Guard Rod to king " + p.getName());
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) giveToKing(p); }, 60L);
    }

    /** Real-looking usernames for the guards. */
    private static String playerName() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        String[] a = {"Shadow", "Pixel", "Frost", "Dark", "Iron", "Silent", "Lucky", "Crazy", "Epic", "Night", "Storm", "Blaze",
                "Swift", "Golden", "Red", "Blue", "Mega", "Ultra", "Toxic", "Cool", "Snow", "Ghost", "Fire", "Ender", "Super", "Royal"};
        String[] b = {"Wolf", "Knight", "Gamer", "Fox", "Dragon", "Ninja", "Steve", "Miner", "Hunter", "Craft", "Blade", "Tiger",
                "Bear", "Hawk", "King", "Builder", "Archer", "Warrior", "Slayer", "Panda", "Creeper", "Viper", "Raven", "Boss"};
        String[] solo = {"Andrei", "Mihai", "Alex", "Vlad", "Ionut", "Darius", "Matei", "Luca", "Radu", "Stefan", "Bogdan", "Tudor",
                "Cristi", "Denis", "Sebi", "David", "Rares", "Edi", "Nico", "Sami"};
        String n = switch (r.nextInt(6)) {
            case 0 -> a[r.nextInt(a.length)] + b[r.nextInt(b.length)];
            case 1 -> a[r.nextInt(a.length)] + b[r.nextInt(b.length)] + (r.nextInt(90) + 10);
            case 2 -> a[r.nextInt(a.length)] + "_" + b[r.nextInt(b.length)];
            case 3 -> solo[r.nextInt(solo.length)] + (r.nextBoolean() ? "_" : "") + (2005 + r.nextInt(16));
            case 4 -> "xX" + b[r.nextInt(b.length)] + "Xx";
            default -> solo[r.nextInt(solo.length)] + b[r.nextInt(b.length)] + r.nextInt(10);
        };
        return n.length() > 16 ? n.substring(0, 16) : n;
    }

    // ---------------------------------------------------------------- the rod

    /** Rod sizes from config: name -> how many Nulls one use summons. */
    Map<String, Integer> sizes() {
        Map<String, Integer> out = new LinkedHashMap<>();
        ConfigurationSection s = cfg().getConfigurationSection("sizes");
        if (s != null) for (String k : s.getKeys(false)) out.put(k.toLowerCase(), Math.max(1, s.getInt(k)));
        if (out.isEmpty()) { out.put("small", 3); out.put("medium", 6); out.put("large", 12); out.put("mega", 24); }
        return out;
    }

    ItemStack rod(String size) {
        int n = sizes().getOrDefault(size, 3);
        String nice = size.substring(0, 1).toUpperCase() + size.substring(1);
        ItemStack it = new ItemStack(Material.FISHING_ROD);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text("Orbital Null Rod", NamedTextColor.DARK_PURPLE, TextDecoration.BOLD)
                .append(Component.text(" - ", NamedTextColor.GRAY).decoration(TextDecoration.BOLD, false))
                .append(Component.text(nice, NamedTextColor.WHITE).decoration(TextDecoration.BOLD, false))
                .decoration(TextDecoration.ITALIC, false));
        m.lore(List.of(
                Component.text("Right-click: rain " + n + " null pearls", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("where you look. A Null spawns", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("where each pearl lands.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("+1 Commander with a mace.", NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false),
                Component.text("Sneak + right-click: send them away", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
        m.setEnchantmentGlintOverride(true);
        m.setUnbreakable(true);
        m.getPersistentDataContainer().set(rodKey, PersistentDataType.BYTE, (byte) 1);
        m.getPersistentDataContainer().set(sizeKey, PersistentDataType.STRING, size);
        it.setItemMeta(m);
        return it;
    }

    boolean isRod(ItemStack it) {
        return it != null && it.hasItemMeta() && it.getItemMeta().getPersistentDataContainer().has(rodKey, PersistentDataType.BYTE);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onUse(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        ItemStack held = p.getInventory().getItemInMainHand();
        if (isSupremeRod(held)) { e.setCancelled(true); useSupreme(p); return; }
        if (isWraithRod(held)) { e.setCancelled(true); useWraith(p); return; }
        if (isAssassinRod(held)) { e.setCancelled(true); useAssassins(p); return; }
        boolean royal = isRoyalRod(held);
        if (!royal && !isRod(held)) return;
        e.setCancelled(true); // no fishing bobber
        String what = royal ? "Royal Guard" : "Null";
        if (p.isSneaking()) {
            int n = dismiss(p.getUniqueId(), royal);
            p.sendActionBar(Component.text("Sent away " + n + " " + what + "(s).", royal ? NamedTextColor.GOLD : NamedTextColor.LIGHT_PURPLE));
            return;
        }
        long now = System.currentTimeMillis();
        UUID cdKey = royal ? new UUID(p.getUniqueId().getMostSignificantBits(), ~p.getUniqueId().getLeastSignificantBits()) : p.getUniqueId();
        long wait = cooldown.getOrDefault(cdKey, 0L) - now;
        if (wait > 0) {
            p.sendActionBar(Component.text(what + " Rod recharging: " + (wait / 1000 + 1) + "s", NamedTextColor.RED));
            return;
        }
        int alive = count(p.getUniqueId(), royal);
        int cap = royal ? rg().getInt("max-alive", 10) : cfg().getInt("max-alive", 0);
        int room = cap <= 0 ? Integer.MAX_VALUE : Math.max(0, cap - alive);
        int want;
        if (royal) want = royalSizes().getOrDefault(held.getItemMeta().getPersistentDataContainer()
                .getOrDefault(sizeKey, PersistentDataType.STRING, "medium"), rg().getInt("count", 4));
        else want = sizes().getOrDefault(held.getItemMeta().getPersistentDataContainer()
                .getOrDefault(sizeKey, PersistentDataType.STRING, "small"), 3);
        boolean withCommander = royal ? rg().getBoolean("captain.enabled", true) : cfg().getBoolean("commander.enabled", true);
        int n = Math.min(room, want);
        if (n == 0) {
            p.sendActionBar(Component.text("You already have the max " + what + "s.", NamedTextColor.RED));
            return;
        }
        if (royal && withCommander && n + 1 > room) withCommander = false; // captain counts toward the guard limit too
        cooldown.put(cdKey, now + (royal ? rg().getInt("cooldown-seconds", 30) : cfg().getInt("cooldown-seconds", 5)) * 1000L);

        // Aim like the other orbital rods: the block you look at, up to target-range away.
        Block tb = p.getTargetBlockExact(cfg().getInt("target-range", 300), FluidCollisionMode.NEVER);
        Location center = tb != null ? tb.getLocation().add(0.5, 1, 0.5) : p.getLocation();
        World w = center.getWorld();
        double spread = 1.5 + Math.sqrt(n) * 1.2;
        double top = Math.min(center.getY() + cfg().getDouble("pearl-height", 40), w.getMaxHeight() - 2);
        int warn = cfg().getInt("warning-ticks", 20);

        // Warning beam at the target.
        for (double y = center.getY(); y < top; y += 1.5)
            w.spawnParticle(Particle.REVERSE_PORTAL, center.getX(), y, center.getZ(), 4, 0.1, 0.1, 0.1, 0.01);
        w.playSound(center, Sound.BLOCK_BEACON_ACTIVATE, 2f, 0.5f);
        p.sendActionBar(royal ? Component.text("The Royal Guard is coming: " + n + " guard(s)", NamedTextColor.GOLD)
                : Component.text("Null strike incoming: " + n + " pearl(s)", NamedTextColor.LIGHT_PURPLE));

        String owner = p.getUniqueId().toString();
        // Every legion gets one extra pearl: it lands first and becomes the mace Commander (Captain for guards).
        int total = n + (withCommander ? 1 : 0);
        final boolean royalF = royal, cmdF = withCommander;
        for (int i = 0; i < total; i++) {
            long delay = warn + i * 2L;
            boolean isCommander = cmdF && i == 0;
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                ThreadLocalRandom r = ThreadLocalRandom.current();
                double ang = r.nextDouble(Math.PI * 2), dist = Math.sqrt(r.nextDouble()) * spread;
                Location from = new Location(w, center.getX() + Math.cos(ang) * dist, top, center.getZ() + Math.sin(ang) * dist);
                w.spawn(from, EnderPearl.class, pearl -> {
                    pearl.setVelocity(new Vector(0, -1.6, 0));
                    pearl.getPersistentDataContainer().set(pearlKey, PersistentDataType.STRING, owner);
                    if (isCommander) pearl.getPersistentDataContainer().set(commanderKey, PersistentDataType.BYTE, (byte) 1);
                    if (royalF) pearl.getPersistentDataContainer().set(royalKey, PersistentDataType.BYTE, (byte) 1);
                });
                w.playSound(from, Sound.ENTITY_ENDER_PEARL_THROW, 1.5f, 0.6f);
            }, delay);
        }
    }

    /** A null pearl landed: no teleport, a Null appears there instead. */
    @EventHandler
    public void onPearlLand(ProjectileHitEvent e) {
        if (!(e.getEntity() instanceof EnderPearl pearl)) return;
        String o = pearl.getPersistentDataContainer().get(pearlKey, PersistentDataType.STRING);
        if (o == null) return;
        boolean isCommander = pearl.getPersistentDataContainer().has(commanderKey, PersistentDataType.BYTE);
        boolean royal = pearl.getPersistentDataContainer().has(royalKey, PersistentDataType.BYTE);
        Location l = pearl.getLocation();
        if (e.getHitBlock() != null) {
            Block b = e.getHitBlock().getRelative(e.getHitBlockFace() != null ? e.getHitBlockFace() : BlockFace.UP);
            for (int up = 0; up < 4 && !(b.isPassable() && b.getRelative(BlockFace.UP).isPassable()); up++) b = b.getRelative(BlockFace.UP);
            l = b.getLocation().add(0.5, 0, 0.5);
        }
        pearl.remove();
        World w = l.getWorld();
        w.spawnParticle(Particle.PORTAL, l.clone().add(0, 1, 0), 80, 0.3, 0.9, 0.3, 1.0);
        w.playSound(l, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 0.5f);
        Player owner = Bukkit.getPlayer(UUID.fromString(o));
        if (owner == null) return;
        if (pearl.getPersistentDataContainer().has(supremeKey, PersistentDataType.BYTE)) {
            w.strikeLightningEffect(l);
            w.playSound(l, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, 2f, 0.4f);
            w.spawnParticle(Particle.EXPLOSION, l.clone().add(0, 0.5, 0), 6, 1, 0.3, 1, 0);
            summonSupremeAt(owner, l);
            return;
        }
        Pair made;
        if (isCommander) {
            w.playSound(l, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, 2f, 0.6f);
            w.spawnParticle(Particle.EXPLOSION, l.clone().add(0, 0.5, 0), 3, 0.5, 0.2, 0.5, 0);
            made = summonCommanderAt(owner, l, royal);
        } else {
            made = summonNullAt(owner, l, royal);
        }
        String bk = pearl.getPersistentDataContainer().get(backupKey(), PersistentDataType.STRING);
        if (made != null && bk != null) { // backup for a Worker: hunt the attacker, then leave
            made.backupFor = UUID.fromString(bk);
            made.expireAt = System.currentTimeMillis() + squad.cfg().getInt("backup.max-seconds", 120) * 1000L;
            if (Bukkit.getEntity(made.backupFor) instanceof LivingEntity le) made.brain.setTarget(le);
        }
    }

    Pair summonCommanderAt(Player owner, Location l) { return summonCommanderAt(owner, l, false); }

    private NamespacedKey backupKey() { return new NamespacedKey(plugin, "null_backup"); }

    /** A mini legion (Nulls + 1 Commander) rains down around someone who attacked a Worker. */
    void rainBackup(Player owner, LivingEntity attacker, int n, boolean withCommander) {
        Location center = attacker.getLocation();
        World w = center.getWorld();
        double spread = 2 + Math.sqrt(n);
        double top = Math.min(center.getY() + cfg().getDouble("pearl-height", 40), w.getMaxHeight() - 2);
        w.playSound(center, Sound.BLOCK_BEACON_ACTIVATE, 2f, 0.5f);
        for (double y = center.getY(); y < top; y += 1.5)
            w.spawnParticle(Particle.REVERSE_PORTAL, center.getX(), y, center.getZ(), 4, 0.1, 0.1, 0.1, 0.01);
        int total = n + (withCommander ? 1 : 0);
        for (int i = 0; i < total; i++) {
            boolean isCommander = withCommander && i == 0;
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                ThreadLocalRandom r = ThreadLocalRandom.current();
                Location c = attacker.isValid() ? attacker.getLocation() : center;
                double ang = r.nextDouble(Math.PI * 2), dist = 2 + Math.sqrt(r.nextDouble()) * spread;
                Location from = new Location(w, c.getX() + Math.cos(ang) * dist, top, c.getZ() + Math.sin(ang) * dist);
                w.spawn(from, EnderPearl.class, pearl -> {
                    pearl.setVelocity(new Vector(0, -1.6, 0));
                    pearl.getPersistentDataContainer().set(pearlKey, PersistentDataType.STRING, owner.getUniqueId().toString());
                    pearl.getPersistentDataContainer().set(backupKey(), PersistentDataType.STRING, attacker.getUniqueId().toString());
                    if (isCommander) pearl.getPersistentDataContainer().set(commanderKey, PersistentDataType.BYTE, (byte) 1);
                });
            }, 10L + i * 2L);
        }
    }

    /** The legion's leader: max netherite + max mace, tougher. Nulls: underscore name. Royal Guards: a Captain with a normal name. */
    Pair summonCommanderAt(Player owner, Location l, boolean royal) {
        ConfigurationSection c = royal ? rg().getConfigurationSection("captain") : cfg().getConfigurationSection("commander");
        String name = royal ? playerName() : (c != null ? c.getString("name", "__________") : "__________");
        // Null Commanders: one random letter in the middle of the name, e.g. _____K____
        if (!royal && name.length() > 1 && (c == null || c.getBoolean("random-middle-letter", true))) {
            String letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
            int mid = name.length() / 2;
            name = name.substring(0, mid) + letters.charAt(ThreadLocalRandom.current().nextInt(letters.length())) + name.substring(mid + 1);
        }
        String tex = royal ? "" : cfg().getString("skin-texture", "block/black_concrete");
        var profile = ResolvableProfile.resolvableProfile().name(name).uuid(UUID.randomUUID());
        if (royal) addRoyalSkin(profile);
        if (tex != null && !tex.isBlank())
            profile.skinPatch(ResolvableProfile.SkinPatch.skinPatch().body(Key.key(tex)).build());
        ItemStack mace =gear(Material.MACE, Enchantment.DENSITY, 5, Enchantment.BREACH, 4, Enchantment.WIND_BURST, 3,
                Enchantment.FIRE_ASPECT, 2, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1);
        Pair p = spawn(owner, l, profile.build(), name, royal ? royalGear() : null);
        p.commander = true;
        if (royal) makeRoyal(p, "Royal Guard Captain");
        p.damage = c != null ? c.getDouble("damage", 24.0) : 24.0;
        p.body.getEquipment().setItemInMainHand(mace);
        try { p.body.getEquipment().setDropChance(EquipmentSlot.HAND, 0f); } catch (Throwable ignored) { }
        p.body.customName(royal ? Component.text(name) : Component.text(name, NamedTextColor.GOLD, TextDecoration.BOLD));
        double hp = c != null ? c.getDouble("health", 40.0) : 40.0;
        var maxHp = p.body.getAttribute(Attribute.MAX_HEALTH);
        if (maxHp != null) maxHp.setBaseValue(hp);
        p.body.setHealth(hp);
        var scale = p.body.getAttribute(Attribute.SCALE);
        if (scale != null) scale.setBaseValue(c != null ? c.getDouble("size", 1.0) : 1.0);
        // Full armor trims (default: quartz flow) on all four pieces.
        String tm = c != null ? c.getString("trim-material", royal ? "gold" : "quartz") : (royal ? "gold" : "quartz");
        String tp = c != null ? c.getString("trim-pattern", "flow") : "flow";
        TrimMaterial mat = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_MATERIAL).get(NamespacedKey.minecraft(tm));
        TrimPattern pat = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_PATTERN).get(NamespacedKey.minecraft(tp));
        if (mat != null && pat != null) {
            EntityEquipment eq = p.body.getEquipment();
            eq.setHelmet(trim(eq.getHelmet(), mat, pat));
            eq.setChestplate(trim(eq.getChestplate(), mat, pat));
            eq.setLeggings(trim(eq.getLeggings(), mat, pat));
            eq.setBoots(trim(eq.getBoots(), mat, pat));
        }
        squad.add(p);
        return p;
    }

    private static ItemStack trim(ItemStack it, TrimMaterial mat, TrimPattern pat) {
        if (it == null || !(it.getItemMeta() instanceof ArmorMeta am)) return it;
        am.setTrim(new ArmorTrim(mat, pat));
        it.setItemMeta(am);
        return it;
    }

    /** Royal look: description line under the name, gear never drops (unless config says so). */
    private void makeRoyal(Pair p, String title) {
        p.royal = true;
        p.dropGear = rg().getBoolean("drop-gear", false);
        try { p.body.setDescription(Component.text(title, NamedTextColor.GOLD)); } catch (Throwable ignored) { }
    }

    Pair summonNullAt(Player owner, Location l) { return summonNullAt(owner, l, false); }

    /** Spawn one Null / Royal Guard at a spot (respects the cap). Only jumps the closest player if attack-nearby-on-landing is on. */
    Pair summonNullAt(Player owner, Location l, boolean royal) {
        int cap = royal ? rg().getInt("max-alive", 10) : cfg().getInt("max-alive", 0);
        if (cap > 0 && count(owner.getUniqueId(), royal) >= cap) return null;
        Pair pair = summon(owner, l, royal);
        if (royal) return pair;
        if (!cfg().getBoolean("attack-nearby-on-landing", false)) return pair;
        Player best = null;
        double bestD = 12 * 12;
        for (Player other : l.getWorld().getPlayers()) {
            if (other.equals(owner) || other.getGameMode() == GameMode.CREATIVE || other.getGameMode() == GameMode.SPECTATOR) continue;
            double d = other.getLocation().distanceSquared(l);
            if (d < bestD) { bestD = d; best = other; }
        }
        if (best != null) pair.brain.setTarget(best);
        return pair;
    }

    /** A fighter that looks exactly like 'of' (skin, name, gear) and hunts it. Owned by 'owner'. */
    Pair mirror(Player owner, LivingEntity of, Location l, int seconds, double damage) {
        ResolvableProfile prof;
        String name = of.getName();
        if (of instanceof Player tp) {
            prof = ResolvableProfile.resolvableProfile().name(tp.getName()).uuid(tp.getUniqueId())
                    .addProperties(tp.getPlayerProfile().getProperties()).build();
        } else {
            prof = ResolvableProfile.resolvableProfile().name(randomName()).uuid(UUID.randomUUID()).build();
        }
        EntityEquipment src = of.getEquipment();
        ItemStack[] gear = src == null ? null : new ItemStack[]{
                copy(src.getHelmet()), copy(src.getChestplate()), copy(src.getLeggings()), copy(src.getBoots()), copy(src.getItemInMainHand())};
        Pair p = spawn(owner, l, prof, name, gear);
        p.dropGear = false;
        p.mirror = true;
        p.damage = damage;
        p.expireAt = System.currentTimeMillis() + seconds * 1000L;
        p.brain.setTarget(of);
        return p;
    }

    private static ItemStack copy(ItemStack it) { return it == null ? null : it.clone(); }

    /** True if e is the owner or one of the owner's Nulls/mirrors. */
    /** Friendly to this fake player: its owner and the owner's bots, except guards of realms at war with it. */
    boolean friendlyTo(Pair p, Entity e) {
        if (e == null) return false;
        Pair o = byBrain.get(e.getUniqueId());
        if (o == null) o = byBody.get(e.getUniqueId());
        if (o != null && guards != null && guards.atWar(p, o)) return false;
        return isFriendly(p.owner, e);
    }

    boolean isFriendly(UUID owner, Entity e) {
        if (e == null) return false;
        if (e.getUniqueId().equals(owner)) return true;
        Pair p = byBrain.get(e.getUniqueId());
        if (p == null) p = byBody.get(e.getUniqueId());
        return p != null && p.owner.equals(owner);
    }

    @EventHandler(ignoreCancelled = true)
    public void onFish(PlayerFishEvent e) {
        ItemStack h = e.getPlayer().getInventory().getItemInMainHand();
        if (isRod(h) || isRoyalRod(h) || isSupremeRod(h) || isWraithRod(h) || isAssassinRod(h)) e.setCancelled(true);
    }

    // ---------------------------------------------------------------- summoning

    private static String randomName() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) sb.append((char) ('0' + r.nextInt(10))); // 10 random digits
        return sb.toString();
    }

    private static ItemStack gear(Material m, Object... enchLevels) {
        ItemStack it = new ItemStack(m);
        for (int i = 0; i + 1 < enchLevels.length; i += 2)
            it.addUnsafeEnchantment((Enchantment) enchLevels[i], (Integer) enchLevels[i + 1]);
        return it;
    }

    private Pair summon(Player owner, Location l, boolean royal) {
        String name = royal ? playerName() : randomName();
        // Skin: any texture from the game itself, e.g. block/black_concrete = fully black. Empty = normal skin.
        // Royal Guards keep a normal player skin (picked from the default skins by their random UUID).
        String tex = royal ? rg().getString("skin-texture", "") : cfg().getString("skin-texture", "block/black_concrete");
        var profile = ResolvableProfile.resolvableProfile().name(name).uuid(UUID.randomUUID());
        if (royal) addRoyalSkin(profile);
        if (tex != null && !tex.isBlank())
            profile.skinPatch(ResolvableProfile.SkinPatch.skinPatch().body(Key.key(tex)).build());
        Pair p = spawn(owner, l, profile.build(), name, royal ? royalGear() : null);
        if (royal) {
            makeRoyal(p, "Royal Guard");
            p.damage = rg().getDouble("damage", 16.0);
        }
        squad.add(p);
        return p;
    }

    /** Knight skin (a real signed Mojang skin) from config royal-guard.skin.value/signature. */
    private void addRoyalSkin(ResolvableProfile.Builder profile) {
        String v = rg().getString("skin.value", ""), s = rg().getString("skin.signature", "");
        if (v == null || v.isBlank()) return;
        profile.addProperties(List.of(new com.destroystokyo.paper.profile.ProfileProperty("textures", v,
                s == null || s.isBlank() ? null : s)));
    }

    /** Royal Guards: full max-enchanted diamond (helmet, chest, legs, boots, sword). */
    private static ItemStack[] royalGear() {
        return new ItemStack[]{
                gear(Material.DIAMOND_HELMET, Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3,
                        Enchantment.MENDING, 1, Enchantment.RESPIRATION, 3, Enchantment.AQUA_AFFINITY, 1),
                gear(Material.DIAMOND_CHESTPLATE, Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1),
                gear(Material.DIAMOND_LEGGINGS, Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3,
                        Enchantment.MENDING, 1, Enchantment.SWIFT_SNEAK, 3),
                gear(Material.DIAMOND_BOOTS, Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3,
                        Enchantment.MENDING, 1, Enchantment.FEATHER_FALLING, 4, Enchantment.DEPTH_STRIDER, 3),
                gear(Material.DIAMOND_SWORD, Enchantment.SHARPNESS, 5, Enchantment.FIRE_ASPECT, 2,
                        Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1, Enchantment.LOOTING, 3, Enchantment.SWEEPING_EDGE, 3)};
    }

    /** gear = helmet, chest, legs, boots, hand (null = full max netherite). */
    private Pair spawn(org.bukkit.OfflinePlayer owner, Location l, ResolvableProfile skin, String name, ItemStack[] gear) {
        int spd = cfg().getInt("speed-level", 2), str = cfg().getInt("strength-level", 2);
        int inf = PotionEffect.INFINITE_DURATION;
        Wolf brain = l.getWorld().spawn(l, Wolf.class, w -> {
            w.setTamed(true);
            w.setOwner(owner);
            w.setInvisible(true);
            w.setSilent(true);
            w.setPersistent(false);
            w.setAdult();
            w.setCollidable(false); // the brain never pushes the body around
            var ms = w.getAttribute(Attribute.MOVEMENT_SPEED);
            if (ms != null && physics()) ms.setBaseValue(0); // the body walks (real physics), not the wolf
            if (spd > 0) w.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, inf, spd - 1, false, false));
            if (str > 0) w.addPotionEffect(new PotionEffect(PotionEffectType.STRENGTH, inf, str - 1, false, false));
        });
        double hp = cfg().getDouble("health", 20.0);
        Mannequin body = l.getWorld().spawn(l, Mannequin.class, m -> {
            m.setProfile(skin);
            m.customName(Component.text(name));
            m.setCustomNameVisible(true);
            try { m.setDescription(null); } catch (Throwable ignored) { m.setDescription(Component.empty()); }
            if (physics()) Legs.physical(m); // gravity, collisions, knockback - like a player
            else { m.setGravity(false); m.setImmovable(true); }
            m.setPersistent(false);
            var maxHp = m.getAttribute(Attribute.MAX_HEALTH);
            if (maxHp != null) maxHp.setBaseValue(hp);
            m.setHealth(hp);
            EntityEquipment eq = m.getEquipment();
            if (gear != null) {
                eq.setHelmet(gear[0]); eq.setChestplate(gear[1]); eq.setLeggings(gear[2]); eq.setBoots(gear[3]); eq.setItemInMainHand(gear[4]);
            } else {
            eq.setHelmet(gear(Material.NETHERITE_HELMET, Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3,
                    Enchantment.MENDING, 1, Enchantment.RESPIRATION, 3, Enchantment.AQUA_AFFINITY, 1));
            eq.setChestplate(gear(Material.NETHERITE_CHESTPLATE, Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1));
            eq.setLeggings(gear(Material.NETHERITE_LEGGINGS, Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3,
                    Enchantment.MENDING, 1, Enchantment.SWIFT_SNEAK, 3));
            eq.setBoots(gear(Material.NETHERITE_BOOTS, Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3,
                    Enchantment.MENDING, 1, Enchantment.FEATHER_FALLING, 4, Enchantment.DEPTH_STRIDER, 3));
            eq.setItemInMainHand(gear(Material.NETHERITE_SWORD, Enchantment.SHARPNESS, 5, Enchantment.FIRE_ASPECT, 2,
                    Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1, Enchantment.LOOTING, 3, Enchantment.SWEEPING_EDGE, 3));
            }
            for (EquipmentSlot s : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET, EquipmentSlot.HAND}) {
                try { eq.setDropChance(s, 0f); } catch (Throwable ignored) { }
            }
            if (spd > 0) m.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, inf, spd - 1, false, false));
            if (str > 0) m.addPotionEffect(new PotionEffect(PotionEffectType.STRENGTH, inf, str - 1, false, false));
        });
        Pair pair = new Pair(brain, body, owner.getUniqueId());
        byBrain.put(brain.getUniqueId(), pair);
        byBody.put(body.getUniqueId(), pair);
        return pair;
    }

    private int count(UUID owner) {
        int n = 0;
        for (Pair p : byBrain.values()) if (p.owner.equals(owner)) n++;
        return n;
    }

    private int count(UUID owner, boolean royal) {
        int n = 0;
        for (Pair p : byBrain.values()) if (p.owner.equals(owner) && p.royal == royal && !p.worker && !p.wraith && !p.assassin && p.realm == null) n++;
        return n;
    }

    int dismiss(UUID owner) { return dismiss(owner, null); }

    /** royal: true = only Royal Guards, false = only Nulls, null = all. */
    int dismiss(UUID owner, Boolean royal) {
        int n = 0;
        for (Pair p : new ArrayList<>(byBrain.values())) {
            if (owner != null && !p.owner.equals(owner)) continue;
            if (royal != null && p.royal != royal) continue;
            if (royal != null && (p.worker || p.wraith || p.assassin || p.realm != null)) continue; // these are sent away with their own rod / command
            p.body.getWorld().spawnParticle(Particle.PORTAL, p.body.getLocation().add(0, 1, 0), 40, 0.3, 0.8, 0.3, 0.5);
            remove(p);
            n++;
        }
        return n;
    }

    private void remove(Pair p) {
        if (survival != null) survival.gone(p);
        legs.forget(p);
        if (tactics != null) tactics.forget(p);
        byBrain.remove(p.brain.getUniqueId());
        byBody.remove(p.body.getUniqueId());
        if (p.brain.isValid()) p.brain.remove();
        if (p.body.isValid()) p.body.remove();
    }

    /** Glue each body to its brain. */
    private void tick() {
        ticks++;
        if (ticks % 10 == 0) totemCheck();
        legs.waterTick();
        for (Pair p : new ArrayList<>(byBrain.values())) {
            if (!p.brain.isValid() || !p.body.isValid()) { remove(p); continue; }
            if (p.expireAt > 0 && System.currentTimeMillis() > p.expireAt) {
                p.body.getWorld().spawnParticle(Particle.PORTAL, p.body.getLocation().add(0, 1, 0), 40, 0.3, 0.8, 0.3, 0.5);
                remove(p);
                continue;
            }
            if (p.brain.isSitting()) p.brain.setSitting(false);
            if (physics()) {
                // the body is the real thing (walks, falls, gets knocked back); the invisible brain just stays inside it
                if (legs.unstuck(p)) continue; // was inside a block: stepped out
                legs.clutch(p); // water bucket: break falls, get out of cobwebs
                p.brain.teleport(p.body.getLocation());
                p.brain.setVelocity(new Vector(0, 0, 0));
                if (p.manual || p.worker) continue; // an AI is steering this one itself
                LivingEntity t = p.brain.getTarget() instanceof LivingEntity le && le.isValid() && !le.isDead()
                        && le.getWorld().equals(p.body.getWorld()) && !friendlyTo(p, le) ? le : null;
                if (t != null) legs.chase(p, t, 2.4, true);
                else if (p.realm != null) legs.brake(p); // guards: the patrol walks them
                else {
                    Player o = Bukkit.getPlayer(p.owner);
                    if (o != null && !o.isDead()) legs.followOwner(p, o, 3.5);
                    else legs.brake(p);
                }
                continue;
            }
            if (p.manual) { // AI is flying the body: keep the invisible brain with it
                p.brain.teleport(p.body.getLocation());
                p.brain.setVelocity(new Vector(0, 0, 0));
                continue;
            }
            Location l = p.brain.getLocation();
            l.setYaw(p.brain.getBodyYaw());
            p.body.teleport(l);
        }
    }

    // ---------------------------------------------------------------- combat

    private static Entity source(Entity damager) {
        if (damager instanceof Projectile pr && pr.getShooter() instanceof Entity e) return e;
        return damager;
    }

    private boolean friendly(Pair p, Entity attacker) {
        if (attacker == null) return false;
        if (attacker.getUniqueId().equals(p.owner)) return true;
        Pair other = byBrain.get(attacker.getUniqueId());
        if (other == null) other = byBody.get(attacker.getUniqueId());
        if (other != null && guards != null && guards.atWar(p, other)) return false; // guards of warring realms fight
        return other != null && other.owner.equals(p.owner);
    }

    /** The owner hitting their own bot (null-rod.owner-can-hit): it gets hurt, but nobody turns on the owner. */
    private boolean ownerHit(Pair p, Entity attacker) {
        return attacker != null && attacker.getUniqueId().equals(p.owner) && cfg().getBoolean("owner-can-hit", true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        Entity victim = e.getEntity();

        // The brain does the hitting: swap the wolf bite for a netherite sword hit from the fake player.
        if (e instanceof EntityDamageByEntityEvent by && byBrain.containsKey(by.getDamager().getUniqueId())) {
            Pair p = byBrain.get(by.getDamager().getUniqueId());
            e.setCancelled(true);
            if (p.noBite) return; // the Supreme AI does its own hitting
            if (!(victim instanceof LivingEntity target) || friendly(p, victim)) return;
            if (tactics != null) tactics.axeBreak(p, target); // they block: axe the shield down first
            p.body.swingMainHand();
            double dmg = (p.damage >= 0 ? p.damage : cfg().getDouble("damage", 17.0)) * Survival.handFactor(p);
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!target.isValid() || !p.body.isValid()) return;
                target.damage(dmg, DamageSource.builder(DamageType.MOB_ATTACK)
                        .withCausingEntity(p.body).withDirectEntity(p.body).build());
                target.setFireTicks(Math.max(target.getFireTicks(), 160)); // Fire Aspect II
                if (p.commander) { // mace smash: boom + launch
                    Location tl = target.getLocation();
                    tl.getWorld().playSound(tl, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, 1.5f, 1f);
                    tl.getWorld().spawnParticle(Particle.EXPLOSION, tl.clone().add(0, 0.5, 0), 1);
                    target.setVelocity(target.getVelocity().add(new Vector(0, 0.9, 0)));
                }
            });
            return;
        }

        // Hits on the invisible brain go to the body instead. The brain itself never takes damage.
        Pair asBrain = byBrain.get(victim.getUniqueId());
        if (asBrain != null) {
            e.setCancelled(true);
            if (e instanceof EntityDamageByEntityEvent by) {
                Entity attacker = source(by.getDamager());
                if ((ownerHit(asBrain, attacker) || !friendly(asBrain, attacker)) && attacker instanceof LivingEntity le) {
                    asBrain.body.damage(e.getDamage(), le);
                }
            }
            return;
        }

        Pair asBody = byBody.get(victim.getUniqueId());
        if (asBody != null) {
            if (asBody.worker && plugin.getConfig().getBoolean("workers.invulnerable", true)) { e.setCancelled(true); return; }
            switch (e.getCause()) {
                case CRAMMING -> { e.setCancelled(true); return; }
                case SUFFOCATION -> { if (!physics() || !plugin.getConfig().getBoolean("survival.suffocation", false)) { e.setCancelled(true); return; } } // they step out of walls instead
                case FALL, DROWNING -> { if (!physics()) { e.setCancelled(true); return; } } // real players get these too
                default -> { }
            }
            if (e instanceof EntityDamageByEntityEvent by) {
                Entity attacker = source(by.getDamager());
                if (ownerHit(asBody, attacker)) return; // you can hit your own bots - they take it and never fight back
                if (friendly(asBody, attacker)) { e.setCancelled(true); return; }
                if (attacker instanceof LivingEntity le) asBody.brain.setTarget(le); // fight back
            }
        }
    }

    /** Nulls never pick a fight on sight: they only go after whoever hits you, whoever you hit, or whoever hits them. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTarget(EntityTargetEvent e) {
        if (!byBrain.containsKey(e.getEntity().getUniqueId()) || e.getTarget() == null) return;
        switch (e.getReason()) {
            case OWNER_ATTACKED_TARGET -> { // you hit a friend from your realm (or an allied one) by accident: they stay out of it
                Pair p = byBrain.get(e.getEntity().getUniqueId());
                if (p != null && p.realm == null && tactics != null && tactics.friends(p.owner, e.getTarget())) e.setCancelled(true);
            }
            case TARGET_ATTACKED_OWNER, TARGET_ATTACKED_ENTITY, CUSTOM -> { }
            default -> e.setCancelled(true);
        }
    }

    @EventHandler
    public void onDeath(EntityDeathEvent e) {
        Pair p = byBody.get(e.getEntity().getUniqueId());
        if (p == null) return;
        e.getDrops().clear();
        e.setDroppedExp(0);
        if (survival != null) survival.onDeath(p, e);
        boolean everything = survival != null && survival.dropsAll(p); // like a real player: the whole inventory
        if (everything || (p.dropGear && cfg().getBoolean("drop-gear", true))) {
            EntityEquipment eq = p.body.getEquipment();
            for (ItemStack it : new ItemStack[]{eq.getHelmet(), eq.getChestplate(), eq.getLeggings(), eq.getBoots(), eq.getItemInMainHand(),
                    everything ? eq.getItemInOffHand() : null})
                if (it != null && !it.getType().isAir()) e.getDrops().add(it.clone());
        }
        if (everything) {
            java.util.Set<Material> have = java.util.EnumSet.noneOf(Material.class);
            for (ItemStack it : e.getDrops()) if (it != null) have.add(it.getType());
            List<ItemStack> spare = new ArrayList<>(supremeAI.carried(p));
            spare.addAll(squad.carried(p));
            for (ItemStack it : spare) {
                if (it == null || it.getType().isAir() || have.contains(it.getType())) continue;
                ItemStack worn = survival.prepare(p, it); // with its wear; null = it broke
                if (worn != null) { e.getDrops().add(worn); have.add(it.getType()); }
            }
            if (p.totems > 0) e.getDrops().add(new ItemStack(Material.TOTEM_OF_UNDYING, Math.min(64, p.totems)));
        }
        remove(p);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEntityEvent e) {
        UUID id = e.getRightClicked().getUniqueId();
        if (byBrain.containsKey(id) || byBody.containsKey(id)) e.setCancelled(true);
    }

    // ---------------------------------------------------------------- Totem of NULL

    /**
     * The Totem of NULL: whoever holds it in a hand commands the Null army bound to it. It saves you like a real totem,
     * but when it pops, that whole army turns to dust. Cursed: it can't be dropped or stored, and it vanishes when you die.
     */
    ItemStack totem(UUID army) {
        ItemStack it = new ItemStack(Material.TOTEM_OF_UNDYING);
        ItemMeta m = it.getItemMeta();
        m.addEnchant(org.bukkit.enchantments.Enchantment.BINDING_CURSE, 1, true);
        m.addEnchant(org.bukkit.enchantments.Enchantment.VANISHING_CURSE, 1, true);
        m.displayName(Component.text("Totem of NULL", NamedTextColor.DARK_PURPLE, TextDecoration.BOLD).decoration(TextDecoration.ITALIC, false));
        m.lore(List.of(
                Component.text("Whoever holds this commands the NULL.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Right-click: follow / guard / stay", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Left-click a target: attack it", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Saves you from death - but when it pops,", NamedTextColor.DARK_RED).decoration(TextDecoration.ITALIC, false),
                Component.text("its whole NULL army dies with it.", NamedTextColor.DARK_RED).decoration(TextDecoration.ITALIC, false)));
        m.setEnchantmentGlintOverride(true);
        m.getPersistentDataContainer().set(totemKey, PersistentDataType.STRING, army.toString());
        it.setItemMeta(m);
        return it;
    }

    boolean isTotem(ItemStack it) {
        return it != null && it.hasItemMeta() && it.getItemMeta().getPersistentDataContainer().has(totemKey, PersistentDataType.STRING);
    }

    /** Normal Nulls and their Commanders go with the totem (not workers, guards, packs, royal guards or the Supreme). */
    private static boolean followsTotem(Pair p) {
        return !p.royal && !p.worker && !p.wraith && !p.assassin && !p.supreme && !p.mirror && p.realm == null && p.backupFor == null;
    }

    private void totemCheck() {
        for (Player pl : Bukkit.getOnlinePlayers()) {
            for (ItemStack it : new ItemStack[]{pl.getInventory().getItemInMainHand(), pl.getInventory().getItemInOffHand()}) {
                if (!isTotem(it)) continue;
                ItemMeta m = it.getItemMeta();
                UUID army;
                try { army = UUID.fromString(m.getPersistentDataContainer().get(totemKey, PersistentDataType.STRING)); } catch (Exception ex) { continue; }
                if (army.equals(pl.getUniqueId())) continue;
                int n = 0;
                for (Pair p : byBrain.values()) {
                    if (!p.owner.equals(army) || !followsTotem(p)) continue;
                    p.owner = pl.getUniqueId();
                    p.brain.setOwner(pl);
                    if (p.brain.getTarget() != null && p.brain.getTarget().equals(pl)) p.brain.setTarget(null);
                    n++;
                }
                m.getPersistentDataContainer().set(totemKey, PersistentDataType.STRING, pl.getUniqueId().toString());
                it.setItemMeta(m);
                pl.showTitle(net.kyori.adventure.title.Title.title(Component.text("Totem of NULL", NamedTextColor.DARK_PURPLE),
                        Component.text(n + " Nulls obey you now", NamedTextColor.GRAY)));
                pl.playSound(pl.getLocation(), Sound.ITEM_TOTEM_USE, 0.6f, 0.6f);
                Player old = Bukkit.getPlayer(army);
                if (old != null) old.sendMessage(Component.text("Your Totem of NULL is in " + pl.getName() + "'s hand. Your " + n + " Nulls obey them now!", NamedTextColor.RED));
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onTotemUse(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (!isTotem(e.getPlayer().getInventory().getItemInMainHand())) return;
        e.setCancelled(true);
        squad.cycleOrder(e.getPlayer());
    }

    /** The totem popped: it saved its holder, and its whole army turns to purple dust (no loot). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTotemPop(org.bukkit.event.entity.EntityResurrectEvent e) {
        if (!(e.getEntity() instanceof Player pl) || e.getHand() == null) return;
        ItemStack it = pl.getInventory().getItem(e.getHand());
        if (!isTotem(it)) return;
        UUID army;
        try { army = UUID.fromString(it.getItemMeta().getPersistentDataContainer().get(totemKey, PersistentDataType.STRING)); } catch (Exception ex) { army = pl.getUniqueId(); }
        int n = 0;
        for (Pair p : new ArrayList<>(byBrain.values())) {
            if (!p.owner.equals(army) || !followsTotem(p)) continue;
            Location l = p.body.getLocation().add(0, 1, 0);
            l.getWorld().spawnParticle(Particle.DUST, l, 40, 0.35, 0.8, 0.35, new Particle.DustOptions(org.bukkit.Color.fromRGB(0x8E44AD), 1.6f));
            l.getWorld().spawnParticle(Particle.WITCH, l, 20, 0.3, 0.7, 0.3, 0.02);
            l.getWorld().playSound(l, Sound.ENTITY_ILLUSIONER_MIRROR_MOVE, 0.7f, 0.6f);
            remove(p); // removed, not killed: nothing drops
            n++;
        }
        pl.showTitle(net.kyori.adventure.title.Title.title(Component.text("Totem of NULL", NamedTextColor.DARK_PURPLE),
                Component.text(n == 0 ? "saved you" : n + " Nulls gave their lives for you", NamedTextColor.GRAY)));
        pl.playSound(pl.getLocation(), Sound.ENTITY_WITHER_DEATH, 0.5f, 1.4f);
        Player o = Bukkit.getPlayer(army);
        if (o != null && !o.equals(pl)) o.sendMessage(Component.text("Your Totem of NULL popped in " + pl.getName() + "'s hand - your " + n + " Nulls turned to dust.", NamedTextColor.RED));
    }

    // Curse of Binding for a totem: it can be moved around your own inventory, but never dropped or put anywhere else.

    @EventHandler(ignoreCancelled = true)
    public void onTotemThrow(org.bukkit.event.player.PlayerDropItemEvent e) {
        if (isTotem(e.getItemDrop().getItemStack())) { e.setCancelled(true); totemNo(e.getPlayer()); }
    }

    @EventHandler(ignoreCancelled = true)
    public void onTotemStore(org.bukkit.event.inventory.InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player pl)) return;
        ItemStack cur = e.getCurrentItem(), cursor = e.getCursor();
        ItemStack swap = e.getHotbarButton() >= 0 ? pl.getInventory().getItem(e.getHotbarButton()) : null;
        if (e.getClick() == org.bukkit.event.inventory.ClickType.SWAP_OFFHAND) swap = pl.getInventory().getItemInOffHand();
        boolean any = isTotem(cur) || isTotem(cursor) || isTotem(swap);
        if (!any) return;
        var top = e.getView().getTopInventory().getType();
        boolean ownOnly = top == org.bukkit.event.inventory.InventoryType.CRAFTING || top == org.bukkit.event.inventory.InventoryType.CREATIVE;
        boolean intoTop = e.getClickedInventory() != null && e.getClickedInventory() != pl.getInventory();
        boolean bad = false;
        if (e.getAction() == org.bukkit.event.inventory.InventoryAction.DROP_ALL_CURSOR || e.getAction() == org.bukkit.event.inventory.InventoryAction.DROP_ONE_CURSOR
                || e.getAction() == org.bukkit.event.inventory.InventoryAction.DROP_ALL_SLOT || e.getAction() == org.bukkit.event.inventory.InventoryAction.DROP_ONE_SLOT) bad = isTotem(cursor) || isTotem(cur);
        else if (!ownOnly && intoTop && (isTotem(cursor) || isTotem(swap))) bad = true;                     // placed into a chest
        else if (!ownOnly && e.isShiftClick() && !intoTop && isTotem(cur)) bad = true;                          // shift-clicked into a chest
        else if (!ownOnly && e.getAction() == org.bukkit.event.inventory.InventoryAction.COLLECT_TO_CURSOR) bad = false;
        if (!bad) {                                                                                             // into a bundle
            boolean bundleCur = cur != null && org.bukkit.Tag.ITEMS_BUNDLES.isTagged(cur.getType()), bundleCursor = cursor != null && org.bukkit.Tag.ITEMS_BUNDLES.isTagged(cursor.getType());
            if ((isTotem(cursor) && bundleCur) || (isTotem(cur) && bundleCursor)) bad = true;
        }
        if (bad) { e.setCancelled(true); totemNo(pl); }
    }

    @EventHandler(ignoreCancelled = true)
    public void onTotemDrag(org.bukkit.event.inventory.InventoryDragEvent e) {
        if (!isTotem(e.getOldCursor())) return;
        int topSize = e.getView().getTopInventory().getSize();
        var top = e.getView().getTopInventory().getType();
        if (top == org.bukkit.event.inventory.InventoryType.CRAFTING || top == org.bukkit.event.inventory.InventoryType.CREATIVE) return;
        for (int raw : e.getRawSlots()) if (raw < topSize) { e.setCancelled(true); if (e.getWhoClicked() instanceof Player pl) totemNo(pl); return; }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onTotemPlace(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getClickedBlock() == null) return;
        Player pl = e.getPlayer();
        if (!isTotem(pl.getInventory().getItemInMainHand()) && !isTotem(pl.getInventory().getItemInOffHand())) return;
        String t = e.getClickedBlock().getType().name();
        if (t.equals("DECORATED_POT") || t.endsWith("SHELF") || t.equals("CHISELED_BOOKSHELF")) { e.setCancelled(true); totemNo(pl); }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onTotemGive(org.bukkit.event.player.PlayerInteractEntityEvent e) {
        Player pl = e.getPlayer();
        if (!isTotem(pl.getInventory().getItem(e.getHand()))) return;
        if (e.getRightClicked() instanceof org.bukkit.entity.ItemFrame || e.getRightClicked() instanceof org.bukkit.entity.Allay
                || e.getRightClicked() instanceof org.bukkit.entity.ArmorStand) { e.setCancelled(true); totemNo(pl); }
    }

    @EventHandler(ignoreCancelled = true)
    public void onTotemStand(org.bukkit.event.player.PlayerArmorStandManipulateEvent e) {
        if (isTotem(e.getPlayerItem())) { e.setCancelled(true); totemNo(e.getPlayer()); }
    }

    private void totemNo(Player pl) {
        pl.sendActionBar(Component.text("The Totem of NULL is cursed - it won't leave you.", NamedTextColor.DARK_PURPLE));
    }

    @EventHandler
    public void onTotemDrop(org.bukkit.event.entity.ItemSpawnEvent e) {
        if (!isTotem(e.getEntity().getItemStack())) return;
        e.getEntity().setInvulnerable(true);     // no lava, fire or cactus
        e.getEntity().setUnlimitedLifetime(true); // never despawns
    }

    // ---------------------------------------------------------------- command

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (a.length > 0 && SquadAI.ORDERS.contains(a[0].toLowerCase())) {
            if (!(s instanceof Player p)) { s.sendMessage("§cPlayers only."); return true; }
            squad.order(p, a);
            return true;
        }
        if (a.length > 0 && a[0].equalsIgnoreCase("clear")) {
            s.sendMessage("§5Removed " + dismiss(null) + " fake player(s).");
            return true;
        }
        if (a.length > 0 && a[0].equalsIgnoreCase("invasion")) {
            if (!(s instanceof Player p)) { s.sendMessage("§cPlayers only."); return true; }
            if (invasion != null) invasion.start(p);
            return true;
        }
        if (a.length > 0 && a[0].equalsIgnoreCase("totem")) {
            Player target = a.length > 1 ? Bukkit.getPlayerExact(a[1]) : (s instanceof Player p ? p : null);
            if (target == null) { s.sendMessage("§cPlayer not found."); return true; }
            target.getInventory().addItem(totem(target.getUniqueId()));
            s.sendMessage("§5Gave a Totem of NULL to " + target.getName() + ". Whoever holds it commands their Nulls. It saves you from death, but then their army turns to dust.");
            return true;
        }
        if (a.length > 0 && a[0].equalsIgnoreCase("supreme")) {
            Player target = a.length > 1 ? Bukkit.getPlayerExact(a[1]) : (s instanceof Player p ? p : null);
            if (target == null) { s.sendMessage("§cPlayer not found."); return true; }
            target.getInventory().addItem(supremeRod());
            s.sendMessage("§4Gave the Supreme Null Commander Rod to " + target.getName() + ".");
            return true;
        }
        Map<String, Integer> sizes = sizes();
        if (a.length > 0 && a[0].equalsIgnoreCase("all")) {
            Player target = a.length > 1 ? Bukkit.getPlayerExact(a[1]) : (s instanceof Player p ? p : null);
            if (target == null) { s.sendMessage("§cPlayer not found."); return true; }
            for (String size : sizes.keySet()) target.getInventory().addItem(rod(size));
            s.sendMessage("§5Gave every Null Rod size to " + target.getName() + ".");
            return true;
        }
        String size = a.length > 0 && sizes.containsKey(a[0].toLowerCase()) ? a[0].toLowerCase() : null;
        int pi = size != null ? 1 : 0;
        if (size == null) size = sizes.keySet().iterator().next();
        Player target = a.length > pi ? Bukkit.getPlayerExact(a[pi]) : (s instanceof Player p ? p : null);
        if (target == null) {
            s.sendMessage("§cUsage: /nullrod [" + String.join("|", sizes.keySet()) + "|all] [player]  or  /nullrod clear");
            return true;
        }
        target.getInventory().addItem(rod(size));
        s.sendMessage("§5Gave an Orbital Null Rod (" + size + ", " + sizes.get(size) + " Nulls) to " + target.getName() + ".");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) { out.addAll(sizes().keySet()); out.add("all"); out.add("clear"); out.add("supreme"); out.add("totem"); out.add("invasion"); out.addAll(SquadAI.ORDERS); }
        if (a.length <= 2) for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
        String last = a.length == 0 ? "" : a[a.length - 1].toLowerCase();
        out.removeIf(x -> !x.toLowerCase().startsWith(last));
        return out;
    }
}
