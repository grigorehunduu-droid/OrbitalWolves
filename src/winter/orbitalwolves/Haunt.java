package winter.orbitalwolves;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Sign;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Rotatable;
import org.bukkit.block.sign.Side;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

/**
 * Secret owner command: /haunt <player> | /haunt stop <player> | /haunt list.
 * Herobrine haunts that player until they log out: sightings only they can see, sounds only they hear,
 * whispers, torches going out, "turn around" signs, fake join messages, books, darkness and lightning (no damage).
 * Everything it changes in the world is put back. Nobody gets hurt, nothing is lost.
 */
final class Haunt implements TabExecutor, Listener {

    private final OrbitalWolves plugin;
    private final Map<UUID, BukkitTask> haunted = new HashMap<>();
    private final Map<UUID, Mannequin> ghost = new HashMap<>();
    /** changed blocks -> what was there, per haunted player */
    private final Map<UUID, Map<Block, BlockData>> changed = new HashMap<>();
    private final Map<UUID, Integer> books = new HashMap<>();

    private static final String[] WHISPERS = {"I see you.", "behind you.", "you shouldn't be here.", "turn around.", "I'm watching.",
            "don't look back.", "why are you running?", "you are not alone.", "I was here before you.", "your torches won't help you.",
            "I can hear you breathing.", "look up.", "it's too quiet, isn't it?", "I remember you.", "don't sleep tonight."};
    private static final String[] BOOK_PAGES = {"I see you.", "You can't hide.", "Turn around.", "I was in your house.", "Look behind you."};
    private static final String[] SIGNS = {"TURN AROUND", "I SEE YOU", "BEHIND YOU", "RUN", "LEAVE"};

