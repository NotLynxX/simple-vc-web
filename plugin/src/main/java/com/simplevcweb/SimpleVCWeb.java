package com.simplevcweb;

import de.maxhenkel.voicechat.api.BukkitVoicechatService;
import de.maxhenkel.voicechat.api.Group;
import de.maxhenkel.voicechat.api.events.CreateGroupEvent;
import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.InputStream;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets players without the Simple Voice Chat mod talk from a web page.
 * Players can also be kept frozen until they set it up (require-setup in the config).
 */
public final class SimpleVCWeb extends JavaPlugin implements Listener {

    // config values
    String serverName = "My Server";
    /** a dialog from the server's own menu pack to go back to, like "mymenu:main". empty = none. */
    String menuDialog = "";
    boolean requireSetup = true, failOpen = true;
    long modCheckMs = 4000, graceMs = 30000, remindMs = 30000;
    String qrMode = "bedrock";
    boolean forceNormalGroups = true;
    /** same name rule Simple Voice Chat uses for groups */
    static final java.util.regex.Pattern GROUP_NAME = java.util.regex.Pattern.compile("^[^\\p{C}\\s][^\\p{C}]{0,23}$");
    final Set<String> allowedCommands = new HashSet<>();

    VoiceBridge bridge;
    private WebServer web;
    private Connector connector;
    private Hub hub;
    private QrMaps qr;
    /** this server's voice address, like https://myserver.simple-vc-web.com */
    private volatile String address;
    /** set when the owner uses their own address instead of simple-vc-web.com */
    private volatile String fixedUrl;
    private volatile String tag;   // this server's 2 letters at the start of every code
    private long startedAt;
    private int healthFailures;
    private final SecureRandom random = new SecureRandom();

    /** players who can't move yet (the sound thread reads this too) */
    final Set<UUID> frozen = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> joinedAt = new HashMap<>();
    private final Map<UUID, Long> lastReminder = new HashMap<>();
    private final Map<UUID, String> lastLinkSent = new HashMap<>();
    private final Set<UUID> shownSetup = new HashSet<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        byte[] page;
        try (InputStream in = getResource("web/index.html")) {
            page = in.readAllBytes();
        } catch (Exception e) {
            getLogger().severe("The voice page is missing from the jar.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        bridge = new VoiceBridge(getLogger());
        bridge.setFrozenCheck(frozen::contains);
        BukkitVoicechatService service = Bukkit.getServicesManager().load(BukkitVoicechatService.class);
        if (service == null) {
            getLogger().severe("Simple Voice Chat isn't installed, so SimpleVCWeb can't work.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        service.registerPlugin(new Addon());

        qr = new QrMaps(this);
        web = new WebServer(getLogger(), new PageHandler(), page);
        int port;
        try {
            port = web.start(getConfig().getString("web.bind", "127.0.0.1"), getConfig().getInt("web.port", 0));
        } catch (Exception e) {
            getLogger().severe("Couldn't start the voice web page: " + e.getMessage());
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        getLogger().info("Voice web page running on port " + port + ".");
        startedAt = System.currentTimeMillis();
        String configured = getConfig().getString("address.public-url", "").trim();
        if (!configured.isEmpty()) {
            // the owner set up their own https address that points at this server's web port
            fixedUrl = configured.replaceAll("/+$", "");
            address = fixedUrl;
            getLogger().info("Voice links will use " + fixedUrl);
        } else {
            // get (or make) this server's address on simple-vc-web.com and connect to it
            hub = new Hub(getLogger(), getConfig().getString("address.hub", "https://simple-vc-web.com"), getDataFolder());
            connector = new Connector(getLogger(), getDataFolder(), getConfig().getString("connection.protocol", "auto"),
                    up -> Bukkit.getScheduler().runTask(this, () -> onConnectionChanged(up)));
            String wanted = getConfig().getString("address.name", "").trim();
            String name = wanted.isEmpty() ? serverName : wanted;
            int localPort = port;
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                Hub.Info info = hub.connect(name, localPort);
                if (info == null) return;
                address = info.url();
                if (info.tag() != null && info.tag().matches("[A-Z2-9]{2}")) {
                    tag = info.tag();
                    Bukkit.getScheduler().runTask(this, this::addTagToCodes);
                }
                connector.start(info.token());
            });
        }
        bridge.start();

        Bukkit.getPluginManager().registerEvents(this, this);
        for (Player p : Bukkit.getOnlinePlayers()) joined(p);
        Bukkit.getScheduler().runTaskTimer(this, this::updatePositions, 1L, 2L);
        Bukkit.getScheduler().runTaskTimer(this, this::snapshot, 5L, 5L);
        Bukkit.getScheduler().runTaskTimer(this, this::gate, 20L, 10L);
        if (connector != null) Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::checkHealth, 20L * 120, 20L * 120);
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (qr != null) qr.take(p);
            if (frozen.contains(p.getUniqueId())) p.clearTitle();
        }
        if (bridge != null) {
            for (VoiceBridge.Session s : bridge.sessions.values()) {
                if (s.conn != null) {
                    s.conn.sendText("{\"type\":\"bye\",\"title\":\"Voice chat restarting\",\"message\":\"The server is restarting. Rejoin, then type the new code from chat.\"}");
                    s.conn.closeAfterFlush();
                }
            }
            bridge.stop();
        }
        if (connector != null) connector.stop();
        if (web != null) web.stop();
    }

