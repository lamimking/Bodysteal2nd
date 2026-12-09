package com.bodysteal.skin;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Hides lost limbs by painting them the secret colour (255,0,254) on the player's skin.
 * The BodyStealHide resource pack makes the game skip those pixels.
 * A limb that was stolen is copied from the owner's skin onto the holder's skin.
 */
public class BodyStealSkinPlugin extends JavaPlugin implements Listener {

    static final int HIDDEN = 0xFFFF00FE;
    /** slot -> {baseX, baseY, overlayX, overlayY, width, height}. Limbs 16x16, body 24x16, head 32x16. */
    static final Map<String, int[]> RECT = Map.of(
            "RIGHT_ARM", new int[]{40, 16, 40, 32, 16, 16},
            "LEFT_ARM", new int[]{32, 48, 48, 48, 16, 16},
            "RIGHT_LEG", new int[]{0, 16, 0, 32, 16, 16},
            "LEFT_LEG", new int[]{16, 48, 0, 48, 16, 16},
            "TORSO", new int[]{16, 16, 16, 32, 24, 16},
            "HEAD", new int[]{0, 0, 32, 0, 32, 16});

    private Plugin bodySteal;
    private Method lostM, heldM, cagedM;
    private final HttpClient http = HttpClient.newHttpClient();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    private final Map<UUID, String> applied = new ConcurrentHashMap<>();   // last signature shown
    private final Set<UUID> pending = ConcurrentHashMap.newKeySet();
    private final Map<UUID, String[]> shown = new ConcurrentHashMap<>();   // texture {value, sig} we last applied
    private final Map<UUID, Long> lastFix = new ConcurrentHashMap<>();
    private final Map<String, BufferedImage> imageCache = new ConcurrentHashMap<>();
    private final Set<UUID> warnedNoSkin = new HashSet<>();
    private final Map<UUID, Long> joinedAt = new ConcurrentHashMap<>();
    static final String DEFAULT_URL = "default:steve";
    private volatile boolean defaultBusy = false;
    private volatile long defaultRetryAt = 0L;

