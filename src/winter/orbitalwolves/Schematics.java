package winter.orbitalwolves;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.structure.Mirror;
import org.bukkit.block.structure.StructureRotation;

/** Reads .litematic (Litematica), .schem (WorldEdit / Sponge v2+v3) and .nbt (structure block) files. */
final class Schematics {

    /** One region of a schematic: blocks relative to the region's origin. */
    static final class Region {
        final String name;
        final int px, py, pz;          // region origin, relative to the schematic origin
        BlockData[] pal = new BlockData[0];
        int n;
        int[] x = new int[256], y = new int[256], z = new int[256], p = new int[256];

        Region(String name, int px, int py, int pz) { this.name = name; this.px = px; this.py = py; this.pz = pz; }

        void add(int X, int Y, int Z, int P) {
            if (n == x.length) {
                int c = n * 2;
                x = java.util.Arrays.copyOf(x, c); y = java.util.Arrays.copyOf(y, c);
                z = java.util.Arrays.copyOf(z, c); p = java.util.Arrays.copyOf(p, c);
            }
            x[n] = X; y[n] = Y; z[n] = Z; p[n] = P; n++;
        }
    }

    static final class Raw {
        final String file;
        final List<Region> regions = new ArrayList<>();
        Raw(String file) { this.file = file; }
        long blocks() { long t = 0; for (Region r : regions) t += r.n; return t; }
    }

    /** Where Litematica put a sub-region (can be moved/rotated in the mod). */
    record RegionOverride(int x, int y, int z, StructureRotation rot, Mirror mir, boolean enabled) { }

    /** Final list of blocks, relative to the build origin, already rotated/mirrored. */
    static final class Plan {
        final String name;
        final List<BlockData> pal = new ArrayList<>();
        private final Map<String, Integer> palIdx = new HashMap<>();
        int n;
        int[] x = new int[1024], y = new int[1024], z = new int[1024], p = new int[1024];
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;

        Plan(String name) { this.name = name; }

        int palette(BlockData d) {
            String k = d.getAsString();
            Integer i = palIdx.get(k);
            if (i == null) { i = pal.size(); pal.add(d); palIdx.put(k, i); }
            return i;
        }

        void add(int X, int Y, int Z, int P) {
            if (n == x.length) {
                int c = n * 2;
                x = java.util.Arrays.copyOf(x, c); y = java.util.Arrays.copyOf(y, c);
                z = java.util.Arrays.copyOf(z, c); p = java.util.Arrays.copyOf(p, c);
            }
            x[n] = X; y[n] = Y; z[n] = Z; p[n] = P; n++;
            minX = Math.min(minX, X); minY = Math.min(minY, Y); minZ = Math.min(minZ, Z);
            maxX = Math.max(maxX, X); maxY = Math.max(maxY, Y); maxZ = Math.max(maxZ, Z);
        }
    }

    // ---------------------------------------------------------------- placing (rotation / mirror)

    /** Same math as vanilla structures and Litematica: mirror first, then rotate around 0,0,0. */
    static int[] tf(int x, int z, Mirror m, StructureRotation r) {
        if (m == Mirror.LEFT_RIGHT) z = -z;
        else if (m == Mirror.FRONT_BACK) x = -x;
        return switch (r) {
            case CLOCKWISE_90 -> new int[]{-z, x};
            case CLOCKWISE_180 -> new int[]{-x, -z};
            case COUNTERCLOCKWISE_90 -> new int[]{z, -x};
            default -> new int[]{x, z};
        };
    }

    static BlockData tfData(BlockData d, Mirror rm, StructureRotation rr, Mirror m, StructureRotation r) {
        BlockData c = d.clone();
        try {
            if (rm != Mirror.NONE) c.mirror(rm);
            if (rr != StructureRotation.NONE) c.rotate(rr);
            if (m != Mirror.NONE) c.mirror(m);
            if (r != StructureRotation.NONE) c.rotate(r);
        } catch (Throwable ignored) { }
        return c;
    }

    static Plan place(Raw raw, String name, StructureRotation rot, Mirror mir, Map<String, RegionOverride> ov) {
        Plan plan = new Plan(name);
        for (Region reg : raw.regions) {
            RegionOverride o = ov != null ? ov.get(reg.name) : null;
            if (o != null && !o.enabled()) continue;
            int rx = o != null ? o.x() : reg.px, ry = o != null ? o.y() : reg.py, rz = o != null ? o.z() : reg.pz;
            StructureRotation rr = o != null ? o.rot() : StructureRotation.NONE;
            Mirror rm = o != null ? o.mir() : Mirror.NONE;
            int[] rp = tf(rx, rz, mir, rot);
            int[] map = new int[reg.pal.length];
            for (int i = 0; i < reg.pal.length; i++)
                map[i] = reg.pal[i] == null ? -1 : plan.palette(tfData(reg.pal[i], rm, rr, mir, rot));
            for (int i = 0; i < reg.n; i++) {
                int pi = map[reg.p[i]];
                if (pi < 0) continue;
                int[] a = tf(reg.x[i], reg.z[i], rm, rr);
                int[] b = tf(a[0], a[1], mir, rot);
                plan.add(rp[0] + b[0], ry + reg.y[i], rp[1] + b[1], pi);
            }
        }
        return plan;
    }

