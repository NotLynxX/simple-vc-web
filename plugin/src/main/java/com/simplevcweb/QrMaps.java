package com.simplevcweb;

import com.simplevcweb.qr.QrCode;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;
import org.bukkit.persistence.PersistentDataType;

import java.awt.Color;
import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** gives players a map with a qr code of their voice link (bedrock players can't click links) */
final class QrMaps {
    private final SimpleVCWeb plugin;
    final NamespacedKey key;
    /** map ids we made. we reuse them so the world doesn't fill up with map files */
    private final List<Integer> pool = new ArrayList<>();
    private final Deque<Integer> free = new ArrayDeque<>();
    private final Map<UUID, Integer> given = new HashMap<>();
    private final Map<UUID, String> givenLink = new HashMap<>();
    private final File file;

    QrMaps(SimpleVCWeb plugin) {
        this.plugin = plugin;
        this.key = new NamespacedKey(plugin, "qr");
        this.file = new File(plugin.getDataFolder(), "qr-maps.yml");
        if (file.exists()) {
            var y = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(file);
            for (int id : y.getIntegerList("map-ids")) { pool.add(id); free.add(id); }
        }
    }

    private void save() {
        var y = new org.bukkit.configuration.file.YamlConfiguration();
        y.set("map-ids", pool);
        try { y.save(file); } catch (Exception e) { plugin.getLogger().warning("Couldn't save qr-maps.yml: " + e); }
    }

    boolean isQr(ItemStack it) {
        if (it == null || it.getType() != Material.FILLED_MAP || !it.hasItemMeta()) return false;
        ItemMeta m = it.getItemMeta();
        return m != null && m.getPersistentDataContainer().has(key, PersistentDataType.STRING);
    }

    private MapView acquire(World world) {
        while (!free.isEmpty()) {
            int id = free.poll();
            MapView v = Bukkit.getMap(id);
            if (v != null) return v;
            pool.remove((Integer) id);
        }
        MapView v = Bukkit.createMap(world);
        pool.add(v.getId());
        save();
        return v;
    }

    /** puts the qr map in the hotbar (or any free slot). false if there's no room */
    boolean give(Player p, String link, String code) {
        if (link.equals(givenLink.get(p.getUniqueId())) && has(p)) return true;
        take(p);
        PlayerInventory inv = p.getInventory();
        int slot = -1;
        for (int i = 0; i < 9; i++) if (empty(inv.getItem(i))) { slot = i; break; }
        if (slot < 0) slot = inv.firstEmpty();
        if (slot < 0 || slot > 35) return false;

        MapView view = acquire(p.getWorld());
        for (MapRenderer r : new ArrayList<>(view.getRenderers())) view.removeRenderer(r);
        view.addRenderer(new QrRenderer(link, code));
        view.setTrackingPosition(false);
        view.setUnlimitedTracking(false);

        ItemStack map = new ItemStack(Material.FILLED_MAP);
        MapMeta meta = (MapMeta) map.getItemMeta();
        meta.setMapView(view);
        meta.displayName(Component.text("Voice chat QR code", NamedTextColor.GREEN).decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
                Component.text("Scan it with your phone's camera", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("to open voice chat. It goes away", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("once you're set up.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)));
        meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, link);
        map.setItemMeta(meta);
        inv.setItem(slot, map);
        if (slot < 9) inv.setHeldItemSlot(slot);
        given.put(p.getUniqueId(), view.getId());
        givenLink.put(p.getUniqueId(), link);
        return true;
    }

    private static boolean empty(ItemStack it) {
        return it == null || it.getType() == Material.AIR || it.getAmount() <= 0;
    }

    boolean has(Player p) {
        for (ItemStack it : p.getInventory().getContents()) if (isQr(it)) return true;
        return false;
    }

    /** takes every qr map away and frees its map id */
    void take(Player p) {
        PlayerInventory inv = p.getInventory();
        ItemStack[] contents = inv.getContents();
        for (int i = 0; i < contents.length; i++) if (isQr(contents[i])) inv.setItem(i, null);
        if (isQr(p.getItemOnCursor())) p.setItemOnCursor(null);
        release(p.getUniqueId());
    }

    void release(UUID u) {
        Integer id = given.remove(u);
        givenLink.remove(u);
        if (id != null && !free.contains(id)) free.add(id);
    }

    /** draws the qr code once */
    static final class QrRenderer extends MapRenderer {
        private final String text, code;
        private boolean drawn;

        QrRenderer(String text, String code) {
            super(false);
            this.text = text;
            this.code = code;
        }

        @Override
        public void render(MapView map, MapCanvas canvas, Player player) {
            if (drawn) return;
            drawn = true;
            QrCode qr = QrCode.encodeText(text, QrCode.Ecc.LOW);
            int n = qr.size;
            boolean withCode = code != null && !code.isEmpty();
            int scale = Math.max(1, (withCode ? 112 : 128) / (n + 4));
            int off = (128 - n * scale) / 2;
            int top = withCode ? Math.max(4, (112 - n * scale) / 2) : off;
            for (int x = 0; x < 128; x++) for (int y = 0; y < 128; y++) canvas.setPixelColor(x, y, Color.WHITE);
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    if (!qr.getModule(x, y)) continue;
                    for (int dy = 0; dy < scale; dy++) for (int dx = 0; dx < scale; dx++) canvas.setPixelColor(off + x * scale + dx, top + y * scale + dy, Color.BLACK);
                }
            }
            if (withCode) {
                String label = "Code: " + code;
                int w = org.bukkit.map.MinecraftFont.Font.getWidth(label);
                canvas.drawText(Math.max(0, (128 - w) / 2), top + n * scale + 4, org.bukkit.map.MinecraftFont.Font, label);
            }
        }
    }
}
