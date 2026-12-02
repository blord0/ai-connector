package xyz.blord.connector;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandException;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

public final class ConnectorPlugin extends JavaPlugin implements Listener {
    private static final long COMMAND_TIMEOUT_SECONDS = 60;

    private static final List<String> PERMISSION_MANAGERS = List.of("LuckPerms", "PermissionsEx", "GroupManager",
            "UltraPermissions", "bPermissions", "PowerRanks", "zPermissions");

    private final EventLog events = new EventLog();
    private final CommandQueue queue = new CommandQueue();
    final LoadedAreas areas = new LoadedAreas(this);
    private ConnectorServer server;
    private Credentials credentials;
    private PrivateFolder privateFolder;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Path folder = getDataFolder().toPath();
        int port = getConfig().getInt("port");
        try {
            privateFolder = PrivateFolder.find(Path.of(""), folder);
            credentials = Credentials.loadOrCreate(privateFolder);
            server = new ConnectorServer(this, credentials, events,
                    getConfig().getString("bind", "127.0.0.1"), port,
                    allowedIps(),
                    getConfig().getBoolean("allow-region-download"));
            server.start();
        } catch (Exception e) {
            getSLF4JLogger().error("Could not open the port", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        setTalkDefault();
        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, queue::tick, 1, 1);
        Bukkit.getScheduler().runTaskTimer(this, areas::forgetOld, 1200, 1200);
        getSLF4JLogger().info("Listening on {}:{}", getConfig().getString("bind", "127.0.0.1"), port);
        for (String old : List.of("secrets", "connections", "connection.json")) {
            if (Files.exists(folder.resolve(old))) {
                getSLF4JLogger().warn("Ignoring {}: credentials in the plugin folder are never used", folder.resolve(old));
            }
        }
        if (!privateFolder.outside()) {
            getSLF4JLogger().warn("There is no folder outside the server to keep tokens in, so they need approval after every start");
        }
        if (!credentials.tokens().waiting().isEmpty()) {
            getSLF4JLogger().warn("Saved tokens that do not work yet: {} (certificate {})",
                    String.join(", ", credentials.tokens().waiting()), credentials.fingerprint());
            getSLF4JLogger().warn("If you know all of them, type in this console: aiconnector approve. If not: aiconnector discard");
        } else if (credentials.tokens().list().isEmpty()) {
            getSLF4JLogger().info("Nobody can connect yet. Type in this console: aiconnector add <name>");
        }
    }

    /** Anything odd stops the plugin, because an empty list would let everyone in. */
    private Set<String> allowedIps() throws IOException {
        if (!(getConfig().get("allowed-ips") instanceof List<?> list) || !list.stream().allMatch(ip -> ip instanceof String)) {
            throw new IOException("allowed-ips must be a list, like [\"1.2.3.4\"]");
        }
        Set<String> ips = new HashSet<>();
        list.forEach(ip -> ips.add((String) ip));
        return ips;
    }

    @Override
    public void onDisable() {
        events.close();
        if (server != null) {
            server.stop();
        }
    }

