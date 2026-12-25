package com.grandland.ask;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Parrot;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class GrandLandAskPlugin extends JavaPlugin implements Listener, TabCompleter {

    private static final Pattern BOLD_PATTERN = Pattern.compile("\\*\\*(.+?)\\*\\*");
    private static final Pattern CODE_PATTERN = Pattern.compile("`([^`]+)`");

    private NamespacedKey helperParrotKey;
    private HttpClient httpClient;

    // Config
    private String bridgeUrl;
    private String bridgeSecret;
    private double spawnDistance;
    private double maxDistance;
    private long idleTimeoutMs;
    private int requestTimeoutSec;
    private String parrotName;
    private boolean requireDiscordLink;

    // Active personal parrot sessions: player UUID -> session
    private final Map<UUID, ParrotSession> sessions = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        this.helperParrotKey = new NamespacedKey(this, "helper_parrot");
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("ask") != null) {
            getCommand("ask").setExecutor(this);
            getCommand("ask").setTabCompleter(this);
        }

        // Track player gaze and check distance/timeout every 4 ticks (0.2s)
        Bukkit.getScheduler().runTaskTimer(this, this::tickParrots, 4L, 4L);

        getLogger().info("GrandLandAsk v" + getDescription().getVersion() + " enabled.");
    }

    @Override
    public void onDisable() {
        for (ParrotSession session : sessions.values()) {
            if (session.parrot != null && !session.parrot.isDead()) {
                session.parrot.remove();
            }
        }
        sessions.clear();
    }

    private void loadSettings() {
        reloadConfig();
        this.bridgeUrl = getConfig().getString("bridge-url", "http://127.0.0.1:25568/ask").trim();
        this.bridgeSecret = getConfig().getString("bridge-secret", "").trim();
        this.spawnDistance = Math.max(1.5, Math.min(6.0, getConfig().getDouble("spawn-distance", 3.5)));
        this.maxDistance = Math.max(5.0, Math.min(32.0, getConfig().getDouble("max-distance", 12.0)));
        this.idleTimeoutMs = Math.max(10L, getConfig().getLong("idle-timeout-seconds", 60L)) * 1000L;
        this.requestTimeoutSec = Math.max(5, Math.min(60, getConfig().getInt("request-timeout-seconds", 25)));
        this.parrotName = color(getConfig().getString("parrot-name", "&6&lGrand Land Helper"));
        this.requireDiscordLink = getConfig().getBoolean("require-discord-link", true);
    }

    // -------------------- Commands --------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("grandlandask.admin")) {
                sender.sendMessage(color("&cNo permission."));
                return true;
            }
            loadSettings();
            sender.sendMessage(color("&8[&6Grand Land Helper&8] &aReloaded config."));
            return true;
        }

        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can use /ask.");
            return true;
        }

        if (!player.hasPermission("grandlandask.use") && !player.hasPermission("grandlandask.admin")) {
            player.sendMessage(color("&cYou don't have permission to use /ask."));
            return true;
        }

        if (args.length == 0) {
            player.sendMessage(color("&8[&6Grand Land Helper&8] &7Usage: &e/ask <your question> &7(or &e/ask dismiss&7)"));
            return true;
        }

        if (args.length == 1 && (args[0].equalsIgnoreCase("dismiss") || args[0].equalsIgnoreCase("bye"))) {
            ParrotSession existing = sessions.remove(player.getUniqueId());
            if (existing != null) {
                despawnParrot(player, existing, true);
                player.sendMessage(color("&8[&6Grand Land Helper&8] &7See you around! &8*poof*"));
            } else {
                player.sendMessage(color("&8[&6Grand Land Helper&8] &7No helper parrot is currently summoned."));
            }
            return true;
        }

        if (bridgeSecret.isEmpty()) {
            player.sendMessage(color("&8[&6Grand Land Helper&8] &cHelper bridge is not configured yet. Try &e/info &cin-game!"));
            return true;
        }

        if (requireDiscordLink && !player.hasPermission("grandlandask.admin") && !isDiscordLinked(player.getUniqueId())) {
            player.sendMessage(color("&8[&6Grand Land Helper&8] &eYou must link your Discord account to use &6/ask&e!"));
            player.sendMessage(color("&7Run &e/discord link &7(or click &a[Link Discord] &7in &e/info&7) and post the 4-digit code in &b#link-mc-account&7."));
            return true;
        }

        String question = String.join(" ", args).trim();
        if (question.length() > 500) {
            question = question.substring(0, 500);
        }

        ParrotSession session = sessions.get(player.getUniqueId());
        if (session != null && session.thinking) {
            player.sendMessage(color("&8[&6Grand Land Helper&8] &7Hold on, I'm still thinking about your last question!"));
            return true;
        }

        if (session == null || session.parrot == null || !session.parrot.isValid()
                || !session.parrot.getWorld().equals(player.getWorld())) {
            if (session != null) {
                despawnParrot(player, session, false);
            }
            session = spawnParrotFor(player);
            if (session == null) {
                player.sendMessage(color("&8[&6Grand Land Helper&8] &cCouldn't summon your helper parrot here."));
                return true;
            }
            sessions.put(player.getUniqueId(), session);
        }

        session.thinking = true;
        session.despawnAt = System.currentTimeMillis() + idleTimeoutMs;
        lookAtPlayer(session.parrot, player);

        player.sendMessage(color("&8[&6Grand Land Helper&8] &7&o*tilts head and thinks...*"));
        queryBridgeAsync(player, session, question);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> opts = new ArrayList<>(Arrays.asList("dismiss"));
            if (sender.hasPermission("grandlandask.admin")) {
                opts.add("reload");
            }
            String prefix = args[0].toLowerCase(Locale.ROOT);
            opts.removeIf(s -> !s.startsWith(prefix));
            return opts;
        }
        return Collections.emptyList();
    }

    // -------------------- Parrot Lifecycle --------------------

    private ParrotSession spawnParrotFor(Player player) {
        Location spawnLoc = findSafeSpawnLocation(player);
        World world = spawnLoc.getWorld();
        if (world == null) return null;

        Parrot parrot = world.spawn(spawnLoc, Parrot.class, p -> {
            p.setCustomName(parrotName);
            p.setCustomNameVisible(true);
            p.setAI(false);
            p.setGravity(false);
            p.setInvulnerable(true);
            p.setSilent(true);
            p.setPersistent(false);
            p.setCollidable(false);
            p.setVariant(Parrot.Variant.BLUE);
            p.getPersistentDataContainer().set(helperParrotKey, PersistentDataType.STRING, player.getUniqueId().toString());
        });

        // Hide from all other online players so ONLY the asker sees their parrot
        for (Player other : Bukkit.getOnlinePlayers()) {
            if (!other.getUniqueId().equals(player.getUniqueId())) {
                other.hideEntity(this, parrot);
            }
        }

        lookAtPlayer(parrot, player);
        spawnSmokePuff(player, parrot.getLocation().add(0, 0.3, 0), 12);
        player.playSound(parrot.getLocation(), Sound.ENTITY_PARROT_AMBIENT, 0.9f, 1.15f);

        return new ParrotSession(player.getUniqueId(), parrot, System.currentTimeMillis() + idleTimeoutMs);
    }

    private Location findSafeSpawnLocation(Player player) {
        Location eye = player.getEyeLocation();
        Vector dir = eye.getDirection().setY(0);
        if (dir.lengthSquared() < 0.001) {
            dir = new Vector(0, 0, 1);
        } else {
            dir.normalize();
        }

        Location best = eye.clone().add(dir.clone().multiply(1.5));
        for (double d = 1.0; d <= spawnDistance; d += 0.5) {
            Location probe = eye.clone().add(dir.clone().multiply(d));
            if (probe.getBlock().isPassable() && probe.clone().add(0, 1, 0).getBlock().isPassable()) {
                best = probe;
            } else {
                break;
            }
        }
        // Hover slightly below eye level so the nameplate sits right in view
        best.setY(best.getY() - 0.15);
        return best;
    }

    private void tickParrots() {
        long now = System.currentTimeMillis();
        double maxDistSq = maxDistance * maxDistance;

        Iterator<Map.Entry<UUID, ParrotSession>> it = sessions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, ParrotSession> entry = it.next();
            ParrotSession session = entry.getValue();
            Player player = Bukkit.getPlayer(entry.getKey());

            if (player == null || !player.isOnline()) {
                if (session.parrot != null && !session.parrot.isDead()) {
                    session.parrot.remove();
                }
                it.remove();
                continue;
            }

            if (session.parrot == null || !session.parrot.isValid()) {
                it.remove();
                continue;
            }

            boolean sameWorld = player.getWorld().equals(session.parrot.getWorld());
            boolean tooFar = !sameWorld || player.getLocation().distanceSquared(session.parrot.getLocation()) > maxDistSq;
            boolean timedOut = !session.thinking && now >= session.despawnAt;

            if (tooFar || timedOut) {
                it.remove();
                despawnParrot(player, session, sameWorld);
                continue;
            }

            lookAtPlayer(session.parrot, player);
        }
    }

    private void lookAtPlayer(Parrot parrot, Player player) {
        Location from = parrot.getLocation();
        Location to = player.getEyeLocation();
        Vector diff = to.toVector().subtract(from.toVector());
        if (diff.lengthSquared() < 0.0001) return;

        Location turned = from.clone();
        turned.setDirection(diff);
        parrot.teleport(turned);
    }

    private void despawnParrot(Player player, ParrotSession session, boolean playFx) {
        if (session.parrot == null) return;
        Location loc = session.parrot.getLocation().add(0, 0.3, 0);
        if (!session.parrot.isDead()) {
            session.parrot.remove();
        }
        if (playFx && player != null && player.isOnline() && player.getWorld().equals(loc.getWorld())) {
            spawnSmokePuff(player, loc, 20);
            player.playSound(loc, Sound.ENTITY_PARROT_FLY, 0.8f, 1.2f);
        }
    }

    private void spawnSmokePuff(Player player, Location loc, int count) {
        Particle smoke = resolveParticle("POOF", "EXPLOSION_NORMAL", "CLOUD");
        if (smoke != null) {
            player.spawnParticle(smoke, loc, count, 0.25, 0.25, 0.25, 0.04);
        }
    }

    // -------------------- Events --------------------

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player joined = event.getPlayer();
        for (ParrotSession session : sessions.values()) {
            if (session.parrot != null && session.parrot.isValid()
                    && !session.ownerId.equals(joined.getUniqueId())) {
                joined.hideEntity(this, session.parrot);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        ParrotSession session = sessions.remove(event.getPlayer().getUniqueId());
        if (session != null && session.parrot != null && !session.parrot.isDead()) {
            session.parrot.remove();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onParrotInteract(PlayerInteractEntityEvent event) {
        if (isHelperParrot(event.getRightClicked())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onParrotDamage(EntityDamageEvent event) {
        if (isHelperParrot(event.getEntity())) {
            event.setCancelled(true);
        }
    }

    private boolean isDiscordLinked(UUID uuid) {
        if (getServer().getPluginManager().getPlugin("DiscordSRV") == null) {
            return true; // Fail open only if DiscordSRV isn't installed
        }
        try {
            Class<?> dsrvClass = Class.forName("github.scarsz.discordsrv.DiscordSRV");
            Object plugin = dsrvClass.getMethod("getPlugin").invoke(null);
            if (plugin == null) return false;
            Object linkMgr = plugin.getClass().getMethod("getAccountLinkManager").invoke(plugin);
            if (linkMgr == null) return false;
            Object discordId = linkMgr.getClass().getMethod("getDiscordId", UUID.class).invoke(linkMgr, uuid);
            return discordId != null && !discordId.toString().isEmpty();
        } catch (Exception e) {
            getLogger().warning("DiscordSRV link check failed: " + e.getMessage());
            return false;
        }
    }

    private boolean isHelperParrot(Entity entity) {
        return entity instanceof Parrot
            && entity.getPersistentDataContainer().has(helperParrotKey, PersistentDataType.STRING);
    }

    // -------------------- Async Bridge HTTP Call --------------------

    private void queryBridgeAsync(Player player, ParrotSession session, String question) {
        UUID uuid = player.getUniqueId();
        String jsonBody = "{\"playerId\":" + jsonString(uuid.toString())
            + ",\"playerName\":" + jsonString(player.getName())
            + ",\"question\":" + jsonString(question) + "}";

        HttpRequest request;
        try {
            request = HttpRequest.newBuilder()
                .uri(URI.create(bridgeUrl))
                .timeout(Duration.ofSeconds(requestTimeoutSec))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + bridgeSecret)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
        } catch (Exception e) {
            session.thinking = false;
            player.sendMessage(color("&8[&6Grand Land Helper&8] &cInvalid bridge URL configuration."));
            return;
        }

        httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            .whenComplete((response, err) -> Bukkit.getScheduler().runTask(this, () -> {
                session.thinking = false;
                session.despawnAt = System.currentTimeMillis() + idleTimeoutMs;

                Player p = Bukkit.getPlayer(uuid);
                if (p == null || !p.isOnline()) return;

                if (err != null) {
                    p.sendMessage(color("&8[&6Grand Land Helper&8] &cSorry, I couldn't reach the guide right now. Try &e/info &cin-game!"));
                    return;
                }

                String body = response.body() != null ? response.body() : "";
                if (response.statusCode() == 200) {
                    String answer = extractJsonField(body, "answer");
                    if (answer == null || answer.isEmpty()) {
                        answer = "Squawk! I'm not sure — try /info in-game or ask a staff member!";
                    }
                    if (session.parrot != null && session.parrot.isValid()) {
                        p.playSound(session.parrot.getLocation(), Sound.ENTITY_PARROT_AMBIENT, 0.9f, 1.05f);
                    }
                    getLogger().info("[/ask] " + p.getName() + " asked: \"" + question + "\" -> "
                        + answer.replace("\r", "").replace("\n", " | "));
                    sendFormattedAnswer(p, answer);
                } else {
                    String errorMsg = extractJsonField(body, "error");
                    if (errorMsg == null || errorMsg.isEmpty()) {
                        errorMsg = "Something went wrong (HTTP " + response.statusCode() + "). Try /info in-game!";
                    }
                    p.sendMessage(color("&8[&6Grand Land Helper&8] &e" + errorMsg));
                }
            }));
    }

    private void sendFormattedAnswer(Player player, String rawAnswer) {
        String formatted = formatMarkdownForChat(rawAnswer);
        String[] lines = formatted.split("\\r?\\n");
        boolean first = true;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (first) {
                player.sendMessage(color("&8[&6Grand Land Helper&8] &f" + trimmed));
                first = false;
            } else {
                player.sendMessage(color("  &f" + trimmed));
            }
        }
    }

    private static String formatMarkdownForChat(String text) {
        // Convert **bold** -> &e...&f and `code` -> &b...&f
        Matcher mBold = BOLD_PATTERN.matcher(text);
        String out = mBold.replaceAll("&e$1&f");
        Matcher mCode = CODE_PATTERN.matcher(out);
        out = mCode.replaceAll("&b$1&f");
        return out;
    }

    // Minimal zero-dependency JSON string escape & field extractor
    private static String jsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String extractJsonField(String json, String fieldName) {
        String needle = "\"" + fieldName + "\"";
        int idx = json.indexOf(needle);
        if (idx < 0) return null;
        int colon = json.indexOf(':', idx + needle.length());
        if (colon < 0) return null;
        int start = json.indexOf('"', colon + 1);
        if (start < 0) return null;

        StringBuilder sb = new StringBuilder();
        for (int i = start + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(++i);
                switch (next) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (i + 4 < json.length()) {
                            try {
                                sb.append((char) Integer.parseInt(json.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                    default -> sb.append(next);
                }
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private static Particle resolveParticle(String... names) {
        for (String name : names) {
            try {
                return Particle.valueOf(name);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return null;
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    private static final class ParrotSession {
        final UUID ownerId;
        final Parrot parrot;
        volatile boolean thinking;
        volatile long despawnAt;

        ParrotSession(UUID ownerId, Parrot parrot, long despawnAt) {
            this.ownerId = ownerId;
            this.parrot = parrot;
            this.despawnAt = despawnAt;
        }
    }
}
