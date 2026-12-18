package winter.orbitalwolves;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Wolf;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

public final class OrbitalWolves extends JavaPlugin implements Listener {

    /** OrbitalPlus marks everything a strike spawns with this key. */
    private static final NamespacedKey STRIKE = new NamespacedKey("orbitalplus", "strike_entity");

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getServer().getPluginManager().registerEvents(this, this);
        PearlTrap trap = new PearlTrap(this);
        getServer().getPluginManager().registerEvents(trap, this);
        var cmd = getCommand("ptrap");
        if (cmd != null) { cmd.setExecutor(trap); cmd.setTabCompleter(trap); }
        nullRod = new NullRod(this);
        nullRod.invasion = new Invasion(this, nullRod);
        army = new ArmyState(this, nullRod);
        haunt = new Haunt(this);
        getServer().getPluginManager().registerEvents(nullRod, this);
        var nr = getCommand("nullrod");
        if (nr != null) { nr.setExecutor(nullRod); nr.setTabCompleter(nullRod); }
        weapons = new SecretWeapons(this, nullRod);
        nullRod.supremeAI.weapons = weapons;
        getServer().getPluginManager().registerEvents(weapons, this);
        var sw = getCommand("sweapon");
        if (sw != null) { sw.setExecutor(weapons); sw.setTabCompleter(weapons); }
        var fd = getCommand("filldispensers");
        if (fd != null) fd.setExecutor(new DispenserFill(this));
        var rgc = getCommand("royalguard");
        if (rgc != null) rgc.setExecutor((s, c, l, a) -> {
            String sub = a.length > 0 ? a[0].toLowerCase() : "";
            if (sub.equals("give")) {
                var sizes = nullRod.royalSizes();
                // /royalguard give [small|medium|large|mega|all] [player]
                String size = a.length > 1 && (sizes.containsKey(a[1].toLowerCase()) || a[1].equalsIgnoreCase("all")) ? a[1].toLowerCase() : null;
                int pi = size != null ? 2 : 1;
                if (size == null) size = getConfig().getString("royal-guard.king-size", "medium");
                org.bukkit.entity.Player t = a.length > pi ? getServer().getPlayerExact(a[pi]) : (s instanceof org.bukkit.entity.Player p ? p : null);
                if (t == null) { s.sendMessage("§cPlayer not found (must be online)."); return true; }
                if (size.equals("all")) for (String z : sizes.keySet()) t.getInventory().addItem(nullRod.royalRod(z));
                else t.getInventory().addItem(nullRod.royalRod(size));
                s.sendMessage("§6Gave Royal Guard Rod (" + size + ") to " + t.getName() + ".");
                return true;
            }
            if (sub.equals("kings")) {
                int n = 0;
                for (org.bukkit.entity.Player p : getServer().getOnlinePlayers()) {
                    if (p.hasPermission("orbitalwolves.royalguard.receive")) { nullRod.giveToKing(p); n++; }
                }
                s.sendMessage("§6Checked " + n + " online king(s). Kings get the rod once; offline kings get it when they join.");
                return true;
            }
            s.sendMessage("§6/royalguard give [small|medium|large|mega|all] [player] §7- give a Royal Guard Rod");
            s.sendMessage("§6/royalguard kings §7- give it to online kings who don't have it yet");
            return true;
        });
        nullRod.guards = new RealmGuards(this, nullRod);
        nullRod.tactics = new Tactics(this, nullRod);
        if (getServer().getPluginManager().getPlugin("voicechat") != null) {
            try { // loaded by name, so the plugin still works on servers without Simple Voice Chat
                nullRod.voice = (Voice) Class.forName("winter.orbitalwolves.CommanderVoice")
                        .getDeclaredConstructor(OrbitalWolves.class, NullRod.class).newInstance(this, nullRod);
            } catch (Throwable t) { getLogger().warning("Talking Commander is off: " + t); }
        }
        if (nullRod.voice == null && getCommand("commandervoice") != null)
            getCommand("commandervoice").setExecutor((s, c, l, a) -> { s.sendMessage("§cThe talking Commander needs Simple Voice Chat on the server."); return true; });
        getServer().getPluginManager().registerEvents(nullRod.guards, this);
        var rgd = getCommand("realmguard");
        if (rgd != null) { rgd.setExecutor(nullRod.guards); rgd.setTabCompleter(nullRod.guards); }
        ChunkLoader loader = new ChunkLoader(this, trap);
        var cl = getCommand("chunkload");
        if (cl != null) { cl.setExecutor(loader); cl.setTabCompleter(loader); }
        workers = new Workers(this, nullRod, loader::addAll);
        nullRod.workers = workers;
        if (getServer().getPluginManager().getPlugin("squaremap") != null) {
            try { // loaded by name, so the plugin still works without squaremap
                map = Class.forName("winter.orbitalwolves.MapMarkers").getDeclaredConstructor(OrbitalWolves.class, NullRod.class).newInstance(this, nullRod);
            } catch (Throwable t) { getLogger().warning("Map icons are off: " + t); }
        }
        var wk = getCommand("worker");
        if (wk != null) { wk.setExecutor(workers); wk.setTabCompleter(workers); }
        var sc = getCommand("scommander");
        if (sc != null) {
            sc.setExecutor((s, c, l, a) -> {
                String sub = a.length > 0 ? a[0].toLowerCase() : "";
                // console: /scommander kill <victim> <owner>
                org.bukkit.entity.Player owner = s instanceof org.bukkit.entity.Player p ? p
                        : (sub.equals("kill") && a.length > 2 ? getServer().getPlayerExact(a[2]) : null);
                if (sub.equals("kill")) {
                    if (a.length < 2) { s.sendMessage("§cUse: /scommander kill <player>"); return true; }
                    if (owner == null) { s.sendMessage("§cFrom the console: /scommander kill <victim> <owner> (owner must be online)"); return true; }
                    org.bukkit.entity.Player v = getServer().getPlayerExact(a[1]);
                    if (v == null) { s.sendMessage("§c" + a[1] + " is not online."); return true; }
                    if (v.equals(owner)) { s.sendMessage("§cThe Supreme Commander will not kill his own master."); return true; }
                    if (v.getGameMode() == org.bukkit.GameMode.CREATIVE || v.getGameMode() == org.bukkit.GameMode.SPECTATOR) {
                        s.sendMessage("§c" + v.getName() + " is in creative/spectator - he can't be hurt."); return true;
                    }
                    s.sendMessage(nullRod.supremeAI.contract(owner, v));
                    return true;
                }
                if (owner == null) { s.sendMessage("§cPlayers only (console: /scommander kill <victim> <owner>)."); return true; }
                if (sub.equals("stop") || sub.equals("cancel")) {
                    int n = nullRod.supremeAI.cancel(owner.getUniqueId(), 0);
                    s.sendMessage(n > 0 ? "§4Contract cancelled. The assassin left." : "§7No contract running.");
                    return true;
                }
                if (sub.equals("status") || sub.equals("list")) {
                    var list = nullRod.supremeAI.contracts(owner.getUniqueId(), 0);
                    if (list.isEmpty()) s.sendMessage("§7No contract running.");
                    else { s.sendMessage("§4Contracts:"); list.forEach(x -> s.sendMessage("§7 - §f" + x)); }
                    return true;
                }
                s.sendMessage("§4/scommander kill <player> §7- the Supreme Commander appears 100 blocks away, flies in with an elytra and hunts them. After the kill he brings you their loot in shulker boxes.");
                s.sendMessage("§4/scommander status §7- where is he?   §4/scommander stop §7- call him off");
                return true;
            });
            sc.setTabCompleter((s, c, l, a) -> {
                if (a.length == 1) return java.util.stream.Stream.of("kill", "status", "stop").filter(x -> x.startsWith(a[0].toLowerCase())).toList();
                if (a.length == 2 && a[0].equalsIgnoreCase("kill"))
                    return getServer().getOnlinePlayers().stream().map(org.bukkit.entity.Player::getName)
                            .filter(n -> n.toLowerCase().startsWith(a[1].toLowerCase()) && !n.equals(s.getName())).toList();
                return java.util.List.of();
            });
        }
        packCommand("wraith", 1, "§3", "Wraiths", "Wraith Rod",
                "all 12 appear 100 blocks away, fly in with elytras and hunt them");
        packCommand("nassassin", 2, "§c", "Null Assassins", "Null Assassin Rod",
                "all 35 appear 100 blocks away, run in on foot and hunt them with swords and cobwebs");
        getServer().getScheduler().runTask(this, this::lockToOwner); // after every command has its executor
    }

    /**
     * The Null commands work only for the server owner(s) in config `owners` (UUIDs) and the console,
     * whatever rank or permissions someone else has (admins with * included).
     */
    private void lockToOwner() {
        java.util.List<String> cmds = getConfig().getStringList("owner-only-commands");
        if (cmds.isEmpty()) cmds = java.util.List.of("nullrod", "scommander", "wraith", "nassassin", "royalguard", "realmguard", "worker", "commandervoice", "sweapon", "chunkload", "filldispensers", "ptrap", "haunt");
        for (String name : cmds) {
            org.bukkit.command.PluginCommand pc = getCommand(name);
            if (pc == null) continue;
            org.bukkit.command.CommandExecutor ex = pc.getExecutor();
            org.bukkit.command.TabCompleter tc = pc.getTabCompleter();
            pc.setExecutor((s, c, l, a) -> {
                if (!isOwner(s)) { s.sendMessage("§cOnly the server owner can use this command."); return true; }
                return ex.onCommand(s, c, l, a);
            });
            pc.setTabCompleter((s, c, l, a) -> isOwner(s) && tc != null ? tc.onTabComplete(s, c, l, a) : java.util.List.of());
        }
    }

    boolean isOwner(org.bukkit.command.CommandSender s) {
        if (!(s instanceof org.bukkit.entity.Player p)) return true; // console, command blocks run by the owner's server
        if (s instanceof org.bukkit.entity.Player && !getConfig().getBoolean("owner-lock", true)) return true;
        for (String u : getConfig().getStringList("owners")) if (u.trim().equalsIgnoreCase(p.getUniqueId().toString())) return true;
        return false;
    }

    /** /wraith and /nassassin: give | kill <player> | status | stop. kind 1 = Wraiths, 2 = Null Assassins. */
    private void packCommand(String name, int kind, String col, String plural, String rodName, String killText) {
        var wc = getCommand(name);
        if (wc != null) {
            wc.setExecutor((s, c, l, a) -> {
                String sub = a.length > 0 ? a[0].toLowerCase() : "";
                if (sub.equals("give")) {
                    org.bukkit.entity.Player t = a.length > 1 ? getServer().getPlayerExact(a[1]) : (s instanceof org.bukkit.entity.Player p ? p : null);
                    if (t == null) { s.sendMessage("§cPlayer not found (must be online)."); return true; }
                    t.getInventory().addItem(kind == 1 ? nullRod.wraithRod() : nullRod.assassinRod());
                    s.sendMessage(col + "Gave the " + rodName + " to " + t.getName() + ".");
                    return true;
                }
                org.bukkit.entity.Player owner = s instanceof org.bukkit.entity.Player p ? p
                        : (sub.equals("kill") && a.length > 2 ? getServer().getPlayerExact(a[2]) : null);
                if (sub.equals("kill")) {
                    if (a.length < 2) { s.sendMessage("§cUse: /" + name + " kill <player>"); return true; }
                    if (owner == null) { s.sendMessage("§cFrom the console: /" + name + " kill <victim> <owner> (owner must be online)"); return true; }
                    org.bukkit.entity.Player v = getServer().getPlayerExact(a[1]);
                    if (v == null) { s.sendMessage("§c" + a[1] + " is not online."); return true; }
                    if (v.equals(owner)) { s.sendMessage("§cThe " + plural + " will not hunt their own master."); return true; }
                    if (v.getGameMode() == org.bukkit.GameMode.CREATIVE || v.getGameMode() == org.bukkit.GameMode.SPECTATOR) {
                        s.sendMessage("§c" + v.getName() + " is in creative/spectator - can't be hurt."); return true;
                    }
                    s.sendMessage(nullRod.supremeAI.packContract(owner, v, kind));
                    return true;
                }
                if (owner == null) { s.sendMessage("§cPlayers only (console: /" + name + " give <player> or /" + name + " kill <victim> <owner>)."); return true; }
                if (sub.equals("stop") || sub.equals("cancel")) {
                    int n = nullRod.supremeAI.cancel(owner.getUniqueId(), kind);
                    s.sendMessage(n > 0 ? col + "The " + plural + " vanish (" + n + ")." : "§7No " + plural + " out.");
                    return true;
                }
                if (sub.equals("status") || sub.equals("list")) {
                    var list = nullRod.supremeAI.contracts(owner.getUniqueId(), kind);
                    if (list.isEmpty()) s.sendMessage("§7No " + plural + " out.");
                    else list.forEach(x -> s.sendMessage(col + x));
                    return true;
                }
                s.sendMessage(col + "/" + name + " give [player] §7- the " + rodName);
                s.sendMessage(col + "/" + name + " kill <player> §7- " + killText + ". Loot comes back in shulker boxes.");
                s.sendMessage(col + "/" + name + " status §7| " + col + "/" + name + " stop §7- call them off");
                return true;
            });
            wc.setTabCompleter((s, c, l, a) -> {
                if (a.length == 1) return java.util.stream.Stream.of("give", "kill", "status", "stop").filter(x -> x.startsWith(a[0].toLowerCase())).toList();
                if (a.length == 2 && (a[0].equalsIgnoreCase("kill") || a[0].equalsIgnoreCase("give")))
                    return getServer().getOnlinePlayers().stream().map(org.bukkit.entity.Player::getName)
                            .filter(n -> n.toLowerCase().startsWith(a[1].toLowerCase())).toList();
                return java.util.List.of();
            });
        }
    }

    private Workers workers;
    private Object map;
    private ArmyState army;
    private Haunt haunt;

    private NullRod nullRod;
    private SecretWeapons weapons;

    @Override
    public void onDisable() {
        if (weapons != null) weapons.cleanup();
        if (workers != null) workers.cleanup();
        if (map != null) try { map.getClass().getDeclaredMethod("shutdown").invoke(map); } catch (Throwable ignored) { }
        if (nullRod != null && nullRod.invasion != null) nullRod.invasion.shutdown();
        if (army != null) army.save(); // before the bots are removed below
        if (haunt != null) haunt.shutdown();
        if (nullRod != null) { if (nullRod.guards != null) nullRod.guards.shutdown(); nullRod.legs.cleanupWater(); if (nullRod.tactics != null) nullRod.tactics.clearWebs(true); if (nullRod.voice != null) nullRod.voice.shutdown(); nullRod.supremeAI.cleanup(); nullRod.dismiss(null); }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpawn(CreatureSpawnEvent e) {
        if (!(e.getEntity() instanceof Wolf wolf)) return;
        // OrbitalPlus finishes setting the wolf up right after spawning it, so check one tick later.
        Bukkit.getScheduler().runTask(this, () -> {
            if (!wolf.isValid()) return;
            if (!wolf.getPersistentDataContainer().has(STRIKE, PersistentDataType.BYTE)) return;
            buff(wolf);
        });
    }

    /**
     * Railgun arrows ignore Totems of Undying. Runs last (MONITOR) so it also beats
     * DeathTotem, which can turn a totem save back on from the inventory.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onResurrect(EntityResurrectEvent e) {
        if (e.isCancelled() || !getConfig().getBoolean("railguns-bypass-totems", true)) return;
        EntityDamageEvent last = e.getEntity().getLastDamageCause();
        if (last == null) return;
        Entity hit = last.getDamageSource().getDirectEntity();
        if (hit == null && last instanceof EntityDamageByEntityEvent by) hit = by.getDamager();
        if (hit instanceof AbstractArrow arrow
                && arrow.getPersistentDataContainer().has(STRIKE, PersistentDataType.BYTE)) {
            e.setCancelled(true);
        }
    }

    private void buff(Wolf wolf) {
        if (getConfig().getBoolean("armor", true)) {
            wolf.getEquipment().setItem(EquipmentSlot.BODY, new ItemStack(Material.WOLF_ARMOR));
            wolf.getEquipment().setDropChance(EquipmentSlot.BODY, 0f); // no free armor when it dies
        }
        int inf = PotionEffect.INFINITE_DURATION;
        if (getConfig().getBoolean("invisibility", true))
            wolf.addPotionEffect(new PotionEffect(PotionEffectType.INVISIBILITY, inf, 0, false, false));
        int str = getConfig().getInt("strength-level", 2);
        if (str > 0) wolf.addPotionEffect(new PotionEffect(PotionEffectType.STRENGTH, inf, str - 1, false, false));
        int spd = getConfig().getInt("speed-level", 2);
        if (spd > 0) wolf.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, inf, spd - 1, false, false));
    }
}
