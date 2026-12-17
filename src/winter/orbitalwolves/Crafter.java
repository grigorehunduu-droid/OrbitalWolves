package winter.orbitalwolves;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.FurnaceRecipe;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.inventory.StonecuttingRecipe;

/**
 * Worker Null "magic workshop": knows the game's recipes (crafting table, stonecutter, furnace)
 * and which raw materials can be gathered from the world.
 */
final class Crafter {

    /** One ingredient slot group: any of these items, this many per craft. */
    record Ing(List<Material> options, int count) { }

    /** kind: 0 stonecutter, 1 crafting table, 2 furnace (smelting is free, no fuel). */
    record R(int amount, List<Ing> ings, int kind) { }

    /** Raw items the gatherers can collect, and the natural blocks that drop them. */
    static final Map<Material, Set<Material>> GATHER = new EnumMap<>(Material.class);
    /** Gather these anywhere (not only underground). */
    static final Set<Material> SURFACE_OK = EnumSet.noneOf(Material.class);

    static {
        src(Material.COBBLESTONE, "STONE");
        src(Material.COBBLED_DEEPSLATE, "DEEPSLATE");
        for (String s : new String[]{"DIRT", "GRAVEL", "SAND", "RED_SAND", "ANDESITE", "DIORITE", "GRANITE", "TUFF", "CALCITE",
                "SANDSTONE", "RED_SANDSTONE", "NETHERRACK", "BLACKSTONE", "BASALT", "END_STONE", "SOUL_SAND", "SOUL_SOIL",
                "SMOOTH_BASALT", "DRIPSTONE_BLOCK"}) {
            Material m = Material.getMaterial(s);
            if (m != null) src(m, s);
        }
        src(Material.CLAY_BALL, "CLAY");
        src(Material.COAL, "COAL_ORE", "DEEPSLATE_COAL_ORE");
        src(Material.RAW_IRON, "IRON_ORE", "DEEPSLATE_IRON_ORE");
        src(Material.RAW_COPPER, "COPPER_ORE", "DEEPSLATE_COPPER_ORE");
        src(Material.RAW_GOLD, "GOLD_ORE", "DEEPSLATE_GOLD_ORE");
        src(Material.DIAMOND, "DIAMOND_ORE", "DEEPSLATE_DIAMOND_ORE");
        src(Material.EMERALD, "EMERALD_ORE", "DEEPSLATE_EMERALD_ORE");
        src(Material.LAPIS_LAZULI, "LAPIS_ORE", "DEEPSLATE_LAPIS_ORE");
        src(Material.REDSTONE, "REDSTONE_ORE", "DEEPSLATE_REDSTONE_ORE");
        src(Material.QUARTZ, "NETHER_QUARTZ_ORE");
        src(Material.GOLD_NUGGET, "NETHER_GOLD_ORE");
        for (Material m : Material.values()) {
            if (m.isLegacy() || !m.isBlock()) continue;
            String n = m.name();
            if ((n.endsWith("_LOG") || n.endsWith("_STEM")) && !n.startsWith("STRIPPED_") && org.bukkit.Tag.LOGS.isTagged(m)) src(m, n);
        }
        for (String s : new String[]{"SAND", "RED_SAND", "GRAVEL", "CLAY_BALL", "NETHERRACK", "BLACKSTONE", "BASALT",
                "END_STONE", "SOUL_SAND", "SOUL_SOIL", "SMOOTH_BASALT"}) {
            Material m = Material.getMaterial(s);
            if (m != null) SURFACE_OK.add(m);
        }
    }

    private static void src(Material item, String... blocks) {
        Set<Material> s = GATHER.computeIfAbsent(item, k -> EnumSet.noneOf(Material.class));
        for (String b : blocks) { Material m = Material.getMaterial(b); if (m != null && m.isBlock()) s.add(m); }
        if (s.isEmpty()) GATHER.remove(item);
    }

    static boolean isLog(Material m) { return GATHER.containsKey(m) && GATHER.get(m).contains(m) && org.bukkit.Tag.LOGS.isTagged(m); }

    // ---------------------------------------------------------------- recipes

    private static Map<Material, List<R>> recipes;

    static List<R> recipes(Material m) {
        if (recipes == null) index();
        return recipes.getOrDefault(m, List.of());
    }