    /** Reached from anywhere except the typed console: players, RCON, command blocks, other plugins, connected clients. */
    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        sender.sendMessage("This only works when it is typed in the server console");
        return true;
    }

    /**
     * Commands typed in the console come through this event. Commands that plugins run as the console do not.
     * Plugins can fire the event themselves, so it also has to come from the code that reads the console.
     * A plugin that reaches into the server's own code could still fake that.
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onConsole(ServerCommandEvent event) {
        String[] words = event.getCommand().strip().split("\\s+");
        if (event.getClass() != ServerCommandEvent.class || !(event.getSender() instanceof ConsoleCommandSender)
                || !Permissions.isOwnCommand(words[0]) || !typed()) {
            return;
        }
        event.setCancelled(true);
        try {
            event.getSender().sendMessage(manageTokens(List.of(words).subList(1, words.length)));
        } catch (IllegalStateException e) {
            event.getSender().sendMessage(e.getMessage());
        } catch (IOException e) {
            getSLF4JLogger().error("The change could not be saved. Removed tokens stay off until the server stops, "
                    + "but may work again after it starts", e);
        }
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

    private String manageTokens(List<String> args) throws IOException {
        Tokens tokens = credentials.tokens();
        String name = args.size() == 2 ? args.get(1) : null;
        if (args.equals(List.of("list"))) {
            return "Tokens: " + String.join(", ", tokens.list())
                    + (tokens.waiting().isEmpty() ? "" : " | not working yet: " + String.join(", ", tokens.waiting()));
        }
        if (args.equals(List.of("approve"))) {
            tokens.approve();
            return "Approved until the server stops: " + String.join(", ", tokens.list());
        }
        if (args.equals(List.of("discard"))) {
            tokens.discard();
            return "Discarded the saved tokens that were not working yet";
        }
        if (args.size() >= 3 && args.getFirst().equals("phrase")) {
            String phrase = String.join(" ", args.subList(2, args.size()));
            return tokens.setPhrase(args.get(1), phrase) ? args.get(1) + " now listens for \"" + phrase + "\""
                    : "There is no token with that name";
        }
        if (args.size() >= 2 && Tokens.validName(args.get(1)) && args.getFirst().equals("add")) {
            name = args.get(1);
            String phrase = args.size() == 2 ? name : String.join(" ", args.subList(2, args.size()));
            String host = getConfig().getString("public-host", "");
            Path file = credentials.addConnection(name, phrase, host.isBlank() ? "127.0.0.1" : host, getConfig().getInt("port"));
            return file == null ? "There already is a token with that name"
                    : "Made " + file + " [" + tokens.id(name) + "], it listens for \"" + phrase + "\" - move it to the client privately, then delete it here";
        }
        if (name != null && args.getFirst().equals("remove")) {
            if (!tokens.remove(name)) {
                return "There is no token with that name";
            }
            areas.releaseAll(name);
            Files.deleteIfExists(credentials.connectionFile(name));
            return "Removed, it does not work anymore";
        }
        return "aiconnector <add <name> [phrase] | phrase <name> <phrase> | remove <name> | list | approve | discard>";
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        // chat from players who may not talk is never stored or sent
        if (Permissions.hasNode(event.getPlayer(), Permissions.TALK)) {
            add("chat", event.getPlayer(), PlainTextComponentSerializer.plainText().serialize(event.originalMessage()));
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

    private void add(String type, Player player, String text) {
        events.add(type, player.getName(), player.getUniqueId().toString(), text, Permissions.hasNode(player, Permissions.BYPASS), type.equals("chat") ? credentials.tokens().addressee(text) : null);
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

    /** What a player may do, or null if they are not online. */
    Map<String, Object> can(UUID id, List<String> nodes, List<String> commands) throws Exception {
        return Bukkit.getScheduler().callSyncMethod(this, () -> {
            Player player = Bukkit.getPlayer(id);
            if (player == null) {
                return null;
            }
            Map<String, Boolean> nodeAnswers = new LinkedHashMap<>();
            nodes.forEach(node -> nodeAnswers.put(node, Permissions.hasNode(player, node)));
            Map<String, Boolean> commandAnswers = new LinkedHashMap<>();
            commands.forEach(command -> commandAnswers.put(command, Permissions.canRun(player, command)));
            return Map.<String, Object>of("player", player.getName(), "uuid", id.toString(), "op", player.isOp(),
                    "bypass", Permissions.hasNode(player, Permissions.BYPASS),
                    "nodes", nodeAnswers, "commands", commandAnswers);
        }).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Runs console commands on the main thread, as many per tick as fit, and returns what each one printed.
     * If they are for a player, only those they are allowed to have run are run; the others return null.
     * May stop early when it takes long. Then the list is shorter, and the commands after it did not run.
     */
    List<String> runCommands(List<String> commands, UUID forPlayer, String client, String from,
                             BooleanSupplier stillAllowed) throws Exception {
        return queue.run(commands, command -> runNow(command, forPlayer, client, from), stillAllowed);
    }

    /** Runs something on the main thread and waits for it. */
    <T> T sync(Callable<T> task) throws Exception {
        return Bukkit.getScheduler().callSyncMethod(this, task).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private String runNow(String command, UUID forPlayer, String client, String from) {
        areas.used(client);
        String who = forPlayer == null ? from : from + " for " + forPlayer;
        if (Permissions.isOwnCommand(command)) {
            getSLF4JLogger().warn("{} was refused: {}", who, command);
            return "Refused: this only works when it is typed in the server console";
        }
        if (forPlayer != null) {
            Player player = Bukkit.getPlayer(forPlayer);
            if (player == null || !Permissions.canRun(player, command)) {
                getSLF4JLogger().info("{} was refused: {}", who, command);
                return null;
            }
        }
        getSLF4JLogger().info("{} ran: {}", who, command);
        List<String> output = new ArrayList<>();
        try {
            CommandSender sender = Bukkit.createCommandSender(
                    message -> output.add(PlainTextComponentSerializer.plainText().serialize(message)));
            if (!Bukkit.dispatchCommand(sender, Permissions.clean(command)) && output.isEmpty()) {
                output.add("Unknown or failed command");
            }
        } catch (CommandException e) {
            // a typo or a broken command: send back what went wrong, like RCON does
            Throwable cause = e;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            output.add(String.valueOf(cause.getMessage()));
        }
        return String.join("\n", output);
    }

    Map<String, Object> status(String client) throws Exception {
        return Bukkit.getScheduler().callSyncMethod(this, () -> Map.<String, Object>of(
                "you", client,
                "phrase", credentials.tokens().phrase(client),
                "version", Bukkit.getMinecraftVersion(),
                "plugin", getPluginMeta().getVersion(),
                "onlineMode", Bukkit.getOnlineMode(),
                "tps", Bukkit.getTPS()[0],
                "players", Bukkit.getOnlinePlayers().stream()
                        .map(p -> Map.of("name", p.getName(), "uuid", p.getUniqueId().toString())).toList()
        )).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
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
        for (Path base : List.of(folder, dimension)) {
            Path file = base.resolve(kind).resolve(name);
            if (Files.isRegularFile(file)) {
                return file;
            }
        }
        return null;
    }
}
