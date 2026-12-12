package org.openfiesta.storage;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

public final class FiestaStorageHelper extends JavaPlugin implements Listener {
    private static final long ACCESS_FLUSH_TICKS = 300;
    private static final long SNAPSHOT_INTERVAL_TICKS = 10;
    private static final int MAX_ACCESS_BATCH = 256;
    private static final int MAX_LOADED_REGIONS = 8192;
    private final Map<Region, Long> accesses = new ConcurrentHashMap<>();
    private final Map<Region, Long> recallQueuedAt = new ConcurrentHashMap<>();
    private final LoadedRegionTracker loadedRegions = new LoadedRegionTracker();
    private final AtomicLong lastWarning = new AtomicLong();
    private volatile Set<Region> blocked = Set.of();
    private ThreadPoolExecutor io;
    private UnixJsonClient client;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Path socket = Path.of(getConfig().getString("socket", "/run/fiesta-storage/helper.sock"));
        long timeoutMillis = Math.max(50, Math.min(2000, getConfig().getLong("request-timeout-ms", 500)));
        this.client = new UnixJsonClient(socket, Duration.ofMillis(timeoutMillis));
        this.io = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), task -> {
                    Thread thread = new Thread(task, "FiestaStorageHelper-IPC");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        Bukkit.getPluginManager().registerEvents(this, this);
        for (World world : Bukkit.getWorlds()) {
            String dimension = dimension(world);
            if (dimension == null) {
                continue;
            }
            for (Chunk chunk : world.getLoadedChunks()) {
                loadedRegions.loaded(dimension, chunk.getX(), chunk.getZ());
            }
        }
        Bukkit.getScheduler().runTaskTimer(this, this::submitPlayerSnapshot, 1, SNAPSHOT_INTERVAL_TICKS);
        Bukkit.getScheduler().runTaskTimer(this, this::submitAccessBatch, ACCESS_FLUSH_TICKS, ACCESS_FLUSH_TICKS);
        getLogger().info("Storage reporting is enabled; remote-region safety still depends on the daemon and mounted region filesystem.");
    }

    @Override
    public void onDisable() {
        if (io != null) {
            io.shutdownNow();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChunkLoad(ChunkLoadEvent event) {
        String dimension = dimension(event.getWorld());
        if (dimension == null) {
            return;
        }
        Region region = new Region(dimension, Math.floorDiv(event.getChunk().getX(), 32), Math.floorDiv(event.getChunk().getZ(), 32));
        accesses.merge(region, System.currentTimeMillis(), Math::max);
        loadedRegions.loaded(dimension, event.getChunk().getX(), event.getChunk().getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChunkUnload(ChunkUnloadEvent event) {
        String dimension = dimension(event.getWorld());
        if (dimension != null) {
            loadedRegions.unloaded(dimension, event.getChunk().getX(), event.getChunk().getZ());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        guardEntry(event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        guardEntry(event);
    }

    private void guardEntry(PlayerMoveEvent event) {
        Location to = event.getTo();
        if (to == null || to.getWorld() == null || event.getFrom().getWorld() == null) {
            return;
        }
        String dimension = dimension(to.getWorld());
        if (dimension == null) {
            return;
        }
        Region target = regionAt(dimension, to);
        if (!blocked.contains(target)) {
            return;
        }
        event.setCancelled(true);
        event.getPlayer().sendActionBar(Component.text("Loading distant region. Please wait."));
        requestRecall(target);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("fstorage")) {
            return false;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("status")) {
            request(sender, new JsonObject(), "status");
            return true;
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("pin")) {
            if (!(sender.isOp() || sender.hasPermission("fiestastorage.admin"))) {
                sender.sendMessage(Component.text("You do not have permission to pin regions."));
                return true;
            }
            String dimension = normalizeDimension(args[1]);
            if (dimension == null) {
                sender.sendMessage(Component.text("Use overworld, nether, or end."));
                return true;
            }
            try {
                JsonObject body = new JsonObject();
                body.addProperty("op", "pin");
                body.addProperty("dimension", dimension);
                body.addProperty("region_x", Integer.parseInt(args[2]));
                body.addProperty("region_z", Integer.parseInt(args[3]));
                request(sender, body, "Region pin request");
            } catch (NumberFormatException exception) {
                sender.sendMessage(Component.text("Region coordinates must be whole numbers."));
            }
            return true;
        }
        sender.sendMessage(Component.text("Usage: /fstorage status or /fstorage pin <dimension> <region-x> <region-z>"));
        return true;
    }

    private void submitPlayerSnapshot() {
        JsonObject request = new JsonObject();
        request.addProperty("op", "players");
        request.addProperty("sent_at_ms", System.currentTimeMillis());
        JsonArray players = new JsonArray();
        for (Player player : Bukkit.getOnlinePlayers()) {
            String dimension = dimension(player.getWorld());
            if (dimension == null) {
                continue;
            }
            Location location = player.getLocation();
            Vector velocity = player.getVelocity();
            JsonObject position = new JsonObject();
            position.addProperty("dimension", dimension);
            position.addProperty("x", location.getX());
            position.addProperty("y", location.getY());
            position.addProperty("z", location.getZ());
            position.addProperty("vx", velocity.getX());
            position.addProperty("vz", velocity.getZ());
            players.add(position);
        }
        request.add("players", players);
        List<LoadedRegionTracker.Region> loaded = loadedRegions.snapshot();
        boolean complete = loaded.size() <= MAX_LOADED_REGIONS;
        request.addProperty("loaded_regions_complete", complete);
        if (complete) {
            JsonArray regions = new JsonArray();
            for (LoadedRegionTracker.Region region : loaded) {
                JsonObject item = new JsonObject();
                item.addProperty("dimension", region.dimension());
                item.addProperty("region_x", region.x());
                item.addProperty("region_z", region.z());
                regions.add(item);
            }
            request.add("loaded_regions", regions);
        }
        enqueue(() -> {
            JsonObject response = requireOk(client.request(request));
            if (!response.has("blocked_regions") || !response.get("blocked_regions").isJsonArray()) {
                warn("Storage daemon response omitted blocked_regions; the Paper movement guard is stale.");
                return;
            }
            Set<Region> next = new HashSet<>();
            for (JsonElement element : response.getAsJsonArray("blocked_regions")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject item = element.getAsJsonObject();
                String dimension = normalizeDimension(stringField(item, "dimension"));
                if (dimension == null || !item.has("region_x") || !item.has("region_z")) {
                    continue;
                }
                next.add(new Region(dimension, item.get("region_x").getAsInt(), item.get("region_z").getAsInt()));
            }
            blocked = Set.copyOf(next);
        });
    }

    private void submitAccessBatch() {
        JsonArray batch = new JsonArray();
        for (Map.Entry<Region, Long> entry : accesses.entrySet()) {
            if (batch.size() >= MAX_ACCESS_BATCH) {
                break;
            }
            if (!accesses.remove(entry.getKey(), entry.getValue())) {
                continue;
            }
            JsonObject item = new JsonObject();
            item.addProperty("dimension", entry.getKey().dimension());
            item.addProperty("region_x", entry.getKey().x());
            item.addProperty("region_z", entry.getKey().z());
            item.addProperty("last_accessed_ms", entry.getValue());
            batch.add(item);
        }
        if (batch.isEmpty()) {
            return;
        }
        JsonObject request = new JsonObject();
        request.addProperty("op", "access");
        request.add("regions", batch);
        boolean submitted = enqueue(() -> {
            try {
                requireOk(client.request(request));
            } catch (IOException exception) {
                for (JsonElement element : batch) {
                    JsonObject item = element.getAsJsonObject();
                    Region region = new Region(item.get("dimension").getAsString(), item.get("region_x").getAsInt(), item.get("region_z").getAsInt());
                    accesses.merge(region, item.get("last_accessed_ms").getAsLong(), Math::max);
                }
                throw exception;
            }
        });
        if (!submitted) {
            for (JsonElement element : batch) {
                JsonObject item = element.getAsJsonObject();
                Region region = new Region(item.get("dimension").getAsString(), item.get("region_x").getAsInt(), item.get("region_z").getAsInt());
                accesses.merge(region, item.get("last_accessed_ms").getAsLong(), Math::max);
            }
        }
    }

    private void requestRecall(Region region) {
        long now = System.currentTimeMillis();
        AtomicBoolean shouldRequest = new AtomicBoolean();
        recallQueuedAt.compute(region, (key, previous) -> {
            if (previous == null || now - previous >= 2000) {
                shouldRequest.set(true);
                return now;
            }
            return previous;
        });
        if (!shouldRequest.get()) {
            return;
        }
        JsonObject request = new JsonObject();
        request.addProperty("op", "recall");
        request.addProperty("dimension", region.dimension());
        request.addProperty("region_x", region.x());
        request.addProperty("region_z", region.z());
        enqueue(() -> requireOk(client.request(request)));
    }

    private void request(CommandSender sender, JsonObject body, String label) {
        if (!body.has("op")) {
            body.addProperty("op", "status");
        }
        boolean submitted = enqueue(() -> {
            try {
                JsonObject response = requireOk(client.request(body));
                String message = response.has("message") ? response.get("message").getAsString() : label + ": " + response.get("ok").getAsBoolean();
                Bukkit.getScheduler().runTask(this, () -> sendIfAvailable(sender, message));
            } catch (IOException exception) {
                Bukkit.getScheduler().runTask(this, () -> sendIfAvailable(sender, "Storage daemon unavailable. Try again later."));
                throw exception;
            }
        });
        if (!submitted) {
            sender.sendMessage(Component.text("Storage helper is busy. Try again shortly."));
        }
    }

    private static void sendIfAvailable(CommandSender sender, String message) {
        if (sender instanceof Player player && !player.isOnline()) {
            return;
        }
        sender.sendMessage(Component.text(message));
    }

    private boolean enqueue(IoAction action) {
        try {
            io.execute(() -> {
                try {
                    action.run();
                } catch (IOException | RuntimeException exception) {
                    warn("Storage daemon is unavailable; regionfs remains the required safety barrier.");
                }
            });
            return true;
        } catch (RejectedExecutionException exception) {
            warn("Storage IPC queue is busy; a helper update was skipped.");
            return false;
        }
    }

    private void warn(String message) {
        long now = System.currentTimeMillis();
        long previous = lastWarning.get();
        if (now - previous >= 30_000 && lastWarning.compareAndSet(previous, now)) {
            getLogger().warning(message);
        }
    }

    private static JsonObject requireOk(JsonObject response) throws IOException {
        if (!response.has("ok") || !response.get("ok").getAsBoolean()) {
            String reason = response.has("error") ? response.get("error").getAsString() : "request rejected";
            throw new IOException("storage daemon rejected request: " + reason);
        }
        return response;
    }

    private static Region regionAt(String dimension, Location location) {
        return new Region(dimension, Math.floorDiv(location.getBlockX(), 512), Math.floorDiv(location.getBlockZ(), 512));
    }

    private static String dimension(World world) {
        return normalizeDimension(world.getKey().toString());
    }

    private static String normalizeDimension(String value) {
        return switch (value.toLowerCase()) {
            case "overworld", "minecraft:overworld" -> "overworld";
            case "nether", "minecraft:the_nether" -> "nether";
            case "end", "minecraft:the_end" -> "end";
            default -> null;
        };
    }

    private static String stringField(JsonObject object, String name) {
        return object.has(name) && object.get(name).isJsonPrimitive() ? object.get(name).getAsString() : "";
    }

    private record Region(String dimension, int x, int z) {}

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }
}