    private static void index() {
        Map<Material, List<R>> out = new EnumMap<>(Material.class);
        Iterator<Recipe> it = Bukkit.recipeIterator();
        while (it.hasNext()) {
            Recipe rec;
            try { rec = it.next(); } catch (Throwable ex) { continue; }
            try {
                ItemStack res = rec.getResult();
                if (res == null || res.getType().isAir() || res.hasItemMeta() && res.getItemMeta().hasCustomName()) continue;
                R r = null;
                if (rec instanceof StonecuttingRecipe sc) r = one(sc.getInputChoice(), res.getAmount(), 0);
                else if (rec instanceof FurnaceRecipe fr) r = one(fr.getInputChoice(), res.getAmount(), 2);
                else if (rec instanceof ShapedRecipe sh) {
                    Map<Character, Integer> counts = new HashMap<>();
                    for (String row : sh.getShape()) for (char ch : row.toCharArray()) if (ch != ' ') counts.merge(ch, 1, Integer::sum);
                    List<Ing> ings = new ArrayList<>();
                    for (var e : sh.getChoiceMap().entrySet()) {
                        if (e.getValue() == null || !counts.containsKey(e.getKey())) continue;
                        List<Material> opts = opts(e.getValue());
                        if (opts == null) { ings = null; break; }
                        ings.add(new Ing(opts, counts.get(e.getKey())));
                    }
                    if (ings != null && !ings.isEmpty()) r = new R(res.getAmount(), merge(ings), 1);
                } else if (rec instanceof ShapelessRecipe sl) {
                    List<Ing> ings = new ArrayList<>();
                    for (RecipeChoice c : sl.getChoiceList()) {
                        List<Material> opts = opts(c);
                        if (opts == null) { ings = null; break; }
                        ings.add(new Ing(opts, 1));
                    }
                    if (ings != null && !ings.isEmpty()) r = new R(res.getAmount(), merge(ings), 1);
                }
                if (r != null) out.computeIfAbsent(res.getType(), k -> new ArrayList<>()).add(r);
            } catch (Throwable ignored) { }
        }
        for (List<R> l : out.values()) l.sort((a, b) -> a.kind() - b.kind()); // stonecutter first, then crafting, then furnace
        recipes = out;
    }

    private static R one(RecipeChoice c, int amount, int kind) {
        List<Material> o = opts(c);
        return o == null ? null : new R(amount, List.of(new Ing(o, 1)), kind);
    }

    private static List<Material> opts(RecipeChoice c) {
        if (!(c instanceof RecipeChoice.MaterialChoice mc)) return null; // exact-item recipes are skipped
        List<Material> l = new ArrayList<>(mc.getChoices());
        l.removeIf(m -> m == null || m.isAir());
        return l.isEmpty() ? null : l;
    }

    private static List<Ing> merge(List<Ing> ings) {
        Map<List<Material>, Integer> m = new LinkedHashMap<>();
        for (Ing i : ings) m.merge(i.options(), i.count(), Integer::sum);
        List<Ing> out = new ArrayList<>();
        for (var e : m.entrySet()) out.add(new Ing(e.getKey(), e.getValue()));
        return out;
    }

    // ---------------------------------------------------------------- planning: what raw stuff must be gathered?

    /**
     * Works out the raw materials needed to make `amount` of `m`, using what is in `avail` first.
     * Adds to raw (gatherable) or cant (impossible). Returns false if part of it can't be made.
     */
    static boolean plan(Material m, int amount, Map<Material, Integer> avail, Map<Material, Integer> raw,
                        Map<Material, Integer> cant, int depth, Set<Material> visiting, int[] budget) {
        if (amount <= 0) return true;
        int a = avail.getOrDefault(m, 0);
        if (a > 0) {
            int t = Math.min(a, amount);
            avail.put(m, a - t);
            amount -= t;
            if (amount == 0) return true;
        }
        if (GATHER.containsKey(m)) { raw.merge(m, amount, Integer::sum); return true; }
        if (depth >= 5 || visiting.contains(m) || --budget[0] < 0) { cant.merge(m, amount, Integer::sum); return false; }
        visiting.add(m);
        try {
            for (R r : recipes(m)) {
                int crafts = (amount + r.amount() - 1) / r.amount();
                Map<Material, Integer> avail2 = new HashMap<>(avail), raw2 = new HashMap<>(raw);
                boolean ok = true;
                for (Ing ing : r.ings()) {
                    boolean found = false;
                    for (Material opt : order(ing.options(), avail2)) {
                        Map<Material, Integer> a3 = new HashMap<>(avail2), r3 = new HashMap<>(raw2), c3 = new HashMap<>();
                        if (plan(opt, ing.count() * crafts, a3, r3, c3, depth + 1, visiting, budget) && c3.isEmpty()) {
                            avail2 = a3; raw2 = r3; found = true; break;
                        }
                    }
                    if (!found) { ok = false; break; }
                }
                if (ok) {
                    avail.clear(); avail.putAll(avail2);
                    raw.clear(); raw.putAll(raw2);
                    return true;
                }
            }
        } finally { visiting.remove(m); }
        cant.merge(m, amount, Integer::sum);
        return false;
    }

    /** Try options we already have first, then ones we can gather, then the rest. */
    private static List<Material> order(List<Material> opts, Map<Material, Integer> avail) {
        List<Material> l = new ArrayList<>(opts);
        l.sort((x, y) -> score(y, avail) - score(x, avail));
        return l.size() > 6 ? l.subList(0, 6) : l;
    }

    private static int score(Material m, Map<Material, Integer> avail) {
        if (avail.getOrDefault(m, 0) > 0) return 3;
        if (GATHER.containsKey(m)) return m == Material.OAK_LOG || m == Material.COBBLESTONE ? 2 : 1; // common stuff first
        return 0;
    }

    static Set<Material> sourcesFor(Set<Material> items) {
        Set<Material> s = new HashSet<>();
        for (Material m : items) if (GATHER.containsKey(m)) s.addAll(GATHER.get(m));
        return s;
    }

    /** Which raw item does breaking this block give? */
    static Material itemFrom(Material block, Set<Material> wanted) {
        for (Material w : wanted) { Set<Material> s = GATHER.get(w); if (s != null && s.contains(block)) return w; }
        return null;
    }
}