    private File dataFile;
    private YamlConfiguration data;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        bodySteal = Bukkit.getPluginManager().getPlugin("BodySteal");
        try {
            lostM = bodySteal.getClass().getMethod("getLostParts", UUID.class);
            heldM = bodySteal.getClass().getMethod("getHeldParts", UUID.class);
            cagedM = bodySteal.getClass().getMethod("isCaged", UUID.class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            getLogger().severe("BodySteal has no getLostParts/getHeldParts/isCaged. Build the newest BodySteal.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        if (getConfig().getString("mineskin-key", "").isBlank()) {
            getLogger().warning("mineskin-key is empty in config.yml. Skins cannot be uploaded until you add a key.");
        }
        dataFile = new File(getDataFolder(), "skins.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);
        Bukkit.getPluginManager().registerEvents(this, this);
        long every = Math.max(5L, getConfig().getLong("check-interval", 20L));
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 60L, every);
    }

    @Override
    public void onDisable() {
        worker.shutdownNow();
    }

    // ------------------------------------------------------------ events

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        applied.remove(p.getUniqueId());
        shown.remove(p.getUniqueId());
        joinedAt.put(p.getUniqueId(), System.currentTimeMillis());
        data.set("originals." + p.getUniqueId(), null);        // re-read the skin they joined with
        String url = getConfig().getString("resource-pack.url", "");
        if (!url.isBlank()) {
            Bukkit.getScheduler().runTaskLater(this, () -> sendPack(p, url), 20L);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        applied.remove(e.getPlayer().getUniqueId());
        pending.remove(e.getPlayer().getUniqueId());
        shown.remove(e.getPlayer().getUniqueId());
        lastFix.remove(e.getPlayer().getUniqueId());
        joinedAt.remove(e.getPlayer().getUniqueId());
    }

    private void sendPack(Player p, String url) {
        try {
            String sha = getConfig().getString("resource-pack.sha1", "");
            byte[] hash = sha.isBlank() ? null : hex(sha);
            boolean force = getConfig().getBoolean("resource-pack.force", true);
            if (hash == null) p.setResourcePack(url);
            else p.setResourcePack(url, hash, force);
        } catch (RuntimeException ex) {
            getLogger().warning("Could not send resource pack: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------ BodySteal state

    @SuppressWarnings("unchecked")
    private Set<String> lost(UUID id) {
        try { return (Set<String>) lostM.invoke(bodySteal, id); } catch (ReflectiveOperationException e) { return Set.of(); }
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> held(UUID id) {
        try { return (Map<String, String>) heldM.invoke(bodySteal, id); } catch (ReflectiveOperationException e) { return Map.of(); }
    }

    private boolean caged(UUID id) {
        try { return (Boolean) cagedM.invoke(bodySteal, id); } catch (ReflectiveOperationException e) { return false; }
    }

    // ------------------------------------------------------------ main loop (main thread)

    private void tick() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            try { check(p); } catch (Exception e) { getLogger().warning("Skin check failed for " + p.getName() + ": " + e); }
        }
    }

    private void check(Player p) {
        UUID id = p.getUniqueId();
        if (pending.contains(id)) return;

        // remember the skin the player came with (before we ever change it)
        if (!data.contains("originals." + id)) {
            if (!recordOriginal(p)) return;
        }

        Set<String> lost = lost(id);
        Map<String, String> held = held(id);
        boolean caged = caged(id);
        boolean allGone = caged || lost.size() >= 6;
        String sig = allGone ? "ALL" : (lost + "|" + held);
        boolean clean = !allGone && lost.isEmpty() && held.isEmpty();
        if (sig.equals(applied.get(id))) {
            if (skinChangedByOther(p)) { adoptNewSkin(p); return; }   // player picked a new skin (/skin set ...)
            if (!clean) enforce(p);     // another plugin (SkinsRestorer) may have put the old skin back
            return;
        }
        if (clean) {
            applyProperty(p, data.getString("originals." + id + ".value"), data.getString("originals." + id + ".sig"));
            applied.put(id, sig);
            return;
        }

        String key = sha1(data.getString("originals." + id + ".url") + "#" + sig + "#" + ownerKey(held));
        String cv = data.getString("cache." + key + ".value");
        if (cv != null) {
            applyProperty(p, cv, data.getString("cache." + key + ".sig"));
            applied.put(id, sig);
            return;
        }

        pending.add(id);
        final Set<String> lostCopy = Set.copyOf(lost);
        final Map<String, String> heldCopy = Map.copyOf(held);
        worker.execute(() -> {
            try {
                BufferedImage img = buildSkin(id, lostCopy, heldCopy, allGone);
                boolean slim = data.getBoolean("originals." + id + ".slim");
                String[] vs = uploadToMineSkin(img, slim);
                Bukkit.getScheduler().runTask(this, () -> {
                    data.set("cache." + key + ".value", vs[0]);
                    data.set("cache." + key + ".sig", vs[1]);
                    saveData();
                    Player now = Bukkit.getPlayer(id);
                    if (now != null) applyProperty(now, vs[0], vs[1]);
                    applied.put(id, sig);
                    pending.remove(id);
                });
            } catch (Exception ex) {
                getLogger().warning("Could not make skin for " + id + ": " + ex.getMessage());
                Bukkit.getScheduler().runTaskLater(this, () -> pending.remove(id), 200L);   // retry in 10 s
            }
        });
    }

    private String ownerKey(Map<String, String> held) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : held.entrySet()) {
            String[] sp = e.getValue().split(":");
            sb.append(e.getKey()).append('=').append(sp[1]).append('@')
                    .append(data.getString("originals." + sp[0] + ".url", "?")).append(';');
        }
        return sb.toString();
    }

    private boolean recordOriginal(Player p) {
        PlayerProfile prof = p.getPlayerProfile();
        ProfileProperty tex = null;
        for (ProfileProperty pp : prof.getProperties()) if (pp.getName().equals("textures")) tex = pp;
        URL skin = prof.getTextures().getSkin();
        if (tex == null || skin == null) {
            return recordDefault(p);
        }
        String base = "originals." + p.getUniqueId();
        data.set(base + ".url", skin.toString());
        data.set(base + ".slim", prof.getTextures().getSkinModel().name().equals("SLIM"));
        data.set(base + ".value", tex.getValue());
        data.set(base + ".sig", tex.getSignature());
        saveData();
        return true;
    }

    /** Player has no premium/SkinsRestorer skin: give them the default Steve skin instead. */
    private boolean recordDefault(Player p) {
        UUID id = p.getUniqueId();
        if (!getConfig().getBoolean("default-skin.enabled", true)) {
            if (warnedNoSkin.add(id)) {
                getLogger().warning(p.getName() + " has no custom skin. Give them one first (SkinsRestorer: /skin set <name>).");
            }
            return false;
        }
        long wait = getConfig().getLong("default-skin.wait-seconds", 5L) * 1000L;   // let SkinsRestorer finish first
        Long j = joinedAt.get(id);
        if (j != null && System.currentTimeMillis() - j < wait) return false;

        String dv = data.getString("default.value");
        if (dv == null) {
            startDefaultUpload();
            return false;
        }
        String base = "originals." + id;
        data.set(base + ".url", DEFAULT_URL);
        data.set(base + ".slim", false);
        data.set(base + ".value", dv);
        data.set(base + ".sig", data.getString("default.sig"));
        saveData();
        getLogger().info(p.getName() + " has no skin, giving them the default Steve skin.");
        return true;
    }

    /** Uploads the Steve skin to MineSkin once; the result is saved in skins.yml and reused. */
    private void startDefaultUpload() {
        if (defaultBusy || System.currentTimeMillis() < defaultRetryAt) return;
        defaultBusy = true;
        worker.execute(() -> {
            try {
                String[] vs = uploadToMineSkin(loadDefaultImage(), false);
                Bukkit.getScheduler().runTask(this, () -> {
                    data.set("default.value", vs[0]);
                    data.set("default.sig", vs[1]);
                    saveData();
                    defaultBusy = false;
                });
            } catch (Exception ex) {
                getLogger().warning("Could not make the default Steve skin: " + ex.getMessage());
                defaultRetryAt = System.currentTimeMillis() + 10000L;
                defaultBusy = false;
            }
        });
    }

    /** plugins/BodyStealSkin/default-skin.png if it exists, otherwise the Steve skin inside the jar. */
    private BufferedImage loadDefaultImage() throws IOException {
        File f = new File(getDataFolder(), "default-skin.png");
        BufferedImage raw;
        if (f.isFile()) {
            raw = ImageIO.read(f);
        } else {
            try (java.io.InputStream in = getResource("steve.png")) {
                if (in == null) throw new IOException("steve.png is missing from the jar");
                raw = ImageIO.read(in);
            }
        }
        return normalize(raw);
    }

    /** True when the player's skin is neither ours nor their remembered original: they chose a new one. */
    private boolean skinChangedByOther(Player p) {
        UUID id = p.getUniqueId();
        String[] want = shown.get(id);
        if (want == null) return false;
        String cur = null;
        for (ProfileProperty pp : p.getPlayerProfile().getProperties()) {
            if (pp.getName().equals("textures")) cur = pp.getValue();
        }
        if (cur == null || cur.equals(want[0])) return false;
        String curUrl = skinUrlOf(cur);
        if (curUrl == null) return false;
        if (curUrl.equals(skinUrlOf(want[0]))) return false;                         // same picture, just re-encoded
        String base = "originals." + id;
        if (curUrl.equals(data.getString(base + ".url"))) return false;               // the old skin was put back: enforce() handles it
        if (cur.equals(data.getString(base + ".value"))) return false;
        return true;
    }

    private void adoptNewSkin(Player p) {
        UUID id = p.getUniqueId();
        getLogger().info(p.getName() + " chose a new skin. Using it as their original skin.");
        data.set("originals." + id, null);      // recordOriginal() reads the new skin on the next check
        shown.remove(id);
        applied.remove(id);
        lastFix.remove(id);
        joinedAt.remove(id);
    }

    private static String skinUrlOf(String value) {
        try {
            String json = new String(java.util.Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            return root.getAsJsonObject("textures").getAsJsonObject("SKIN").get("url").getAsString();
        } catch (Exception e) {
            return null;
        }
    }

    /** If something else replaced our edited skin, put it back (at most once every 5 seconds). */
    private void enforce(Player p) {
        String[] want = shown.get(p.getUniqueId());
        if (want == null) return;
        String cur = null;
        for (ProfileProperty pp : p.getPlayerProfile().getProperties()) {
            if (pp.getName().equals("textures")) cur = pp.getValue();
        }
        if (want[0].equals(cur)) return;
        long now = System.currentTimeMillis();
        Long last = lastFix.get(p.getUniqueId());
        if (last != null && now - last < 5000L) return;
        lastFix.put(p.getUniqueId(), now);
        getLogger().info("Another plugin changed " + p.getName() + "'s skin. Putting the BodySteal skin back.");
        applyProperty(p, want[0], want[1]);
    }

    private void applyProperty(Player p, String value, String sig) {
        if (value == null) return;
        shown.put(p.getUniqueId(), new String[]{value, sig});
        PlayerProfile prof = p.getPlayerProfile();
        prof.setProperty(new ProfileProperty("textures", value, sig));
        p.setPlayerProfile(prof);
    }

    // ------------------------------------------------------------ skin drawing (worker thread)

    private BufferedImage loadSkin(UUID owner) throws IOException {
        String url = data.getString("originals." + owner + ".url");
        if (url == null) return null;
        BufferedImage img = imageCache.get(url);
        if (img == null) {
            img = DEFAULT_URL.equals(url) ? loadDefaultImage() : normalize(ImageIO.read(new URL(url)));
            imageCache.put(url, img);
        }
        return img;
    }

    /** Always a 64x64 ARGB image. Old 64x32 skins get their left limbs copied from the right ones. */
    private static BufferedImage normalize(BufferedImage raw) {
        BufferedImage out = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < Math.min(32, raw.getHeight()); y++)
            for (int x = 0; x < Math.min(64, raw.getWidth()); x++) out.setRGB(x, y, raw.getRGB(x, y));
        if (raw.getHeight() >= 64) {
            for (int y = 32; y < 64; y++) for (int x = 0; x < 64; x++) out.setRGB(x, y, raw.getRGB(x, y));
        } else {
            copy(out, RECT.get("RIGHT_LEG"), out, RECT.get("LEFT_LEG"));
            copy(out, RECT.get("RIGHT_ARM"), out, RECT.get("LEFT_ARM"));
        }
        return out;
    }

    private static void copy(BufferedImage src, int[] from, BufferedImage dst, int[] to) {
        int w = Math.min(from[4], to[4]), h = Math.min(from[5], to[5]);
        for (int i = 0; i < 2; i++) {                 // 0 = base layer, 1 = overlay layer
            int sx = from[i * 2], sy = from[i * 2 + 1], dx = to[i * 2], dy = to[i * 2 + 1];
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) dst.setRGB(dx + x, dy + y, src.getRGB(sx + x, sy + y));
        }
    }

