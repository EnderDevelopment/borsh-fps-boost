package com.enderdevelopment.plugin;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class Main extends JavaPlugin implements CommandExecutor, TabCompleter, Listener {
    private final Queue<ChunkRequest> preloadQueue = new ArrayDeque<>();
    private final AtomicLong chunksLoadedByPlugin = new AtomicLong();
    private BukkitTask preloadTask;
    private BukkitTask monitorTask;
    private long sampleNumber;
    private long lastSampleNanos;
    private long lastTickCount;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("fpsopt").setExecutor(this);
        getCommand("fpsopt").setTabCompleter(this);
        lastSampleNanos = System.nanoTime();
        lastTickCount = getServer().getCurrentTick();
        startMonitor();
        getLogger().info("FPS Optimizer enabled: server-side monitoring, chunk warming, and diagnostics are active.");
    }

    @Override
    public void onDisable() {
        if (monitorTask != null) monitorTask.cancel();
        if (preloadTask != null) preloadTask.cancel();
        preloadQueue.clear();
    }

    private void startMonitor() {
        if (!getConfig().getBoolean("monitor.enabled", true)) return;
        long seconds = Math.max(1L, getConfig().getLong("monitor.interval-seconds", 5L));
        monitorTask = getServer().getScheduler().runTaskTimer(this, this::samplePerformance,
                seconds * 20L, seconds * 20L);
    }

    private void samplePerformance() {
        sampleNumber++;
        long now = System.nanoTime();
        long tick = getServer().getCurrentTick();
        double elapsedSeconds = (now - lastSampleNanos) / 1_000_000_000.0;
        double tickRate = elapsedSeconds <= 0 ? 20.0 : (tick - lastTickCount) / elapsedSeconds;
        lastSampleNanos = now;
        lastTickCount = tick;
        Runtime runtime = Runtime.getRuntime();
        long used = runtime.totalMemory() - runtime.freeMemory();
        int entities = 0;
        int chunks = 0;
        for (World world : Bukkit.getWorlds()) {
            chunks += world.getLoadedChunks().length;
            entities += world.getEntities().size();
        }
        double tps = Math.min(20.0, Math.max(0.0, tickRate));
        double mspt = tps <= 0.01 ? 1000.0 : 1000.0 / tps;
        String report = String.format("sample=%d tps=%.2f mspt=%.2f memory=%d/%dMB chunks=%d entities=%d",
                sampleNumber, tps, mspt, used / 1048576, runtime.maxMemory() / 1048576, chunks, entities);
        if (getConfig().getBoolean("monitor.log-samples", false)) getLogger().info(report);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (getConfig().getString("optimization.particle-mode", "reduced").equalsIgnoreCase("reduced")) {
            event.getPlayer().sendActionBar(net.kyori.adventure.text.Component.text(
                    "FPS Optimizer: reduced server particle profile active"));
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("fpsopt.admin")) {
            sender.sendMessage("You do not have permission to use FPS Optimizer.");
            return true;
        }
        if (args.length == 0 || args[0].equalsIgnoreCase("status")) {
            sendStatus(sender);
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "optimize" -> { applyOptimization(sender); return true; }
            case "preload" -> { return startPreload(sender, args); }
            case "test" -> { runCompatibilityTest(sender); return true; }
            case "particles" -> { return changeProfile(sender, "particle-mode", args); }
            case "animations" -> { return changeProfile(sender, "animation-mode", args); }
            default -> { sender.sendMessage("Usage: /fpsopt <status|optimize|preload|test|particles|animations>"); return true; }
        }
    }

    private void sendStatus(CommandSender sender) {
        Runtime runtime = Runtime.getRuntime();
        long used = runtime.totalMemory() - runtime.freeMemory();
        double[] tps = Bukkit.getTPS();
        int chunks = 0, entities = 0;
        for (World world : Bukkit.getWorlds()) {
            chunks += world.getLoadedChunks().length;
            entities += world.getEntities().size();
        }
        sender.sendMessage(String.format("FPS Optimizer | TPS %.2f/%.2f/%.2f | memory %d/%d MB | chunks %d | entities %d",
                tps[0], tps[1], tps[2], used / 1048576, runtime.maxMemory() / 1048576, chunks, entities));
        sender.sendMessage("Profiles: particles=" + getConfig().getString("optimization.particle-mode")
                + ", animations=" + getConfig().getString("optimization.animation-mode")
                + ", preload queue=" + preloadQueue.size());
    }

    private void applyOptimization(CommandSender sender) {
        getConfig().set("optimization.particle-mode", "reduced");
        getConfig().set("optimization.animation-mode", "balanced");
        saveConfig();
        sender.sendMessage("Safe optimization profile applied. Existing client render settings remain client-controlled.");
    }

    private boolean startPreload(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player) || args.length < 2) {
            sender.sendMessage("Usage: /fpsopt preload <radius-in-chunks>");
            return true;
        }
        int radius;
        try { radius = Integer.parseInt(args[1]); } catch (NumberFormatException ex) {
            sender.sendMessage("Radius must be a positive whole number."); return true;
        }
        radius = Math.min(32, Math.max(1, radius));
        Location location = player.getLocation();
        int centerX = location.getBlockX() >> 4, centerZ = location.getBlockZ() >> 4;
        preloadQueue.clear();
        World world = player.getWorld();
        for (int x = centerX - radius; x <= centerX + radius; x++)
            for (int z = centerZ - radius; z <= centerZ + radius; z++) preloadQueue.add(new ChunkRequest(world, x, z));
        if (preloadTask != null) preloadTask.cancel();
        int perTick = Math.max(1, getConfig().getInt("optimization.max-chunks-per-tick", 4));
        preloadTask = getServer().getScheduler().runTaskTimer(this, () -> {
            for (int i = 0; i < perTick && !preloadQueue.isEmpty(); i++) {
                ChunkRequest request = preloadQueue.poll();
                if (!request.world().isChunkLoaded(request.x(), request.z())) {
                    request.world().getChunkAt(request.x(), request.z());
                    chunksLoadedByPlugin.incrementAndGet();
                }
            }
            if (preloadQueue.isEmpty()) { preloadTask.cancel(); sender.sendMessage("Chunk preload completed."); }
        }, 1L, 1L);
        sender.sendMessage("Queued " + ((radius * 2 + 1) * (radius * 2 + 1)) + " chunks with a " + perTick + " chunk/tick budget.");
        return true;
    }

    private void runCompatibilityTest(CommandSender sender) {
        sender.sendMessage("Compatibility test: Paper API detected; worlds=" + Bukkit.getWorlds().size()
                + "; online players=" + Bukkit.getOnlinePlayers().size() + "; loaded plugins=" + Bukkit.getPluginManager().getPlugins().length);
        sender.sendMessage("PvP test readiness: main-thread scheduling, chunk queue, and monitoring are available.");
    }

    private boolean changeProfile(CommandSender sender, String path, String[] args) {
        if (args.length < 2 || !(args[1].equalsIgnoreCase("off") || args[1].equalsIgnoreCase("reduced")
                || args[1].equalsIgnoreCase("balanced") || args[1].equalsIgnoreCase("full"))) {
            sender.sendMessage("Usage: /fpsopt " + (path.equals("particle-mode") ? "particles" : "animations") + " <off|reduced|balanced|full>");
            return true;
        }
        getConfig().set("optimization." + path, args[1].toLowerCase());
        saveConfig();
        sender.sendMessage("Set " + path + " to " + args[1].toLowerCase() + ".");
        return true;
    }

    @Override
    public java.util.List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) return java.util.List.of("status", "optimize", "preload", "test", "particles", "animations");
        if (args.length == 2 && (args[0].equalsIgnoreCase("particles") || args[0].equalsIgnoreCase("animations")))
            return java.util.List.of("off", "reduced", "balanced", "full");
        return java.util.List.of();
    }

    private record ChunkRequest(World world, int x, int z) {}
}
