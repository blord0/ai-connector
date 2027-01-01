package xyz.blord.connector;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandException;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Future;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

public final class ConnectorPlugin extends JavaPlugin implements Listener {
    private static final long COMMAND_TIMEOUT_SECONDS = 60;
    /** How long to wait for replies that come after a command finished, like LuckPerms' from its own thread. */
    private static final long LATE_REPLY_MILLIS = 500;
    private static final long ASKED_MILLIS = 10 * 60_000;
    static final String RAN_AS_PLAYER = "Ran as the player, so the reply only went to them";
    static final String FAILED_AS_PLAYER = "Ran as the player, but the command failed";
    static final String ASKED_PLAYER = "Asked the player to confirm in chat, it runs as them only if they click Run";
    /** How long a player has to click Run for a restricted agent. */
    private static final Duration CONFIRM_TIME = Duration.ofMinutes(2);
    /** The longest command a player can type, without the slash. */
    private static final int MAX_TYPED = 255;

    private static final List<String> PERMISSION_MANAGERS = List.of("LuckPerms", "PermissionsEx", "GroupManager",
            "UltraPermissions", "bPermissions", "PowerRanks", "zPermissions");

    private record LoadedConfig(String bind, int port, Set<InetAddress> allowedIps, boolean regionDownload,
                                boolean fileAccess) {
    }

