package com.yourname.sellplugin.gui;

import com.yourname.sellplugin.SellPlugin;
import com.yourname.sellplugin.manager.ConfigManager;
import com.yourname.sellplugin.manager.MultiplierManager;
import com.yourname.sellplugin.manager.MultiplierManager.LeaderboardEntry;
import com.yourname.sellplugin.util.NumberFormatter;
import com.yourname.sellplugin.util.Scheduler;
import com.yourname.sellplugin.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Top-sellers leaderboard GUI – full double-chest (54 slots).
 *
 * Rows 0-4 (slots 0-44): up to 36 player entries per page (4 rows × 9).
 * Row 5  (slots 45-53):  navigation bar.
 *   45 – Close
 *   48 – Previous page  (directly left of page indicator)
 *   49 – Page indicator
 *   50 – Next page      (directly right of page indicator)
 *
 * Each entry is a player-head ItemStack with:
 *   - Display name: rank + player name
 *   - Lore: total earnings
 *
 * Player head skins are set via SkullMeta#setOwningPlayer(OfflinePlayer).
 * The Minecraft client resolves and caches the actual texture, so the server
 * itself does not directly call the Mojang API per-request.
 * To further protect against any server-side profile lookups, heads are
 * scheduled with a 2-tick delay between each other.
 */
public class TopSellGUI implements InventoryHolder {

    private static final int SIZE          = 54;
    private static final int ENTRIES_PER_PAGE = 36; // rows 0-3 (4 × 9)

    public static final int SLOT_CLOSE = 45;
    public static final int SLOT_PREV  = 48;
    public static final int SLOT_INFO  = 49;
    public static final int SLOT_NEXT  = 50;

    // Shipped default, used only when the config key has been deleted outright.
    private static final List<String> DEFAULT_ENTRY_LORE = List.of(
            "<dark_gray>━━━━━━━━━━━━━━━━━━━",
            "<gray> ▸ Total earned: <green>${earned}",
            "<dark_gray>━━━━━━━━━━━━━━━━━━━"
    );

    private final Inventory inv;
    private final SellPlugin plugin;
    private final Player viewer;
    private final List<LeaderboardEntry> entries;
    private final int page; // 0-based

    /**
     * Builds the GUI from an already-computed leaderboard. Never touches disk, so it is safe on a
     * region thread; use {@link #openFor} to fetch the leaderboard off-thread first.
     */
    public TopSellGUI(SellPlugin plugin, Player viewer, List<LeaderboardEntry> entries, int page) {
        this.plugin  = plugin;
        this.viewer  = viewer;
        this.entries = entries;
        this.page    = page;

        ConfigManager cfg = plugin.getConfigManager();
        String title = cfg.getText("top-sell.title", "<dark_gray><bold>Top sellers");
        this.inv = Bukkit.createInventory(this, SIZE, title);
        populate();
    }

    /**
     * Builds the leaderboard on the async scheduler (it scans the data folder) and then opens the
     * GUI on the viewer's entity scheduler.
     */
    public static void openFor(SellPlugin plugin, Player viewer, int page) {
        plugin.getMultiplierManager().getLeaderboardAsync(entries ->
                Scheduler.runEntity(plugin, viewer, () -> {
                    if (!viewer.isOnline()) return;
                    new TopSellGUI(plugin, viewer, entries, page).open(viewer);
                }));
    }

    // ── Layout ───────────────────────────────────────────────────────────────