    void loadSettings() {
        reloadConfig();
        var c = getConfig();
        serverName = c.getString("server-name", "My Server");
        menuDialog = c.getString("menu-dialog", "").trim();
        requireSetup = c.getBoolean("require-setup", true);
        failOpen = c.getBoolean("let-players-play-if-voice-is-down", true);
        modCheckMs = Math.max(0, c.getInt("mod-check-seconds", 4)) * 1000L;
        graceMs = Math.max(0, c.getInt("reconnect-grace-seconds", 30)) * 1000L;
        remindMs = Math.max(5, c.getInt("remind-seconds", 30)) * 1000L;
        qrMode = c.getString("qr-map", "bedrock").toLowerCase(Locale.ROOT);
        forceNormalGroups = c.getBoolean("groups.only-members-hear-you", true);
        allowedCommands.clear();
        for (String s : c.getStringList("allowed-commands")) allowedCommands.add(s.toLowerCase(Locale.ROOT).replace("/", ""));
        if (allowedCommands.isEmpty()) allowedCommands.addAll(List.of("voice", "msg", "tell", "w", "r", "reply", "m", "help", "login", "l", "register", "reg"));
    }

    // connecting to simple voice chat

    final class Addon implements VoicechatPlugin {
        @Override
        public String getPluginId() {
            return "simplevcweb";
        }

        @Override
        public void initialize(VoicechatApi api) {
            if (api instanceof VoicechatServerApi s) useApi(s);
        }

        @Override
        public void registerEvents(EventRegistration registration) {
            registration.registerEvent(VoicechatServerStartedEvent.class, e -> useApi(e.getVoicechat()));
            registration.registerEvent(CreateGroupEvent.class, SimpleVCWeb.this::onCreateGroup);
        }
    }

    private void useApi(VoicechatServerApi api) {
        bridge.api = api;
        if (!bridge.categoryRegistered) {
            try {
                api.registerVolumeCategory(api.volumeCategoryBuilder().setId(VoiceBridge.CATEGORY).setName("Browser voice chat")
                        .setDescription("Players talking from the voice web page instead of the mod").build());
                bridge.categoryRegistered = true;
            } catch (Throwable t) {
                getLogger().fine("No volume category: " + t);
            }
        }
    }

    /**
     * all groups work the same: you hear your group and people near you, but only your group hears you.
     * if a mod player makes an "open" or "isolated" group, we swap it for a normal one with the same name and password.
     */
    private void onCreateGroup(CreateGroupEvent event) {
        if (!forceNormalGroups) return;
        Group g = event.getGroup();
        VoicechatConnection c = event.getConnection();
        if (g == null || c == null || g.getType() == Group.Type.NORMAL) return;
        if (!event.cancel()) return;
        String name = g.getName(), pass = passwordOf(g);
        boolean hidden = g.isHidden();
        UUID who = c.getPlayer() == null ? null : c.getPlayer().getUuid();
        Bukkit.getScheduler().runTask(this, () -> {
            VoicechatServerApi api = bridge.api;
            if (api == null || who == null) return;
            VoicechatConnection now = api.getConnectionOf(who);
            if (now == null) return;
            Group normal;
            try {
                Group.Builder b = api.groupBuilder().setName(name).setType(Group.Type.NORMAL).setHidden(hidden).setPersistent(false);
                if (pass != null && !pass.isEmpty()) b.setPassword(pass);
                normal = b.build();
            } catch (RuntimeException e) {
                return;
            }
            now.setGroup(normal);
            Player p = Bukkit.getPlayer(who);
            if (p != null) p.sendMessage(Component.text("On this server every group is the same: only your group hears you, and you still hear players near you.", NamedTextColor.GRAY));
            snapshot();
        });
    }

    /** the voice chat api doesn't give out group passwords, so we read it from the group. null if we can't. */
    static String passwordOf(Group g) {
        try {
            Object inner = g.getClass().getMethod("getGroup").invoke(g);
            Object pw = inner.getClass().getMethod("getPassword").invoke(inner);
            return pw == null ? "" : (String) pw;
        } catch (Throwable t) {
            return g.hasPassword() ? null : "";
        }
    }