    private final EventLog events = new EventLog();
    private final CommandQueue queue = new CommandQueue();
    final LoadedAreas areas = new LoadedAreas(this);
    /** Per client, when each player last talked to it. Main thread only. */
    private final Map<String, Map<UUID, Long>> asked = new HashMap<>();
    /** "client uuid" of each question a player has not answered yet, to when it runs out. Main thread only. */
    private final Map<String, Long> prompts = new HashMap<>();
    private ConnectorServer server;
    private Credentials credentials;
    private String boundHost;
    private int boundPort;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Path folder = getDataFolder().toPath();
        try {
            LoadedConfig config = loadConfig();
            credentials = Credentials.loadOrCreate(folder.toAbsolutePath().normalize());
            server = new ConnectorServer(this, credentials, events,
                    config.bind(), config.port(),
                    config.allowedIps(),
                    config.regionDownload(),
                    config.fileAccess());
            server.start();
            boundHost = config.bind();
            boundPort = config.port();
        } catch (Exception e) {
            getSLF4JLogger().error("Could not open the port", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        setTalkDefault();
        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, queue::tick, 1, 1);
        Bukkit.getScheduler().runTaskTimer(this, areas::tick, 1, 1);
        listenFirst();
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            areas.forgetOld();
            pruneAsked();
        }, 1200, 1200);
        getSLF4JLogger().info("Listening on {}:{}", boundHost, boundPort);
        if (credentials.tokens().names().isEmpty()) {
            getSLF4JLogger().info("Nobody can connect yet. Type in this console: aiconnector add <name>");
        }
    }

    /**
     * Bukkit quietly uses the defaults for a broken config or a missing option. That must not happen with the ones
     * that keep people out, because their defaults let everyone in.
     */
    private LoadedConfig loadConfig() throws IOException {
        YamlConfiguration config = new YamlConfiguration();
        try {
            config.load(getDataFolder().toPath().resolve("config.yml").toFile());
        } catch (InvalidConfigurationException e) {
            throw new IOException("config.yml can't be read: " + e.getMessage(), e);
        }
        String bind = config.getString("bind", "127.0.0.1");
        if (bind.isBlank()) {
            throw new IOException("config.yml needs a bind address");
        }
        if (!config.isInt("port") || config.getInt("port") < 1 || config.getInt("port") > 65535) {
            throw new IOException("config.yml needs port between 1 and 65535");
        }
        int port = config.getInt("port");
        if (!config.isList("allowed-ips")) {
            throw new IOException("config.yml needs allowed-ips, like [\"1.2.3.4\"] (or [] for any address)");
        }
        List<?> rawIps = config.getList("allowed-ips");
        if (rawIps == null || !rawIps.stream().allMatch(ip -> ip instanceof String)) {
            throw new IOException("allowed-ips must be a list, like [\"1.2.3.4\"]");
        }
        Set<InetAddress> ips = new HashSet<>();
        for (Object item : rawIps) {
            String ip = (String) item;
            try {
                ips.add(InetAddress.ofLiteral(ip));
            } catch (IllegalArgumentException e) {
                throw new IOException("allowed-ips has an invalid IP address: " + ip, e);
            }
        }
        if (!config.isBoolean("allow-region-download")) {
            throw new IOException("config.yml needs allow-region-download, true or false");
        }
        if (config.contains("allow-file-access") && !config.isBoolean("allow-file-access")) {
            throw new IOException("config.yml needs allow-file-access, true or false");
        }
        // a config from before this existed does not have it, and that must not turn it on
        boolean fileAccess = config.getBoolean("allow-file-access", false);
        if (!config.contains("allow-file-access")) {
            getSLF4JLogger().info("File access is off. To turn it on, add allow-file-access: true to config.yml");
        }
        return new LoadedConfig(bind, port, Set.copyOf(ips), config.getBoolean("allow-region-download"), fileAccess);
    }

    @Override
    public void onDisable() {
        events.close();
        areas.releaseAll();
        if (server != null) {
            server.stop();
        }
    }

    /**
     * Reached from anywhere except the typed console: players, RCON, command blocks, other plugins, connected clients.
     * Only players with ai.list and RCON may run list; everything else requires the typed server console.
     */
    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if ((sender instanceof Player || sender instanceof RemoteConsoleCommandSender)
                && args.length == 1 && args[0].equalsIgnoreCase("list")) {
            if (!sender.hasPermission(Permissions.LIST)) {
                sender.sendMessage(Component.text("You don't have permission to use this command", NamedTextColor.RED));
                return true;
            }
            sendTokenList(sender);
            return true;
        }
        sender.sendMessage("This only works when it is typed in the server console");
        return true;
    }

    /** Players with ai.list and RCON get list; console gets everything. disable lists connected agents that are on, enable the ones that are off. */
    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            return List.of();
        }
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        if (!(sender instanceof ConsoleCommandSender)) {
            if ((sender instanceof Player || sender instanceof RemoteConsoleCommandSender)
                    && args.length == 1 && sender.hasPermission(Permissions.LIST) && "list".startsWith(typed)) {
                return List.of("list");
            }
            return List.of();
        }
        List<String> options = List.of();
        if (args.length == 1) {
            options = List.of("add", "edit", "phrase", "remove", "disable", "enable", "list", "reload");
        } else if (args.length == 2 && server != null && (args[0].equalsIgnoreCase("disable") || args[0].equalsIgnoreCase("enable"))) {
            boolean off = args[0].equalsIgnoreCase("enable");
            options = server.connected().stream().filter(name -> server.isDisabled(name) == off).toList();
        } else if (args.length == 3 && args[0].equalsIgnoreCase("edit")) {
            options = List.of("color", "name", "mode");
        } else if (args.length == 4 && args[0].equalsIgnoreCase("edit")
                && (args[2].equalsIgnoreCase("color") || args[2].equalsIgnoreCase("colour"))) {
            options = List.copyOf(NamedTextColor.NAMES.keys());
        } else if (args.length == 4 && args[0].equalsIgnoreCase("edit") && args[2].equalsIgnoreCase("mode")) {
            options = List.of(Tokens.RESTRICTED, Tokens.ELEVATED);
        }
        return options.stream().filter(option -> option.toLowerCase(Locale.ROOT).startsWith(typed)).toList();
    }

    /**
     * Commands typed in the console come through this event. Commands that plugins run as the console do not.
     * Plugins can fire the event themselves, so it also has to come from the code that reads the console. They can
     * also change what was typed, so this listener is kept first. A plugin that really wants to can still get
     * around that, because plugins can do anything.
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onConsole(ServerCommandEvent event) {
        String[] words = event.getCommand().strip().split("\\s+");
        if (event.getClass() != ServerCommandEvent.class || !(event.getSender() instanceof ConsoleCommandSender)
                || !Permissions.isOwnCommand(words[0]) || !typed()) {
            return;
        }
        event.setCancelled(true);
        List<String> args = List.of(words).subList(1, words.length);
        if (args.size() == 1 && args.getFirst().equalsIgnoreCase("list")) {
            sendTokenList(event.getSender());
            return;
        }
        try {
            event.getSender().sendMessage(manageTokens(args));
        } catch (IllegalStateException e) {
            event.getSender().sendMessage(e.getMessage());
        } catch (IOException e) {
            getSLF4JLogger().error("The change could not be saved. Removed or restricted tokens stay that way until the "
                    + "server stops, but may work again after it starts", e);
        }
    }

    /** Puts this plugin's listener before those of the others. */
    private void listenFirst() {
        HandlerList list = ServerCommandEvent.getHandlerList();
        for (RegisteredListener listener : list.getRegisteredListeners()) {
            if (listener.getPlugin() != this && listener.getPriority() == EventPriority.LOWEST) {
                list.unregister(listener);
                list.register(listener);
            }
        }
    }

    @EventHandler
    public void onPlugin(PluginEnableEvent event) {
        Bukkit.getScheduler().runTask(this, this::listenFirst);
    }

    @EventHandler
    public void onStart(ServerLoadEvent event) {
        listenFirst();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        areas.worldGone(event.getWorld());
    }

    private boolean typed() {
        ClassLoader own = getClass().getClassLoader();
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> {
            for (StackWalker.StackFrame frame : (Iterable<StackWalker.StackFrame>) frames::iterator) {
                if (frame.getClassName().equals("net.minecraft.server.dedicated.DedicatedServer")
                        && frame.getMethodName().equals("handleConsoleInputs")) {
                    return true;
                }
                ClassLoader loader = frame.getDeclaringClass().getClassLoader();
                if (loader != own && loader instanceof ConfiguredPluginClassLoader) {
                    return false; // another plugin is in between
                }
            }
            return false;
        });
    }

    private String editToken(String name, String what, String value) throws IOException {
        Tokens tokens = credentials.tokens();
        String field = what.toLowerCase(Locale.ROOT);
        if (field.equals("color") || field.equals("colour")) {
            String color = value.toLowerCase(Locale.ROOT);
            return tokens.setColor(name, color) ? name + " is now shown in " + color : "There is no token with that name";
        }
        if (field.equals("mode")) {
            String mode = value.toLowerCase(Locale.ROOT);
            try {
                if (!tokens.setMode(name, mode)) {
                    return "There is no token with that name";
                }
            } finally {
                if (tokens.restricted(name)) {
                    areas.releaseAll(name); // also when saving failed, it is restricted already
                }
            }
            getSLF4JLogger().info("{} was made {} in the console", name, mode);
            return name + " is now " + mode + (mode.equals(Tokens.RESTRICTED)
                    ? ": only what a normal player could do, no files or console commands" : ": full access");
        }
        if (!field.equals("name")) {
            return "aiconnector edit <name> <color|name|mode> <value>";
        }
        boolean off = server != null && server.isDisabled(name);
        boolean renamed = tokens.rename(name, value, () -> {
            if (server != null) {
                server.forget(value); // nothing said before is for the new name
                if (off) {
                    server.setDisabled(value, true);
                }
            }
        });
        if (!renamed) {
            return "There is no token with that name";
        }
        areas.releaseAll(name);
        asked.remove(name);
        if (server != null) {
            server.forget(name);
        }
        Path oldConnection = credentials.connectionFile(name);
        if (Files.exists(oldConnection)) {
            try {
                Files.move(oldConnection, credentials.connectionFile(value), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                getSLF4JLogger().warn("Renamed {} to {}, but could not rename {}", name, value, oldConnection, e);
            }
        }
        getSLF4JLogger().info("{} was renamed to {} in the console", name, value);
        return name + " is now called " + value + " and listens for \"" + tokens.phrase(value) + "\"";
    }

    private String reloadAll() {
        String configError = null;
        boolean restartNeeded = false;
        try {
            LoadedConfig config = loadConfig();
            reloadConfig();
            if (server != null) {
                server.updateConfig(config.allowedIps(), config.regionDownload(), config.fileAccess());
            }
            restartNeeded = !config.bind().equals(boundHost) || config.port() != boundPort;
        } catch (IOException e) {
            configError = e.getMessage();
            getSLF4JLogger().warn("Could not reload config.yml: {}", configError);
        }

        String tokensError = null;
        int tokenCount = 0;
        try {
            Set<String> off = new HashSet<>();
            Set<String> removed = credentials.tokens().reload(renamed -> {
                if (server == null) {
                    return;
                }
                renamed.forEach((name, old) -> {
                    if (server.isDisabled(old)) {
                        off.add(name);
                    }
                });
                renamed.keySet().forEach(name -> {
                    if (!credentials.tokens().exists(name)) {
                        server.forget(name); // nothing said before is for the new name
                    }
                });
                off.forEach(name -> server.setDisabled(name, true));
            });
            credentials.tokens().names().stream().filter(credentials.tokens()::restricted).forEach(areas::releaseAll);
            for (String name : removed) {
                areas.releaseAll(name);
                asked.remove(name);
                if (server != null && !off.contains(name)) {
                    server.forget(name);
                }
            }
            events.wake();
            tokenCount = credentials.tokens().names().size();
        } catch (IOException | IllegalStateException e) {
            tokensError = e.getMessage();
            getSLF4JLogger().warn("Could not reload tokens.json: {}", tokensError);
        }

        if (configError != null && tokensError != null) {
            return "Reload failed: config.yml (" + configError + "); tokens.json (" + tokensError
                    + "). Keeping current config and tokens";
        }
        String tokenLabel = tokenCount == 1 ? "1 token" : tokenCount + " tokens";
        String restartNote = restartNeeded
                ? " Still listening on " + boundHost + ":" + boundPort
                        + "; changes to bind, port, or TLS certificates require a full server restart."
                : " Changes to bind, port, or TLS certificates require a full server restart.";
        if (configError != null) {
            getSLF4JLogger().info("Reloaded tokens.json ({}) in the console", tokenLabel);
            return "Reloaded tokens.json (" + tokenLabel + "), but config.yml failed to reload (" + configError
                    + "); keeping current config";
        }
        if (tokensError != null) {
            getSLF4JLogger().info("Reloaded config.yml in the console");
            return "Reloaded config.yml, but tokens.json failed to reload (" + tokensError
                    + "); keeping current tokens." + restartNote;
        }
        getSLF4JLogger().info("Reloaded config.yml and tokens.json ({}) in the console", tokenLabel);
        return "Reloaded config.yml and tokens.json (" + tokenLabel + ")." + restartNote;
    }

    private List<Component> tokenListLines() {
        List<Tokens.Info> list = credentials.tokens().list();
        if (list.isEmpty()) {
            return List.of(Component.text("No tokens", NamedTextColor.GRAY));
        }
        List<Component> lines = new ArrayList<>(list.size());
        for (Tokens.Info info : list) {
            boolean active = server != null && server.isActive(info.name());
            NamedTextColor modeColor = Tokens.ELEVATED.equals(info.mode()) ? NamedTextColor.GOLD : NamedTextColor.GRAY;
            NamedTextColor statusColor = active ? NamedTextColor.GREEN : NamedTextColor.RED;
            lines.add(Component.empty()
                    .append(info.tag())
                    .append(Component.text(" \"" + info.phrase() + "\" ", NamedTextColor.WHITE))
                    .append(Component.text(info.mode(), modeColor))
                    .append(Component.text(" "))
                    .append(Component.text(active ? "active" : "inactive", statusColor)));
        }
        return lines;
    }

    private void sendTokenList(CommandSender sender) {
        tokenListLines().forEach(sender::sendMessage);
    }

    private String manageTokens(List<String> args) throws IOException {
        Tokens tokens = credentials.tokens();
        String sub = args.isEmpty() ? "" : args.getFirst().toLowerCase(Locale.ROOT);
        String name = args.size() == 2 ? args.get(1) : null;
        if (args.size() == 1 && sub.equals("reload")) {
            return reloadAll();
        }
        if (args.size() >= 3 && sub.equals("phrase")) {
            String phrase = String.join(" ", args.subList(2, args.size()));
            return tokens.setPhrase(args.get(1), phrase) ? args.get(1) + " now listens for \"" + phrase + "\""
                    : "There is no token with that name";
        }
        if (args.size() == 4 && sub.equals("edit")) {
            return editToken(args.get(1), args.get(2), args.get(3));
        }
        if (args.size() >= 2 && Tokens.validName(args.get(1)) && sub.equals("add")) {
            if (server != null && getConfig().getInt("port") != boundPort) {
                return "The port in config.yml was changed, restart the server before adding a token";
            }
            name = args.get(1);
            String phrase = args.size() == 2 ? name : String.join(" ", args.subList(2, args.size()));
            String host = getConfig().getString("public-host", "");
            Path file = credentials.addConnection(name, phrase, host.isBlank() ? "127.0.0.1" : host, getConfig().getInt("port"));
            return file == null ? "There already is a token with that name"
                    : "Made " + file + " [" + tokens.id(name) + "], it listens for \"" + phrase + "\" and is restricted (aiconnector edit "
                    + name + " mode elevated for full access) - move it to the client privately, then delete it here";
        }
        if (name != null && (sub.equals("disable") || sub.equals("enable"))) {
            boolean off = sub.equals("disable");
            if (server == null) {
                return "The connector is not running";
            }
            if (!tokens.exists(name)) {
                return "There is no token with that name";
            }
            if (!server.setDisabled(name, off)) {
                return name + " already is " + (off ? "turned off" : "turned on");
            }
            getSLF4JLogger().info("{} was turned {} in the console", name, off ? "off" : "on");
            return off ? name + " is turned off until the server stops: it gets no chat and its commands are refused"
                    : name + " is turned on again. Chat from while it was off is not sent to it";
        }
        if (name != null && sub.equals("remove")) {
            // only clean up after a token that exists, the name could be anything (like ../tokens)
            boolean known = tokens.exists(name);
            try {
                if (!tokens.remove(name)) {
                    return "There is no token with that name";
                }
            } finally {
                if (known) {
                    areas.releaseAll(name);
                    asked.remove(name);
                    if (server != null) {
                        server.forget(name);
                    }
                    Files.deleteIfExists(credentials.connectionFile(name));
                }
            }
            return "Removed, it does not work anymore";
        }
        return "aiconnector <add <name> [phrase] | edit <name> <color|name|mode> <value> | phrase <name> <phrase> | remove <name> | disable <name> | enable <name> | list | reload>";
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        String text = PlainTextComponentSerializer.plainText().serialize(event.originalMessage());
        // chat a player typed is async, chat a command or plugin made them say (like /sudo) is not
        boolean forced = !event.isAsynchronous();
        // permissions can only be read safely on the main thread
        if (Bukkit.isPrimaryThread()) {
            chat(player, text, forced);
        } else if (isEnabled()) {
            Bukkit.getScheduler().runTask(this, () -> chat(player, text, forced));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        add("join", event.getPlayer(), "");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        add("quit", event.getPlayer(), "");
    }

    /**
     * Chat from players who may not talk is never stored or sent. Of forced chat only the fact that it
     * happened is sent, so it can never count as the player asking for something.
     */
    private void chat(Player player, String text, boolean forced) {
        if (Permissions.hasNode(player, Permissions.TALK)) {
            String to = credentials.tokens().addressee(text);
            if (forced) {
                events.add("forced", player.getName(), player.getUniqueId().toString(), "", false, to);
                return;
            }
            if (to != null && (server == null || !server.isDisabled(to))) {
                asked.computeIfAbsent(to, name -> new HashMap<>()).put(player.getUniqueId(), System.currentTimeMillis());
            }
            events.add("chat", player.getName(), player.getUniqueId().toString(), text,
                    Permissions.hasNode(player, Permissions.BYPASS), to);
        }
    }

    private void add(String type, Player player, String text) {
        events.add(type, player.getName(), player.getUniqueId().toString(), text,
                Permissions.hasNode(player, Permissions.BYPASS), null);
    }

    /** Whether the player talked to this client a short time ago, so it cannot act as someone who did not ask. */
    private boolean askedRecently(String client, UUID player) {
        Map<UUID, Long> times = asked.getOrDefault(client, Map.of());
        return System.currentTimeMillis() - times.getOrDefault(player, 0L) < ASKED_MILLIS;
    }

    /** Drops expired entries from {@link #asked} so disconnected players do not accumulate. */
    private void pruneAsked() {
        long cutoff = System.currentTimeMillis() - ASKED_MILLIS;
        asked.values().forEach(times -> times.values().removeIf(time -> time <= cutoff));
        asked.entrySet().removeIf(entry -> entry.getValue().isEmpty());
    }

    /** Everyone may talk, unless a permission manager decides who can. */
    private void setTalkDefault() {
        boolean managed = PERMISSION_MANAGERS.stream().anyMatch(n -> getServer().getPluginManager().getPlugin(n) != null);
        Permission talk = getServer().getPluginManager().getPermission(Permissions.TALK);
        if (talk != null) {
            talk.setDefault(managed ? PermissionDefault.OP : PermissionDefault.TRUE);
        }
        getSLF4JLogger().info(managed ? "Permission manager found, players need {} to talk"
                : "No permission manager found, everyone has {}", Permissions.TALK);
    }

    /** What a player may do, or null if they are not online. Commands are answered with yes, no or as-player. */
    Map<String, Object> can(String client, UUID id, List<String> nodes, List<String> commands, boolean ignoreBypass,
                            BooleanSupplier stillAllowed) throws Exception {
        List<Callable<Object>> steps = new ArrayList<>();
        steps.add(() -> {
            Player player = Bukkit.getPlayer(id);
            return player == null ? null : Map.of("player", player.getName(), "uuid", id.toString(),
                    "op", player.isOp(), "bypass", Permissions.hasNode(player, Permissions.BYPASS));
        });
        nodes.forEach(node -> steps.add(() -> {
            Player player = Bukkit.getPlayer(id);
            return player == null ? null : Permissions.hasNode(player, node);
        }));
        commands.forEach(command -> steps.add(() -> {
            Player player = Bukkit.getPlayer(id);
            if (player == null) {
                return null;
            }
            if (credentials.tokens().restricted(client)) {
                return askedRecently(client, id) && Permissions.normalCanRun(player, command) ? "as-player" : "no";
            }
            return Permissions.canRun(player, command, ignoreBypass).name().toLowerCase(Locale.ROOT).replace('_', '-');
        }));
        List<Object> results = queue.run(client, steps, stillAllowed);
        if (results.size() < steps.size()) {
            if (!stillAllowed.getAsBoolean()) {
                throw new CancellationException("the token was removed or turned off");
            }
            throw new TimeoutException();
        }
        if (results.contains(null)) {
            return null;
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        ((Map<?, ?>) results.getFirst()).forEach((key, value) -> answer.put((String) key, value));
        Map<String, Object> nodeAnswers = new LinkedHashMap<>();
        Map<String, Object> commandAnswers = new LinkedHashMap<>();
        for (int i = 0; i < nodes.size(); i++) {
            nodeAnswers.put(nodes.get(i), results.get(1 + i));
        }
        for (int i = 0; i < commands.size(); i++) {
            commandAnswers.put(commands.get(i), results.get(1 + nodes.size() + i));
        }
        answer.put("nodes", nodeAnswers);
        answer.put("commands", commandAnswers);
        return answer;
    }

    /**
     * Runs console commands on the main thread, as many per tick as fit, and returns what each one printed.
     * If they are for a player, only those they are allowed to have run are run; the others return null.
     * May stop early when it takes long. Then the list is shorter, and the commands after it did not run.
     */
    List<String> runCommands(List<String> commands, UUID forPlayer, boolean ignoreBypass,
                             String client, String from, BooleanSupplier stillAllowed) throws Exception {
        List<List<String>> replies = new ArrayList<>();
        List<Callable<String>> steps = new ArrayList<>();
        AtomicBoolean plugin = new AtomicBoolean();
        AtomicBoolean refused = new AtomicBoolean();
        final Object replyLock = new Object();
        for (String command : commands) {
            List<String> reply = Collections.synchronizedList(new ArrayList<>());
            replies.add(reply);
            steps.add(() -> {
                if (Permissions.hasPluginCommand(command)) {
                    plugin.set(true);
                }
                String out = runNow(command, forPlayer, ignoreBypass, client, from, reply, replyLock);
                if (out == null && forPlayer != null) {
                    refused.set(true);
                }
                return out;
            });
        }
        List<String> outputs = new ArrayList<>(queue.run(client, steps, () -> stillAllowed.getAsBoolean() && !refused.get()));
        // some plugins (LuckPerms) answer later from their own thread: wait a little for those, here and not on the
        // main thread. Minecraft's own commands always answer at once, so a batch of only those does not wait
        long end = System.currentTimeMillis() + LATE_REPLY_MILLIS;
        if (plugin.get()) {
            synchronized (replyLock) {
                boolean waited = false;
                long remaining;
                while (silent(outputs, replies) && (remaining = end - System.currentTimeMillis()) > 0) {
                    waited = true;
                    replyLock.wait(remaining);
                }
                if (waited && !silent(outputs, replies)) {
                    long settleEnd = Math.min(end, System.currentTimeMillis() + 25);
                    long settle;
                    while ((settle = settleEnd - System.currentTimeMillis()) > 0) {
                        replyLock.wait(settle);
                    }
                }
            }
        }
        for (int i = 0; i < outputs.size(); i++) {
            if ("".equals(outputs.get(i))) {
                synchronized (replies.get(i)) {
                    outputs.set(i, String.join("\n", replies.get(i)));
                }
            }
        }
        return outputs;
    }

    /** Whether a command that ran has not said anything yet. */
    private static boolean silent(List<String> outputs, List<List<String>> replies) {
        for (int i = 0; i < outputs.size(); i++) {
            if ("".equals(outputs.get(i)) && replies.get(i).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** Runs something on the main thread and waits for it. */
    <T> T sync(BooleanSupplier stillAllowed, Callable<T> task) throws Exception {
        Future<T> future = Bukkit.getScheduler().callSyncMethod(this, () -> {
            if (!stillAllowed.getAsBoolean()) {
                throw new CancellationException("the token was removed");
            }
            return task.call();
        });
        try {
            return future.get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            if (future.cancel(false)) {
                throw e; // it will not run later, when nobody waits for it anymore
            }
            return future.get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS); // it is running now
        }
    }

    private String runNow(String command, UUID forPlayer, boolean ignoreBypass, String client, String from,
                          List<String> output, Object replyLock) {
        boolean elevated = !credentials.tokens().restricted(client);
        if (elevated) {
            areas.used(client); // restricted agents can't keep chunks loaded
        }
        String who = forPlayer == null ? from : from + " for " + forPlayer;
        if (Permissions.isOwnCommand(command)) {
            if (elevated && Permissions.isOwnListCommand(command)) {
                if (forPlayer != null) {
                    Player player = Bukkit.getPlayer(forPlayer);
                    if (player == null || Permissions.canRun(player, command, ignoreBypass) != Permissions.Answer.YES) {
                        getSLF4JLogger().info("{} was refused: {}", who, command);
                        return null;
                    }
                }
                getSLF4JLogger().info("{} ran: {}", who, Permissions.clean(command));
                PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
                return String.join("\n", tokenListLines().stream().map(plain::serialize).toList());
            }
            getSLF4JLogger().warn("{} was refused: {}", who, command);
            return forPlayer == null ? "Refused: this only works when it is typed in the server console" : null;
        }
        String line = Permissions.clean(command);
        if (credentials.tokens().restricted(client)) {
            if (forPlayer == null) {
                getSLF4JLogger().info("{} was refused (restricted): {}", who, command);
                return "Refused: a restricted agent can only run commands for a player who asked";
            }
            if (line.length() > MAX_TYPED) {
                return "Refused: a player can't type a command that long";
            }
            Player player = Bukkit.getPlayer(forPlayer);
            if (player == null || !askedRecently(client, forPlayer) || !Permissions.normalCanRun(player, command)) {
                getSLF4JLogger().info("{} was refused (restricted): {}", who, command);
                return null;
            }
            // one question at a time, so the chat can't be flooded and a click can't land on a newer one
            long now = System.currentTimeMillis();
            prompts.values().removeIf(until -> until <= now);
            String key = client + " " + forPlayer;
            if (prompts.containsKey(key)) {
                return "Refused: the player has not answered your last command yet, wait until they click Run or Cancel";
            }
            prompts.put(key, now + CONFIRM_TIME.toMillis());
            askToConfirm(player, command, client, who, key);
            return ASKED_PLAYER;
        }
        if (forPlayer != null) {
            Player player = Bukkit.getPlayer(forPlayer);
            Permissions.Answer answer = player == null ? Permissions.Answer.NO
                    : Permissions.canRun(player, command, ignoreBypass);
            if (answer == Permissions.Answer.AS_PLAYER && askedRecently(client, forPlayer)) {
                return runAsPlayer(player, command, client, who, true);
            }
            if (answer != Permissions.Answer.YES) {
                getSLF4JLogger().info("{} was refused: {}", who, command);
                return null;
            }
            line = Permissions.forConsole(player, command, ignoreBypass);
        }
        getSLF4JLogger().info("{} ran: {}", who, line);
        try {
            CommandSender sender = Bukkit.createCommandSender(message -> {
                output.add(PlainTextComponentSerializer.plainText().serialize(message));
                synchronized (replyLock) {
                    replyLock.notifyAll();
                }
            });
            if (!Bukkit.dispatchCommand(sender, line) && output.isEmpty()) {
                output.add("Unknown or failed command");
            }
        } catch (CommandException e) {
            // a typo or a broken command: send back what went wrong, like RCON does
            Throwable cause = e;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            output.add(String.valueOf(cause.getMessage()));
        } catch (RuntimeException e) {
            getSLF4JLogger().warn("A command failed", e);
            output.add("The command failed: " + e.getMessage()); // other commands of the batch did run
        }
        synchronized (output) {
            return String.join("\n", output);
        }
    }

    /**
     * For restricted agents: the player sees the command and only a click of their own runs it. The agent never sees
     * the click's id, and having talked to it once is not a yes for whatever it wants to run as them.
     */
    private void askToConfirm(Player player, String command, String client, String who, String key) {
        UUID id = player.getUniqueId();
        String hash = credentials.tokens().hashOf(client); // a new token with the same name is not the one that asked
        AtomicBoolean answered = new AtomicBoolean();
        ClickCallback.Options once = ClickCallback.Options.builder().uses(1).lifetime(CONFIRM_TIME).build();
        Component run = Component.text("[Run]", NamedTextColor.GREEN).clickEvent(ClickEvent.callback(audience -> {
            if (!isEnabled() || !(audience instanceof Player clicked) || !clicked.getUniqueId().equals(id)
                    || !answered.compareAndSet(false, true)) {
                return;
            }
            prompts.remove(key);
            // things may have changed since it was asked
            if (!Objects.equals(hash, credentials.tokens().hashOf(client)) || !credentials.tokens().restricted(client)
                    || (server != null && server.isDisabled(client)) || !Permissions.normalCanRun(clicked, command)) {
                clicked.sendMessage(Component.text("That can't run anymore", NamedTextColor.GRAY));
                getSLF4JLogger().info("{} was refused after the click (restricted): {}", who, command);
                return;
            }
            getSLF4JLogger().info("{} confirmed: {}", who, command);
            if (runAsPlayer(clicked, command, client, who, false) == null) {
                clicked.sendMessage(Component.text("That was stopped", NamedTextColor.GRAY));
            }
        }, once));
        Component cancel = Component.text("[Cancel]", NamedTextColor.RED).clickEvent(ClickEvent.callback(audience -> {
            if (audience instanceof Player clicked && clicked.getUniqueId().equals(id) && answered.compareAndSet(false, true)) {
                prompts.remove(key);
                clicked.sendMessage(Component.text("Cancelled", NamedTextColor.GRAY));
                getSLF4JLogger().info("{} was cancelled by the player: {}", who, command);
            }
        }, once));
        String shown = Permissions.clean(command).replaceAll("[\\p{Cntrl}\\p{Cf}\\u00a7\\u2028\\u2029]", " ");
        player.sendMessage(Component.empty().append(credentials.tokens().inNameColor(client, "[" + shownName(client) + "]"))
                .append(Component.text(" wants to run this as you: ", NamedTextColor.WHITE))
                .append(Component.text("/" + shown, NamedTextColor.YELLOW)).append(Component.text(" "))
                .append(run).append(Component.text(" ")).append(cancel));
        getSLF4JLogger().info("{} asked the player to confirm: {}", who, command);
    }

    /** As if the player had typed it, so the command checks their permissions by itself. */
    private String runAsPlayer(Player player, String command, String client, String who, boolean unsure) {
        String line = Permissions.usable(player, command);
        // other plugins can stop or change commands that players type
        PlayerCommandPreprocessEvent event = new PlayerCommandPreprocessEvent(player, "/" + line);
        getServer().getPluginManager().callEvent(event);
        String changed = Permissions.clean(event.getMessage());
        if (event.isCancelled() || Permissions.isOwnCommand(changed)) {
            getSLF4JLogger().info("{} was stopped by another plugin: {}", who, command);
            return null;
        }
        // what really runs has to pass too, a plugin or the twin of a command may have changed it
        if (credentials.tokens().restricted(client) && !Permissions.normalCanRun(event.getPlayer(), changed)) {
            getSLF4JLogger().info("{} was refused (restricted): {}", who, changed);
            return null;
        }
        String label = changed.split("\\s+", 2)[0];
        String note = unsure ? "I can't tell if you're allowed to use /" + label + ", so I'm running it as you. I can't see what it replies."
                : "Running /" + label + " as you. I can't see what it replies.";
        event.getPlayer().sendMessage(Component.empty().append(credentials.tokens().inNameColor(client, "[" + shownName(client) + "]"))
                .append(Component.text(" ")).append(Component.text(note, NamedTextColor.WHITE)));
        getSLF4JLogger().info("{} ran as the player: {}", who, changed);
        try {
            if (!Bukkit.dispatchCommand(event.getPlayer(), changed)) {
                return FAILED_AS_PLAYER;
            }
        } catch (RuntimeException e) {
            getSLF4JLogger().warn("A command failed", e);
            return FAILED_AS_PLAYER;
        }
        return RAN_AS_PLAYER;
    }

    /** The token's name as players see it, with a capital first letter. */
    private static String shownName(String client) {
        return client.isEmpty() ? client : Character.toUpperCase(client.charAt(0)) + client.substring(1);
    }

    /**
     * Shows a chat message from a client, to one player or to everyone. The name in front is always the
     * token's, and the text is shown as it is. Returns false if the player is not online.
     */
    boolean say(String client, String who, UUID to, String message, String color, BooleanSupplier stillAllowed)
            throws Exception {
        String shown = message.replaceAll("[\\p{Cntrl}\\u00a7\\u2028\\u2029]", " ");
        TextColor resolved = Tokens.color(color.toLowerCase(Locale.ROOT));
        Component line = Component.empty().append(credentials.tokens().inNameColor(client, "[" + shownName(client) + "]"))
                .append(Component.text(" ")).append(Component.text(shown, resolved == null ? NamedTextColor.WHITE : resolved));
        return sync(stillAllowed, () -> {
            // the owner can have everyone see every message, also ones meant for one player
            UUID only = getConfig().getBoolean("public-replies", false) ? null : to;
            Player player = only == null ? null : Bukkit.getPlayer(only);
            if (only != null && player == null) {
                return false;
            }
            if (player == null) {
                Bukkit.getOnlinePlayers().forEach(p -> p.sendMessage(line));
            } else {
                player.sendMessage(line);
            }
            getSLF4JLogger().info("{} said to {}: {}", who, player == null ? "everyone" : player.getName(), shown);
            return true;
        });
    }

    Map<String, Object> status(String client, BooleanSupplier stillAllowed) throws Exception {
        return sync(stillAllowed, () -> Map.<String, Object>of(
                "you", client,
                "strictFor", true, // ignoreBypass works, and a "for" batch stops at a refusal
                "phrase", credentials.tokens().phrase(client),
                "mode", credentials.tokens().mode(client),
                "version", Bukkit.getMinecraftVersion(),
                "plugin", getPluginMeta().getVersion(),
                "onlineMode", Bukkit.getOnlineMode(),
                "tps", Bukkit.getTPS()[0],
                "players", Bukkit.getOnlinePlayers().stream()
                        .map(p -> Map.of("name", p.getName(), "uuid", p.getUniqueId().toString())).toList()
        ));
    }

    /** Finds a region file, or a chunk that was too big for its region file. Returns null if there is none. */
    Path regionFile(String worldKey, String kind, int x, int z, boolean bigChunk) {
        NamespacedKey key = NamespacedKey.fromString(worldKey);
        World world = key == null ? null : Bukkit.getWorld(key);
        if (world == null) {
            return null;
        }
        String name = bigChunk ? "c." + x + "." + z + ".mcc" : "r." + x + "." + z + ".mca";
        Path folder = world.getWorldFolder().toPath();
        Path dimension = folder.resolve("dimensions").resolve(key.getNamespace()).resolve(key.getKey());
        for (Path base : List.of(dimension, folder)) {
            Path file = base.resolve(kind).resolve(name);
            if (Files.isRegularFile(file)) {
                return file;
            }
        }
        return null;
    }
}
