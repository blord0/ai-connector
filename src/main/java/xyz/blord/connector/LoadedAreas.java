package xyz.blord.connector;

import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Keeps areas loaded for clients. A chunk stays loaded until nobody needs it anymore, so clients cannot unload
 * each other's areas. Everything here runs on the main thread.
 */
final class LoadedAreas {
    private static final int MAX_CHUNKS = 4096;
    /** Areas of a client that ran no commands for this long are released, in case it crashed. */
    private static final long FORGET_MILLIS = 30 * 60_000;

    private static final int MAX_LOADING = 32;

    private record Spot(World world, int x, int z) {
    }

    private record Request(Area area, Spot spot) {
    }

    private static final class Area {
        final String client;
        final World world;
        final int total;
        final Set<Spot> loaded = new HashSet<>();
        boolean released;
        boolean failed;
        long lastUsed = System.currentTimeMillis();

        Area(String client, World world, int total) {
            this.client = client;
            this.world = world;
            this.total = total;
        }
    }

    record Progress(int loaded, int total, boolean failed) {
    }

    private final Plugin plugin;
    private final Map<String, Area> areas = new HashMap<>();
    private final Map<Spot, Integer> users = new HashMap<>();
    private final ArrayDeque<Request> waiting = new ArrayDeque<>();
    private int loading;

    LoadedAreas(Plugin plugin) {
        this.plugin = plugin;
    }

    /** Starts loading the chunks of a block area. Returns its id, or null if the client has too much loaded. */
    String load(String client, World world, int x0, int z0, int x1, int z1) {
        int cx0 = Math.min(x0, x1) >> 4, cx1 = Math.max(x0, x1) >> 4;
        int cz0 = Math.min(z0, z1) >> 4, cz1 = Math.max(z0, z1) >> 4;
        long count = (long) (cx1 - cx0 + 1) * (cz1 - cz0 + 1);
        long used = areas.values().stream().filter(a -> a.client.equals(client)).mapToLong(a -> a.total).sum();
        if (count > MAX_CHUNKS - used) {
            return null;
        }
        Area area = new Area(client, world, (int) count);
        String id = UUID.randomUUID().toString();
        areas.put(id, area);
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                waiting.add(new Request(area, new Spot(world, cx, cz)));
            }
        }
        return id;
    }

    /** Called every tick. Only a few chunks load at once, also after areas were released, so nobody can flood it. */
    void tick() {
        while (loading < MAX_LOADING && !waiting.isEmpty()) {
            Request request = waiting.poll();
            Area area = request.area();
            Spot spot = request.spot();
            if (area.released) {
                continue;
            }
            loading++;
            try {
                spot.world().getChunkAtAsync(spot.x(), spot.z()).whenComplete((chunk, error) -> {
                    loading--;
                    if (error != null || chunk == null) {
                        area.failed = true;
                    } else if (!area.released && plugin.isEnabled() && area.loaded.add(spot)
                            && users.merge(spot, 1, Integer::sum) == 1) {
                        spot.world().addPluginChunkTicket(spot.x(), spot.z(), plugin);
                    }
                });
            } catch (RuntimeException e) {
                loading--;
                area.failed = true;
                continue;
            }
        }
    }

    /** The world is being unloaded, so nothing in it can stay loaded. */
    void worldGone(World world) {
        releaseIf(a -> a.world == world);
    }

    /** Null if it is not an area of this client. */
    Progress progress(String client, String id) {
        Area area = areas.get(id);
        return area == null || !area.client.equals(client) ? null
                : new Progress(area.loaded.size(), area.total, area.failed);
    }

    boolean release(String client, String id) {
        Area area = areas.get(id);
        if (area == null || !area.client.equals(client)) {
            return false;
        }
        areas.remove(id);
        free(area);
        return true;
    }

    void releaseAll(String client) {
        releaseIf(a -> a.client.equals(client));
    }

    void releaseAll() {
        waiting.clear();
        releaseIf(a -> true);
    }

    void used(String client) {
        areas.values().stream().filter(a -> a.client.equals(client)).forEach(a -> a.lastUsed = System.currentTimeMillis());
    }

    void forgetOld() {
        long now = System.currentTimeMillis();
        releaseIf(a -> now - a.lastUsed > FORGET_MILLIS);
    }

    private void releaseIf(Predicate<Area> test) {
        for (Iterator<Area> i = areas.values().iterator(); i.hasNext(); ) {
            Area area = i.next();
            if (test.test(area)) {
                i.remove();
                free(area);
            }
        }
    }

    private void free(Area area) {
        area.released = true;
        waiting.removeIf(request -> request.area() == area);
        for (Spot spot : area.loaded) {
            if (users.merge(spot, -1, Integer::sum) <= 0) {
                users.remove(spot);
                spot.world().removePluginChunkTicket(spot.x(), spot.z(), plugin);
            }
        }
    }
}