    // ---------------------------------------------------------------- loading

    static Raw load(File f) throws IOException { return parse(f.getName(), readNbt(f)); }

    /** Turn an already-read NBT file into blocks (run on the main thread). */
    static Raw parse(String fileName, Map<String, Object> root) throws IOException {
        File f = new File(fileName);
        String n = f.getName().toLowerCase(Locale.ROOT);
        if (n.endsWith(".litematic")) return litematic(f.getName(), root);
        if (n.endsWith(".schem")) return schem(f.getName(), root);
        if (n.endsWith(".nbt")) return structure(f.getName(), root);
        throw new IOException("Unknown file type (use .litematic, .schem or .nbt)");
    }

    static BlockData blockData(String s) {
        if (s == null) return null;
        try {
            BlockData d = Bukkit.createBlockData(s);
            Material m = d.getMaterial();
            if (m == Material.CAVE_AIR || m == Material.VOID_AIR) return Material.AIR.createBlockData();
            return d;
        } catch (Throwable ex) {
            int b = s.indexOf('[');
            if (b > 0) try { return Bukkit.createBlockData(s.substring(0, b)); } catch (Throwable ignored) { }
            return null; // a block this server doesn't know: skip it
        }
    }

    private static BlockData blockData(Map<String, Object> c) {
        String name = (String) c.get("Name");
        Map<String, Object> props = cmp(c.get("Properties"));
        if (props != null && !props.isEmpty()) {
            StringBuilder sb = new StringBuilder(name).append('[');
            boolean first = true;
            for (var e : props.entrySet()) {
                if (!first) sb.append(',');
                sb.append(e.getKey()).append('=').append(e.getValue());
                first = false;
            }
            name = sb.append(']').toString();
        }
        return blockData(name);
    }

