package xyz.blord.connector;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContextBuilder;
import com.mojang.brigadier.context.ParsedCommandNode;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.entity.Player;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Answers what a player may do. Call it on the main thread. */
final class Permissions {
    static final String TALK = "ai.talk";
    static final String BYPASS = "ai.bypass";
    static final String LIST = "ai.list";

    enum Answer {
        /** They may do it, so it can run with the power of the console. */
        YES,
        NO,
        /** It cannot be told from outside, so it may only run as the player. The command then checks itself. */
        AS_PLAYER
    }

    private static final Pattern RUN = Pattern.compile("\\srun\\s+");
    private static final String VANILLA = "org.bukkit.craftbukkit.command.VanillaCommandWrapper";
    private static final String PLUGIN_BRIGADIER = "io.papermc.paper.command.brigadier.PluginVanillaCommandWrapper";
    /** What a part of a command has when it has no check of its own: Brigadier gives all of them the same one. */
    private static final Predicate<?> NO_CHECK = LiteralArgumentBuilder.literal("x").getRequirement();

    private Permissions() {
    }

    /** Removes the slash of a typed command. The only place that does, so a check and a run see the same. */
    static String clean(String command) {
        String line = command.strip();
        return line.startsWith("/") ? line.substring(1) : line;
    }

    /** Whether any part of this command line is a plugin's command. Only those can answer after they finished. */
    static boolean hasPluginCommand(String commandLine) {
        for (String part : RUN.split(clean(commandLine))) {
            String[] words = part.strip().split("\\s+");
            Command command = Bukkit.getCommandMap().getCommand(words[0].toLowerCase(Locale.ROOT));
            if (command != null && !isVanilla(command)) {
                return true;
            }
        }
        return false;
    }

    /** Whether any part of this command line is the command that manages tokens. */
    static boolean isOwnCommand(String commandLine) {
        for (String part : RUN.split(commandLine.strip())) {
            String label = part.strip().split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
            if (label.startsWith("/")) {
                label = label.substring(1);
            }
            if (label.equals("aiconnector") || label.equals("aiconnector:aiconnector")) {
                return true;
            }
        }
        return false;
    }

    /** Whether the whole command line is just aiconnector list (not chained with execute ... run). */
    static boolean isOwnListCommand(String commandLine) {
        String[] words = clean(commandLine).split("\\s+");
        if (words.length != 2) {
            return false;
        }
        String label = words[0].toLowerCase(Locale.ROOT);
        return (label.equals("aiconnector") || label.equals("aiconnector:aiconnector"))
                && words[1].equalsIgnoreCase("list");
    }

    /** Checks a permission node using Bukkit's effective permissions (respecting OP defaults and permission plugins). */
    static boolean hasNode(Player player, String node) {
        return player.hasPermission(node);
    }

    /** Whether a command may be run for the player. Always with ai.bypass, except for managing tokens. */
    static Answer canRun(Player player, String commandLine, boolean ignoreBypass) {
        if (isOwnCommand(commandLine)) {
            if (isOwnListCommand(commandLine)
                    && ((!ignoreBypass && hasNode(player, BYPASS)) || hasNode(player, LIST))) {
                return Answer.YES;
            }
            return Answer.NO; // only the console, whatever permissions someone has
        }
        if (!ignoreBypass && hasNode(player, BYPASS)) {
            return Answer.YES;
        }
        String line = clean(commandLine);
        // "execute ... run seed" needs both execute and seed
        String[] parts = RUN.split(line);
        Answer answer = Answer.YES;
        boolean plugin = false;
        for (String part : parts) {
            String[] words = part.strip().split("\\s+");
            Command command = Bukkit.getCommandMap().getCommand(words[0].toLowerCase(Locale.ROOT));
            plugin |= command != null && !isVanilla(command);
            Answer one = either(player, words);
            if (one == Answer.NO) {
                return Answer.NO;
            }
            if (one == Answer.AS_PLAYER) {
                answer = Answer.AS_PLAYER;
            }
        }
        if (line.contains("@") && !hasNode(player, "minecraft.command.selector")) {
            return plugin ? Answer.AS_PLAYER : Answer.NO; // may be a selector, also inside text
        }
        return answer;
    }