    private void populate() {
        ConfigManager cfg = plugin.getConfigManager();

        // Fill entire GUI with filler
        Material fillerMat = cfg.getFillerBlock();
        ItemStack bg = makeItem(fillerMat, " ", Collections.emptyList());
        for (int i = 0; i < SIZE; i++) inv.setItem(i, bg);

        // ── Player entries (rows 0-3) ────────────────────────────────────────
        int start = page * ENTRIES_PER_PAGE;
        int end   = Math.min(start + ENTRIES_PER_PAGE, entries.size());

        for (int i = start; i < end; i++) {
            final int slot = i - start;
            LeaderboardEntry entry = entries.get(i);
            int rank = i + 1;
            // Schedule each skull with a small staggered delay to avoid any
            // potential server-side profile look-up spikes (2 ticks apart).
            // Runs on the viewer's region thread so it is Folia-safe.
            Scheduler.runEntityLater(plugin, viewer, () -> {
                if (viewer.isOnline()) {
                    inv.setItem(slot, buildEntryHead(entry, rank));
                }
            }, (long) slot * 2L);
        }

        // ── Navigation bar (row 5) ──────────────────────────────────────────

        // Close button
        List<String> closeLore = cfg.getIconLore("topsell-close",
                List.of(cfg.getRawText("top-sell.close-lore", "<gray>Close the leaderboard.")));
        inv.setItem(SLOT_CLOSE, makeItem(
                cfg.getIconMaterial("topsell-close", Material.BARRIER),
                cfg.getIconName("topsell-close", "<red><bold>Close"),
                closeLore));

        // Previous page
        if (page > 0) {
            List<String> prevLore = cfg.getIconLore("prev-page",
                    List.of(cfg.getRawText("top-sell.prev-page-lore", "<gray>Previous page.")));
            inv.setItem(SLOT_PREV, makeItem(
                    cfg.getIconMaterial("prev-page", Material.ARROW),
                    cfg.getIconName("prev-page", "<yellow>← Previous"),
                    prevLore));
        }

        // Page indicator
        int totalPages = Math.max(1, (int) Math.ceil((double) entries.size() / ENTRIES_PER_PAGE));
        List<String> infoLore = Collections.singletonList(
                Text.legacy(Text.fill(cfg.getRawText("top-sell.total-players", "<gray>Total players: <white>{count}"),
                        "count", entries.size())));
        inv.setItem(SLOT_INFO, makeItem(
                cfg.getIconMaterial("page-indicator", Material.PAPER),
                Text.legacy(cfg.getRawText("top-sell.page-indicator", "<white>Page {page} / {total}")
                        .replace("{page}", String.valueOf(page + 1))
                        .replace("{total}", String.valueOf(totalPages))),
                infoLore));

        // Next page
        if ((page + 1) * ENTRIES_PER_PAGE < entries.size()) {
            List<String> nextLore = cfg.getIconLore("next-page",
                    List.of(cfg.getRawText("top-sell.next-page-lore", "<gray>Next page.")));
            inv.setItem(SLOT_NEXT, makeItem(
                    cfg.getIconMaterial("next-page", Material.ARROW),
                    cfg.getIconName("next-page", "<yellow>Next →"),
                    nextLore));
        }
    }

    // ── Entry head builder ───────────────────────────────────────────────────

    private ItemStack buildEntryHead(LeaderboardEntry entry, int rank) {
        ItemStack skull = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta  = (SkullMeta) skull.getItemMeta();
        if (meta == null) return skull;

        // Set skin (uses server's cached profile data; client fetches texture)
        // Built from the uuid/name already in the entry: Bukkit.getOfflinePlayer(..).getName() would
        // read playerdata from disk on the region thread.
        meta.setPlayerProfile(Bukkit.createProfile(entry.uuid,
                MultiplierManager.isUnknownName(entry.name) ? null : entry.name));

        // Display name: rank + player name
        String rankColour = rankColour(rank);
        meta.setDisplayName(Text.legacy(Text.fill(
                plugin.getConfigManager().getRawText("top-sell.entry-name", "{rank_color}#{rank} <white>{player}"),
                "rank", rank, "rank_color", rankColour, "player", entry.name)));

        List<String> lore = new ArrayList<>();
        for (String line : plugin.getConfigManager().getRawTextList("top-sell.entry-lore", DEFAULT_ENTRY_LORE)) {
            lore.add(Text.legacy(Text.fill(line,
                    "rank", rank, "rank_color", rankColour, "player", entry.name,
                    "earned", NumberFormatter.format(entry.totalEarnings))));
        }
        meta.setLore(lore);

        skull.setItemMeta(meta);
        return skull;
    }

    /** The colour tag a rank is drawn in, so a server can restyle the podium. */
    private String rankColour(int rank) {
        ConfigManager cfg = plugin.getConfigManager();
        if (rank == 1) return cfg.getRawText("top-sell.rank-color-first", "<gold>");
        if (rank == 2) return cfg.getRawText("top-sell.rank-color-second", "<gray>");
        if (rank == 3) return cfg.getRawText("top-sell.rank-color-third", "<dark_red>");
        return cfg.getRawText("top-sell.rank-color-other", "<white>");
    }

    // ── Navigation helpers ───────────────────────────────────────────────────

    public boolean hasPrevPage() { return page > 0; }

    public boolean hasNextPage() {
        return (page + 1) * ENTRIES_PER_PAGE < entries.size();
    }

    public TopSellGUI prevPage() {
        return new TopSellGUI(plugin, viewer, entries, page - 1);
    }

    public TopSellGUI nextPage() {
        return new TopSellGUI(plugin, viewer, entries, page + 1);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private ItemStack makeItem(Material mat, String name, List<String> lore) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            if (!lore.isEmpty()) meta.setLore(lore);
            item.setItemMeta(meta);
        }
        return item;
    }

    @Override
    public Inventory getInventory() {
        return inv;
    }

    public void open(Player p) {
        p.openInventory(inv);
    }
}