    private static Raw litematic(String file, Map<String, Object> root) throws IOException {
        Raw raw = new Raw(file);
        Map<String, Object> regs = cmp(root.get("Regions"));
        if (regs == null) throw new IOException("Not a Litematica file");
        for (var e : regs.entrySet()) {
            Map<String, Object> r = cmp(e.getValue());
            Map<String, Object> pos = cmp(r.get("Position")), size = cmp(r.get("Size"));
            int sx = i(size.get("x")), sy = i(size.get("y")), sz = i(size.get("z"));
            Region reg = new Region(e.getKey(), i(pos.get("x")), i(pos.get("y")), i(pos.get("z")));
            List<?> palL = (List<?>) r.get("BlockStatePalette");
            reg.pal = new BlockData[palL.size()];
            for (int k = 0; k < palL.size(); k++) reg.pal[k] = blockData(cmp(palL.get(k)));
            long[] arr = (long[]) r.get("BlockStates");
            int ax = Math.abs(sx), ay = Math.abs(sy), az = Math.abs(sz);
            int offX = sx < 0 ? sx + 1 : 0, offY = sy < 0 ? sy + 1 : 0, offZ = sz < 0 ? sz + 1 : 0;
            int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(Math.max(1, reg.pal.length - 1)));
            long mask = (1L << bits) - 1, layer = (long) ax * az, vol = layer * ay;
            for (long idx = 0; idx < vol; idx++) {
                long start = idx * bits;
                int si = (int) (start >> 6), ei = (int) (((idx + 1) * bits - 1) >> 6), off = (int) (start & 63);
                if (ei >= arr.length) break;
                int v = (int) (si == ei ? (arr[si] >>> off) & mask : ((arr[si] >>> off) | (arr[ei] << (64 - off))) & mask);
                if (v >= reg.pal.length || reg.pal[v] == null) continue;
                int y = (int) (idx / layer), rem = (int) (idx % layer), z = rem / ax, x = rem % ax;
                reg.add(x + offX, y + offY, z + offZ, v);
            }
            raw.regions.add(reg);
        }
        return raw;
    }

    private static Raw schem(String file, Map<String, Object> root) throws IOException {
        Map<String, Object> s = root.containsKey("Schematic") ? cmp(root.get("Schematic")) : root;
        int w = i(s.get("Width")) & 0xFFFF, h = i(s.get("Height")) & 0xFFFF, l = i(s.get("Length")) & 0xFFFF;
        Map<String, Object> palette;
        byte[] data;
        if (s.containsKey("Blocks")) { Map<String, Object> b = cmp(s.get("Blocks")); palette = cmp(b.get("Palette")); data = (byte[]) b.get("Data"); }
        else { palette = cmp(s.get("Palette")); data = (byte[]) s.get("BlockData"); }
        if (palette == null || data == null) throw new IOException("Not a WorldEdit .schem file (old .schematic is not supported)");
        int max = 0;
        for (Object v : palette.values()) max = Math.max(max, i(v));
        Region reg = new Region("main", 0, 0, 0);
        reg.pal = new BlockData[max + 1];
        for (var e : palette.entrySet()) reg.pal[i(e.getValue())] = blockData(e.getKey());
        int idx = 0, pos = 0;
        while (pos < data.length) {
            int v = 0, shift = 0, b;
            do { b = data[pos++]; v |= (b & 0x7F) << shift; shift += 7; } while ((b & 0x80) != 0 && pos < data.length);
            int y = idx / (w * l), rem = idx % (w * l), z = rem / w, x = rem % w;
            if (v < reg.pal.length && reg.pal[v] != null) reg.add(x, y, z, v);
            idx++;
        }
        Raw raw = new Raw(file);
        raw.regions.add(reg);
        return raw;
    }

    private static Raw structure(String file, Map<String, Object> root) throws IOException {
        List<?> palL = (List<?>) root.get("palette");
        if (palL == null && root.get("palettes") instanceof List<?> ps && !ps.isEmpty()) palL = (List<?>) ps.get(0);
        List<?> blocks = (List<?>) root.get("blocks");
        if (palL == null || blocks == null) throw new IOException("Not a structure block .nbt file");
        Region reg = new Region("main", 0, 0, 0);
        reg.pal = new BlockData[palL.size()];
        for (int k = 0; k < palL.size(); k++) reg.pal[k] = blockData(cmp(palL.get(k)));
        for (Object o : blocks) {
            Map<String, Object> b = cmp(o);
            List<?> pos = (List<?>) b.get("pos");
            int st = i(b.get("state"));
            if (st < reg.pal.length && reg.pal[st] != null) reg.add(i(pos.get(0)), i(pos.get(1)), i(pos.get(2)), st);
        }
        Raw raw = new Raw(file);
        raw.regions.add(reg);
        return raw;
    }

    // ---------------------------------------------------------------- tiny NBT reader

    @SuppressWarnings("unchecked")
    static Map<String, Object> cmp(Object o) { return o instanceof Map<?, ?> m ? (Map<String, Object>) m : null; }

    static int i(Object o) { return o instanceof Number n ? n.intValue() : 0; }

    static Map<String, Object> readNbt(File f) throws IOException {
        byte[] bytes = Files.readAllBytes(f.toPath());
        InputStream in = new ByteArrayInputStream(bytes);
        if (bytes.length > 2 && (bytes[0] & 0xFF) == 0x1F && (bytes[1] & 0xFF) == 0x8B) in = new GZIPInputStream(in);
        try (DataInputStream d = new DataInputStream(new BufferedInputStream(in))) {
            if (d.readByte() != 10) throw new IOException("Not an NBT file");
            d.readUTF();
            return cmp(payload(d, 10, 0));
        }
    }

    private static Object payload(DataInputStream d, int t, int depth) throws IOException {
        if (depth > 512) throw new IOException("NBT too deep");
        switch (t) {
            case 1: return d.readByte();
            case 2: return d.readShort();
            case 3: return d.readInt();
            case 4: return d.readLong();
            case 5: return d.readFloat();
            case 6: return d.readDouble();
            case 7: { int n = d.readInt(); byte[] b = new byte[n]; d.readFully(b); return b; }
            case 8: return d.readUTF();
            case 9: {
                int et = d.readByte(), n = d.readInt();
                List<Object> l = new ArrayList<>(Math.max(0, Math.min(n, 1 << 16)));
                for (int k = 0; k < n; k++) l.add(payload(d, et, depth + 1));
                return l;
            }
            case 10: {
                Map<String, Object> m = new LinkedHashMap<>();
                while (true) {
                    int tt = d.readByte();
                    if (tt == 0) return m;
                    String name = d.readUTF();
                    m.put(name, payload(d, tt, depth + 1));
                }
            }
            case 11: { int n = d.readInt(); int[] a = new int[n]; for (int k = 0; k < n; k++) a[k] = d.readInt(); return a; }
            case 12: { int n = d.readInt(); long[] a = new long[n]; for (int k = 0; k < n; k++) a[k] = d.readLong(); return a; }
            default: throw new IOException("Bad NBT tag " + t);
        }
    }
}