    boolean hasMod(UUID u) {
        VoicechatServerApi api = bridge.api;
        if (api == null) return false;
        try {
            VoicechatConnection c = api.getConnectionOf(u);
            return c != null && c.isInstalled();
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean isBedrock(UUID u) {
        return u.getMostSignificantBits() == 0;
    }

    // links

    /** the voice address, but only once it's connected. null while it's starting. */
    String baseUrl() {
        if (fixedUrl != null) return fixedUrl;
        return connector != null && connector.connected() ? address : null;
    }

    String linkFor(VoiceBridge.Session s) {
        String b = baseUrl();
        return b == null ? null : b + "/?c=" + s.code;
    }

    /** true when voice can't work right now, so nobody gets stuck frozen waiting for it */
    private boolean voiceDown() {
        if (baseUrl() != null) return false;
        if (connector == null) return true;
        if (address == null && hub != null && hub.problem != null) return true;
        return connector.state() == Connector.State.FAILED || System.currentTimeMillis() - startedAt > 120_000;
    }

    private void onConnectionChanged(boolean up) {
        // open voice pages reconnect on their own, so we just resend the link to frozen players
        if (up) lastReminder.clear();
    }

    private void checkHealth() {
        if (connector == null || !connector.connected()) return;
        if (connector.healthy(address)) { healthFailures = 0; return; }
        if (++healthFailures >= 3) {
            getLogger().warning("The voice address stopped answering. Reconnecting.");
            healthFailures = 0;
            connector.restart();
        }
    }

    void sendLink(Player p, VoiceBridge.Session s) {
        String link = linkFor(s);
        if (link == null) {
            p.sendMessage(Component.text("Voice chat is starting up. Your link will appear here in a moment.", NamedTextColor.YELLOW));
            return;
        }
        lastLinkSent.put(p.getUniqueId(), link);
        p.sendMessage(Component.empty());
        p.sendMessage(Component.text("🎙 Voice chat", NamedTextColor.GREEN).decorate(TextDecoration.BOLD));
        String base = baseUrl();
        Component code = Component.text(pretty(s.code), NamedTextColor.YELLOW).decorate(TextDecoration.BOLD);
        if (s.bedrock) {
            if (!"off".equals(qrMode)) p.sendMessage(Component.text("Scan the QR code on the map in your hand with your phone's camera,", NamedTextColor.GRAY));
            p.sendMessage(Component.text(("off".equals(qrMode) ? "On" : "or on") + " any phone or computer go to:", NamedTextColor.GRAY));
            p.sendMessage(Component.text(base, NamedTextColor.AQUA));
            p.sendMessage(Component.text("and type your code: ", NamedTextColor.GRAY).append(code));
        } else {
            p.sendMessage(Component.text("[ Click here to open voice chat ]", NamedTextColor.AQUA).decorate(TextDecoration.BOLD)
                    .clickEvent(ClickEvent.openUrl(link))
                    .hoverEvent(HoverEvent.showText(Component.text("Opens the voice page with your code filled in"))));
            p.sendMessage(Component.text("Or go to ", NamedTextColor.GRAY)
                    .append(Component.text(base, NamedTextColor.AQUA).clickEvent(ClickEvent.openUrl(base)))
                    .append(Component.text(" and type your code: ", NamedTextColor.GRAY)).append(code));
        }
        p.sendMessage(Component.text("Keep the page open while you play. No mic? Pick \"just let me listen\".", NamedTextColor.GRAY));
        if (!s.bedrock) p.sendMessage(Component.text("Have the Simple Voice Chat mod? Turn it on and rejoin instead.", NamedTextColor.DARK_GRAY));
        p.sendMessage(Component.empty());
    }

    /**
     * shows a small window with a button that opens this player's voice page.
     * uses the normal /dialog command so each player can get their own link.
     */
    void showVoiceDialog(Player p, VoiceBridge.Session s) {
        if (s == null || s.bedrock) return;   // bedrock can't open links from menus, they get the code and qr map instead
        String link = linkFor(s), base = baseUrl();
        boolean mod = hasMod(p.getUniqueId());
        boolean ready = s.ready();
        String body;
        if (mod) body = "You're using the Simple Voice Chat mod, so you're all set. Press V in game for its own menu.";
        else if (link == null) body = "Voice chat is starting up. Try again in a moment.";
        else body = (ready ? "Your voice page is connected." : "You can't move until voice chat is set up. Press the button, then pick \"Use my microphone\" or \"just let me listen\".")
                + "\n\nYour code: " + pretty(s.code) + "\nOn another device, go to " + base + " and type the code.";
        StringBuilder d = new StringBuilder();
        d.append("{type:\"minecraft:multi_action\",title:{text:\"Voice chat\",color:\"green\",bold:true}");
        d.append(",body:[{type:\"minecraft:plain_message\",width:310,contents:{text:").append(Json.str(body)).append(",color:\"gray\"}}]");
        d.append(",columns:1,actions:[");
        if (!mod && link != null) {
            d.append("{label:{text:").append(Json.str(ready ? "Open voice chat again" : "Open voice chat")).append(",color:\"aqua\"},width:200")
             .append(",action:{type:\"open_url\",url:").append(Json.str(link)).append("}")
             .append(",tooltip:{text:\"Opens the voice page with your code filled in\"}}");
        } else {
            d.append("{label:{text:\"OK\"},width:200}");
        }
        if (menuDialog.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) d.append("],exit_action:{label:{text:\"Back\"},width:200,action:{type:\"show_dialog\",dialog:").append(Json.str(menuDialog)).append("}}");
        else d.append("],exit_action:{label:{text:\"Close\"},width:200}");
        d.append(",can_close_with_escape:true,pause:false}");
        try {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "minecraft:dialog show " + p.getUniqueId() + " " + d);
        } catch (Throwable t) {
            getLogger().fine("Couldn't show the voice dialog: " + t);
        }
    }

    // players coming and going

    private static final String CODE_LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    /**
     * a code that's easy to read (no 0/O or 1/I mixups). on simple-vc-web.com it starts with
     * this server's 2 letter tag, so the main site knows which server it's for.
     */
    private String newCode() {
        String start = tag == null ? "" : tag;
        for (int tries = 0; tries < 100; tries++) {
            StringBuilder b = new StringBuilder(start);
            for (int i = 0; i < 6; i++) b.append(CODE_LETTERS.charAt(random.nextInt(CODE_LETTERS.length())));
            String c = b.toString();
            if (!bridge.codes.containsKey(c)) return c;
        }
        return start + newToken().substring(0, 6).toUpperCase(Locale.ROOT);
    }

    /** shows long codes as ABCD-EFGH so they're easier to type */
    static String pretty(String code) {
        return code.length() == 8 ? code.substring(0, 4) + "-" + code.substring(4) : code;
    }

    private String newToken() {
        byte[] b = new byte[16];
        random.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** players who joined before we knew our tag get codes with it, so the main site can find us */
    private void addTagToCodes() {
        for (VoiceBridge.Session s : bridge.sessions.values()) {
            String old = s.code;
            if (old.startsWith(tag) && old.length() == 8) continue;
            if (!bridge.codes.remove(old, s.uuid)) continue;   // already used
            s.code = newCode();
            bridge.codes.put(s.code, s.uuid);
        }
    }

    /** tells the player their code was used, in case it wasn't them */
    private void codeUsed(UUID u) {
        Player p = Bukkit.getPlayer(u);
        if (p == null) return;
        VoiceBridge.Session s = bridge.sessions.get(u);
        String link = s == null ? null : linkFor(s);
        if (link != null) lastLinkSent.put(u, link);   // the code changed, but don't pop the window up again
        p.sendMessage(Component.text("Your voice code was just used to open voice chat. ", NamedTextColor.GRAY)
                .append(Component.text("[Not you?]", NamedTextColor.RED)
                        .clickEvent(ClickEvent.runCommand("/voice reset"))
                        .hoverEvent(HoverEvent.showText(Component.text("Kicks that page out and gives you a new code")))));
    }

    /** throws out this player's voice page and gives them a new code */
    private void reset(Player p) {
        VoiceBridge.Session old = bridge.sessions.get(p.getUniqueId());
        if (old != null && old.conn != null) {
            old.conn.attachment = null;
            old.conn.sendText("{\"type\":\"bye\",\"title\":\"Voice chat reset\",\"message\":\"This page was signed out. Type the new code from game chat.\"}");
            old.conn.closeAfterFlush();
        }
        joined(p);
        lastReminder.remove(p.getUniqueId());
        lastLinkSent.remove(p.getUniqueId());
        p.sendMessage(Component.text("Done. Any open voice page was signed out, and you have a new code.", NamedTextColor.GREEN));
        VoiceBridge.Session s = bridge.sessions.get(p.getUniqueId());
        if (s != null && !hasMod(p.getUniqueId())) sendLink(p, s);
    }

    private void joined(Player p) {
        UUID u = p.getUniqueId();
        bridge.names.put(u, p.getName());
        VoiceBridge.Session old = bridge.sessions.remove(u);
        if (old != null) {
            bridge.tokens.remove(old.token);
            bridge.codes.remove(old.code);
            bridge.stopAudio(old);
        }
        VoiceBridge.Session s = new VoiceBridge.Session(u, p.getName(), newToken(), newCode(), isBedrock(u));
        bridge.sessions.put(u, s);
        bridge.tokens.put(s.token, u);
        bridge.codes.put(s.code, u);
        joinedAt.put(u, System.currentTimeMillis());
        qr.take(p);   // leftovers from a crash
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        joined(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player p = event.getPlayer();
        UUID u = p.getUniqueId();
        qr.take(p);
        frozen.remove(u);
        joinedAt.remove(u);
        lastReminder.remove(u);
        lastLinkSent.remove(u);
        shownSetup.remove(u);
        bridge.positions.remove(u);
        VoiceBridge.Session s = bridge.sessions.remove(u);
        if (s != null) {
            bridge.tokens.remove(s.token);
            bridge.codes.remove(s.code);
            bridge.stopAudio(s);
            if (s.conn != null) {
                s.conn.sendText("{\"type\":\"bye\",\"title\":\"You left the server\",\"message\":\"Voice chat ended. You can close this tab.\"}");
                s.conn.closeAfterFlush();
            }
        }
    }

    private void updatePositions() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            Location l = p.getLocation();
            bridge.positions.put(p.getUniqueId(), new VoiceBridge.Pos(l.getWorld() == null ? "" : l.getWorld().getName(), l.getX(), l.getY() + 1.6, l.getZ(), l.getYaw()));
        }
    }

    /** saves who is in which group and who has the mod, so the sound thread can read it */
    void snapshot() {
        VoicechatServerApi api = bridge.api;
        if (api == null) return;
        try {
            Map<UUID, UUID> groupOf = new HashMap<>();
            Map<UUID, VoicechatConnection> mods = new HashMap<>();
            Map<UUID, List<UUID>> members = new HashMap<>();
            for (Player p : Bukkit.getOnlinePlayers()) {
                UUID u = p.getUniqueId();
                VoicechatConnection c = api.getConnectionOf(u);
                if (c == null) continue;
                if (c.isInstalled()) mods.put(u, c);
                Group g = c.getGroup();
                if (g != null) {
                    groupOf.put(u, g.getId());
                    members.computeIfAbsent(g.getId(), k -> new ArrayList<>()).add(u);
                }
            }
            List<VoiceBridge.GroupInfo> list = new ArrayList<>();
            for (Group g : api.getGroups()) {
                list.add(new VoiceBridge.GroupInfo(g.getId(), g.getName(), g.hasPassword(), g.isHidden(), List.copyOf(members.getOrDefault(g.getId(), List.of()))));
            }
            list.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
            bridge.groupOf = groupOf;
            bridge.modConnections = mods;
            bridge.groups = list;
        } catch (Throwable t) {
            getLogger().fine("snapshot failed: " + t);
        }
    }

    // groups from the page

    private void groupReply(VoiceBridge.Session s, boolean ok, String error) {
        WebServer.WsConn c = s.conn;
        if (c == null) return;
        c.sendText("{\"type\":\"groupResult\",\"ok\":" + ok + (error == null ? "" : ",\"error\":" + Json.str(error)) + "}");
    }

    private void groupAction(VoiceBridge.Session s, Map<String, String> m) {
        VoicechatServerApi api = bridge.api;
        Player p = Bukkit.getPlayer(s.uuid);
        if (api == null || p == null) { groupReply(s, false, "Voice chat isn't ready yet."); return; }
        VoicechatConnection c = api.getConnectionOf(s.uuid);
        if (c == null) { groupReply(s, false, "Voice chat isn't ready yet."); return; }
        switch (m.getOrDefault("type", "")) {
            case "leave" -> {
                c.setGroup(null);
                groupReply(s, true, null);
            }
            case "create" -> {
                String name = m.getOrDefault("name", "").trim();
                String pass = m.getOrDefault("pass", "");
                if (!GROUP_NAME.matcher(name).matches()) { groupReply(s, false, "Give the group a name of up to 24 letters."); return; }
                if (pass.length() > 32) { groupReply(s, false, "That password is too long."); return; }
                for (Group g : api.getGroups()) {
                    if (g.getName().equalsIgnoreCase(name)) { groupReply(s, false, "There's already a group with that name."); return; }
                }
                Group g;
                try {
                    Group.Builder b = api.groupBuilder().setName(name).setType(Group.Type.NORMAL).setPersistent(false);
                    if (!pass.isEmpty()) b.setPassword(pass);
                    g = b.build();
                } catch (RuntimeException e) {
                    groupReply(s, false, "Couldn't make that group. Try a different name.");
                    return;
                }
                c.setGroup(g);
                groupReply(s, true, null);
            }
            case "join" -> {
                Group g;
                try { g = api.getGroup(UUID.fromString(m.getOrDefault("id", ""))); } catch (IllegalArgumentException e) { g = null; }
                if (g == null) { groupReply(s, false, "That group doesn't exist anymore."); return; }
                if (g.hasPassword()) {
                    String real = passwordOf(g);
                    if (real == null) { groupReply(s, false, "Couldn't check this group's password."); return; }
                    if (!real.equals(m.getOrDefault("pass", ""))) { groupReply(s, false, "That password isn't right."); return; }
                }
                c.setGroup(g);
                groupReply(s, true, null);
            }
            default -> { }
        }
        snapshot();
        bridge.pushState(s);
    }

    @EventHandler(ignoreCancelled = true)
    public void onSneak(PlayerToggleSneakEvent event) {
        VoiceBridge.Session s = bridge.sessions.get(event.getPlayer().getUniqueId());
        if (s != null && s.conn != null) s.conn.sendText("{\"type\":\"sneak\",\"on\":" + event.isSneaking() + "}");
    }

    // keeping players frozen until voice is set up

    private boolean mayPlay(Player p, VoiceBridge.Session s, long now) {
        if (!requireSetup || p.hasPermission("simplevcweb.bypass")) return true;
        if (hasMod(p.getUniqueId())) return true;
        if (s == null) return true;
        if (s.ready()) return true;
        if (s.mode != null && s.disconnectedAt > 0 && now - s.disconnectedAt < graceMs) return true;
        return failOpen && voiceDown();
    }

    private void gate() {
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            UUID u = p.getUniqueId();
            VoiceBridge.Session s = bridge.sessions.get(u);
            if (mayPlay(p, s, now)) {
                if (frozen.remove(u)) released(p);
                continue;
            }
            frozen.add(u);
            long since = now - joinedAt.getOrDefault(u, now);
            if (since < modCheckMs && s != null && s.mode == null) {
                p.sendActionBar(Component.text("Checking for voice chat…", NamedTextColor.GRAY));
                continue;
            }
            remind(p, s, now);
        }
    }

