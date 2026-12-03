package xyz.blord.connector;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;

import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.plugin.IllegalPluginAccessException;

import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** The HTTPS server. Nothing is read or answered without the token. */
final class ConnectorServer {
    private static final int MAX_BODY = 1024 * 1024;
    private static final int MAX_FAILURES = 10;
    private static final long BLOCK_MILLIS = 5 * 60_000;
    private static final long MAX_WAIT_SECONDS = 25;
    private static final Set<String> KINDS = Set.of("region", "entities", "poi");

    private static final int MAX_BATCH = 2000;
    private static final int MAX_MESSAGE = 2000;
    private static final int MAX_CHECKS = 200;
    private static final int MAX_REQUESTS = 32;
    private static final long MAX_REGION = 512L * 1024 * 1024;

    private record Failures(int count, long since) {
    }

    private final ConnectorPlugin plugin;
    private final Credentials credentials;
    private final EventLog events;
    private final Set<InetAddress> allowedIps;
    private final boolean regionDownload;
    private final HttpsServer http;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Failures> failures = new ConcurrentHashMap<>();
    private final Gson gson = new GsonBuilder().serializeNulls().create();
    private final Map<String, Semaphore> open = new ConcurrentHashMap<>();
    /** When each token last asked for something, to tell which agents are connected. */
    private final Map<String, Long> seen = new ConcurrentHashMap<>();
    /** Tokens turned off in the console until the server stops: they get nothing, but stay connected. */
    private final Set<String> disabled = ConcurrentHashMap.newKeySet();
    private final Semaphore downloads = new Semaphore(2);
    private long lastFailureLog;
    private int unloggedFailures;

    ConnectorServer(ConnectorPlugin plugin, Credentials credentials, EventLog events, String bind, int port,
                    Set<String> allowedIps, boolean regionDownload) throws IOException {
        this.plugin = plugin;
        this.credentials = credentials;
        this.events = events;
        this.allowedIps = allowedIps.stream().map(InetAddress::ofLiteral).collect(Collectors.toSet());
        this.regionDownload = regionDownload;
        // drop clients that connect and then send nothing
        setDefaultProperty("sun.net.httpserver.maxReqTime", "15");
        setDefaultProperty("jdk.httpserver.maxConnections", "128");
        setDefaultProperty("sun.net.httpserver.nodelay", "true");
        http = HttpsServer.create(new InetSocketAddress(bind, port), 0);
        http.setHttpsConfigurator(new HttpsConfigurator(credentials.tls()) {
            @Override
            public void configure(HttpsParameters params) {
                SSLParameters ssl = getSSLContext().getDefaultSSLParameters();
                ssl.setProtocols(new String[]{"TLSv1.3"});
                params.setSSLParameters(ssl);
            }
        });
        http.setExecutor(threads);
        http.createContext("/", this::handle);
    }

    void start() {
        http.start();
    }

    void stop() {
        http.stop(2); // time to answer those waiting for events, so they hear about the shutdown
        threads.shutdownNow();
    }

    private void handle(HttpExchange exchange) {
        try (exchange) {
            route(exchange);
        }
    }

