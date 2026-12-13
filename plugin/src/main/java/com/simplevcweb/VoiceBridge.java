package com.simplevcweb;

import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.audiochannel.EntityAudioChannel;
import de.maxhenkel.voicechat.api.audiochannel.StaticAudioChannel;
import de.maxhenkel.voicechat.api.audiolistener.PlayerAudioListener;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import de.maxhenkel.voicechat.api.packets.EntitySoundPacket;
import de.maxhenkel.voicechat.api.packets.LocationalSoundPacket;
import de.maxhenkel.voicechat.api.packets.SoundPacket;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Moves sound between web page players and Simple Voice Chat.
 *
 * talking: if you're not in a group, your voice is played from your player, so everyone near you hears it.
 * if you're in a group, only your group gets it.
 *
 * listening: voice chat gives us every voice you should hear. we make far away voices quieter, put them
 * on the left or right, use your volume settings, mix them and send them to your page.
 */
final class VoiceBridge {
    static final int FRAME = 960;           // 20ms of sound, same size voice chat uses
    static final String CATEGORY = "web_voice";

    /** where a player is and which way they face */
    record Pos(String world, double x, double y, double z, float yaw) {}

    /** a voice chat group */
    record GroupInfo(UUID id, String name, boolean locked, boolean hidden, List<UUID> members) {}

    static final class Source {
        OpusDecoder decoder;
        final ArrayDeque<short[]> queue = new ArrayDeque<>();
        volatile float gain = 1f, pan = 0f;
        volatile long last;
        volatile UUID sender;
        boolean playing;
    }

    static final class Session {
        final UUID uuid;
        final String name;
        final String token;
        volatile String code;       // used once, then swapped for a new one
        final boolean bedrock;
        volatile WebServer.WsConn conn;
        volatile String mode;               // null until set up, then "mic" or "listen"
        volatile boolean muted, deaf, whisper, groupsOpen;
        volatile boolean d3 = true;
        volatile String up = "pcm", down = "pcm";
        volatile long disconnectedAt;
        volatile long readyAt;
        volatile boolean canSpeak = true, canListen = true;
        volatile boolean audioStarted;
        final Map<UUID, Float> volume = new ConcurrentHashMap<>();
        final Set<UUID> silenced = ConcurrentHashMap.newKeySet();
        final UUID groupVoiceId = UUID.randomUUID();
        EntityAudioChannel channel;
        StaticAudioChannel groupChannel;
        Set<UUID> groupTargets = Set.of();
        PlayerAudioListener listener;
        OpusEncoder upEncoder, encL, encR;
        final Map<UUID, Source> sources = new ConcurrentHashMap<>();
        int tick;

        Session(UUID uuid, String name, String token, boolean bedrock) {
            this(uuid, name, token, "", bedrock);
        }

        Session(UUID uuid, String name, String token, String code, boolean bedrock) {
            this.uuid = uuid;
            this.name = name;
            this.token = token;
            this.code = code;
            this.bedrock = bedrock;
        }

        boolean ready() {
            WebServer.WsConn c = conn;
            return mode != null && c != null && c.isOpen();
        }
    }

    private final Logger log;
    final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    final Map<String, UUID> tokens = new ConcurrentHashMap<>();
    /** the short codes players type in */
    final Map<String, UUID> codes = new ConcurrentHashMap<>();
    final Map<UUID, Pos> positions = new ConcurrentHashMap<>();
    final Map<UUID, String> names = new ConcurrentHashMap<>();
    // copied from the main thread every few ticks, read by the sound thread
    volatile Map<UUID, UUID> groupOf = Map.of();
    volatile Map<UUID, VoicechatConnection> modConnections = Map.of();
    volatile List<GroupInfo> groups = List.of();
    volatile VoicechatServerApi api;
    volatile boolean categoryRegistered;
    private ScheduledExecutorService mixer;
    private Predicate<UUID> frozen = u -> false;

    VoiceBridge(Logger log) {
        this.log = log;
    }