    private void remind(Player p, VoiceBridge.Session s, long now) {
        UUID u = p.getUniqueId();
        shownSetup.add(u);
        String link = linkFor(s);
        boolean tabClosed = s.mode != null;
        Component sub = link == null ? Component.text("Voice chat is starting, one moment…", NamedTextColor.YELLOW)
                : tabClosed ? Component.text("Your voice tab closed. Open it again to keep playing", NamedTextColor.YELLOW)
                : s.bedrock ? Component.text("Scan the QR code on your map, or open the link in chat", NamedTextColor.YELLOW)
                : Component.text("Click the link in chat to keep playing", NamedTextColor.YELLOW);
        // on bedrock the title covers the map in your hand, so bedrock players only get chat
        if (!s.bedrock) {
            p.showTitle(Title.title(Component.text("Set up voice chat", NamedTextColor.GREEN), sub,
                    Title.Times.times(Duration.ZERO, Duration.ofSeconds(3), Duration.ofMillis(300))));
        }
        Long last = lastReminder.get(u);
        boolean newLink = link != null && !link.equals(lastLinkSent.get(u));
        if (last == null || now - last >= remindMs || newLink) {
            lastReminder.put(u, now);
            sendLink(p, s);
            if ((last == null || newLink) && link != null) showVoiceDialog(p, s);
        }
        if (link != null && ("everyone".equals(qrMode) || ("bedrock".equals(qrMode) && s.bedrock))) {
            if (!qr.give(p, link, pretty(s.code)) && newLink) p.sendMessage(Component.text("(Your inventory is full, so there's no QR map. Use the code instead.)", NamedTextColor.DARK_GRAY));
        }
    }