    private void route(HttpExchange exchange) {
        String client = null;
        try {
            client = authorize(exchange);
            if (client == null) {
                return;
            }
            seen.put(client, System.currentTimeMillis());
            Semaphore requests = open.computeIfAbsent(client, name -> new Semaphore(MAX_REQUESTS));
            if (!requests.tryAcquire()) {
                error(exchange, 503, "too many requests at once");
                return;
            }
            try {
                route(exchange, client);
            } finally {
                requests.release();
            }
        } catch (CancellationException e) {
            if (client != null && disabled.contains(client)) {
                error(exchange, 403, "you were turned off in the server console");
            } else {
                error(exchange, 401, "the token was removed or turned off");
            }
        } catch (InterruptedException e) {
            error(exchange, 503, "the server is stopping; the command may or may not have run");
            Thread.currentThread().interrupt();
        } catch (IllegalPluginAccessException e) {
            error(exchange, 503, "the server is stopping");
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException | JsonParseException e) {
            error(exchange, 400, "bad request");
        } catch (TimeoutException e) {
            error(exchange, 504, "the server is too busy; the command may or may not have run");
        } catch (IOException e) {
            // the client went away
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IllegalArgumentException) {
                error(exchange, 400, "bad request");
                return;
            }
            if (e.getCause() instanceof CancellationException) {
                if (client != null && disabled.contains(client)) {
                    error(exchange, 403, "you were turned off in the server console");
                } else {
                    error(exchange, 401, "the token was removed or turned off");
                }
                return;
            }
            if (e.getCause() instanceof IllegalPluginAccessException) {
                error(exchange, 503, "the server is stopping");
                return;
            }
            plugin.getSLF4JLogger().warn("Request failed", e);
            error(exchange, 500, "request failed, see the server log");
        } catch (Exception e) {
            plugin.getSLF4JLogger().warn("Request failed", e);
            error(exchange, 500, "request failed, see the server log");
        }
    }

    private void route(HttpExchange exchange, String client) throws Exception {
        String route = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
        // events still answer (with nothing), so its listener keeps running and it shows up for enable
        if (disabled.contains(client) && !route.equals("GET /v1/events")) {
            error(exchange, 403, "you were turned off in the server console");
            return;
        }
        switch (route) {
            case "GET /v1/status" -> reply(exchange, 200, plugin.status(client, still(exchange, client)));
            case "POST /v1/command" -> command(exchange, client);
            case "POST /v1/say" -> say(exchange, client);
            case "POST /v1/can" -> can(exchange, client);
            case "POST /v1/load" -> load(exchange, client);
            case "POST /v1/loaded" -> loaded(exchange, client);
            case "POST /v1/unload" -> unload(exchange, client);
            case "GET /v1/events" -> events(exchange, client);
            case "GET /v1/region" -> region(exchange, client);
            default -> error(exchange, 404, "no such route");
        }
    }

    /** Whose token was used, or null after refusing the request. */
    private String authorize(HttpExchange exchange) {
        InetAddress address = exchange.getRemoteAddress().getAddress();
        if (!allowedIps.isEmpty() && !allowedIps.contains(address)) {
            error(exchange, 403, "address not allowed");
            return null;
        }
        String ip = address.getHostAddress();
        // the right token always works, so nobody can lock the owner out by guessing
        String client = credentials.tokens().owner(exchange.getRequestHeaders().getFirst("Authorization"));
        if (client != null) {
            failures.remove(ip);
            return client;
        }
        long now = System.currentTimeMillis();
        if (failures.size() > 10_000) {
            failures.entrySet().removeIf(e -> now - e.getValue().since() > BLOCK_MILLIS);
            if (failures.size() > 10_000) {
                failures.clear();
            }
        }
        Failures past = failures.compute(ip, (key, old) -> old == null || now - old.since() > BLOCK_MILLIS
                ? new Failures(1, now) : new Failures(old.count() + 1, old.since()));
        logWrongToken(ip, now);
        if (past.count() > MAX_FAILURES) {
            error(exchange, 429, "too many wrong tokens");
        } else {
            error(exchange, 401, "wrong token");
        }
        return null;
    }

    /** At most one line every ten seconds, so guessing cannot fill the log. */
    private synchronized void logWrongToken(String ip, long now) {
        unloggedFailures++;
        if (now - lastFailureLog >= 10_000) {
            plugin.getSLF4JLogger().warn("Wrong token from {} ({} wrong since the last message)", ip, unloggedFailures);
            lastFailureLog = now;
            unloggedFailures = 0;
        }
    }

    private JsonObject body(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            error(exchange, 413, "request too long");
            return null;
        }
        JsonObject json = gson.fromJson(new String(body, StandardCharsets.UTF_8), JsonObject.class);
        if (json == null) {
            throw new IllegalArgumentException("no body");
        }
        return json;
    }

    private static String text(JsonObject json, String key) {
        if (!json.has(key) || !json.get(key).isJsonPrimitive()) {
            throw new IllegalArgumentException("no " + key);
        }
        return json.get(key).getAsString().strip();
    }

    /** Players are named by UUID, because Bedrock names can be anything. */
    private static UUID uuid(JsonObject json, String key) {
        String value = text(json, key);
        if (!value.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
            throw new IllegalArgumentException("bad " + key);
        }
        return UUID.fromString(value);
    }

    private static List<String> texts(JsonObject json, String key) {
        List<String> values = new ArrayList<>();
        if (json.has(key)) {
            if (!json.get(key).isJsonArray()) {
                throw new IllegalArgumentException("bad " + key);
            }
            json.getAsJsonArray(key).forEach(e -> {
                if (!e.isJsonPrimitive()) {
                    throw new IllegalArgumentException("bad " + key);
                }
                values.add(e.getAsString());
            });
        }
        return values;
    }

    private void load(HttpExchange exchange, String client) throws Exception {
        JsonObject json = body(exchange);
        if (json == null) {
            return;
        }
        int x0 = number(json, "x0"), z0 = number(json, "z0"), x1 = number(json, "x1"), z1 = number(json, "z1");
        NamespacedKey key = NamespacedKey.fromString(json.has("world") ? text(json, "world") : "minecraft:overworld");
        String id = plugin.sync(still(exchange, client), () -> {
            World world = key == null ? null : Bukkit.getWorld(key);
            if (world == null) {
                throw new IllegalArgumentException("no such world");
            }
            return plugin.areas.load(client, world, x0, z0, x1, z1);
        });
        if (id == null) {
            error(exchange, 409, "too much is loaded, unload something first");
        } else {
            reply(exchange, 200, Map.of("id", id));
        }
    }

    private void loaded(HttpExchange exchange, String client) throws Exception {
        JsonObject json = body(exchange);
        if (json == null) {
            return;
        }
        String id = text(json, "id");
        LoadedAreas.Progress progress = plugin.sync(still(exchange, client), () -> plugin.areas.progress(client, id));
        if (progress == null) {
            error(exchange, 404, "no such area");
        } else {
            reply(exchange, 200, progress);
        }
    }

    private void unload(HttpExchange exchange, String client) throws Exception {
        JsonObject json = body(exchange);
        if (json == null) {
            return;
        }
        String id = text(json, "id");
        if (plugin.sync(still(exchange, client), () -> plugin.areas.release(client, id))) {
            reply(exchange, 200, Map.of());
        } else {
            error(exchange, 404, "no such area");
        }
    }

    private static int number(JsonObject json, String key) {
        int value = json.has(key) && json.get(key).isJsonPrimitive() ? json.get(key).getAsInt() : Integer.MAX_VALUE;
        if (Math.abs((long) value) > 30_000_000) {
            throw new IllegalArgumentException("bad " + key);
        }
        return value;
    }

    private static boolean flag(JsonObject json, String key) {
        if (!json.has(key)) {
            return false;
        }
        if (!json.get(key).isJsonPrimitive() || !json.get(key).getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("bad " + key);
        }
        return json.get(key).getAsBoolean();
    }

    private void can(HttpExchange exchange, String client) throws Exception {
        JsonObject json = body(exchange);
        if (json == null) {
            return;
        }
        List<String> nodes = texts(json, "nodes");
        List<String> commands = texts(json, "commands").stream().map(ConnectorServer::clean).toList();
        if (nodes.size() + commands.size() > MAX_CHECKS) {
            throw new IllegalArgumentException("too many");
        }
        boolean ignoreBypass = flag(json, "ignoreBypass");
        Map<String, Object> answer = plugin.can(client, uuid(json, "player"), nodes, commands, ignoreBypass,
                still(exchange, client));
        if (answer == null) {
            error(exchange, 404, "that player is not online");
        } else {
            reply(exchange, 200, answer);
        }
    }

    private void say(HttpExchange exchange, String client) throws Exception {
        JsonObject json = body(exchange);
        if (json == null) {
            return;
        }
        String message = text(json, "text");
        if (message.isEmpty() || message.length() > MAX_MESSAGE) {
            throw new IllegalArgumentException("bad text");
        }
        UUID to = json.has("to") ? uuid(json, "to") : null;
        String color = json.has("color") ? text(json, "color") : "white";
        String ip = exchange.getRemoteAddress().getAddress().getHostAddress();
        if (plugin.say(client, client + " (" + ip + ")", to, message, color, still(exchange, client))) {
            reply(exchange, 200, Map.of("sent", true));
        } else {
            error(exchange, 404, "that player is not online");
        }
    }

    private void command(HttpExchange exchange, String client) throws Exception {
        JsonObject json = body(exchange);
        if (json == null) {
            return;
        }
        boolean batch = json.has("commands");
        List<String> commands = (batch ? texts(json, "commands") : List.of(text(json, "command")))
                .stream().map(ConnectorServer::clean).toList();
        UUID forPlayer = json.has("for") ? uuid(json, "for") : null;
        boolean ignoreBypass = flag(json, "ignoreBypass");
        if (commands.isEmpty() || commands.size() > MAX_BATCH) {
            throw new IllegalArgumentException("bad number of commands");
        }
        String ip = exchange.getRemoteAddress().getAddress().getHostAddress();
        List<String> outputs = plugin.runCommands(commands, forPlayer, ignoreBypass, client,
                client + " (" + ip + ")", still(exchange, client));
        if (batch) {
            reply(exchange, 200, Map.of("outputs", outputs));
        } else if (outputs.isEmpty()) {
            error(exchange, 503, "the server is too busy; the command did not run");
        } else if (outputs.getFirst() == null) {
            error(exchange, 422, "that player is not online or may not run this command");
        } else {
            boolean asPlayer = outputs.getFirst().equals(ConnectorPlugin.RAN_AS_PLAYER)
                    || outputs.getFirst().equals(ConnectorPlugin.FAILED_AS_PLAYER);
            reply(exchange, 200, Map.of("output", outputs.getFirst(), "asPlayer", asPlayer && forPlayer != null));
        }
    }

    /** Agents that asked for something in the last minute. Their listeners ask every 25 seconds. */
    List<String> connected() {
        long since = System.currentTimeMillis() - 60_000;
        return seen.entrySet().stream().filter(e -> e.getValue() >= since && credentials.tokens().exists(e.getKey()))
                .map(Map.Entry::getKey).sorted().toList();
    }

    boolean isDisabled(String client) {
        return disabled.contains(client);
    }

    /** Returns false if it already was. */
    boolean setDisabled(String client, boolean off) {
        if (off) {
            if (!disabled.add(client)) {
                return false;
            }
            events.hide(client);
            return true;
        }
        if (!disabled.contains(client)) {
            return false;
        }
        events.show(client); // first, so what was said until now is hidden before it gets anything
        boolean removed = disabled.remove(client);
        events.wake();
        return removed;
    }

    void forget(String client) {
        events.forget(client);
        disabled.remove(client);
        seen.remove(client);
        open.remove(client);
    }

    private static void setDefaultProperty(String key, String value) {
        if (System.getProperty(key) == null) {
            System.setProperty(key, value);
        }
    }

    private static byte[] bearerHash(HttpExchange exchange) {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            return null;
        }
        return Tokens.hash(auth.substring("Bearer ".length())).getBytes(StandardCharsets.US_ASCII);
    }

    /** Whether the token of this request still works. */
    private BooleanSupplier still(HttpExchange exchange, String client) {
        byte[] tokenHash = bearerHash(exchange);
        return () -> {
            // a token that was renamed counts as another one, so what it started before stops
            String owner = credentials.tokens().ownerByHash(tokenHash);
            return owner != null && owner.equals(client) && !disabled.contains(owner);
        };
    }

    private static String clean(String command) {
        String line = command.strip();
        // control characters could forge lines in the server log
        if (line.isEmpty() || line.chars().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029)) {
            throw new IllegalArgumentException("bad command");
        }
        return line;
    }

    private void events(HttpExchange exchange, String client) throws Exception {
        Map<String, String> query = query(exchange);
        long wait = Math.clamp(Long.parseLong(query.getOrDefault("wait", "0")), 0L, MAX_WAIT_SECONDS);
        long after = Long.parseLong(query.getOrDefault("after", "0"));
        if (after > 0 && query.containsKey("session") && !query.get("session").equals(events.session)) {
            after = 0; // the server restarted, so the old id means nothing
        }
        byte[] tokenHash = bearerHash(exchange);
        boolean addressedOnly = "1".equals(query.get("addressed"));
        boolean wasOff = disabled.contains(client);
        EventLog.Batch batch = events.after(after, wait * 1000, addressedOnly ? client : null, () -> {
            String cur = credentials.tokens().ownerByHash(tokenHash);
            return cur == null || !cur.equals(client) || disabled.contains(cur) != wasOff;
        });
        String current = credentials.tokens().ownerByHash(tokenHash);
        if (current == null) {
            error(exchange, 401, "the token was removed");
            return;
        }
        seen.put(current, System.currentTimeMillis());
        // what is said while turned off is skipped for good, also if the agent was not listening then
        boolean off = disabled.contains(current);
        reply(exchange, 200, Map.of("session", events.session, "last", batch.last(),
                "events", off ? List.of() : events.visible(current, batch.events()), "lostChat", off ? 0 : batch.lostChat(),
                "now", System.currentTimeMillis(), "disabled", off,
                "onlineMode", Bukkit.getOnlineMode(), "phrase", credentials.tokens().phrase(current),
                "you", current, "stopping", events.closed())); // also told to those turned off
    }

    private void region(HttpExchange exchange, String client) throws Exception {
        Map<String, String> query = query(exchange);
        String kind = query.getOrDefault("kind", "region");
        if (!regionDownload || !KINDS.contains(kind)) {
            error(exchange, 403, "not allowed");
            return;
        }
        String world = query.getOrDefault("world", "minecraft:overworld");
        int x = Integer.parseInt(query.get("x")), z = Integer.parseInt(query.get("z"));
        boolean big = "1".equals(query.get("big"));
        BooleanSupplier still = still(exchange, client);
        Path file = plugin.sync(still, () -> plugin.regionFile(world, kind, x, z, big));
        if (file == null) {
            error(exchange, 404, "no such region");
            return;
        }
        downloads.acquire(); // the whole file is kept in memory
        try {
            if (!still.getAsBoolean()) {
                throw new CancellationException(); // answered like any other removed or turned off token
            }
            send(exchange, file);
        } finally {
            downloads.release();
        }
    }

    private void send(HttpExchange exchange, Path file) throws Exception {
        byte[] data;
        try {
            data = readUnchanged(file);
        } catch (IOException e) {
            plugin.getSLF4JLogger().warn("Could not read {}", file, e);
            error(exchange, 500, "could not read that region");
            return;
        }
        // the client checks the length and the hash, so a broken download cannot pass as complete
        exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
        exchange.getResponseHeaders().set("X-SHA256",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)));
        exchange.sendResponseHeaders(200, data.length == 0 ? -1 : data.length);
        if (data.length > 0) {
            exchange.getResponseBody().write(data);
        }
    }

    /** Reads a file, and tries again if the server wrote to it meanwhile. */
    private static byte[] readUnchanged(Path file) throws IOException, InterruptedException {
        for (int attempt = 0; attempt < 5; attempt++) {
            BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class);
            if (before.size() > MAX_REGION) {
                throw new IOException("file too big");
            }
            byte[] data = Files.readAllBytes(file);
            BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class);
            if (data.length == after.size() && before.lastModifiedTime().equals(after.lastModifiedTime())) {
                return data;
            }
            Thread.sleep(500);
        }
        throw new IOException("the server keeps writing to this file");
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> values = new HashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw != null) {
            for (String part : raw.split("&")) {
                int i = part.indexOf('=');
                if (i > 0) {
                    values.put(URLDecoder.decode(part.substring(0, i), StandardCharsets.UTF_8),
                            URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8));
                }
            }
        }
        return values;
    }

    private void error(HttpExchange exchange, int code, String message) {
        try {
            reply(exchange, code, Map.of("error", message));
        } catch (IOException e) {
            // an answer was already started, or the client went away
        }
    }

    private void reply(HttpExchange exchange, int code, Object value) throws IOException {
        byte[] body = gson.toJson(value).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(code, body.length);
        exchange.getResponseBody().write(body);
    }
}