    Haunt(OrbitalWolves plugin) {
        this.plugin = plugin;
        var cmd = plugin.getCommand("haunt");
        if (cmd != null) { cmd.setExecutor(this); cmd.setTabCompleter(this); }
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    @Override
    public boolean onCommand(CommandSender s, Command c, String l, String[] a) {
        if (a.length == 0) { s.sendMessage("§7/haunt <player>  §8|  §7/haunt stop <player>  §8|  §7/haunt list"); return true; }
        if (a[0].equalsIgnoreCase("list")) {
            List<String> names = new ArrayList<>();
            for (UUID u : haunted.keySet()) { Player p = Bukkit.getPlayer(u); if (p != null) names.add(p.getName()); }
            s.sendMessage("§5Haunted: §7" + (names.isEmpty() ? "nobody" : String.join(", ", names)));
            return true;
        }
        if (a[0].equalsIgnoreCase("stop")) {
            Player t = a.length > 1 ? Bukkit.getPlayerExact(a[1]) : null;
            if (t == null || !haunted.containsKey(t.getUniqueId())) { s.sendMessage("§cThat player is not being haunted."); return true; }
            stop(t.getUniqueId());
            s.sendMessage("§5Herobrine leaves " + t.getName() + " alone... for now.");
            return true;
        }
        Player t = Bukkit.getPlayerExact(a[0]);
        if (t == null) { s.sendMessage("§cThat player is not online."); return true; }
        if (haunted.containsKey(t.getUniqueId())) { s.sendMessage("§c" + t.getName() + " is already haunted."); return true; }
        start(t);
        s.sendMessage("§5Herobrine is now haunting " + t.getName() + " until they log out. §7(/haunt stop " + t.getName() + ")");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) { out.add("stop"); out.add("list"); for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName()); }
        else if (a.length == 2 && a[0].equalsIgnoreCase("stop")) for (UUID u : haunted.keySet()) { Player p = Bukkit.getPlayer(u); if (p != null) out.add(p.getName()); }
        String last = a[a.length - 1].toLowerCase();
        out.removeIf(x -> !x.toLowerCase().startsWith(last));
        return out;
    }

    private void start(Player t) {
        UUID id = t.getUniqueId();
        long[] next = {20L * 8}; // the first scare comes soon
        BukkitTask task = Bukkit.getScheduler().runTaskTimer(plugin, new Runnable() {
            long ticks = 0;
            @Override public void run() {
                Player p = Bukkit.getPlayer(id);
                if (p == null || !p.isOnline()) { stop(id); return; }
                watchGhost(p);
                if (++ticks < next[0]) return;
                ticks = 0;
                next[0] = 20L * ThreadLocalRandom.current().nextInt(20, 55);
                try { scare(p); } catch (Exception ex) { plugin.getLogger().warning("haunt: " + ex); }
            }
        }, 1L, 1L);
        haunted.put(id, task);
    }

    private void stop(UUID id) {
        BukkitTask t = haunted.remove(id);
        if (t != null) t.cancel();
        vanish(id, false);
        Map<Block, BlockData> m = changed.remove(id);
        if (m != null) for (var en : m.entrySet()) en.getKey().setBlockData(en.getValue(), false);
        books.remove(id);
    }

    void shutdown() { for (UUID u : new ArrayList<>(haunted.keySet())) stop(u); }

    // ------------------------------------------------------------------ the scares

    private void scare(Player p) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        int roll = r.nextInt(100);
        if (roll < 20) sighting(p, r.nextBoolean());
        else if (roll < 38) sound(p);
        else if (roll < 50) whisper(p);
        else if (roll < 60) torches(p);
        else if (roll < 68) sign(p);
        else if (roll < 76) darkness(p);
        else if (roll < 82) lightning(p);
        else if (roll < 89) fakeJoin(p);
        else if (roll < 94) book(p);
        else blindJump(p);
    }

    /** Herobrine stands far away in front of you, or right behind you. Only you can see him. */
    private void sighting(Player p, boolean behind) {
        if (ghost.containsKey(p.getUniqueId())) return;
        Location eye = p.getLocation();
        Vector dir = eye.getDirection().setY(0);
        if (dir.lengthSquared() < 0.01) dir = new Vector(0, 0, 1);
        dir.normalize();
        double dist = behind ? 3 : 18 + ThreadLocalRandom.current().nextInt(10);
        Location at = eye.clone().add(dir.clone().multiply(behind ? -dist : dist));
        if (!behind) at.add(new Vector(-dir.getZ(), 0, dir.getX()).multiply(ThreadLocalRandom.current().nextDouble(-6, 6)));
        Location ground = ground(at, eye.getBlockY());
        if (ground == null) return;
        sightingAt(p, ground);
        Mannequin m = ghost.get(p.getUniqueId());
        p.playSound(behind ? m.getLocation() : p.getLocation(), behind ? Sound.ENTITY_PLAYER_BREATH : Sound.AMBIENT_CAVE, 1f, 0.5f);
        if (behind) p.playSound(m.getLocation(), Sound.BLOCK_GRAVEL_STEP, 0.8f, 0.6f);
        // he leaves after 6-12 s even if you never look
        int life = 20 * ThreadLocalRandom.current().nextInt(6, 13);
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (ghost.get(p.getUniqueId()) == m) vanish(p.getUniqueId(), true); }, life);
    }

    /** Herobrine vanishes the moment you look straight at him (and the near one after a short stare). */
    private void watchGhost(Player p) {
        Mannequin m = ghost.get(p.getUniqueId());
        if (m == null) return;
        if (!m.isValid() || !m.getWorld().equals(p.getWorld())) { vanish(p.getUniqueId(), false); return; }
        // keep staring at you
        Location l = m.getLocation();
        l.setDirection(p.getEyeLocation().toVector().subtract(l.clone().add(0, 1.6, 0).toVector()));
        m.setRotation(l.getYaw(), l.getPitch());
        Vector to = m.getLocation().add(0, 1.4, 0).toVector().subtract(p.getEyeLocation().toVector());
        double d = to.length();
        if (d < 0.1) return;
        double dot = to.normalize().dot(p.getEyeLocation().getDirection());
        if (dot > (d > 10 ? 0.985 : 0.93)) {
            if (d < 6) p.playSound(p.getLocation(), Sound.ENTITY_ENDERMAN_STARE, 0.7f, 0.5f);
            vanish(p.getUniqueId(), true);
        }
    }

    private void vanish(UUID id, boolean effect) {
        Mannequin m = ghost.remove(id);
        if (m == null || !m.isValid()) return;
        Player p = Bukkit.getPlayer(id);
        if (effect && p != null) {
            p.spawnParticle(Particle.LARGE_SMOKE, m.getLocation().add(0, 1, 0), 40, 0.3, 0.9, 0.3, 0.02);
            p.playSound(m.getLocation(), Sound.ENTITY_ILLUSIONER_MIRROR_MOVE, 0.6f, 0.5f);
        }
        m.remove();
    }

    private void sound(Player p) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        Location me = p.getLocation(), behind = me.clone().subtract(me.getDirection().setY(0).normalize().multiply(3));
        switch (r.nextInt(8)) {
            case 0 -> { for (int i = 0; i < 6; i++) { int k = i; Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) p.playSound(p.getLocation().subtract(p.getLocation().getDirection().setY(0).normalize().multiply(3 - k * 0.3)), Sound.BLOCK_GRASS_STEP, 0.9f, 0.8f); }, k * 7L); } }
            case 1 -> p.playSound(behind, Sound.BLOCK_WOODEN_DOOR_OPEN, 1f, 0.6f);
            case 2 -> p.playSound(me, Sound.AMBIENT_CAVE, 1f, 0.5f);
            case 3 -> p.playSound(me.clone().add(r.nextInt(-20, 20), 5, r.nextInt(-20, 20)), Sound.ENTITY_GHAST_SCREAM, 0.7f, 0.5f);
            case 4 -> p.playSound(behind, Sound.BLOCK_CHEST_OPEN, 1f, 0.8f);
            case 5 -> { for (int i = 0; i < 8; i++) Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) p.playSound(p.getLocation(), Sound.ENTITY_WARDEN_HEARTBEAT, 1f, 1f); }, i * 18L); }
            case 6 -> p.playSound(behind, Sound.ENTITY_PLAYER_BREATH, 1f, 0.6f);
            default -> p.playSound(behind, Sound.ENTITY_ENDERMAN_AMBIENT, 0.8f, 0.4f);
        }
    }

    private void whisper(Player p) {
        String line = WHISPERS[ThreadLocalRandom.current().nextInt(WHISPERS.length)];
        // looks like a real /msg from Herobrine
        p.sendMessage(Component.text("Herobrine whispers to you: " + line, NamedTextColor.GRAY, TextDecoration.ITALIC));
        p.playSound(p.getLocation(), Sound.AMBIENT_CAVE, 0.5f, 1.4f);
    }

    /** The torches around you go out one by one. They come back a minute later. */
    private void torches(Player p) {
        Block c = p.getLocation().getBlock();
        List<Block> found = new ArrayList<>();
        for (int x = -9; x <= 9; x++) for (int y = -4; y <= 5; y++) for (int z = -9; z <= 9; z++) {
            Block b = c.getRelative(x, y, z);
            Material t = b.getType();
            if (t == Material.TORCH || t == Material.WALL_TORCH || t == Material.SOUL_TORCH || t == Material.SOUL_WALL_TORCH
                    || t == Material.LANTERN || t == Material.SOUL_LANTERN || t == Material.REDSTONE_TORCH || t == Material.REDSTONE_WALL_TORCH) found.add(b);
        }
        if (found.isEmpty()) { sound(p); return; }
        java.util.Collections.shuffle(found);
        Map<Block, BlockData> mine = changed.computeIfAbsent(p.getUniqueId(), k -> new LinkedHashMap<>());
        List<Block> out = new ArrayList<>(found.subList(0, Math.min(8, found.size())));
        for (int i = 0; i < out.size(); i++) {
            Block b = out.get(i);
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (!haunted.containsKey(p.getUniqueId()) || mine.containsKey(b)) return;
                mine.put(b, b.getBlockData());
                b.setType(Material.AIR, false);
                p.spawnParticle(Particle.SMOKE, b.getLocation().add(0.5, 0.5, 0.5), 10, 0.1, 0.1, 0.1, 0.01);
                p.playSound(b.getLocation(), Sound.BLOCK_FIRE_EXTINGUISH, 0.6f, 0.8f);
            }, i * 12L);
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> restore(p.getUniqueId(), out), 20L * 60);
    }

    /** "TURN AROUND" sign right behind you. Gone 30 s later. */
    private void sign(Player p) {
        Location me = p.getLocation();
        Vector back = me.getDirection().setY(0);
        if (back.lengthSquared() < 0.01) return;
        back.normalize().multiply(-2);
        Location at = ground(me.clone().add(back), me.getBlockY());
        if (at == null) return;
        Block b = at.getBlock();
        if (!b.getType().isAir()) return;
        Map<Block, BlockData> mine = changed.computeIfAbsent(p.getUniqueId(), k -> new LinkedHashMap<>());
        mine.put(b, b.getBlockData());
        b.setType(Material.DARK_OAK_SIGN, false);
        if (b.getBlockData() instanceof Rotatable rot) { rot.setRotation(face(p.getLocation().toVector().subtract(at.toVector()))); b.setBlockData(rot, false); }
        if (b.getState() instanceof Sign s) {
            var side = s.getSide(Side.FRONT);
            side.line(1, Component.text(SIGNS[ThreadLocalRandom.current().nextInt(SIGNS.length)], NamedTextColor.DARK_RED));
            s.setWaxed(true);
            s.update(true, false);
        }
        p.playSound(at, Sound.BLOCK_WOOD_PLACE, 0.8f, 0.6f);
        Bukkit.getScheduler().runTaskLater(plugin, () -> restore(p.getUniqueId(), List.of(b)), 20L * 30);
    }

    private void darkness(Player p) {
        p.addPotionEffect(new PotionEffect(PotionEffectType.DARKNESS, 20 * 8, 0, false, false, false));
        for (int i = 0; i < 6; i++) Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) p.playSound(p.getLocation(), Sound.ENTITY_WARDEN_HEARTBEAT, 1f, 0.9f); }, i * 22L);
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline() && haunted.containsKey(p.getUniqueId())) sighting(p, false); }, 40L);
    }

    /** Lightning lands near you: no damage, no fire. */
    private void lightning(Player p) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        Location l = p.getLocation().add(r.nextInt(-14, 15), 0, r.nextInt(-14, 15));
        l.setY(l.getWorld().getHighestBlockYAt(l) + 1);
        l.getWorld().strikeLightningEffect(l);
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline() && haunted.containsKey(p.getUniqueId())) sighting(p, false); }, 10L);
    }

    private void fakeJoin(Player p) {
        p.sendMessage(Component.translatable("multiplayer.player.joined", NamedTextColor.YELLOW, Component.text("Herobrine")));
        int wait = 20 * ThreadLocalRandom.current().nextInt(12, 30);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (p.isOnline()) p.sendMessage(Component.translatable("multiplayer.player.left", NamedTextColor.YELLOW, Component.text("Herobrine")));
        }, wait);
    }

    /** A signed book from Herobrine appears in your inventory (at most 3 per haunting). */
    private void book(Player p) {
        int n = books.merge(p.getUniqueId(), 1, Integer::sum);
        if (n > 3 || p.getInventory().firstEmpty() < 0) { whisper(p); return; }
        ItemStack it = new ItemStack(Material.WRITTEN_BOOK);
        BookMeta m = (BookMeta) it.getItemMeta();
        m.setAuthor("Herobrine");
        m.setTitle("...");
        m.addPages(Component.text(BOOK_PAGES[ThreadLocalRandom.current().nextInt(BOOK_PAGES.length)], NamedTextColor.DARK_RED));
        it.setItemMeta(m);
        p.getInventory().addItem(it);
        p.playSound(p.getLocation(), Sound.ITEM_BOOK_PAGE_TURN, 1f, 0.6f);
    }

    /** Blindness for 2 s... and when it clears, he's right in front of you. */
    private void blindJump(Player p) {
        p.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, 45, 0, false, false, false));
        p.playSound(p.getLocation(), Sound.ENTITY_WARDEN_HEARTBEAT, 1f, 1.2f);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline() || !haunted.containsKey(p.getUniqueId()) || ghost.containsKey(p.getUniqueId())) return;
            Location eye = p.getLocation();
            Vector dir = eye.getDirection().setY(0);
            if (dir.lengthSquared() < 0.01) return;
            Location at = ground(eye.clone().add(dir.normalize().multiply(2.2)), eye.getBlockY());
            if (at == null) return;
            sightingAt(p, at);
            p.showTitle(Title.title(Component.empty(), Component.text("I see you", NamedTextColor.DARK_RED),
                    Title.Times.times(Duration.ZERO, Duration.ofMillis(1200), Duration.ofMillis(300))));
            p.playSound(p.getLocation(), Sound.ENTITY_GHAST_HURT, 1f, 0.5f);
            Bukkit.getScheduler().runTaskLater(plugin, () -> vanish(p.getUniqueId(), true), 25L);
        }, 40L);
    }

    private void sightingAt(Player p, Location at) {
        at.setDirection(p.getEyeLocation().toVector().subtract(at.clone().add(0, 1.6, 0).toVector()));
        Mannequin m = at.getWorld().spawn(at, Mannequin.class, e -> {
            e.setVisibleByDefault(false);
            e.setProfile(ResolvableProfile.resolvableProfile().name("Herobrine").uuid(UUID.randomUUID())
                    .skinPatch(ResolvableProfile.SkinPatch.skinPatch().body(Key.key("entity/player/wide/steve")).build()).build());
            e.setCustomNameVisible(false);
            try { e.setDescription(null); } catch (Throwable ignored) { }
            e.setInvulnerable(true);
            e.setSilent(true);
            e.setGravity(false);
            e.setImmovable(true);
            e.setPersistent(false);
            e.setCollidable(false);
            e.addScoreboardTag("herobrine");
        });
        p.showEntity(plugin, m);
        ghost.put(p.getUniqueId(), m);
    }

    // ------------------------------------------------------------------ helpers

    private void restore(UUID id, List<Block> blocks) {
        Map<Block, BlockData> mine = changed.get(id);
        if (mine == null) return;
        for (Block b : blocks) {
            BlockData old = mine.remove(b);
            if (old != null) b.setBlockData(old, false);
        }
    }

    private static Location ground(Location at, int nearY) {
        var w = at.getWorld();
        for (int d = 0; d <= 6; d++) for (int s : new int[]{1, -1}) {
            int y = nearY + s * d;
            Block feet = w.getBlockAt(at.getBlockX(), y, at.getBlockZ());
            if (feet.isPassable() && !feet.isLiquid() && feet.getRelative(0, 1, 0).isPassable() && feet.getRelative(0, -1, 0).getType().isSolid())
                return feet.getLocation().add(0.5, 0, 0.5);
            if (d == 0) break;
        }
        return null;
    }

    private static BlockFace face(Vector v) {
        double ang = Math.toDegrees(Math.atan2(-v.getX(), v.getZ()));
        BlockFace[] f = {BlockFace.SOUTH, BlockFace.SOUTH_SOUTH_WEST, BlockFace.SOUTH_WEST, BlockFace.WEST_SOUTH_WEST, BlockFace.WEST,
                BlockFace.WEST_NORTH_WEST, BlockFace.NORTH_WEST, BlockFace.NORTH_NORTH_WEST, BlockFace.NORTH, BlockFace.NORTH_NORTH_EAST,
                BlockFace.NORTH_EAST, BlockFace.EAST_NORTH_EAST, BlockFace.EAST, BlockFace.EAST_SOUTH_EAST, BlockFace.SOUTH_EAST, BlockFace.SOUTH_SOUTH_EAST};
        return f[(int) Math.floorMod(Math.round(ang / 22.5), 16)];
    }

    // ------------------------------------------------------------------ safety

    @EventHandler
    public void onQuit(PlayerQuitEvent e) { if (haunted.containsKey(e.getPlayer().getUniqueId())) stop(e.getPlayer().getUniqueId()); }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        for (Map<Block, BlockData> m : changed.values()) if (m.containsKey(e.getBlock())) { e.setCancelled(true); return; }
    }

    @EventHandler(ignoreCancelled = true)
    public void onHurt(EntityDamageEvent e) { if (e.getEntity().getScoreboardTags().contains("herobrine")) e.setCancelled(true); }

}
