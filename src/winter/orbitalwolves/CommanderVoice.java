package winter.orbitalwolves;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.maxhenkel.voicechat.api.BukkitVoicechatService;
import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.EntityAudioChannel;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.MicrophonePacketEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/**
 * The talking NULL Commander. Players near a Commander talk to it with Simple Voice Chat (or type "commander ..."
 * in chat); Gemini hears them and answers, and the answer is spoken out loud from the Commander with a Gemini voice
 * (proximity voice, so only people near it hear it) and shown in chat. Its owner can give orders by voice.
 * The Gemini API key lives in plugins/OrbitalWolves/gemini-key.txt (never in the config or on GitHub).
 */
final class CommanderVoice implements Voice, VoicechatPlugin, Listener, CommandExecutor, TabCompleter {

    private static final String BASE = "https://generativelanguage.googleapis.com/v1beta/";
    private static final String CATEGORY = "null_commander";

    private final OrbitalWolves plugin;
    private final NullRod rod;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private volatile VoicechatServerApi api;

    /** What a player is saying right now (48 kHz samples), filled on the voice chat thread. */
    private static final class Ear { OpusDecoder dec; final short[] buf = new short[48000 * 12]; int n; long last; }
    private final Map<UUID, Ear> ears = new ConcurrentHashMap<>();
    private final Set<UUID> listening = ConcurrentHashMap.newKeySet(); // players close to a Commander

    private static final class Mouth { EntityAudioChannel ch; AudioPlayer player; }
    private final Map<UUID, Mouth> mouths = new HashMap<>();              // commander body -> its voice
    private final Map<UUID, Deque<String>> history = new HashMap<>();     // commander body -> last lines
    private final Map<UUID, LivingEntity> lastTarget = new HashMap<>();
    private final Map<String, Long> eventCd = new HashMap<>();
    private final Map<UUID, Long> talkedTo = new ConcurrentHashMap<>();   // player -> when the Commander last answered them
    private final Set<UUID> busy = ConcurrentHashMap.newKeySet();
    private final Deque<Long> calls = new ArrayDeque<>();
    private volatile String textModel, ttsModel, lastError;
    private volatile boolean altVoiceForm;
    /** How we ask the model to think as little as possible (fast answers). Models differ: try each in turn. */
    private static final String[] THINK = {"{\"thinkingLevel\":\"minimal\"}", "{\"thinkingBudget\":0}", "{\"thinkingLevel\":\"low\"}", null};
    private volatile boolean badText, badTts; // the chosen model is gone (404): pick automatically instead
    private final File keyFile, groqFile, cacheDir;
    private long keyStamp = -1, groqStamp = -1;
    private String key, groqKey;
    private int ticks;