    void setFrozenCheck(Predicate<UUID> p) {
        this.frozen = p;
    }

    void start() {
        mixer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "svw-mixer");
            t.setDaemon(true);
            t.setPriority(Thread.MAX_PRIORITY - 1);
            return t;
        });
        mixer.scheduleAtFixedRate(this::mixAll, 20, 20, TimeUnit.MILLISECONDS);
    }

    void stop() {
        if (mixer != null) mixer.shutdownNow();
        for (Session s : sessions.values()) stopAudio(s);
    }

    double defaultDistance() {
        VoicechatServerApi a = api;
        try { return a == null ? 48 : a.getVoiceChatDistance(); } catch (Throwable t) { return 48; }
    }

    GroupInfo groupById(UUID id) {
        if (id == null) return null;
        for (GroupInfo g : groups) if (g.id().equals(id)) return g;
        return null;
    }

    // starting and stopping a player's audio

    /** call this on the main thread once the page picks mic or listen only */
    void startAudio(Session s, Object bukkitPlayer, boolean canSpeak, boolean canListen) {
        VoicechatServerApi a = api;
        if (a == null || s.audioStarted) return;
        s.canSpeak = canSpeak;
        s.canListen = canListen;
        try {
            s.channel = a.createEntityAudioChannel(UUID.randomUUID(), a.fromEntity(bukkitPlayer));
            if (s.channel != null && categoryRegistered) s.channel.setCategory(CATEGORY);
            if (canListen) {
                s.listener = a.playerAudioListenerBuilder().setPlayer(s.uuid).setPacketListener(p -> onPacket(s, p)).build();
                a.registerAudioListener(s.listener);
            }
            s.upEncoder = a.createEncoder();
            s.audioStarted = true;
        } catch (Throwable t) {
            log.log(Level.WARNING, "Couldn't connect " + s.name + " to Simple Voice Chat", t);
        }
    }

    void stopAudio(Session s) {
        VoicechatServerApi a = api;
        try {
            if (s.listener != null && a != null) a.unregisterAudioListener(s.listener);
        } catch (Throwable ignored) { }
        s.listener = null;
        stoppedTalking(s);
        s.channel = null;
        s.groupChannel = null;
        for (OpusEncoder e : new OpusEncoder[]{s.upEncoder, s.encL, s.encR}) {
            try { if (e != null) e.close(); } catch (Throwable ignored) { }
        }
        s.upEncoder = s.encL = s.encR = null;
        for (Source src : s.sources.values()) {
            synchronized (src) {
                try { if (src.decoder != null) src.decoder.close(); } catch (Throwable ignored) { }
            }
        }
        s.sources.clear();
        s.audioStarted = false;
    }

    // mic audio from the page

    void onMic(Session s, byte[] data) {
        if (data.length < 2 || !"mic".equals(s.mode) || s.muted || s.deaf || !s.canSpeak || !s.audioStarted) return;
        try {
            byte[] opus;
            if (data[0] == 2) {
                if (data.length - 1 > 1275) return;
                opus = new byte[data.length - 1];
                System.arraycopy(data, 1, opus, 0, opus.length);
            } else if (data[0] == 1) {
                int n = (data.length - 1) / 2;
                if (n != FRAME || s.upEncoder == null) return;
                short[] pcm = new short[FRAME];
                for (int i = 0; i < FRAME; i++) pcm[i] = (short) ((data[1 + 2 * i] & 0xFF) | (data[2 + 2 * i] << 8));
                opus = s.upEncoder.encode(pcm);
            } else {
                return;
            }
            UUID group = groupOf.get(s.uuid);
            if (group != null) sendToGroup(s, group, opus);
            else {
                EntityAudioChannel ch = s.channel;
                if (ch != null) {
                    ch.setWhispering(s.whisper);
                    ch.send(opus);
                }
            }
        } catch (Throwable t) {
            log.log(Level.FINE, "mic packet failed", t);
        }
    }

    /** in a group only the group hears you. mod players get it from voice chat, web players get it from us */
    private void sendToGroup(Session s, UUID groupId, byte[] opus) {
        GroupInfo g = groupById(groupId);
        if (g == null) return;
        Set<UUID> mod = new HashSet<>();
        for (UUID m : g.members()) {
            if (m.equals(s.uuid)) continue;
            Session other = sessions.get(m);
            if (other != null && other.audioStarted && other.mode != null) {
                if (!other.silenced.contains(s.uuid)) receive(other, s.groupVoiceId, s.uuid, opus, 1f, 0f);
            } else if (modConnections.containsKey(m)) {
                mod.add(m);
            }
        }
        VoicechatServerApi a = api;
        if (mod.isEmpty() || a == null) return;
        if (s.groupChannel == null) {
            s.groupChannel = a.createStaticAudioChannel(UUID.randomUUID());
            if (s.groupChannel == null) return;
            if (categoryRegistered) s.groupChannel.setCategory(CATEGORY);
        }
        if (!mod.equals(s.groupTargets)) {
            s.groupChannel.clearTargets();
            for (UUID m : mod) {
                VoicechatConnection c = modConnections.get(m);
                if (c != null) s.groupChannel.addTarget(c);
            }
            s.groupTargets = mod;
        }
        s.groupChannel.send(opus);
    }

    void stoppedTalking(Session s) {
        try {
            EntityAudioChannel ch = s.channel;
            if (ch != null) ch.flush();
            StaticAudioChannel g = s.groupChannel;
            if (g != null) g.flush();
            if (s.upEncoder != null) s.upEncoder.resetState();
        } catch (Throwable ignored) { }
    }

    // voices for the page

    private void onPacket(Session s, SoundPacket p) {
        if (s.mode == null) return;
        UUID sender = p.getSender();
        if (s.uuid.equals(sender)) return;
        EntityAudioChannel own = s.channel;
        if (own != null && own.getId().equals(p.getChannelId())) return;
        StaticAudioChannel ownGroup = s.groupChannel;
        if (ownGroup != null && ownGroup.getId().equals(p.getChannelId())) return;

        float gain = 1f, pan = 0f;
        Pos me = positions.get(s.uuid);
        Pos from = null;
        double dist = defaultDistance();
        if (p instanceof EntitySoundPacket e) {
            dist = e.getDistance();
            from = positions.get(e.getEntityUuid());
            if (from == null) gain = 0.7f;
        } else if (p instanceof LocationalSoundPacket l) {
            dist = l.getDistance();
            if (me != null) from = new Pos(me.world(), l.getPosition().getX(), l.getPosition().getY(), l.getPosition().getZ(), 0);
        }
        if (me != null && from != null) {
            double dx = from.x() - me.x(), dy = from.y() - me.y(), dz = from.z() - me.z();
            double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
            gain = (float) Math.max(0, Math.min(1, 1 - d / Math.max(1, dist)));
            double flat = Math.sqrt(dx * dx + dz * dz);
            if (flat > 0.5) {
                double yaw = Math.toRadians(me.yaw());
                double rx = -Math.cos(yaw), rz = -Math.sin(yaw);   // the listener's right-hand side
                pan = (float) ((dx * rx + dz * rz) / flat);
            }
        }
        receive(s, p.getChannelId(), sender, p.getOpusEncodedData(), gain, pan);
    }

    private void receive(Session s, UUID channelId, UUID sender, byte[] opus, float gain, float pan) {
        Source src = s.sources.computeIfAbsent(channelId, k -> new Source());
        synchronized (src) {
            src.sender = sender;
            src.last = System.currentTimeMillis();
            src.gain = gain;
            src.pan = pan;
            if (opus == null || opus.length == 0) {
                if (src.decoder != null) src.decoder.resetState();
                return;
            }
            try {
                if (src.decoder == null) src.decoder = api.createDecoder();
                short[] pcm = src.decoder.decode(opus);
                if (pcm == null || pcm.length == 0) return;
                if (pcm.length != FRAME) pcm = java.util.Arrays.copyOf(pcm, FRAME);
                src.queue.addLast(pcm);
                while (src.queue.size() > 8) src.queue.removeFirst();
            } catch (Throwable t) {
                log.log(Level.FINE, "decode failed", t);
            }
        }
    }

    private void mixAll() {
        long now = System.currentTimeMillis();
        for (Session s : sessions.values()) {
            try {
                mix(s, now);
            } catch (Throwable t) {
                log.log(Level.FINE, "mix failed for " + s.name, t);
            }
        }
    }

    private void mix(Session s, long now) {
        WebServer.WsConn conn = s.conn;
        if (conn == null || !conn.isOpen() || s.mode == null) return;
        float[] l = null, r = null;
        for (Iterator<Map.Entry<UUID, Source>> it = s.sources.entrySet().iterator(); it.hasNext(); ) {
            Source src = it.next().getValue();
            short[] f;
            synchronized (src) {
                if (src.queue.isEmpty() && now - src.last > 15000) {
                    if (src.decoder != null) src.decoder.close();
                    it.remove();
                    continue;
                }
                if (!src.playing && src.queue.size() >= 2) src.playing = true;
                if (!src.playing) continue;
                f = src.queue.pollFirst();
                if (f == null) { src.playing = false; continue; }
                if (src.queue.size() > 4) src.queue.pollFirst();   // catch up if we've fallen behind
            }
            if (s.deaf) continue;
            UUID who = src.sender;
            if (who != null && s.silenced.contains(who)) continue;
            float vol = who == null ? 1f : s.volume.getOrDefault(who, 1f);
            float pan = s.d3 ? src.pan : 0f;
            float gl = src.gain * vol * Math.min(1f, 1f - pan * 0.8f);
            float gr = src.gain * vol * Math.min(1f, 1f + pan * 0.8f);
            if (l == null) { l = new float[FRAME]; r = new float[FRAME]; }
            for (int i = 0; i < FRAME; i++) {
                float v = f[i] / 32768f;
                l[i] += v * gl;
                r[i] += v * gr;
            }
        }
        if (l != null) send(s, conn, l, r);
        if (++s.tick % 12 == 0) sendState(s, conn, now);
    }

    private static short clip(float v) {
        if (v > 1f) v = 1f; else if (v < -1f) v = -1f;
        return (short) (v * 32767);
    }

    private void send(Session s, WebServer.WsConn conn, float[] l, float[] r) {
        if ("opus".equals(s.down) && api != null) {
            try {
                if (s.encL == null) { s.encL = api.createEncoder(); s.encR = api.createEncoder(); }
                short[] sl = new short[FRAME], sr = new short[FRAME];
                for (int i = 0; i < FRAME; i++) { sl[i] = clip(l[i]); sr[i] = clip(r[i]); }
                byte[] a = s.encL.encode(sl), b = s.encR.encode(sr);
                byte[] out = new byte[3 + a.length + b.length];
                out[0] = 1;
                out[1] = (byte) (a.length >>> 8);
                out[2] = (byte) a.length;
                System.arraycopy(a, 0, out, 3, a.length);
                System.arraycopy(b, 0, out, 3 + a.length, b.length);
                conn.sendAudio(out);
                return;
            } catch (Throwable t) {
                s.down = "pcm";
            }
        }
        // plain sound for browsers that can't decode opus
        int frames = FRAME / 2;
        byte[] out = new byte[1 + frames * 4];
        out[0] = 2;
        for (int i = 0, o = 1; i < frames; i++) {
            short a = clip((l[2 * i] + l[2 * i + 1]) * 0.5f), b = clip((r[2 * i] + r[2 * i + 1]) * 0.5f);
            out[o++] = (byte) a; out[o++] = (byte) (a >> 8);
            out[o++] = (byte) b; out[o++] = (byte) (b >> 8);
        }
        conn.sendAudio(out);
    }

    // what the page shows

    private boolean isWeb(UUID u) {
        Session o = sessions.get(u);
        return o != null && o.audioStarted && o.mode != null;
    }

    private boolean hasVoice(UUID u) {
        return modConnections.containsKey(u) || isWeb(u);
    }

    private void player(StringBuilder sb, UUID u, Integer blocks, Set<UUID> talking) {
        sb.append("{\"u\":\"").append(u).append("\",\"n\":").append(Json.str(names.getOrDefault(u, "Someone")))
          .append(",\"web\":").append(isWeb(u)).append(",\"t\":").append(talking.contains(u));
        if (blocks != null) sb.append(",\"d\":").append(blocks);
        sb.append('}');
    }

    void sendState(Session s, WebServer.WsConn conn, long now) {
        Set<UUID> talking = new HashSet<>();
        for (Source src : s.sources.values()) if (src.sender != null && now - src.last < 400) talking.add(src.sender);
        UUID myGroupId = groupOf.get(s.uuid);
        GroupInfo myGroup = groupById(myGroupId);
        Set<UUID> members = myGroup == null ? Set.of() : new HashSet<>(myGroup.members());

        StringBuilder sb = new StringBuilder("{\"type\":\"state\",\"frozen\":").append(frozen.test(s.uuid));
        if (myGroup != null) sb.append(",\"group\":{\"id\":\"").append(myGroup.id()).append("\",\"n\":").append(Json.str(myGroup.name())).append('}');
        else sb.append(",\"group\":null");

        // group members first
        sb.append(",\"members\":[");
        int n = 0;
        if (myGroup != null) {
            for (UUID m : myGroup.members()) {
                if (m.equals(s.uuid)) continue;
                if (n++ > 0) sb.append(',');
                player(sb, m, null, talking);
            }
        }
        // then players near you with voice chat, closest first
        sb.append("],\"near\":[");
        Pos me = positions.get(s.uuid);
        double range = defaultDistance();
        List<Object[]> near = new ArrayList<>();
        if (me != null) {
            for (Map.Entry<UUID, Pos> e : positions.entrySet()) {
                UUID u = e.getKey();
                if (u.equals(s.uuid) || members.contains(u) || !hasVoice(u)) continue;
                Pos p = e.getValue();
                if (!p.world().equals(me.world())) continue;
                double dx = p.x() - me.x(), dy = p.y() - me.y(), dz = p.z() - me.z();
                double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (d <= range) near.add(new Object[]{u, d});
            }
        }
        near.sort((a, b) -> Double.compare((double) a[1], (double) b[1]));
        n = 0;
        for (Object[] o : near) {
            if (n >= 30) break;
            if (n++ > 0) sb.append(',');
            player(sb, (UUID) o[0], (int) Math.round((double) o[1]), talking);
        }
        sb.append(']');

        // the group list: every time while the groups window is open, otherwise once in a while
        if (s.groupsOpen || s.tick % 48 == 0) {
            sb.append(",\"groups\":[");
            n = 0;
            for (GroupInfo g : groups) {
                if (g.hidden() && !g.id().equals(myGroupId)) continue;
                if (n++ > 0) sb.append(',');
                sb.append("{\"id\":\"").append(g.id()).append("\",\"n\":").append(Json.str(g.name())).append(",\"lock\":").append(g.locked()).append(",\"m\":[");
                int k = 0;
                for (UUID m : g.members()) {
                    if (k++ > 0) sb.append(',');
                    sb.append(Json.str(names.getOrDefault(m, "Someone")));
                }
                sb.append("]}");
            }
            sb.append(']');
        }
        sb.append('}');
        conn.sendText(sb.toString());
    }

    /** sends an update right away (after joining or leaving a group) */
    void pushState(Session s) {
        WebServer.WsConn c = s.conn;
        if (c != null && c.isOpen()) sendState(s, c, System.currentTimeMillis());
    }
}