    private void released(Player p) {
        UUID u = p.getUniqueId();
        qr.take(p);
        p.clearTitle();
        lastReminder.remove(u);
        if (shownSetup.remove(u)) {
            VoiceBridge.Session s = bridge.sessions.get(u);
            String how = hasMod(u) ? "the mod" : s != null && "listen".equals(s.mode) ? "listen-only mode" : "your voice page";
            p.sendMessage(Component.text("✔ Voice chat is set up with " + how + ". Have fun!", NamedTextColor.GREEN));
        }
    }

    boolean isFrozen(Entity e) {
        return e instanceof Player p && frozen.contains(p.getUniqueId());
    }

    // what frozen players can't do

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (!frozen.contains(event.getPlayer().getUniqueId())) return;
        Location from = event.getFrom(), to = event.getTo();
        if (to == null) return;
        if (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ()) {
            Location back = from.clone();
            back.setYaw(to.getYaw());
            back.setPitch(to.getPitch());
            event.setTo(back);
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (!frozen.contains(event.getPlayer().getUniqueId())) return;
        PlayerTeleportEvent.TeleportCause c = event.getCause();
        if (c == PlayerTeleportEvent.TeleportCause.ENDER_PEARL || c == PlayerTeleportEvent.TeleportCause.CONSUMABLE_EFFECT) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (frozen.contains(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        if (frozen.contains(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (frozen.contains(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (frozen.contains(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onHurt(EntityDamageEvent event) {
        if (isFrozen(event.getEntity())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent event) {
        Entity d = event.getDamager();
        if (d instanceof Projectile pr && pr.getShooter() instanceof Player shooter) d = shooter;
        if (isFrozen(d)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onTarget(EntityTargetLivingEntityEvent event) {
        if (isFrozen(event.getTarget())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onHunger(FoodLevelChangeEvent event) {
        if (isFrozen(event.getEntity())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (isFrozen(event.getEntity())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent event) {
        if (frozen.contains(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (frozen.contains(event.getPlayer().getUniqueId()) || qr.isQr(event.getItemDrop().getItemStack())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        if (!frozen.contains(event.getPlayer().getUniqueId())) return;
        String msg = event.getMessage();
        String label = msg.length() > 1 ? msg.substring(1).split(" ")[0].toLowerCase(Locale.ROOT) : "";
        int colon = label.indexOf(':');
        if (colon >= 0) label = label.substring(colon + 1);
        if (allowedCommands.contains(label)) return;
        event.setCancelled(true);
        event.getPlayer().sendMessage(Component.text("Set up voice chat first. Type /voice to get your link.", NamedTextColor.YELLOW));
    }

    // the qr map can't be moved, dropped or kept
    @EventHandler(ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        if (qr.isQr(event.getCurrentItem()) || qr.isQr(event.getCursor())) { event.setCancelled(true); return; }
        if (event.getHotbarButton() >= 0 && event.getWhoClicked() instanceof Player p && qr.isQr(p.getInventory().getItem(event.getHotbarButton()))) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrag(InventoryDragEvent event) {
        if (qr.isQr(event.getOldCursor())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent event) {
        if (qr.isQr(event.getMainHandItem()) || qr.isQr(event.getOffHandItem())) event.setCancelled(true);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        event.getDrops().removeIf(qr::isQr);
        qr.release(event.getEntity().getUniqueId());
    }

    // the page talking to us

    final class PageHandler implements WebServer.Handler {
        @Override
        public String tokenForCode(String code) {
            // remove() so a code only works once, even if two people type it at the same time
            UUID u = bridge.codes.remove(code);
            VoiceBridge.Session s = u == null ? null : bridge.sessions.get(u);
            if (s == null || !code.equals(s.code)) return null;
            s.code = newCode();
            bridge.codes.put(s.code, u);
            Bukkit.getScheduler().runTask(SimpleVCWeb.this, () -> codeUsed(u));
            return s.token;
        }

        @Override
        public boolean accepts(String token) {
            return token != null && bridge.tokens.containsKey(token);
        }

        @Override
        public void onOpen(WebServer.WsConn conn, String token) {
            UUID u = bridge.tokens.get(token);
            VoiceBridge.Session s = u == null ? null : bridge.sessions.get(u);
            if (s == null) {
                conn.sendText("{\"type\":\"bye\",\"title\":\"Link expired\",\"message\":\"Join the server and type /voice for a new link.\"}");
                conn.closeAfterFlush();
                return;
            }
            WebServer.WsConn old = s.conn;
            s.conn = conn;
            conn.attachment = s;
            s.disconnectedAt = 0;
            if (old != null && old != conn) {
                old.attachment = null;
                old.sendText("{\"type\":\"bye\",\"title\":\"Opened somewhere else\",\"message\":\"Your voice chat moved to another tab or device.\"}");
                old.closeAfterFlush();
            }
        }

        @Override
        public void onText(WebServer.WsConn conn, String text) {
            if (!(conn.attachment instanceof VoiceBridge.Session s)) return;
            Map<String, String> m = Json.parse(text);
            String type = m.getOrDefault("type", "");
            switch (type) {
                case "hello" -> {
                    s.up = "opus".equals(m.get("up")) ? "opus" : "pcm";
                    s.down = "opus".equals(m.get("down")) ? "opus" : "pcm";
                    if (hasMod(s.uuid)) {
                        conn.sendText("{\"type\":\"bye\",\"title\":\"You already have the mod\",\"message\":\"Simple Voice Chat is working in your game, so you don't need this page.\"}");
                        conn.closeAfterFlush();
                        return;
                    }
                    conn.sendText("{\"type\":\"welcome\",\"name\":" + Json.str(s.name) + ",\"uuid\":\"" + s.uuid + "\",\"server\":" + Json.str(serverName)
                            + ",\"distance\":" + (int) bridge.defaultDistance() + ",\"bedrock\":" + s.bedrock + "}");
                }
                case "mode" -> {
                    String mode = m.get("mode");
                    if (!"mic".equals(mode) && !"listen".equals(mode)) return;
                    s.mode = mode;
                    s.readyAt = System.currentTimeMillis();
                    if (mode.equals("listen")) bridge.stoppedTalking(s);
                    if (!s.audioStarted) {
                        Bukkit.getScheduler().runTask(SimpleVCWeb.this, () -> {
                            Player p = Bukkit.getPlayer(s.uuid);
                            if (p != null && bridge.sessions.get(s.uuid) == s) {
                                bridge.startAudio(s, p, p.hasPermission("voicechat.speak"), p.hasPermission("voicechat.listen"));
                            }
                        });
                    }
                }
                case "mute" -> {
                    s.muted = "true".equals(m.get("muted"));
                    if (s.muted) bridge.stoppedTalking(s);
                }
                case "prefs" -> {
                    if (m.containsKey("deaf")) s.deaf = "true".equals(m.get("deaf"));
                    if (m.containsKey("d3")) s.d3 = !"false".equals(m.get("d3"));
                    if (s.deaf) bridge.stoppedTalking(s);
                }
                case "whisper" -> s.whisper = "true".equals(m.get("on"));
                case "groupsOpen" -> s.groupsOpen = "true".equals(m.get("on"));
                case "pvol" -> {
                    try {
                        UUID who = UUID.fromString(m.getOrDefault("u", ""));
                        float v = Float.parseFloat(m.getOrDefault("v", "100")) / 100f;
                        s.volume.put(who, Math.max(0f, Math.min(2f, v)));
                        if ("true".equals(m.get("s"))) s.silenced.add(who); else s.silenced.remove(who);
                    } catch (IllegalArgumentException ignored) { }
                }
                case "create", "join", "leave" -> Bukkit.getScheduler().runTask(SimpleVCWeb.this, () -> groupAction(s, m));
                case "talking" -> {
                    if (!"true".equals(m.get("on"))) bridge.stoppedTalking(s);
                }
                default -> { }
            }
        }

        @Override
        public void onBinary(WebServer.WsConn conn, byte[] data) {
            if (conn.attachment instanceof VoiceBridge.Session s) bridge.onMic(s, data);
        }

        @Override
        public void onClose(WebServer.WsConn conn) {
            if (!(conn.attachment instanceof VoiceBridge.Session s)) return;
            if (s.conn == conn) {
                s.conn = null;
                s.disconnectedAt = System.currentTimeMillis();
                bridge.stoppedTalking(s);
            }
        }
    }

    // /voice

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        boolean admin = sender.hasPermission("simplevcweb.admin");
        switch (sub) {
            case "reload" -> {
                if (!admin) break;
                loadSettings();
                sender.sendMessage(Component.text("Settings reloaded. (Address changes need a restart.)", NamedTextColor.GREEN));
                return true;
            }
            case "who" -> {
                if (!admin) break;
                List<String> mod = new ArrayList<>(), page = new ArrayList<>(), waiting = new ArrayList<>();
                for (Player p : Bukkit.getOnlinePlayers()) {
                    VoiceBridge.Session s = bridge.sessions.get(p.getUniqueId());
                    if (hasMod(p.getUniqueId())) mod.add(p.getName());
                    else if (s != null && s.ready()) page.add(p.getName() + " (" + ("listen".equals(s.mode) ? "listening" : s.muted ? "muted" : "mic") + ")");
                    else waiting.add(p.getName());
                }
                sender.sendMessage(Component.text("Mod: " + (mod.isEmpty() ? "nobody" : String.join(", ", mod)), NamedTextColor.GREEN));
                sender.sendMessage(Component.text("Browser: " + (page.isEmpty() ? "nobody" : String.join(", ", page)), NamedTextColor.AQUA));
                sender.sendMessage(Component.text("Not set up: " + (waiting.isEmpty() ? "nobody" : String.join(", ", waiting)), NamedTextColor.YELLOW));
                return true;
            }
            case "address", "url" -> {
                if (!admin) break;
                String a = address == null ? "not set up yet" : address;
                sender.sendMessage(Component.text("Voice address: " + a, NamedTextColor.GREEN));
                if (connector != null) {
                    String st = switch (connector.state()) {
                        case CONNECTED -> "connected";
                        case STARTING -> "connecting...";
                        case FAILED -> "can't connect";
                        default -> "off";
                    };
                    sender.sendMessage(Component.text("Connection: " + st, connector.connected() ? NamedTextColor.GREEN : NamedTextColor.YELLOW));
                    if (hub != null && hub.problem != null) sender.sendMessage(Component.text("Problem: " + hub.problem, NamedTextColor.RED));
                    if (!connector.connected()) {
                        List<String> out = connector.recentOutput();
                        for (String line : out.subList(Math.max(0, out.size() - 5), out.size())) sender.sendMessage(Component.text("  " + line, NamedTextColor.DARK_GRAY));
                    }
                }
                sender.sendMessage(Component.text("Players must set up voice to play: " + (requireSetup ? "yes" : "no") + "  (/voice require on|off)", NamedTextColor.GRAY));
                return true;
            }
            case "require" -> {
                if (!admin) break;
                if (args.length < 2 || !(args[1].equalsIgnoreCase("on") || args[1].equalsIgnoreCase("off"))) {
                    sender.sendMessage(Component.text("Use /voice require on or /voice require off", NamedTextColor.GRAY));
                    return true;
                }
                requireSetup = args[1].equalsIgnoreCase("on");
                getConfig().set("require-setup", requireSetup);
                saveConfig();
                sender.sendMessage(Component.text(requireSetup ? "Players without the mod now have to set up voice before they can play."
                        : "Players can now play without setting up voice. They can still use /voice.", NamedTextColor.GREEN));
                return true;
            }
            case "reconnect" -> {
                if (!admin) break;
                if (connector == null) { sender.sendMessage(Component.text("You're using your own address, so there's nothing to reconnect.", NamedTextColor.GRAY)); return true; }
                connector.restart();
                sender.sendMessage(Component.text("Reconnecting the voice address.", NamedTextColor.GREEN));
                return true;
            }
            case "reset" -> {
                if (!(sender instanceof Player p)) { sender.sendMessage("Only players can reset their voice code."); return true; }
                reset(p);
                return true;
            }
            default -> {
                if (!(sender instanceof Player p)) { sender.sendMessage("Usage: /voice who|address|require on|off|reconnect|reload"); return true; }
                if (hasMod(p.getUniqueId())) {
                    p.sendMessage(Component.text("You're using the Simple Voice Chat mod, so you're all set.", NamedTextColor.GREEN));
                    return true;
                }
                VoiceBridge.Session s = bridge.sessions.get(p.getUniqueId());
                if (s == null) return true;
                sendLink(p, s);
                showVoiceDialog(p, s);
                String link = linkFor(s);
                if (link != null && frozen.contains(p.getUniqueId()) && !"off".equals(qrMode) && (s.bedrock || "everyone".equals(qrMode))) qr.give(p, link, pretty(s.code));
                return true;
            }
        }
        sender.sendMessage(Component.text("Only staff can do that.", NamedTextColor.RED));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            List<String> subs = sender.hasPermission("simplevcweb.admin") ? List.of("reset", "who", "address", "require", "reconnect", "reload") : List.of("reset");
            for (String s : subs) if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(s);
        }
        return out;
    }
}