    CommanderVoice(OrbitalWolves plugin, NullRod rod) {
        this.plugin = plugin;
        this.rod = rod;
        keyFile = new File(plugin.getDataFolder(), "gemini-key.txt");
        groqFile = new File(plugin.getDataFolder(), "groq-key.txt");
        if (!groqFile.exists()) {
            try {
                Files.writeString(groqFile.toPath(), "# Paste your Groq API key on the line below (from https://console.groq.com/keys), save, done.\n"
                        + "# With it the Supreme Commander hears and thinks with Groq (fast, free); Gemini only makes his voice.\n"
                        + "# No restart needed. Keep this file private.\n", StandardCharsets.UTF_8);
            } catch (Exception ignored) { }
        }
        cacheDir = new File(plugin.getDataFolder(), "voice-cache");
        cacheDir.mkdirs();
        if (!keyFile.exists()) {
            try {
                Files.writeString(keyFile.toPath(), "# Paste your Gemini API key on the line below (from https://aistudio.google.com/apikey), save, done.\n"
                        + "# No restart needed. Keep this file private: anyone with the key can use your Gemini account.\n", StandardCharsets.UTF_8);
            } catch (Exception ignored) { }
        }
        BukkitVoicechatService svc = Bukkit.getServicesManager().load(BukkitVoicechatService.class);
        if (svc != null) svc.registerPlugin(this);
        else plugin.getLogger().warning("[commander-voice] Simple Voice Chat service not found: the Commander can only talk in chat.");
        Bukkit.getPluginManager().registerEvents(this, plugin);
        var cmd = plugin.getCommand("commandervoice");
        if (cmd != null) { cmd.setExecutor(this); cmd.setTabCompleter(this); }
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 5L);
    }

    private ConfigurationSection cfg() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("commander-voice");
        return c != null ? c : plugin.getConfig().createSection("commander-voice");
    }

    private boolean on() { return cfg().getBoolean("enabled", true); }

    /** The key from gemini-key.txt (first line that is not a # comment), or the GEMINI_API_KEY environment variable. */
    private synchronized String key() {
        if (keyFile.lastModified() != keyStamp) {
            keyStamp = keyFile.lastModified();
            key = null;
            try {
                for (String l : Files.readAllLines(keyFile.toPath(), StandardCharsets.UTF_8)) {
                    String s = l.trim();
                    if (!s.isEmpty() && !s.startsWith("#")) { key = s; break; }
                }
            } catch (Exception ignored) { }
        }
        if (key != null) return key;
        String env = System.getenv("GEMINI_API_KEY");
        return env == null || env.isBlank() ? null : env.trim();
    }

    /** The key from groq-key.txt, or the GROQ_API_KEY environment variable. */
    private synchronized String groqKey() {
        if (!cfg().getBoolean("use-groq", true)) return null;
        if (groqFile.lastModified() != groqStamp) {
            groqStamp = groqFile.lastModified();
            groqKey = null;
            groqList = null;
            try {
                for (String l : Files.readAllLines(groqFile.toPath(), StandardCharsets.UTF_8)) {
                    String s = l.trim();
                    if (!s.isEmpty() && !s.startsWith("#")) { groqKey = s; break; }
                }
            } catch (Exception ignored) { }
        }
        if (groqKey != null) return groqKey;
        String env = System.getenv("GROQ_API_KEY");
        return env == null || env.isBlank() ? null : env.trim();
    }

    // ================================================================ Simple Voice Chat

    @Override public String getPluginId() { return "orbitalwolves_commander"; }

    @Override public void initialize(VoicechatApi a) { if (a instanceof VoicechatServerApi s) setApi(s); }

    @Override public void registerEvents(EventRegistration r) {
        r.registerEvent(VoicechatServerStartedEvent.class, e -> setApi(e.getVoicechat()));
        r.registerEvent(MicrophonePacketEvent.class, this::onMic);
    }

    private void setApi(VoicechatServerApi s) {
        if (s == null || api == s) return;
        api = s;
        try {
            s.registerVolumeCategory(s.volumeCategoryBuilder().setId(CATEGORY).setName("NULL Commander")
                    .setDescription("The voice of the NULL Commander").build());
        } catch (Throwable ignored) { }
    }

    /** Voice chat thread: collect what players near a Commander say. */
    private void onMic(MicrophonePacketEvent e) {
        if (api == null) setApi(e.getVoicechat());
        VoicechatConnection c = e.getSenderConnection();
        if (c == null || c.getPlayer() == null) return;
        UUID id = c.getPlayer().getUuid();
        if (!listening.contains(id)) return;
        byte[] data = e.getPacket().getOpusEncodedData();
        if (data == null || data.length == 0) return;
        Ear ear = ears.computeIfAbsent(id, k -> new Ear());
        synchronized (ear) {
            if (ear.dec == null || ear.dec.isClosed()) ear.dec = e.getVoicechat().createDecoder();
            short[] s = ear.dec.decode(data);
            int k = Math.min(ear.buf.length - ear.n, s.length);
            System.arraycopy(s, 0, ear.buf, ear.n, k);
            ear.n += k;
            ear.last = System.currentTimeMillis();
        }
    }

    // ================================================================ personality, memory, eyes, speaking first

    /** Voice + speaking style for the line being made on this thread (each owner can pick a personality). */
    private static final ThreadLocal<String[]> VOICE = new ThreadLocal<>();

    private String personality(UUID owner) {
        return cfg().getString("personality-of." + owner, cfg().getString("personality", "default")).toLowerCase(Locale.ROOT);
    }

    private ConfigurationSection pers(UUID owner) {
        ConfigurationSection s = cfg().getConfigurationSection("personalities." + personality(owner));
        return s;
    }

    private String[] voiceFor(UUID owner) {
        ConfigurationSection s = pers(owner);
        String v = s != null ? s.getString("voice", null) : null, st = s != null ? s.getString("voice-style", null) : null;
        return new String[]{v != null ? v : cfg().getString("voice", "Algenib"), st != null ? st : cfg().getString("voice-style", "Say in a cold, deep, calm commanding voice:")};
    }

    private String voiceName() { String[] v = VOICE.get(); return v != null ? v[0] : cfg().getString("voice", "Algenib"); }
    private String voiceStyle() { String[] v = VOICE.get(); return v != null ? v[1] : cfg().getString("voice-style", "Say in a cold, deep, calm commanding voice:"); }

    // memory: short notes the Commander keeps about his master (saved, so they survive restarts)
    private File memFile() { return new File(plugin.getDataFolder(), "commander-memory.yml"); }
    private org.bukkit.configuration.file.YamlConfiguration mem;

    private synchronized List<String> notes(UUID owner) {
        if (mem == null) mem = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(memFile());
        return new ArrayList<>(mem.getStringList(owner.toString()));
    }

    private synchronized void remember(UUID owner, String note) {
        if (note == null || note.isBlank() || note.length() > 200) return;
        List<String> l = notes(owner);
        for (String x : l) if (x.equalsIgnoreCase(note.trim())) return;
        l.add(note.trim());
        int max = cfg().getInt("memory-max-notes", 40);
        while (l.size() > max) l.remove(0);
        mem.set(owner.toString(), l);
        try { mem.save(memFile()); } catch (Exception ex) { fail("memory: " + ex.getMessage()); }
    }

    private synchronized int forget(UUID owner) {
        int n = notes(owner).size();
        mem.set(owner.toString(), null);
        try { mem.save(memFile()); } catch (Exception ignored) { }
        return n;
    }

    /** What he can see around him right now. */
    private String eyes(NullRod.Pair c, Player speaker) {
        StringBuilder sb = new StringBuilder();
        Location at = c.body.getLocation();
        List<String> ppl = new ArrayList<>();
        for (Player pl : at.getWorld().getPlayers()) {
            if (pl.equals(speaker) || pl.getGameMode() == org.bukkit.GameMode.SPECTATOR) continue;
            double d = pl.getLocation().distance(at);
            if (d <= 96) ppl.add(pl.getName() + " (" + Math.round(d) + " blocks, hp " + Math.round(pl.getHealth()) + ")");
        }
        sb.append("Players near you: ").append(ppl.isEmpty() ? "none" : String.join(", ", ppl)).append(". ");
        Map<String, Integer> mobs = new HashMap<>();
        for (var e : at.getWorld().getNearbyEntities(at, 32, 16, 32))
            if (e instanceof org.bukkit.entity.Enemy && rod.pairOfBody(e.getUniqueId()) == null) mobs.merge(e.getType().name().toLowerCase(Locale.ROOT).replace('_', ' '), 1, Integer::sum);
        sb.append("Monsters within 32 blocks: ").append(mobs.isEmpty() ? "none" : mobs.toString().replaceAll("[{}]", "")).append(". ");
        Player o = Bukkit.getPlayer(c.owner);
        if (o != null) {
            Location ol = o.getLocation();
            sb.append("Your master is at ").append(ol.getBlockX()).append(" ").append(ol.getBlockY()).append(" ").append(ol.getBlockZ())
                    .append(" with ").append(Math.round(o.getHealth())).append(" health. ");
        }
        String w = rod.workers != null ? rod.workers.summary(c.owner) : null;
        if (w != null) sb.append("Worker NULLs: ").append(w).append(". ");
        World wd = at.getWorld();
        sb.append("Weather: ").append(wd.isThundering() ? "storm" : wd.hasStorm() ? "snow/rain" : "clear").append(".");
        return sb.toString();
    }

    private static final String COMMANDS = "Commands you can run for your master (field \"command\", without the slash, only when your master clearly asks for that): "
            + "worker mine <ore...> (no number = no limit; ores like diamond_ore, iron_ore, nether_quartz_ore, ancient_debris) | worker mine <radius> <ore...> | "
            + "worker chop | worker farm | worker collect | worker stop | worker pause | worker resume | worker status | "
            + "worker dismiss <number|half|all> | worker summon <number> | worker build litematica | worker build confirm | worker build free on|off | worker cleanup | "
            + "nullrod follow | nullrod stay | nullrod guard | nullrod calm | nullrod trust <player> | nullrod untrust <player>. "
            + "Put \"\" when no command is needed.";

    // speaking first: short warnings and news, at most one per kind every little while
    private final Map<String, Long> noticeCd = new HashMap<>();

    @Override
    public void notice(UUID owner, String kind, String line) {
        if (!on() || !cfg().getBoolean("speak-first", true)) return;
        NullRod.Pair c = null;
        Player o = Bukkit.getPlayer(owner);
        for (NullRod.Pair p : commanders()) if (p.owner.equals(owner)) { c = p; if (o != null && p.body.getWorld().equals(o.getWorld())) break; }
        if (c == null) return;
        String ck = owner + ":" + kind;
        long now = System.currentTimeMillis();
        if (now < noticeCd.getOrDefault(ck, 0L)) return;
        noticeCd.put(ck, now + cfg().getLong("speak-first-cooldown-seconds", 45) * 1000L);
        NullRod.Pair cc = c;
        String k = key();
        File f = cacheFile(line);
        if (f.exists() || k == null || api == null || !rate()) { say(cc, line, f.exists() ? readPcm(f) : null); return; }
        String[] v = voiceFor(owner);
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            VOICE.set(v);
            short[] pcm = null;
            try { pcm = speech(k, line); if (pcm != null) writePcm(f, pcm); } catch (Exception ex) { fail(ex.getMessage()); }
            finally { VOICE.remove(); }
            short[] out = pcm;
            Bukkit.getScheduler().runTask(plugin, () -> say(cc, line, out));
        });
    }

    private void watch(List<NullRod.Pair> cmds) {
        if (!cfg().getBoolean("speak-first", true)) return;
        Set<UUID> done = new HashSet<>();
        for (NullRod.Pair c : cmds) {
            if (!done.add(c.owner)) continue;
            Player o = Bukkit.getPlayer(c.owner);
            if (o == null || !o.getWorld().equals(c.body.getWorld()) || o.getLocation().distanceSquared(c.body.getLocation()) > 48 * 48) continue;
            Location ol = o.getLocation();
            org.bukkit.util.Vector look = ol.getDirection().setY(0);
            for (var e : o.getNearbyEntities(7, 3, 7)) {
                if (!(e instanceof org.bukkit.entity.Creeper || e instanceof org.bukkit.entity.Enemy) || rod.pairOfBody(e.getUniqueId()) != null) continue;
                org.bukkit.util.Vector to = e.getLocation().toVector().subtract(ol.toVector()).setY(0);
                if (to.lengthSquared() < 0.01 || look.lengthSquared() < 0.01 || look.normalize().dot(to.normalize()) > -0.3) continue; // only behind you
                boolean creeper = e instanceof org.bukkit.entity.Creeper;
                notice(c.owner, creeper ? "creeper" : "behind", line(c.owner, creeper ? "creeper" : "behind"));
                break;
            }
            double max = o.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH) != null ? o.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue() : 20;
            if (o.getHealth() < max * 0.3 && !o.isDead()) notice(c.owner, "hurt", line(c.owner, "hurt"));
        }
    }

    private String line(UUID owner, String kind) {
        List<String> l = cfg().getStringList("first-lines." + kind);
        if (l.isEmpty()) l = switch (kind) {
            case "creeper" -> List.of("Master. A creeper, right behind you.", "Creeper behind you. Move.");
            case "behind" -> List.of("Something is behind you, master.", "Behind you. Turn around.");
            case "hurt" -> List.of("You are badly hurt, master. Fall back and heal.", "Your health is low. Retreat, I will cover you.");
            default -> List.of("Master.");
        };
        return l.get(ThreadLocalRandom.current().nextInt(l.size()));
    }

    // ================================================================ every 5 ticks
    private List<NullRod.Pair> commanders() {
        List<NullRod.Pair> out = new ArrayList<>();
        for (NullRod.Pair p : rod.pairs()) if (p.supreme && p.body.isValid() && !p.body.isDead()) out.add(p); // only the Supreme Commander talks
        return out;
    }

    private NullRod.Pair nearest(Player pl, double radius) {
        NullRod.Pair best = null;
        double bd = radius * radius;
        for (NullRod.Pair p : commanders()) {
            if (!p.body.getWorld().equals(pl.getWorld())) continue;
            double d = p.body.getLocation().distanceSquared(pl.getLocation());
            if (d <= bd) { bd = d; best = p; }
        }
        return best;
    }

    private void tick() {
        ticks++;
        List<NullRod.Pair> cmds = commanders();
        // who the Commanders can hear
        Set<UUID> near = new HashSet<>();
        if (on() && cfg().getBoolean("listen", true) && (key() != null || groqKey() != null) && !cmds.isEmpty()) {
            double r = cfg().getDouble("hear-radius", 12), r2 = r * r;
            for (Player pl : Bukkit.getOnlinePlayers())
                for (NullRod.Pair c : cmds)
                    if (c.body.getWorld().equals(pl.getWorld()) && c.body.getLocation().distanceSquared(pl.getLocation()) <= r2) { near.add(pl.getUniqueId()); break; }
        }
        listening.retainAll(near);
        listening.addAll(near);
        if (ticks % 4 == 0 && on()) watch(cmds);
        // someone finished talking (a short silence)
        long now = System.currentTimeMillis(), gap = cfg().getLong("silence-ms", 700);
        for (var en : ears.entrySet()) {
            Ear ear = en.getValue();
            short[] pcm = null;
            synchronized (ear) {
                if (ear.n > 0 && (now - ear.last > gap || ear.n >= ear.buf.length)) {
                    pcm = Arrays.copyOf(ear.buf, ear.n);
                    ear.n = 0;
                    if (ear.dec != null) ear.dec.resetState();
                }
            }
            if (pcm != null) heard(en.getKey(), pcm);
        }
        // battle events
        if (ticks % 2 == 0) {
            Set<UUID> alive = new HashSet<>();
            for (NullRod.Pair c : cmds) {
                UUID id = c.body.getUniqueId();
                alive.add(id);
                LivingEntity t = target(c);
                if (!lastTarget.containsKey(id)) { lastTarget.put(id, t); event(c, "summon"); continue; }
                LivingEntity old = lastTarget.get(id);
                if (t != null && old == null) event(c, "fight");
                else if (old != null && t != old && old.isDead()) event(c, "kill");
                lastTarget.put(id, t);
            }
            lastTarget.keySet().retainAll(alive);
            history.keySet().retainAll(alive);
            for (var it = mouths.entrySet().iterator(); it.hasNext(); ) {
                var en = it.next();
                if (alive.contains(en.getKey())) continue;
                if (en.getValue().player != null) try { en.getValue().player.stopPlaying(); } catch (Throwable ignored) { }
                it.remove();
            }
        }
    }

    /** Who the Supreme Commander is fighting (his own AI first, then the brain). */
    private LivingEntity target(NullRod.Pair c) {
        LivingEntity t = rod.supremeAI.generalTarget(c.owner);
        if (t == null) t = c.brain.getTarget();
        return t == null || !t.isValid() || t.isDead() ? null : t;
    }

    /** A player near a Commander said something. */
    private void heard(UUID id, short[] pcm48) {
        if (pcm48.length < 48000 * cfg().getDouble("min-speech-seconds", 0.5)) return;
        Player pl = Bukkit.getPlayer(id);
        if (pl == null) return;
        NullRod.Pair c = nearest(pl, cfg().getDouble("hear-radius", 12));
        if (c == null) return;
        ask(c, pl, null, wav16k(pcm48));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        if (!on() || !cfg().getBoolean("chat", true)) return;
        String msg = PlainTextComponentSerializer.plainText().serialize(e.message());
        UUID id = e.getPlayer().getUniqueId();
        boolean named = Pattern.compile("\\b(commander|comandant\\w*|comandante|supreme|suprem\\w*|null)\\b", Pattern.CASE_INSENSITIVE).matcher(msg).find();
        boolean talking = System.currentTimeMillis() - talkedTo.getOrDefault(id, 0L) < 30_000;
        if (!named && !talking) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player pl = Bukkit.getPlayer(id);
            if (pl == null) return;
            NullRod.Pair c = nearest(pl, cfg().getDouble("chat-radius", 24));
            if (c != null) ask(c, pl, msg, null);
        });
    }

    // ================================================================ thinking and talking

    private synchronized boolean rate() {
        long now = System.currentTimeMillis();
        while (!calls.isEmpty() && now - calls.peekFirst() > 60_000) calls.pollFirst();
        if (calls.size() >= cfg().getInt("max-requests-per-minute", 12)) return false;
        calls.addLast(now);
        return true;
    }

    private String persona(NullRod.Pair c, Player speaker) {
        String owner = Bukkit.getOfflinePlayer(c.owner).getName();
        if (owner == null) owner = "your master";
        int army = 0;
        for (NullRod.Pair p : rod.pairs()) if (p.owner.equals(c.owner) && !p.worker && p.body.isValid()) army++;
        LivingEntity t = target(c);
        String fight = t == null ? "nobody" : t instanceof Player tp ? tp.getName() : t.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
        World w = c.body.getWorld();
        String where = switch (w.getEnvironment()) { case NETHER -> "Nether"; case THE_END -> "End"; default -> "Overworld"; };
        long time = w.getTime();
        String role = "the Supreme Commander, the boss of " + owner + "'s NULL army: a faceless NULL in max netherite with a mace and an elytra, "
                + "who hunts down anyone " + owner + " names and brings back their loot";
        String tpl = cfg().getString("persona", "You are {role} on the Minecraft server Winter Wonderland. NULLs are faceless soldiers with black skin, "
                + "scrambled names and netherite armor. You are cold, calm, loyal to {owner} and a little eerie; you talk like a battle-hardened commander. "
                + "Your replies are spoken out loud: 1 or 2 short sentences, at most 25 words, no emojis, no *actions*. "
                + "Answer in the language the speaker used (often Romanian or English). Never say you are an AI.");
        ConfigurationSection ps = pers(c.owner);
        String talk = ps != null ? ps.getString("talk", "") : "";
        boolean isMaster = speaker.getUniqueId().equals(c.owner);
        List<String> notes = cfg().getBoolean("memory", true) ? notes(c.owner) : List.of();
        return tpl.replace("{role}", role).replace("{owner}", owner)
                + (talk.isBlank() ? "" : "\nYour personality: " + talk)
                + (notes.isEmpty() ? "" : "\nThings you remember about " + owner + ": " + String.join("; ", notes) + ".")
                + (cfg().getBoolean("world-awareness", true) ? "\nWhat you see: " + eyes(c, speaker) : "")
                + (isMaster && cfg().getBoolean("run-commands", true) ? "\n" + COMMANDS : "")
                + "\nRight now: health " + Math.round(c.body.getHealth()) + "/" + Math.round(SupremeAI.maxHp(c)) + ", fighting " + fight + ", "
                + army + " NULLs in the army, in the " + where + ", " + (time > 12500 && time < 23500 ? "night" : "day") + "."
                + "\nThe speaker is " + speaker.getName() + (speaker.getUniqueId().equals(c.owner) ? ", your master." : ", not your master (you don't take orders from them).");
    }

    /** Send what the player said (audio or text) to Gemini; speak the answer. */
    private void ask(NullRod.Pair c, Player pl, String text, byte[] wav) {
        String k = key(), gk = groqKey();
        if (!on() || (k == null && gk == null)) return;
        UUID cid = c.body.getUniqueId();
        List<String> players = new ArrayList<>();
        for (Player x : Bukkit.getOnlinePlayers()) players.add(x.getName());
        if (!busy.add(cid)) return;
        if (!rate()) { busy.remove(cid); return; }
        String sys = persona(c, pl);
        List<String> hist = new ArrayList<>(history.getOrDefault(cid, new ArrayDeque<>()));
        boolean master = pl.getUniqueId().equals(c.owner);
        String speaker = pl.getName();
        UUID pid = pl.getUniqueId();
        String[] voice = voiceFor(c.owner);
        pl.sendActionBar(net.kyori.adventure.text.Component.text(cfg().getString("name", "Supreme Commander") + " is thinking...",
                net.kyori.adventure.text.format.NamedTextColor.DARK_PURPLE));
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            VOICE.set(voice);
            try {
                JsonObject r = gk != null ? groqThink(gk, sys, hist, speaker, text, wav, players) : null;
                if (r == null && k != null) { r = think(k, sys, hist, speaker, text, wav); if (r != null) lastBrain = "Gemini " + textModel; }
                if (r == null) return;
                String heard = str(r, "heard"), reply = str(r, "reply").trim(), order = str(r, "order"), target = str(r, "target");
                String command = str(r, "command").trim(), note = str(r, "remember").trim();
                if (master && !note.isEmpty() && cfg().getBoolean("memory", true)) remember(c.owner, note);
                if (reply.isEmpty()) return; // they weren't talking to the Commander
                Feed feed = cfg().getBoolean("speak", true) && api != null && k != null ? new Feed() : null;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!c.body.isValid()) return;
                    Deque<String> h = history.computeIfAbsent(cid, x -> new ArrayDeque<>());
                    h.addLast(speaker + ": " + (heard.isBlank() ? (text != null ? text : "(said something)") : heard));
                    h.addLast("You: " + reply);
                    while (h.size() > 12) h.pollFirst();
                    talkedTo.put(pid, System.currentTimeMillis());
                    say(c, reply, null);              // words in chat right away
                    if (feed != null) playFeed(c, feed); // voice plays while it is being made
                    Player p = Bukkit.getPlayer(pid);
                    if (master && p != null && cfg().getBoolean("voice-orders", true)) obey(p, order, target);
                    if (master && p != null && !command.isEmpty() && cfg().getBoolean("run-commands", true)) run(p, command);
                });
                if (feed != null) {
                    long s0 = System.currentTimeMillis();
                    boolean ok = false;
                    try { ok = speakStream(k, reply, feed); } catch (Exception ex) { fail("speaking: " + ex.getMessage()); }
                    if (!ok) { short[] pcm = speech(k, reply); if (pcm != null) { feed.firstAt = System.currentTimeMillis(); feed.q.add(pcm); } else voiceResting(pid); }
                    feed.done = true;
                    if (cfg().getBoolean("log-timing", true)) plugin.getLogger().info("[commander-voice] voice started after "
                            + (feed.firstAt > 0 ? (feed.firstAt - s0) + " ms" : "- (no voice)") + ", fully made after " + (System.currentTimeMillis() - s0) + " ms" + (ok ? " (streamed)" : ""));
                }
            } catch (Exception ex) {
                fail(ex.getMessage());
            } finally {
                VOICE.remove();
                busy.remove(cid);
            }
        });
    }

    /** Run a command he was asked for, as his master - only the kinds on the allowed list. */
    private void run(Player o, String command) {
        String cmd = command.startsWith("/") ? command.substring(1) : command;
        String first = cmd.split(" ")[0].toLowerCase(Locale.ROOT);
        if (!cfg().getStringList("allowed-commands").isEmpty() ? !cfg().getStringList("allowed-commands").contains(first) : !(first.equals("worker") || first.equals("nullrod"))) return;
        if (cmd.contains(";") || cmd.length() > 120) return;
        plugin.getLogger().info("[commander-voice] runs for " + o.getName() + ": /" + cmd);
        o.performCommand(cmd);
    }

    private final Map<UUID, Long> restNote = new ConcurrentHashMap<>();

    /** No voice could be made (free daily limit used up): say so once in a while, words still come in chat. */
    private void voiceResting(UUID pid) {
        long now = System.currentTimeMillis();
        if (now < restNote.getOrDefault(pid, 0L)) return;
        restNote.put(pid, now + 3 * 3600_000L);
        Bukkit.getScheduler().runTask(plugin, () -> { Player p = Bukkit.getPlayer(pid); if (p != null) p.sendMessage("§8(The Commander's voice is resting - Google's free voice limit is used up for now. He answers in chat.)"); });
    }

    private void obey(Player o, String order, String target) {
        if (order == null) return;
        switch (order.toLowerCase(Locale.ROOT)) {
            case "follow", "stay", "guard" -> rod.squad.order(o, new String[]{order.toLowerCase(Locale.ROOT)});
            case "calm" -> { // call off the hunt and calm the army
                int n = rod.supremeAI.cancel(o.getUniqueId(), 0);
                if (n > 0) o.sendMessage("§4Contract cancelled.");
                rod.squad.order(o, new String[]{"calm"});
            }
            case "attack" -> { // a contract, like /scommander kill <player>
                if (target == null || target.isBlank()) return;
                Player v = Bukkit.getPlayerExact(target);
                if (v == null) for (Player x : Bukkit.getOnlinePlayers()) if (x.getName().toLowerCase(Locale.ROOT).startsWith(target.toLowerCase(Locale.ROOT).replace(" ", ""))) { v = x; break; }
                if (v == null) { o.sendMessage("§c" + target + " is not online."); return; }
                if (v.equals(o) || v.getGameMode() == org.bukkit.GameMode.CREATIVE || v.getGameMode() == org.bukkit.GameMode.SPECTATOR) return;
                o.sendMessage(rod.supremeAI.contract(o, v));
            }
            default -> { }
        }
    }

    /** A battle line (summon, fight, kill, totem, test): saved voice files, so each line costs Gemini only once. */
    @Override
    public void event(NullRod.Pair c, String kind) {
        if (!on() || !cfg().getBoolean("battle-lines", true) || c == null || !c.body.isValid()) return;
        String ck = c.body.getUniqueId() + ":" + kind;
        long now = System.currentTimeMillis(), cd = cfg().getLong("line-cooldown-seconds." + kind, kind.equals("fight") ? 25 : 10) * 1000L;
        if (now < eventCd.getOrDefault(ck, 0L)) return;
        eventCd.put(ck, now + cd);
        List<String> lines = cfg().getStringList("lines." + kind);
        if (lines.isEmpty()) return;
        String line = lines.get(ThreadLocalRandom.current().nextInt(lines.size()));
        String k = key();
        File f = cacheFile(line);
        if (f.exists() || k == null || api == null) {
            short[] pcm = f.exists() ? readPcm(f) : null;
            say(c, line, pcm);
            return;
        }
        if (!rate()) { say(c, line, null); return; }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            short[] pcm = null;
            try { pcm = speech(k, line); if (pcm != null) writePcm(f, pcm); }
            catch (Exception ex) { fail(ex.getMessage()); }
            short[] out = pcm;
            Bukkit.getScheduler().runTask(plugin, () -> say(c, line, out));
        });
    }

    /** Show the line in chat to people near, and play the voice from the Commander. */
    private void say(NullRod.Pair c, String text, short[] pcm) {
        if (!c.body.isValid()) return;
        String name = cfg().getString("name", "Supreme Commander");
        double r = cfg().getDouble("subtitle-radius", 32);
        Location at = c.body.getLocation();
        for (Player pl : at.getWorld().getPlayers())
            if (pl.getLocation().distanceSquared(at) <= r * r) pl.sendMessage("§8[§5" + name + "§8] §f" + text);
        if (pcm == null || api == null) return;
        VoicechatServerApi a = api;
        try {
            Mouth m = mouth(c, a);
            if (m == null) return;
            double vol = cfg().getDouble("volume", 1.0);
            short[] out = pcm;
            if (vol != 1.0) {
                out = new short[pcm.length];
                for (int i = 0; i < pcm.length; i++) out[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(pcm[i] * vol)));
            }
            m.player = a.createAudioPlayer(m.ch, a.createEncoder(), out);
            m.player.startPlaying();
        } catch (Throwable ex) {
            fail("voice playback: " + ex);
        }
    }

    /** The Commander's voice channel (follows him around); stops whatever he was saying. */
    private Mouth mouth(NullRod.Pair c, VoicechatServerApi a) {
        Mouth m = mouths.computeIfAbsent(c.body.getUniqueId(), x -> new Mouth());
        if (m.ch == null) {
            m.ch = a.createEntityAudioChannel(UUID.randomUUID(), a.fromEntity(c.body));
            if (m.ch == null) return null;
            m.ch.setDistance((float) cfg().getDouble("voice-distance", 32));
            m.ch.setCategory(CATEGORY);
        }
        if (m.player != null && m.player.isPlaying()) m.player.stopPlaying();
        return m;
    }

    /** Play voice pieces as they arrive (silence while waiting for the next piece, up to 15 s). */
    private void playFeed(NullRod.Pair c, Feed f) {
        VoicechatServerApi a = api;
        if (a == null || !c.body.isValid()) return;
        double vol = cfg().getDouble("volume", 1.0);
        try {
            Mouth m = mouth(c, a);
            if (m == null) return;
            m.player = a.createAudioPlayer(m.ch, a.createEncoder(), () -> {
                short[] out = new short[960];
                int n = 0;
                while (n < 960) {
                    if (f.cur == null || f.pos >= f.cur.length) { f.cur = f.q.poll(); f.pos = 0; if (f.cur == null) break; }
                    int k = Math.min(960 - n, f.cur.length - f.pos);
                    for (int i = 0; i < k; i++) out[n + i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(f.cur[f.pos + i] * vol)));
                    n += k;
                    f.pos += k;
                }
                if (n == 0) return f.done || ++f.waited > 750 ? null : new short[960];
                f.waited = 0;
                return out;
            });
            m.player.startPlaying();
        } catch (Throwable ex) {
            fail("voice playback: " + ex);
        }
    }

    // ================================================================ Groq (hearing + thinking, fast and free)

    private static final String GROQ = "https://api.groq.com/openai/v1/";
    /** Best first. Only the ones this key can use are tried. */
    private static final List<String> GROQ_THINK = List.of("openai/gpt-oss-120b", "llama-3.3-70b-versatile",
            "meta-llama/llama-4-maverick-17b-128e-instruct", "moonshotai/kimi-k2-instruct", "openai/gpt-oss-20b", "llama-3.1-8b-instant");
    private volatile List<String> groqList; // models this Groq key can use
    private volatile String lastBrain;

    private Res groqCall(String gk, String path, String type, byte[] body, int timeoutSec) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(GROQ + path)).timeout(Duration.ofSeconds(timeoutSec)).header("Authorization", "Bearer " + gk);
        b = body == null ? b.GET() : b.header("Content-Type", type).POST(HttpRequest.BodyPublishers.ofByteArray(body));
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Res(r.statusCode(), r.body());
    }

    private synchronized List<String> groqModels(String gk) {
        if (groqList != null) return groqList;
        try {
            Res r = groqCall(gk, "models", null, null, 15);
            if (r.code() != 200) { fail("groq: could not list models: " + errText(r)); return List.of(); }
            List<String> out = new ArrayList<>();
            for (JsonElement e : JsonParser.parseString(r.body()).getAsJsonObject().getAsJsonArray("data")) {
                JsonObject m = e.getAsJsonObject();
                if (m.has("active") && !m.get("active").getAsBoolean()) continue;
                out.add(m.get("id").getAsString());
            }
            groqList = out;
            plugin.getLogger().info("[commander-voice] Groq key works: " + out.size() + " models");
            return out;
        } catch (Exception ex) { fail("groq: " + ex.getMessage()); return List.of(); }
    }

    /** The models to try, best first, without the ones that are resting (rate limit). */
    private List<String> groqOrder(String gk, String cfgKey, List<String> preferred, boolean hear) {
        List<String> have = groqModels(gk);
        java.util.LinkedHashSet<String> s = new java.util.LinkedHashSet<>();
        String c = cfg().getString(cfgKey, "auto");
        if (!"auto".equalsIgnoreCase(c)) s.add(c);
        for (String m : preferred) if (have.isEmpty() || have.contains(m)) s.add(m);
        for (String m : have) {
            String n = m.toLowerCase(Locale.ROOT);
            boolean w = n.contains("whisper");
            if (hear == w && !n.matches(".*(guard|tts|playai|orpheus|compound|distil|prompt).*")) s.add(m);
        }
        s.removeIf(m -> blocked("groq:" + m));
        List<String> out = new ArrayList<>(s);
        return out.size() > 3 ? out.subList(0, 3) : out;
    }

    private void groqBusy(String m, Res r) {
        long until = System.currentTimeMillis() + (r.code() == 429 ? (r.body().toLowerCase(Locale.ROOT).contains("per day") ? 3_600_000 : 60_000)
                : r.code() == 404 || r.body().contains("decommissioned") || r.body().contains("model_not_found") ? 86_400_000 : 20_000);
        blocked.put("groq:" + m, until);
    }

    private static final Pattern GHOST = Pattern.compile("(?i)(thanks? (you )?for watching|subscribe|abona|vizionare|subtitr|amara\\.org|www\\.|\\.com)");

    /** Speech -> text with Whisper on Groq. "" = nothing said, null = it failed. */
    private String groqHear(String gk, byte[] wav, String hint) throws Exception {
        for (String m : groqOrder(gk, "groq-hear-model", List.of("whisper-large-v3", "whisper-large-v3-turbo"), true)) {
            String bd = "----nullcmd" + System.nanoTime();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            for (String[] kv : new String[][]{{"model", m}, {"response_format", "verbose_json"}, {"temperature", "0"}, {"prompt", hint}}) {
                o.write(("--" + bd + "\r\nContent-Disposition: form-data; name=\"" + kv[0] + "\"\r\n\r\n" + kv[1] + "\r\n").getBytes(StandardCharsets.UTF_8));
            }
            o.write(("--" + bd + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            o.write(wav);
            o.write(("\r\n--" + bd + "--\r\n").getBytes(StandardCharsets.UTF_8));
            Res r;
            try { r = groqCall(gk, "audio/transcriptions", "multipart/form-data; boundary=" + bd, o.toByteArray(), 10); }
            catch (java.net.http.HttpTimeoutException ex) { blocked.put("groq:" + m, System.currentTimeMillis() + 120_000); fail("groq hearing: " + m + " too slow"); continue; }
            if (r.code() != 200) { groqBusy(m, r); fail("groq hearing: " + m + " " + errText(r)); continue; }
            JsonObject j = JsonParser.parseString(r.body()).getAsJsonObject();
            String txt = str(j, "text").trim();
            if (j.has("segments") && j.get("segments").isJsonArray()) { // drop parts that were only noise
                StringBuilder sb = new StringBuilder();
                for (JsonElement se : j.getAsJsonArray("segments")) {
                    JsonObject sg = se.getAsJsonObject();
                    double ns = sg.has("no_speech_prob") ? sg.get("no_speech_prob").getAsDouble() : 0;
                    double lp = sg.has("avg_logprob") ? sg.get("avg_logprob").getAsDouble() : 0;
                    if (ns > 0.6 || lp < -1.2) continue;
                    sb.append(str(sg, "text"));
                }
                txt = sb.toString().trim();
            }
            if (GHOST.matcher(txt).find() && txt.length() < 60) txt = "";
            return txt;
        }
        return null;
    }

    /** Groq: hear (Whisper) + think (fast open model). null = Groq failed (Gemini can try). */
    private JsonObject groqThink(String gk, String sys, List<String> hist, String speaker, String text, byte[] wav, List<String> players) throws Exception {
        long t0 = System.currentTimeMillis();
        String heard = text;
        if (wav != null) {
            heard = groqHear(gk, wav, "Minecraft. Supreme Commander, NULL, comandant. " + String.join(", ", players) + ".");
            if (heard == null) return null;
            if (heard.isBlank()) { JsonObject o = new JsonObject(); o.addProperty("reply", ""); return o; }
        }
        long t1 = System.currentTimeMillis();
        StringBuilder p = new StringBuilder();
        if (!hist.isEmpty()) p.append("Conversation so far:\n").append(String.join("\n", hist)).append("\n\n");
        p.append("Players online: ").append(String.join(", ", players)).append("\n");
        if (wav != null) p.append(speaker).append(" said out loud (heard through a microphone, may have small mistakes): \"").append(heard).append("\"\n");
        else p.append(speaker).append(" wrote in chat: \"").append(heard).append("\"\n");
        p.append("Answer with a JSON object only: {\"reply\": your spoken answer, \"order\": \"none\" | \"follow\" | \"stay\" | \"guard\" | \"calm\" | \"attack\", \"target\": player name or \"\", \"command\": a command from your list or \"\", \"remember\": a short fact worth remembering about your master (a place, a like, a name) or \"\"}. "
                + "If they are not talking to you (talking to someone else, noise, random words), reply must be \"\". "
                + "order: attack = hunt a player down and kill them (target = that player's exact name from the list), "
                + "calm = stop / call off the hunt, follow / stay / guard = orders for the NULL army; otherwise none. "
                + "Orders can be in any language (for example Romanian: omoara-l = attack, opreste-te = calm, urmeaza-ma = follow, stai = stay, pazeste = guard).");
        for (String m : groqOrder(gk, "groq-think-model", GROQ_THINK, false)) {
            for (int tries = 0; tries < 2; tries++) {
                JsonObject body = new JsonObject();
                body.addProperty("model", m);
                JsonArray msgs = new JsonArray();
                JsonObject s1 = new JsonObject(); s1.addProperty("role", "system"); s1.addProperty("content", sys); msgs.add(s1);
                JsonObject u = new JsonObject(); u.addProperty("role", "user"); u.addProperty("content", p.toString()); msgs.add(u);
                body.add("messages", msgs);
                body.addProperty("temperature", cfg().getDouble("temperature", 0.9));
                body.addProperty("max_completion_tokens", 600);
                if (tries == 0) body.add("response_format", JsonParser.parseString("{\"type\":\"json_object\"}"));
                if (m.contains("gpt-oss")) body.addProperty("reasoning_effort", "low");
                if (m.contains("qwen")) body.addProperty("reasoning_format", "hidden");
                Res r;
                try { r = groqCall(gk, "chat/completions", "application/json", body.toString().getBytes(StandardCharsets.UTF_8), cfg().getInt("think-timeout-seconds", 10)); }
                catch (java.net.http.HttpTimeoutException ex) { blocked.put("groq:" + m, System.currentTimeMillis() + 120_000); fail("groq thinking: " + m + " too slow"); break; }
                if (r.code() == 400 && tries == 0 && !r.body().contains("decommissioned")) continue; // try once without the JSON setting
                if (r.code() != 200) { groqBusy(m, r); fail("groq thinking: " + m + " " + errText(r)); break; }
                JsonObject msg = JsonParser.parseString(r.body()).getAsJsonObject().getAsJsonArray("choices").get(0).getAsJsonObject().getAsJsonObject("message");
                String out = str(msg, "content").replaceAll("(?s)<think>.*?</think>", "").trim();
                int a = out.indexOf('{'), b = out.lastIndexOf('}');
                JsonObject o;
                try { o = JsonParser.parseString(a >= 0 && b > a ? out.substring(a, b + 1) : out).getAsJsonObject(); }
                catch (Exception ex) { o = new JsonObject(); o.addProperty("reply", out.length() > 200 ? "" : out); }
                o.addProperty("heard", heard);
                lastBrain = "Groq " + (wav != null ? "Whisper + " : "") + m;
                if (cfg().getBoolean("log-timing", true)) plugin.getLogger().info("[commander-voice] Groq: " + (wav != null ? "heard in " + (t1 - t0) + " ms, " : "")
                        + "thought in " + (System.currentTimeMillis() - t1) + " ms (" + m + ")");
                return o;
            }
        }
        return null;
    }

    // ================================================================ Gemini

    private record Res(int code, String body) { }

    private Res call(String k, String url, String json, int timeoutSec) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(timeoutSec)).header("x-goog-api-key", k);
        b = json == null ? b.GET() : b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json));
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Res(r.statusCode(), r.body());
    }

    private static String errText(Res r) {
        try {
            JsonObject o = JsonParser.parseString(r.body()).getAsJsonObject();
            if (o.has("error")) return r.code() + " " + o.getAsJsonObject("error").get("message").getAsString();
        } catch (Exception ignored) { }
        return "HTTP " + r.code();
    }

    /** Overloaded or out of quota: another model may answer right away. */
    private static boolean busyCode(int code) { return code == 429 || code >= 500; }

    private void fail(String msg) {
        lastError = msg == null ? "unknown error" : msg.length() > 220 ? msg.substring(0, 220) : msg;
        plugin.getLogger().warning("[commander-voice] " + lastError);
    }

    private static double version(String name) {
        Matcher m = Pattern.compile("gemini-(\\d+(?:\\.\\d+)?)").matcher(name);
        return m.find() ? Double.parseDouble(m.group(1)) : 0;
    }

    private volatile boolean listed;
    private volatile List<String> textAlts = List.of(), ttsAlts = List.of();
    private final Map<String, Integer> thinkModes = new ConcurrentHashMap<>();
    /** Models that ran out of (free) messages or are gone, and until when to skip them. */
    private final Map<String, Long> blocked = new ConcurrentHashMap<>();

    private boolean blocked(String m) { return System.currentTimeMillis() < blocked.getOrDefault(m, 0L); }

    /** 429 per day = skip until Google resets (midnight in California); 429 per minute = skip 1 minute; 404 = skip a day. */
    private void noteBusy(String m, Res r) {
        long until;
        if (r.code() == 404 || (r.code() == 429 && r.body().contains("PerDay"))) {
            java.time.ZoneId la = java.time.ZoneId.of("America/Los_Angeles");
            until = java.time.ZonedDateTime.now(la).toLocalDate().plusDays(1).atStartOfDay(la).toInstant().toEpochMilli();
            plugin.getLogger().info("[commander-voice] " + m + (r.code() == 404 ? " is gone" : " used up its free messages for today") + ", skipping it");
        } else if (r.code() == 429) until = System.currentTimeMillis() + 60_000;
        else until = System.currentTimeMillis() + 20_000;
        blocked.put(m, until);
    }

    /** The chosen model first, then the backups (best first), at most 3. */
    private List<String> order(String main, List<String> alts) {
        java.util.LinkedHashSet<String> s = new java.util.LinkedHashSet<>();
        if (main != null) s.add(main);
        s.addAll(alts);
        s.removeIf(this::blocked);
        if (s.isEmpty()) fail("all Gemini models are out of free messages for today (Google free plan)");
        List<String> out = new ArrayList<>(s);
        return out.size() > 3 ? out.subList(0, 3) : out;
    }

    /** Ask Google which models this key can use: the chosen ones (config) + backups for when they are overloaded. */
    private synchronized void pickModels(String k) throws Exception {
        String ct = cfg().getString("text-model", "auto"), cs = cfg().getString("tts-model", "auto");
        if (!listed) {
            Res r = call(k, BASE + "models?pageSize=1000", null, 15);
            if (r.code() == 200) {
                Map<String, Double> text = new HashMap<>(), tts = new HashMap<>();
                for (JsonElement e : JsonParser.parseString(r.body()).getAsJsonObject().getAsJsonArray("models")) {
                    JsonObject m = e.getAsJsonObject();
                    String name = m.get("name").getAsString().replace("models/", "");
                    boolean gen = false;
                    if (m.has("supportedGenerationMethods")) for (JsonElement x : m.getAsJsonArray("supportedGenerationMethods")) if (x.getAsString().equals("generateContent")) gen = true;
                    if (!gen || !name.startsWith("gemini")) continue;
                    String n = name.toLowerCase(Locale.ROOT);
                    double v = version(n);
                    if (n.contains("tts")) tts.put(name, v * 10 + (n.contains("flash") ? 5 : 0) - (n.contains("preview") ? 1 : 0) - (n.contains("lite") ? 2 : 0) - (n.contains("pro") ? 3 : 0));
                    else if (n.contains("flash") && !n.matches(".*(image|live|audio|embed|exp|robotics|computer|thinking|native|aqa|learnlm|gemma).*"))
                        text.put(name, v * 10 - (n.contains("preview") ? 3 : 0) + (n.contains("lite") ? 15 : 0)); // lite = fast answers
                }
                textAlts = text.entrySet().stream().sorted(Map.Entry.<String, Double>comparingByValue().reversed()).map(Map.Entry::getKey).limit(4).toList();
                ttsAlts = tts.entrySet().stream().sorted(Map.Entry.<String, Double>comparingByValue().reversed()).map(Map.Entry::getKey).limit(3).toList();
                listed = true;
                plugin.getLogger().info("[commander-voice] thinking models: " + textAlts + ", speaking models: " + ttsAlts);
            } else if ("auto".equalsIgnoreCase(ct) || "auto".equalsIgnoreCase(cs)) throw new IllegalStateException("could not list Gemini models: " + errText(r));
        }
        if (textModel == null) textModel = !"auto".equalsIgnoreCase(ct) && !badText ? ct : textAlts.isEmpty() ? null : textAlts.get(0);
        if (ttsModel == null) ttsModel = !"auto".equalsIgnoreCase(cs) && !badTts ? cs : ttsAlts.isEmpty() ? null : ttsAlts.get(0);
        if (textModel == null) throw new IllegalStateException("no Gemini text model found for this key");
    }

    private JsonObject think(String k, String sys, List<String> hist, String speaker, String text, byte[] wav) throws Exception {
        pickModels(k);
        StringBuilder prompt = new StringBuilder();
        if (!hist.isEmpty()) prompt.append("Conversation so far:\n").append(String.join("\n", hist)).append("\n\n");
        if (wav != null) prompt.append(speaker).append(" is speaking near you (the audio). ");
        else prompt.append(speaker).append(" wrote in chat: \"").append(text).append("\"\n");
        prompt.append("Fill in: heard = what ").append(speaker).append(" said, written out. reply = your spoken answer. "
                + "If it is silence, noise, music, or people talking to each other and not to you, reply must be an empty string. "
                + "order = an order if they gave one: attack = hunt a player down and kill them (target = that player's name), "
                + "calm = stop / call off the hunt, follow / stay / guard = orders for the NULL army; otherwise none. "
                + "command = a command from your list when your master asks for that (else empty). remember = a short fact worth remembering about your master (else empty).");
        JsonObject body = new JsonObject();
        JsonObject si = new JsonObject();
        si.add("parts", arr(part("text", sys)));
        body.add("system_instruction", si);
        JsonArray parts = new JsonArray();
        if (wav != null) {
            JsonObject inline = new JsonObject();
            inline.addProperty("mime_type", "audio/wav");
            inline.addProperty("data", Base64.getEncoder().encodeToString(wav));
            JsonObject p = new JsonObject();
            p.add("inline_data", inline);
            parts.add(p);
        }
        parts.add(part("text", prompt.toString()));
        JsonObject content = new JsonObject();
        content.addProperty("role", "user");
        content.add("parts", parts);
        body.add("contents", arr(content));
        JsonObject gc = new JsonObject();
        gc.addProperty("temperature", cfg().getDouble("temperature", 0.9));
        gc.addProperty("maxOutputTokens", 400);
        gc.addProperty("responseMimeType", "application/json");
        gc.add("responseSchema", JsonParser.parseString("{\"type\":\"OBJECT\",\"properties\":{\"heard\":{\"type\":\"STRING\"},\"reply\":{\"type\":\"STRING\"},"
                + "\"order\":{\"type\":\"STRING\",\"enum\":[\"none\",\"follow\",\"stay\",\"guard\",\"calm\",\"attack\"]},\"target\":{\"type\":\"STRING\"},\"command\":{\"type\":\"STRING\"},\"remember\":{\"type\":\"STRING\"}},"
                + "\"required\":[\"heard\",\"reply\",\"order\"]}"));
        body.add("generationConfig", gc);
        long t0 = System.currentTimeMillis();
        Res r = null;
        String used = null;
        for (String m : order(textModel, textAlts)) {
            try { r = thinkCall(k, m, body, gc); }
            catch (java.net.http.HttpTimeoutException ex) { blocked.put(m, System.currentTimeMillis() + 120_000); fail("thinking: " + m + " did not answer in time, trying another model"); r = null; continue; }
            if (r.code() == 200) { used = m; break; }
            if (r.code() == 404) { noteBusy(m, r); if (m.equals(textModel)) { badText = true; textModel = null; } continue; }
            if (busyCode(r.code())) { noteBusy(m, r); fail("thinking: " + m + " is busy (" + errText(r) + "), trying another model"); continue; }
            break;
        }
        if (cfg().getBoolean("log-timing", true)) plugin.getLogger().info("[commander-voice] thought for " + (System.currentTimeMillis() - t0) + " ms" + (used != null ? " (" + used + ")" : ""));
        if (r == null || r.code() != 200) { if (r != null) fail("thinking: " + errText(r)); return null; }
        String out = texts(r.body()).trim();
        if (out.startsWith("```")) out = out.replaceAll("^```(json)?", "").replaceAll("```$", "").trim();
        try { return JsonParser.parseString(out).getAsJsonObject(); }
        catch (Exception ex) { JsonObject o = new JsonObject(); o.addProperty("reply", out.length() > 200 ? "" : out); return o; }
    }

    /** One model, thinking as little as it allows (models differ in how that is asked). */
    private Res thinkCall(String k, String m, JsonObject body, JsonObject gc) throws Exception {
        int timeout = cfg().getInt("think-timeout-seconds", 10);
        while (true) {
            int mode = thinkModes.getOrDefault(m, 0);
            gc.remove("thinkingConfig");
            if (THINK[mode] != null) gc.add("thinkingConfig", JsonParser.parseString(THINK[mode]));
            Res r = call(k, BASE + "models/" + m + ":generateContent", body.toString(), timeout);
            if (r.code() != 400 || THINK[mode] == null) return r; // a 400 with a thinking setting: try the next way to ask
            thinkModes.put(m, mode + 1);
        }
    }

    private String ttsBody(String line) {
        String style = voiceStyle();
        String voice = voiceName();
        JsonObject body = new JsonObject();
        JsonObject c = new JsonObject();
        c.add("parts", arr(part("text", style + " " + line)));
        body.add("contents", arr(c));
        JsonObject gc = new JsonObject();
        JsonArray mods = new JsonArray();
        mods.add("AUDIO");
        gc.add("responseModalities", mods);
        gc.add("speechConfig", JsonParser.parseString(altVoiceForm
                ? "{\"voiceConfig\":{\"voice\":\"" + voice + "\"}}"
                : "{\"voiceConfig\":{\"prebuiltVoiceConfig\":{\"voiceName\":\"" + voice + "\"}}}"));
        body.add("generationConfig", gc);
        return body.toString();
    }

    /** Every audio piece in one answer (or one streamed chunk), as 48 kHz samples. */
    private static List<short[]> audioParts(JsonObject o) {
        List<short[]> out = new ArrayList<>();
        if (!o.has("candidates")) return out;
        for (JsonElement ce : o.getAsJsonArray("candidates")) {
            JsonObject cont = ce.getAsJsonObject().getAsJsonObject("content");
            if (cont == null || !cont.has("parts")) continue;
            for (JsonElement pe : cont.getAsJsonArray("parts")) {
                JsonObject p = pe.getAsJsonObject();
                JsonObject in = p.has("inlineData") ? p.getAsJsonObject("inlineData") : p.has("inline_data") ? p.getAsJsonObject("inline_data") : null;
                if (in == null || !in.has("data")) continue;
                String mime = in.has("mimeType") ? in.get("mimeType").getAsString() : in.has("mime_type") ? in.get("mime_type").getAsString() : "";
                Matcher rm = Pattern.compile("rate=(\\d+)").matcher(mime);
                int rate = rm.find() ? Integer.parseInt(rm.group(1)) : 24000;
                out.add(to48k(Base64.getDecoder().decode(in.get("data").getAsString()), rate));
            }
        }
        return out;
    }

    /** Text -> 48 kHz voice samples, or null (whole clip at once: for saved battle lines). */
    private short[] speech(String k, String line) throws Exception {
        pickModels(k);
        int timeout = cfg().getInt("voice-timeout-seconds", 20);
        for (String m : order(ttsModel, ttsAlts)) {
            for (int attempt = 0; attempt < 2; attempt++) {
                Res r;
                try { r = call(k, BASE + "models/" + m + ":generateContent", ttsBody(line), timeout); }
                catch (java.net.http.HttpTimeoutException ex) { fail("speaking: " + m + " did not answer in time"); break; }
                if (r.code() == 400 && attempt == 0) { altVoiceForm = !altVoiceForm; continue; } // the other way to name the voice
                if (r.code() == 404) { noteBusy(m, r); if (m.equals(ttsModel)) { badTts = true; ttsModel = null; } break; }
                if (busyCode(r.code())) { noteBusy(m, r); fail("speaking: " + m + " is busy (" + errText(r) + ")"); break; }
                if (r.code() != 200) { fail("speaking: " + errText(r)); return null; }
                List<short[]> parts = audioParts(JsonParser.parseString(r.body()).getAsJsonObject());
                if (parts.isEmpty()) { fail("speaking: no audio in the answer"); return null; }
                int n = 0;
                for (short[] s : parts) n += s.length;
                short[] all = new short[n];
                int at = 0;
                for (short[] s : parts) { System.arraycopy(s, 0, all, at, s.length); at += s.length; }
                return all;
            }
        }
        return null;
    }

    /** Voice that plays while Gemini is still making it. */
    private static final class Feed {
        final java.util.concurrent.ConcurrentLinkedQueue<short[]> q = new java.util.concurrent.ConcurrentLinkedQueue<>();
        volatile boolean done;
        volatile long firstAt;
        short[] cur;
        int pos, waited;
    }

    /** Streams the voice into the feed piece by piece. true = some voice came. */
    private boolean speakStream(String k, String line, Feed feed) throws Exception {
        pickModels(k);
        int timeout = cfg().getInt("voice-timeout-seconds", 20);
        for (String m : order(ttsModel, ttsAlts)) {
            for (int attempt = 0; attempt < 2; attempt++) {
                HttpRequest req = HttpRequest.newBuilder(URI.create(BASE + "models/" + m + ":streamGenerateContent?alt=sse"))
                        .timeout(Duration.ofSeconds(timeout)).header("x-goog-api-key", k).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(ttsBody(line))).build();
                HttpResponse<java.util.stream.Stream<String>> resp;
                try { resp = http.send(req, HttpResponse.BodyHandlers.ofLines()); }
                catch (java.net.http.HttpTimeoutException ex) { fail("speaking: " + m + " did not answer in time"); break; }
                int code = resp.statusCode();
                if (code != 200) {
                    Res er;
                    try (var s = resp.body()) { er = new Res(code, String.join("\n", s.toList())); }
                    String err = errText(er);
                    if (code == 400 && attempt == 0) { altVoiceForm = !altVoiceForm; continue; }
                    if (code == 404) { noteBusy(m, er); if (m.equals(ttsModel)) { badTts = true; ttsModel = null; } break; }
                    fail("speaking: " + m + " " + err);
                    if (busyCode(code)) { noteBusy(m, er); break; }
                    return false;
                }
                boolean got = false;
                try (var s = resp.body()) {
                    var it = s.iterator();
                    while (it.hasNext()) {
                        String l = it.next();
                        if (!l.startsWith("data:")) continue;
                        try {
                            for (short[] a : audioParts(JsonParser.parseString(l.substring(5).trim()).getAsJsonObject())) {
                                if (!got) feed.firstAt = System.currentTimeMillis();
                                feed.q.add(a);
                                got = true;
                            }
                        } catch (Exception ignored) { }
                    }
                }
                if (got) return true;
                break; // this model gave no audio in a stream: try the next
            }
        }
        return false;
    }
    private static JsonObject part(String k, String v) { JsonObject o = new JsonObject(); o.addProperty(k, v); return o; }
    private static JsonArray arr(JsonElement e) { JsonArray a = new JsonArray(); a.add(e); return a; }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private static String texts(String body) {
        StringBuilder sb = new StringBuilder();
        JsonObject o = JsonParser.parseString(body).getAsJsonObject();
        if (!o.has("candidates")) return "";
        JsonObject c = o.getAsJsonArray("candidates").get(0).getAsJsonObject().getAsJsonObject("content");
        if (c == null || !c.has("parts")) return "";
        for (JsonElement p : c.getAsJsonArray("parts")) {
            JsonObject po = p.getAsJsonObject();
            if (po.has("thought") && po.get("thought").getAsBoolean()) continue;
            if (po.has("text")) sb.append(po.get("text").getAsString());
        }
        return sb.toString();
    }

    // ================================================================ audio helpers

    /** 16-bit little-endian PCM at any rate -> 48 kHz samples (linear). */
    private static short[] to48k(byte[] le, int rate) {
        int n = le.length / 2;
        short[] in = new short[n];
        for (int i = 0; i < n; i++) in[i] = (short) ((le[2 * i] & 0xFF) | (le[2 * i + 1] << 8));
        if (rate == 48000) return in;
        int m = (int) ((long) n * 48000 / rate);
        short[] out = new short[m];
        for (int i = 0; i < m; i++) {
            double src = (double) i * rate / 48000;
            int a = (int) src;
            double f = src - a;
            int b = Math.min(n - 1, a + 1);
            out[i] = (short) Math.round(in[Math.min(a, n - 1)] * (1 - f) + in[b] * f);
        }
        return out;
    }

    /** 48 kHz voice -> a small 16 kHz WAV file for Gemini. */
    private static byte[] wav16k(short[] pcm48) {
        int n = pcm48.length / 3;
        ByteArrayOutputStream b = new ByteArrayOutputStream(44 + n * 2);
        int data = n * 2;
        writeStr(b, "RIFF"); writeInt(b, 36 + data); writeStr(b, "WAVE"); writeStr(b, "fmt ");
        writeInt(b, 16); writeShort(b, 1); writeShort(b, 1); writeInt(b, 16000); writeInt(b, 32000); writeShort(b, 2); writeShort(b, 16);
        writeStr(b, "data"); writeInt(b, data);
        for (int i = 0; i < n; i++) writeShort(b, (pcm48[3 * i] + pcm48[3 * i + 1] + pcm48[3 * i + 2]) / 3);
        return b.toByteArray();
    }

    private static void writeStr(ByteArrayOutputStream b, String s) { b.writeBytes(s.getBytes(StandardCharsets.US_ASCII)); }
    private static void writeInt(ByteArrayOutputStream b, int v) { b.write(v); b.write(v >> 8); b.write(v >> 16); b.write(v >> 24); }
    private static void writeShort(ByteArrayOutputStream b, int v) { b.write(v); b.write(v >> 8); }

    private File cacheFile(String line) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1").digest((voiceName() + "|" + (VOICE.get() != null ? voiceStyle() : cfg().getString("voice-style", "")) + "|" + line).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 10; i++) sb.append(String.format("%02x", h[i]));
            return new File(cacheDir, sb + ".pcm");
        } catch (Exception e) { return new File(cacheDir, Integer.toHexString(line.hashCode()) + ".pcm"); }
    }

    private static void writePcm(File f, short[] pcm) {
        try (DataOutputStream o = new DataOutputStream(new java.io.BufferedOutputStream(new FileOutputStream(f)))) {
            o.writeInt(pcm.length);
            for (short s : pcm) o.writeShort(s);
        } catch (Exception ignored) { }
    }

    private static short[] readPcm(File f) {
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(new FileInputStream(f)))) {
            short[] s = new short[in.readInt()];
            for (int i = 0; i < s.length; i++) s[i] = in.readShort();
            return s;
        } catch (Exception e) { return null; }
    }

    // ================================================================ /commandervoice

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        String sub = a.length == 0 ? "status" : a[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "test" -> {
                NullRod.Pair c = s instanceof Player pl ? nearest(pl, 64) : null;
                if (c == null) { List<NullRod.Pair> all = commanders(); c = all.isEmpty() ? null : all.get(0); }
                if (c == null) { s.sendMessage("§cThe Supreme Commander is not here. Summon him first (/nullrod supreme)."); return true; }
                eventCd.remove(c.body.getUniqueId() + ":test");
                event(c, "test");
                s.sendMessage("§5The Supreme Commander is testing his voice" + (key() == null ? " §c(no Gemini key yet: chat only)" : "") + "§5.");
            }
            case "personality", "voice" -> {
                if (!(s instanceof Player pl)) { s.sendMessage("§cPlayers only."); return true; }
                ConfigurationSection all = cfg().getConfigurationSection("personalities");
                List<String> names = all == null ? List.of() : new ArrayList<>(all.getKeys(false));
                if (a.length < 2 || !names.contains(a[1].toLowerCase(Locale.ROOT))) { s.sendMessage("§5Personalities: §f" + String.join(", ", names) + " §7(now: " + personality(pl.getUniqueId()) + ")"); return true; }
                cfg().set("personality-of." + pl.getUniqueId(), a[1].toLowerCase(Locale.ROOT));
                plugin.saveConfig();
                s.sendMessage("§5Your Supreme Commander is now §f" + a[1].toLowerCase(Locale.ROOT) + "§5.");
            }
            case "memory" -> {
                if (!(s instanceof Player pl)) { s.sendMessage("§cPlayers only."); return true; }
                List<String> n = notes(pl.getUniqueId());
                s.sendMessage("§5He remembers (" + n.size() + "): §f" + (n.isEmpty() ? "nothing yet" : String.join(" §8|§f ", n)));
            }
            case "forget" -> {
                if (!(s instanceof Player pl)) { s.sendMessage("§cPlayers only."); return true; }
                s.sendMessage("§5He forgot " + forget(pl.getUniqueId()) + " things.");
            }
            case "models" -> {
                textModel = null; ttsModel = null; thinkModes.clear(); blocked.clear(); listed = false; badText = false; badTts = false; groqList = null;
                s.sendMessage("§5It will look for the best Gemini models again on the next line.");
            }
            default -> {
                s.sendMessage("§5Talking Supreme Commander: " + (on() ? "§aon" : "§coff (commander-voice.enabled)"));
                s.sendMessage("§7Groq key (hearing + thinking): " + (groqKey() != null ? "§afound" : "§cmissing §7- plugins/OrbitalWolves/groq-key.txt (Gemini does it instead)"));
                s.sendMessage("§7Gemini key (his voice): " + (key() != null ? "§afound" : "§cmissing §7- plugins/OrbitalWolves/gemini-key.txt (chat only)"));
                if (lastBrain != null) s.sendMessage("§7Last answer by: §f" + lastBrain);
                s.sendMessage("§7Voice chat: " + (api != null ? "§aconnected" : "§cnot connected (chat only)") + " §7· listening to §f" + listening.size() + "§7 player(s)");
                s.sendMessage("§7Models: §f" + (textModel == null ? "auto" : textModel) + "§7 / §f" + (ttsModel == null ? "auto" : ttsModel));
                if (lastError != null) s.sendMessage("§7Last problem: §c" + lastError);
                s.sendMessage("§7/commandervoice test §8- §7say a test line · §7/commandervoice models §8- §7pick models again");
                s.sendMessage("§7/commandervoice personality <name> §8- §7his voice + manner · §7/commandervoice memory §8|§7 forget");
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        if (a.length == 2 && (a[0].equalsIgnoreCase("personality") || a[0].equalsIgnoreCase("voice"))) { ConfigurationSection all = cfg().getConfigurationSection("personalities"); return all == null ? List.of() : new ArrayList<>(all.getKeys(false)); }
        return a.length == 1 ? List.of("status", "test", "models", "personality", "memory", "forget") : List.of();
    }

    @Override
    public void shutdown() {
        for (Mouth m : mouths.values()) if (m.player != null) try { m.player.stopPlaying(); } catch (Throwable ignored) { }
        mouths.clear();
        listening.clear();
    }
}