    private BufferedImage buildSkin(UUID id, Set<String> lost, Map<String, String> held, boolean allGone) throws IOException {
        BufferedImage mine = loadSkin(id);
        BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        if (allGone) {
            for (int y = 0; y < 64; y++) for (int x = 0; x < 64; x++) img.setRGB(x, y, HIDDEN);
            return img;
        }
        for (int y = 0; y < 64; y++) for (int x = 0; x < 64; x++) img.setRGB(x, y, mine.getRGB(x, y));

        for (String slot : lost) {
            int[] r = RECT.get(slot);
            if (r == null) continue;
            fill(img, r, r[0], r[1], HIDDEN);
            fill(img, r, r[2], r[3], 0x00000000);     // overlay layer (sleeve/jacket/hat): plain transparent
        }
        for (Map.Entry<String, String> e : held.entrySet()) {
            int[] dest = RECT.get(e.getKey());
            String[] sp = e.getValue().split(":");
            int[] srcRect = RECT.get(sp[1]);
            if (dest == null || srcRect == null) continue;
            BufferedImage owner = loadSkin(UUID.fromString(sp[0]));
            if (owner == null) { fill(img, dest, dest[0], dest[1], HIDDEN); fill(img, dest, dest[2], dest[3], 0); continue; }
            copy(owner, srcRect, img, dest);
        }
        return img;
    }

