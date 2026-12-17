package winter.orbitalwolves;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;

import xyz.jpenilla.squaremap.api.BukkitAdapter;
import xyz.jpenilla.squaremap.api.Key;
import xyz.jpenilla.squaremap.api.MapWorld;
import xyz.jpenilla.squaremap.api.SimpleLayerProvider;
import xyz.jpenilla.squaremap.api.Squaremap;
import xyz.jpenilla.squaremap.api.SquaremapProvider;
import xyz.jpenilla.squaremap.api.marker.Marker;
import xyz.jpenilla.squaremap.api.marker.MarkerOptions;

/**
 * Live icons for every Null (workers, fighters, commanders, Supreme...) and every Realm Guard on the squaremap website.
 * Two layers you can tick on/off in the map's layer box. Loaded by name, so OrbitalWolves still works without squaremap.
 */
final class MapMarkers {

    private final OrbitalWolves plugin;
    private final NullRod rod;
    private final Squaremap api;
    private final Map<UUID, SimpleLayerProvider[]> layers = new HashMap<>(); // world -> {nulls, guards}
    private final Set<String> icons = new HashSet<>();

    MapMarkers(OrbitalWolves plugin, NullRod rod) {
        this.plugin = plugin;
        this.rod = rod;
        this.api = SquaremapProvider.get();
        icon("ow_worker", new Color(150, 150, 150), new Color(40, 40, 40));
        icon("ow_null", new Color(120, 60, 200), new Color(15, 15, 15));
        icon("ow_commander", new Color(230, 180, 40), new Color(15, 15, 15));
        icon("ow_royal", new Color(250, 215, 70), new Color(90, 20, 120));
        icon("ow_supreme", new Color(220, 30, 30), new Color(10, 10, 10));
        icon("ow_wraith", new Color(60, 200, 210), new Color(10, 10, 10));
        icon("ow_assassin", new Color(200, 40, 40), new Color(40, 0, 0));
        icon("ow_guard", new Color(240, 240, 240), new Color(30, 60, 140));
        icon("ow_captain", new Color(255, 210, 60), new Color(30, 60, 140));
        Bukkit.getScheduler().runTaskTimer(plugin, this::update, 100L, Math.max(20L, cfg().getLong("update-ticks", 40)));
    }

    private ConfigurationSection cfg() {
        ConfigurationSection s = plugin.getConfig().getConfigurationSection("map");
        return s != null ? s : plugin.getConfig().createSection("map");
    }

    /** A small round icon: coloured ring around a dark centre (like a Null's face). */
    private void icon(String name, Color ring, Color inside) {
        int n = 24;
        BufferedImage img = new BufferedImage(n, n, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(inside);
        g.fillOval(2, 2, n - 4, n - 4);
        g.setColor(ring);
        g.setStroke(new BasicStroke(3f));
        g.drawOval(2, 2, n - 4, n - 4);
        g.setColor(new Color(255, 255, 255, 220)); // two little eyes
        g.fillRect(8, 10, 3, 3);
        g.fillRect(13, 10, 3, 3);
        g.dispose();
        Key k = Key.of(name);
        try {
            if (api.iconRegistry().hasEntry(k)) api.iconRegistry().unregister(k);
            api.iconRegistry().register(k, img);
            icons.add(name);
        } catch (Throwable ex) { plugin.getLogger().warning("[map] icon " + name + ": " + ex); }
    }

    private SimpleLayerProvider[] layersFor(World w) {
        SimpleLayerProvider[] l = layers.get(w.getUID());
        if (l != null) return l;
        MapWorld mw = api.getWorldIfEnabled(BukkitAdapter.worldIdentifier(w)).orElse(null);
        if (mw == null) return null;
        SimpleLayerProvider nulls = SimpleLayerProvider.builder(cfg().getString("nulls-label", "Nulls"))
                .showControls(true).defaultHidden(cfg().getBoolean("nulls-hidden-by-default", true)).layerPriority(20).zIndex(260).build();
        SimpleLayerProvider guards = SimpleLayerProvider.builder(cfg().getString("guards-label", "Realm Guards"))
                .showControls(true).defaultHidden(cfg().getBoolean("guards-hidden-by-default", false)).layerPriority(21).zIndex(261).build();
        Key kn = Key.of("orbitalwolves_nulls"), kg = Key.of("orbitalwolves_guards");
        if (mw.layerRegistry().hasEntry(kn)) mw.layerRegistry().unregister(kn);
        if (mw.layerRegistry().hasEntry(kg)) mw.layerRegistry().unregister(kg);
        if (cfg().getBoolean("show-nulls", true)) mw.layerRegistry().register(kn, nulls);
        if (cfg().getBoolean("show-guards", true)) mw.layerRegistry().register(kg, guards);
        l = new SimpleLayerProvider[]{nulls, guards};
        layers.put(w.getUID(), l);
        return l;
    }

    private void update() {
        if (!cfg().getBoolean("enabled", true)) return;
        for (SimpleLayerProvider[] l : layers.values()) { l[0].clearMarkers(); l[1].clearMarkers(); }
        int size = cfg().getInt("icon-size", 16);
        for (NullRod.Pair p : rod.pairs()) {
            if (p.body == null || !p.body.isValid()) continue;
            Location at = p.body.getLocation();
            SimpleLayerProvider[] l = layersFor(at.getWorld());
            if (l == null) continue;
            boolean guard = p.realm != null;
            String icon, label;
            if (guard) { icon = p.commander ? "ow_captain" : "ow_guard"; label = (p.commander ? "Guard Captain" : "Realm Guard") + " - " + p.realm; }
            else if (p.worker) { icon = "ow_worker"; label = "Worker Null"; }
            else if (p.supreme) { icon = "ow_supreme"; label = "Supreme Null Commander"; }
            else if (p.wraith) { icon = "ow_wraith"; label = "Wraith"; }
            else if (p.assassin) { icon = "ow_assassin"; label = "Null Assassin"; }
            else if (p.royal) { icon = p.commander ? "ow_royal" : "ow_royal"; label = p.commander ? "Royal Guard Captain" : "Royal Guard"; }
            else if (p.commander) { icon = "ow_commander"; label = "Null Commander"; }
            else { icon = "ow_null"; label = "Null"; }
            if (!icons.contains(icon)) continue;
            String owner = guard ? null : Bukkit.getOfflinePlayer(p.owner).getName();
            String tip = label + (owner != null && cfg().getBoolean("show-owner", true) ? " (" + owner + ")" : "")
                    + " - " + at.getBlockX() + ", " + at.getBlockY() + ", " + at.getBlockZ();
            Marker m = Marker.icon(BukkitAdapter.point(at), Key.of(icon), size)
                    .markerOptions(MarkerOptions.builder().hoverTooltip(tip).build());
            l[guard ? 1 : 0].addMarker(Key.of("ow_" + p.body.getUniqueId().toString().replace("-", "")), m);
        }
    }

    void shutdown() {
        for (var en : layers.entrySet()) {
            World w = Bukkit.getWorld(en.getKey());
            if (w == null) continue;
            api.getWorldIfEnabled(BukkitAdapter.worldIdentifier(w)).ifPresent(mw -> {
                for (String k : new String[]{"orbitalwolves_nulls", "orbitalwolves_guards"}) {
                    Key key = Key.of(k);
                    if (mw.layerRegistry().hasEntry(key)) mw.layerRegistry().unregister(key);
                }
            });
        }
        layers.clear();
        for (String n : icons) { try { api.iconRegistry().unregister(Key.of(n)); } catch (Throwable ignored) { } }
    }
}
