package com.yourname.sellplugin.manager;

import com.yourname.sellplugin.SellPlugin;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import com.yourname.sellplugin.util.Scheduler;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public class MultiplierManager implements Listener {
    private final SellPlugin plugin;
    private final File dataFolder;

    // UUID -> (Category -> Money Earned). Concurrent: Folia region threads and the
    // async leaderboard build all touch it.
    private final Map<UUID, Map<String, Double>> cache = new ConcurrentHashMap<>();

    // UUID -> last known player name. Filled on join, from the data files and (async only)
    // from the server profile lookup, so a region thread never has to resolve a name from disk.
    private final Map<UUID, String> nameCache = new ConcurrentHashMap<>();

    // Totals/names parsed from the data files of players who are not in {@link #cache}.
    // Those files only change through this plugin (savePlayer), so they are parsed once.
    private final Map<UUID, DiskEntry> diskCache = new ConcurrentHashMap<>();

    // Leaderboard cache
    private volatile List<LeaderboardEntry> leaderboardCache = null;
    private volatile long leaderboardCacheTime = 0;
    private List<Consumer<List<LeaderboardEntry>>> leaderboardWaiters = null; // guarded by this
    private static final String UNKNOWN_NAME = "Unknown";
    private static final long LEADERBOARD_CACHE_TTL = 30_000L;

    public MultiplierManager(SellPlugin plugin) {
        this.plugin = plugin;
        this.dataFolder = new File(plugin.getDataFolder(), "data");
        if (!dataFolder.exists()) {
            dataFolder.mkdirs();
        }
        // Registered here rather than in SellPlugin#onEnable so a fix to this class does not
        // require rebuilding SellPlugin.class (the jar on Main carries a hand-patched copy of it).
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    /** Remembers the name of a joining player and warms their stats off the region thread. */
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        UUID uuid = e.getPlayer().getUniqueId();
        nameCache.put(uuid, e.getPlayer().getName());
        if (!cache.containsKey(uuid)) {
            Scheduler.runAsync(plugin, () -> {
                try {
                    cache.putIfAbsent(uuid, readStats(uuid));
                } catch (Exception ex) {
                    plugin.getLogger().warning("Could not preload sell stats for " + uuid + ": " + ex.getMessage());
                }
            });
        }
    }

    /** Synchronous load; only a fallback for a stats lookup that beats the async preload. */
    public void loadPlayer(UUID uuid) {
        cache.putIfAbsent(uuid, readStats(uuid));
    }

    private Map<String, Double> readStats(UUID uuid) {
        File file = new File(dataFolder, uuid.toString() + ".yml");
        Map<String, Double> stats = new ConcurrentHashMap<>();

        if (file.exists()) {
            YamlConfiguration config = YamlConfiguration.loadConfiguration(file);
            if (config.contains("stats")) {
                for (String category : config.getConfigurationSection("stats").getKeys(false)) {
                    stats.put(category, config.getDouble("stats." + category));
                }
            }
        }
        return stats;
    }

    public void savePlayer(UUID uuid) {
        Map<String, Double> stats = cache.get(uuid);
        if (stats == null || stats.isEmpty()) return;

        File file = new File(dataFolder, uuid.toString() + ".yml");
        YamlConfiguration config = new YamlConfiguration();

        for (Map.Entry<String, Double> entry : stats.entrySet()) {
            config.set("stats." + entry.getKey(), entry.getValue());
        }

        // Persist player name for the leaderboard
        String savedName = nameCache.get(uuid);
        if (savedName == null) {
            Player online = Bukkit.getPlayer(uuid);
            if (online != null) savedName = online.getName();
        }
        if (savedName == null) {
            // Not cached (never joined this session): only reached from saveAll() on disable,
            // never from a region thread.
            savedName = Bukkit.getOfflinePlayer(uuid).getName();
        }
        if (savedName != null) {
            config.set("name", savedName);
        }

        try {
            config.save(file);
        } catch (IOException e) {
            plugin.getLogger().severe("Failed to save data for " + uuid.toString());
        }

        leaderboardCache = null; // invalidate leaderboard cache
    }

    public void saveAll() {
        for (UUID uuid : cache.keySet()) {
            savePlayer(uuid);
        }
    }

    // -----------------------------------------------------------------------
    // Multiplier – geometric progression
    //
    //   cost[0]           = startMultiplier          (to reach 1.1x)
    //   cost[i]           = startMultiplier * factor^i
    //   cumulative[level] = sum of cost[0..level-1]
    //
    //   The returned value is stepped: 1.0, 1.1, 1.2, … up to maxMultiplier.
    // -----------------------------------------------------------------------
    public double getMultiplier(Player p, String category) {
        if (!plugin.getConfigManager().isMultipliersEnabled()) return 1.0;
        if (!cache.containsKey(p.getUniqueId())) loadPlayer(p.getUniqueId());

        double moneyEarned = cache.get(p.getUniqueId()).getOrDefault(category, 0.0);

        double start  = plugin.getConfigManager().getStartMultiplier();
        double factor = plugin.getConfigManager().getMultiplierFactor();
        double max    = plugin.getConfigManager().getMaxMultiplier();

        int maxLevel = (int) Math.round((max - 1.0) / 0.1);
        int level = 0;
        double cumulative = 0.0;
        double cost = start;

        while (level < maxLevel) {
            cumulative += cost;
            if (moneyEarned < cumulative) break;
            level++;
            cost *= factor;
        }

        return 1.0 + level * 0.1;
    }

    /**
     * Returns the player's effective multiplier for a category. Kept as a
     * distinct method (rather than inlining {@link #getMultiplier}) so callers
     * don't need to change; the daily-bonus component was removed.
     */
    public double getEffectiveMultiplier(Player p, String category) {
        return getMultiplier(p, category);
    }

    /**
     * Returns the cumulative money required to reach milestone {@code milestoneIndex}
     * (0-based). Index 0 = 1.0x (no cost). Index 1 = 1.1x (costs startMultiplier).
     */
    public double getCumulativeThreshold(int milestoneIndex) {
        if (milestoneIndex <= 0) return 0.0;
        double start  = plugin.getConfigManager().getStartMultiplier();
        double factor = plugin.getConfigManager().getMultiplierFactor();
        if (Math.abs(factor - 1.0) < 0.0001) {
            return start * milestoneIndex;
        }
        return start * (Math.pow(factor, milestoneIndex) - 1.0) / (factor - 1.0);
    }

    public void addEarnings(Player p, String category, double amount) {
        if (!cache.containsKey(p.getUniqueId())) loadPlayer(p.getUniqueId());

        Map<String, Double> stats = cache.get(p.getUniqueId());
        stats.merge(category, amount, Double::sum);

        leaderboardCache = null; // invalidate leaderboard cache
    }

    public Map<String, Double> getStats(Player p) {
        if (!cache.containsKey(p.getUniqueId())) loadPlayer(p.getUniqueId());
        return cache.get(p.getUniqueId());
    }

    /** Returns the total money earned in a specific category. */
    public double getMoneyEarned(Player p, String category) {
        if (!cache.containsKey(p.getUniqueId())) loadPlayer(p.getUniqueId());
        return cache.get(p.getUniqueId()).getOrDefault(category, 0.0);
    }

    // -----------------------------------------------------------------------
    // Leaderboard
    // -----------------------------------------------------------------------

    /**
     * Delivers the leaderboard to {@code callback}. If a fresh copy is cached the callback runs
     * immediately on the calling thread; otherwise the board is built on the async scheduler
     * (it reads every data file) and the callback runs on an async thread. Callers on a Folia
     * region thread must hop back to the entity/region scheduler inside the callback.
     */
    public void getLeaderboardAsync(Consumer<List<LeaderboardEntry>> callback) {
        long now = System.currentTimeMillis();
        List<LeaderboardEntry> cached = leaderboardCache;
        if (cached != null && (now - leaderboardCacheTime) < LEADERBOARD_CACHE_TTL) {
            callback.accept(cached);
            return;
        }
        synchronized (this) {
            if (leaderboardWaiters != null) { // a build is already running
                leaderboardWaiters.add(callback);
                return;
            }
            leaderboardWaiters = new ArrayList<>();
            leaderboardWaiters.add(callback);
        }
        Scheduler.runAsync(plugin, () -> {
            List<LeaderboardEntry> built;
            try {
                built = buildLeaderboard();
                leaderboardCache = built;
                leaderboardCacheTime = System.currentTimeMillis();
            } catch (Throwable t) {
                plugin.getLogger().warning("Could not build the top-sell leaderboard: " + t);
                built = Collections.emptyList();
            }
            List<Consumer<List<LeaderboardEntry>>> waiters;
            synchronized (this) {
                waiters = leaderboardWaiters;
                leaderboardWaiters = null;
            }
            for (Consumer<List<LeaderboardEntry>> w : waiters) {
                try {
                    w.accept(built);
                } catch (Throwable t) {
                    plugin.getLogger().warning("Top-sell leaderboard callback failed: " + t);
                }
            }
        });
    }

    /** Runs on an async thread only: lists the data folder and may load player data from disk. */
    private List<LeaderboardEntry> buildLeaderboard() {
        Map<UUID, Double> totals = new HashMap<>();
        Map<UUID, String> names  = new HashMap<>();

        // Add online/cached players first
        for (Map.Entry<UUID, Map<String, Double>> e : cache.entrySet()) {
            double total = e.getValue().values().stream().mapToDouble(Double::doubleValue).sum();
            totals.put(e.getKey(), total);
            String name = resolveName(e.getKey(), null);
            if (name != null) names.put(e.getKey(), name);
        }

        // Read remaining player files from disk (parsed once, then served from diskCache)
        if (dataFolder.exists()) {
            File[] files = dataFolder.listFiles((d, n) -> n.endsWith(".yml"));
            if (files != null) {
                for (File file : files) {
                    try {
                        UUID uuid = UUID.fromString(file.getName().replace(".yml", ""));
                        if (totals.containsKey(uuid)) continue;

                        DiskEntry de = diskCache.get(uuid);
                        if (de == null) {
                            YamlConfiguration cfg = YamlConfiguration.loadConfiguration(file);
                            double total = 0.0;
                            if (cfg.contains("stats")) {
                                for (String cat : cfg.getConfigurationSection("stats").getKeys(false)) {
                                    total += cfg.getDouble("stats." + cat);
                                }
                            }
                            de = new DiskEntry(total, cfg.getString("name"));
                            diskCache.put(uuid, de);
                        }
                        totals.put(uuid, de.total);

                        String name = resolveName(uuid, de.name);
                        if (name != null) names.put(uuid, name);
                    } catch (IllegalArgumentException ignored) {
                        // file name isn't a valid UUID – skip
                    }
                }
            }
        }

        List<LeaderboardEntry> entries = new ArrayList<>();
        for (Map.Entry<UUID, Double> e : totals.entrySet()) {
            String name = names.getOrDefault(e.getKey(), UNKNOWN_NAME);
            entries.add(new LeaderboardEntry(e.getKey(), name, e.getValue()));
        }
        entries.sort((a, b) -> Double.compare(b.totalEarnings, a.totalEarnings));
        return entries;
    }

    /** Async only. Order: join-time cache, name stored in the data file, then the server's lookup. */
    private String resolveName(UUID uuid, String fileName) {
        String name = nameCache.get(uuid);
        if (name != null) return name;
        if (fileName != null) {
            nameCache.put(uuid, fileName);
            return fileName;
        }
        // May read playerdata from disk: acceptable here because we are on the async scheduler.
        name = Bukkit.getOfflinePlayer(uuid).getName();
        if (name != null) nameCache.put(uuid, name);
        return name;
    }

    private static final class DiskEntry {
        final double total;
        final String name;
        DiskEntry(double total, String name) { this.total = total; this.name = name; }
    }

    public static boolean isUnknownName(String name) {
        return UNKNOWN_NAME.equals(name);
    }

    // -----------------------------------------------------------------------
    // Inner classes
    // -----------------------------------------------------------------------

    public static class LeaderboardEntry {
        public final UUID uuid;
        public final String name;
        public final double totalEarnings;

        public LeaderboardEntry(UUID uuid, String name, double totalEarnings) {
            this.uuid = uuid;
            this.name = name;
            this.totalEarnings = totalEarnings;
        }
    }
}