    private static void fill(BufferedImage img, int[] r, int x0, int y0, int argb) {
        for (int y = 0; y < r[5]; y++) for (int x = 0; x < r[4]; x++) img.setRGB(x0 + x, y0 + y, argb);
    }

    // ------------------------------------------------------------ MineSkin v2

    private String[] uploadToMineSkin(BufferedImage img, boolean slim) throws Exception {
        String key = getConfig().getString("mineskin-key", "");
        if (key.isBlank()) throw new IOException("mineskin-key is empty in config.yml");

        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(img, "png", png);

        String boundary = "----BodySteal" + System.nanoTime();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        part(body, boundary, "variant", slim ? "slim" : "classic");
        part(body, boundary, "visibility", "unlisted");
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"skin.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(png.toByteArray());
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.mineskin.org/v2/generate"))
                .header("Authorization", "Bearer " + key)
                .header("User-Agent", "BodyStealSkin/1.0")
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        JsonObject root = JsonParser.parseString(res.body()).getAsJsonObject();

        String[] vs = findTexture(root);
        if (vs != null) return vs;

        // queued job: poll it
        String jobId = root.has("job") && root.getAsJsonObject("job").has("id")
                ? root.getAsJsonObject("job").get("id").getAsString() : null;
        if (jobId == null) throw new IOException("MineSkin said (" + res.statusCode() + "): " + shorten(res.body()));
        for (int i = 0; i < 30; i++) {
            Thread.sleep(2000);
            HttpRequest poll = HttpRequest.newBuilder(URI.create("https://api.mineskin.org/v2/queue/" + jobId))
                    .header("Authorization", "Bearer " + key)
                    .header("User-Agent", "BodyStealSkin/1.0").GET().build();
            HttpResponse<String> pr = http.send(poll, HttpResponse.BodyHandlers.ofString());
            vs = findTexture(JsonParser.parseString(pr.body()).getAsJsonObject());
            if (vs != null) return vs;
        }
        throw new IOException("MineSkin job timed out");
    }

    private static void part(ByteArrayOutputStream o, String b, String name, String val) throws IOException {
        o.write(("--" + b + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + val + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    /** Finds the object that holds both "value" and "signature" anywhere in the answer. */
    private static String[] findTexture(JsonElement e) {
        if (e == null) return null;
        if (e.isJsonObject()) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("value") && o.has("signature") && o.get("value").isJsonPrimitive())
                return new String[]{o.get("value").getAsString(), o.get("signature").getAsString()};
            for (Map.Entry<String, JsonElement> en : o.entrySet()) {
                String[] r = findTexture(en.getValue());
                if (r != null) return r;
            }
        } else if (e.isJsonArray()) {
            JsonArray a = e.getAsJsonArray();
            for (JsonElement x : a) { String[] r = findTexture(x); if (r != null) return r; }
        }
        return null;
    }

    // ------------------------------------------------------------ helpers

    private void saveData() {
        try { data.save(dataFile); } catch (IOException e) { getLogger().warning("Could not save skins.yml: " + e.getMessage()); }
    }

    private static String shorten(String s) { return s.length() > 300 ? s.substring(0, 300) : s; }

    private static String sha1(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
}