    /**
     * For restricted agents: whether a normal player could run this, one who is not OP and has only what everyone
     * gets by default, and the player who asked may run it too. It then only runs as the player who asked, never as
     * the console. Plugin commands only count when a permission everyone has is known to fit them.
     */
    static boolean normalCanRun(Player player, String commandLine) {
        if (isOwnCommand(commandLine) || canRun(player, commandLine, true) == Answer.NO) {
            return false;
        }
        String line = clean(commandLine);
        if (line.contains("@") && !forEveryone("minecraft.command.selector")) {
            return false;
        }
        for (String part : RUN.split(line)) {
            String[] words = part.strip().split("\\s+");
            Command command = Bukkit.getCommandMap().getCommand(words[0].toLowerCase(Locale.ROOT));
            if (command == null) {
                return false;
            }
            String permission = command.getPermission();
            boolean open = permission == null || Arrays.stream(permission.split(";")).anyMatch(Permissions::forEveryone);
            if (!open) {
                return false;
            }
            if (isVanilla(command)) {
                // the parts after the name were checked for the asking player, who may be OP. Paper checks those
                // parts in code that can't be read from here, so any part with a check of its own is a no
                if (hasOwnChecks(command, words, 1)) {
                    return false;
                }
            } else {
                // OPs have every permission a plugin checks without registering it, so nothing here can tell
                if (player.isOp() || !(command instanceof PluginIdentifiableCommand owned)) {
                    return false;
                }
                // a plugin's Brigadier command: every part, the command itself too, must have no check of its own
                if (command.getClass().getName().equals(PLUGIN_BRIGADIER) && hasOwnChecks(command, words, 0)) {
                    return false;
                }
                // every permission that fits has to be one everyone has, and one has to fit
                Set<String> known = known(player, owned.getPlugin());
                Set<String> fitting = fitting(known, owned.getPlugin(), command, words);
                if (fitting.isEmpty() || !fitting.stream().allMatch(Permissions::forEveryone)) {
                    return false;
                }
                // and the player must not have more below them, like homes.home.others below homes.home
                boolean more = known.stream().anyMatch(node -> !forEveryone(node) && hasNode(player, node)
                        && fitting.stream().anyMatch(fit -> node.startsWith(fit + ".")));
                if (more) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Whether any part of a Brigadier command, from a position on, has a check of its own, or the command could not
     * be read. A check can't be read from here, so any check counts.
     */
    private static boolean hasOwnChecks(Command command, String[] words, int from) {
        List<ParsedCommandNode<?>> nodes = parse(command, words);
        return nodes == null || nodes.isEmpty() // nothing read means nothing checked
                || nodes.stream().skip(from).anyMatch(node -> node.getNode().getRequirement() != NO_CHECK);
    }

    /** Whether every player who is not OP has this permission, without a permission plugin giving it. */
    private static boolean forEveryone(String node) {
        Permission permission = Bukkit.getPluginManager().getPermission(node.strip());
        return permission != null && (permission.getDefault() == PermissionDefault.TRUE
                || permission.getDefault() == PermissionDefault.NOT_OP);
    }

    /**
     * A plugin can replace one of Minecraft's commands (Essentials' give for give, while minecraft:give stays).
     * Then a permission for either of the two is enough, whichever name was used. Two plugins' commands never count
     * for each other.
     */
    private static Answer either(Player player, String[] words) {
        String name = words[0].toLowerCase(Locale.ROOT);
        Answer answer = one(player, words);
        String other = twin(name);
        if (answer == Answer.YES || other == null) {
            return answer;
        }
        String[] twinWords = words.clone();
        twinWords[0] = other;
        Answer second = one(player, twinWords);
        if (second == Answer.YES || answer == Answer.AS_PLAYER || second == Answer.AS_PLAYER) {
            return second == Answer.YES ? Answer.YES : Answer.AS_PLAYER;
        }
        return Answer.NO;
    }

    /** One command of a line. Non-vanilla plugin commands always run as the player unless ai.bypass is set. */
    private static Answer one(Player player, String[] words) {
        Command command = Bukkit.getCommandMap().getCommand(words[0].toLowerCase(Locale.ROOT));
        if (command == null || !command.testPermissionSilent(player)) {
            return Answer.NO;
        }
        if (isVanilla(command)) {
            return inside(player, command, words);
        }
        return command instanceof PluginIdentifiableCommand owned
                ? fits(player, owned.getPlugin(), command, words) : Answer.AS_PLAYER;
    }

    /**
     * Some of Minecraft's commands need more for parts of them, like "random reset" when everyone may use random.
     * Reads the command as the console would, then checks each word of it for the player.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Answer inside(Player player, Command command, String[] words) {
        List<ParsedCommandNode<?>> nodes = parse(command, words);
        if (nodes == null) {
            return Answer.AS_PLAYER;
        }
        try {
            Object asPlayer = command.getClass().getMethod("getListener", CommandSender.class).invoke(null, player);
            for (ParsedCommandNode node : nodes.subList(Math.min(1, nodes.size()), nodes.size())) { // the command itself was checked already
                if (!node.getNode().canUse(asPlayer)) {
                    return Answer.NO;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            JavaPlugin.getPlugin(ConnectorPlugin.class).getSLF4JLogger().warn("Could not check {}", words[0], e);
            return Answer.AS_PLAYER;
        }
        return nodes.isEmpty() ? Answer.AS_PLAYER : Answer.YES; // nothing was read, so nothing was checked
    }

    /** The parts of one of Minecraft's commands, read as the console would. Null if it could not be read. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<ParsedCommandNode<?>> parse(Command command, String[] words) {
        try {
            // Paper has no API for this
            Method source = command.getClass().getMethod("getListener", CommandSender.class);
            Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            Object commands = server.getClass().getMethod("getCommands").invoke(server);
            CommandDispatcher dispatcher = (CommandDispatcher) commands.getClass().getMethod("getDispatcher").invoke(commands);
            String[] line = words.clone();
            line[0] = line[0].toLowerCase(Locale.ROOT);
            CommandContextBuilder context = dispatcher.parse(String.join(" ", line),
                    source.invoke(null, Bukkit.getConsoleSender())).getContext();
            List<ParsedCommandNode<?>> nodes = new ArrayList<>();
            for (; context != null; context = context.getChild()) {
                nodes.addAll((List<ParsedCommandNode<?>>) context.getNodes());
            }
            return nodes;
        } catch (ReflectiveOperationException | RuntimeException e) {
            JavaPlugin.getPlugin(ConnectorPlugin.class).getSLF4JLogger().warn("Could not check {}", words[0], e);
            return null;
        }
    }

    /** The other name of a command that a plugin replaced (give and minecraft:give), or null if there is none. */
    private static String twin(String name) {
        String other = name.startsWith("minecraft:") ? name.substring("minecraft:".length())
                : name.contains(":") ? null : "minecraft:" + name;
        if (other == null) {
            return null;
        }
        Command command = Bukkit.getCommandMap().getCommand(name);
        Command twin = Bukkit.getCommandMap().getCommand(other);
        return command == null || twin == null || command == twin || isVanilla(command) == isVanilla(twin) ? null : other;
    }

    /**
     * For running a line as the console on behalf of a player: if a part resolved to a plugin command that replaced a
     * vanilla command (so permission came from its minecraft: twin), rewrites that part to the vanilla twin so the
     * console runs the vanilla command instead of the plugin's replacement.
     */
    static String forConsole(Player player, String commandLine, boolean ignoreBypass) {
        String line = clean(commandLine);
        if (!ignoreBypass && hasNode(player, BYPASS)) {
            return line;
        }
        // "run" only starts another command after these, anywhere else it is just text
        boolean chains = line.split("\\s+", 2)[0].toLowerCase(Locale.ROOT).matches("(minecraft:)?(execute|return)");
        String[] parts = chains ? RUN.split(line) : new String[]{line};
        boolean changed = false;
        for (int i = 0; i < parts.length; i++) {
            String[] words = parts[i].strip().split("\\s+", 2);
            String name = words[0].toLowerCase(Locale.ROOT);
            Command command = Bukkit.getCommandMap().getCommand(name);
            String other = twin(name);
            if (command != null && !isVanilla(command) && other != null && other.startsWith("minecraft:")) {
                parts[i] = other + (words.length > 1 ? " " + words[1] : "");
                changed = true;
            }
        }
        if (!changed) {
            return line;
        }
        for (int i = 0; i < parts.length; i++) {
            parts[i] = parts[i].strip();
        }
        return String.join(" run ", parts);
    }

    /**
     * For running a line as the player: uses the twin of a command (see {@link #twin}) where the player may use only
     * that one, so a permission for either is enough there too.
     */
    static String usable(Player player, String commandLine) {
        String line = clean(commandLine);
        String[] parts = RUN.split(line);
        boolean changed = false;
        for (int i = 0; i < parts.length; i++) {
            String[] words = parts[i].strip().split("\\s+", 2);
            String name = words[0].toLowerCase(Locale.ROOT);
            String other = twin(name);
            if (other != null && !Bukkit.getCommandMap().getCommand(name).testPermissionSilent(player)
                    && Bukkit.getCommandMap().getCommand(other).testPermissionSilent(player)) {
                parts[i] = other + (words.length > 1 ? " " + words[1] : "");
                changed = true;
            }
        }
        if (!changed) {
            return line;
        }
        for (int i = 0; i < parts.length; i++) {
            parts[i] = parts[i].strip();
        }
        return String.join(" run ", parts);
    }

    private static boolean isVanilla(Command command) {
        return command.getClass().getName().equals(VANILLA);
    }

    /**
     * Compares the command with every permission that is known for its plugin. "lp user Bob permission set" fits
     * luckperms.user.permission.set. Fast-fails with NO when matching permissions exist and the player has none of
     * them; otherwise returns AS_PLAYER so the plugin command runs as the player and checks itself.
     */
    private static Answer fits(Player player, Plugin plugin, Command command, String[] words) {
        Set<String> fitting = fitting(known(player, plugin), plugin, command, words);
        if (fitting.isEmpty()) {
            return Answer.AS_PLAYER;
        }
        if (fitting.stream().noneMatch(node -> hasNode(player, node))) {
            return Answer.NO;
        }
        return Answer.AS_PLAYER;
    }

    /** Every permission of the plugin that is known: registered, in its plugin.yml, or given to the player. */
    private static Set<String> known(Player player, Plugin plugin) {
        String prefix = plugin.getName().toLowerCase(Locale.ROOT) + ".";
        Set<String> known = new HashSet<>();
        for (Permission permission : plugin.getPluginMeta().getPermissions()) {
            collect(permission.getName(), prefix, known, 0);
        }
        for (Permission permission : Bukkit.getPluginManager().getPermissions()) {
            collect(permission.getName(), prefix, known, 0);
        }
        for (PermissionAttachmentInfo info : player.getEffectivePermissions()) {
            collect(info.getPermission(), prefix, known, 0);
        }
        return known;
    }

    /** The known permissions of the plugin that fit the command. */
    private static Set<String> fitting(Set<String> known, Plugin plugin, Command command, String[] words) {
        String prefix = plugin.getName().toLowerCase(Locale.ROOT) + ".";
        Set<String> names = new HashSet<>();
        names.add(command.getName().toLowerCase(Locale.ROOT));
        command.getAliases().forEach(alias -> names.add(alias.toLowerCase(Locale.ROOT)));
        List<String> args = Arrays.stream(words).skip(1).map(word -> word.toLowerCase(Locale.ROOT)).toList();

        Set<String> fitting = new HashSet<>();
        for (String node : known) {
            if (node.endsWith("*")) {
                continue;
            }
            String[] path = node.substring(prefix.length()).split("\\.");
            if (path.length == 0) {
                continue;
            }
            boolean about = names.contains(path[0]);
            boolean fits = about ? inOrder(path, 1, args)
                    : !args.isEmpty() && path[0].equals(args.getFirst()) && inOrder(path, 0, args);
            if (fits) {
                fitting.add(node);
            }
        }
        return fitting;
    }

    /** Adds a permission and everything below it. */
    private static void collect(String node, String prefix, Set<String> known, int depth) {
        String name = node.toLowerCase(Locale.ROOT);
        boolean own = name.startsWith(prefix) && name.length() > prefix.length();
        if (!own || !known.add(name) || depth > 20) {
            return;
        }
        Permission permission = Bukkit.getPluginManager().getPermission(node);
        if (permission != null) {
            new ArrayList<>(permission.getChildren().keySet()).forEach(child -> collect(child, prefix, known, depth + 1));
        }
    }

    /** Whether the words of the node, from a position on, all come up in the arguments in the same order. */
    private static boolean inOrder(String[] path, int from, List<String> args) {
        int i = from;
        for (String arg : args) {
            if (i < path.length && path[i].equals(arg)) {
                i++;
            }
        }
        return i == path.length;
    }
}
