package xyz.blord.connector;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContextBuilder;
import com.mojang.brigadier.context.ParsedCommandNode;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.entity.Player;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Answers what a player may do. Call it on the main thread. */
final class Permissions {
    static final String TALK = "ai.talk";
    static final String BYPASS = "ai.bypass";

    enum Answer {
        /** They may do it, so it can run with the power of the console. */
        YES,
        NO,
        /** It cannot be told from outside, so it may only run as the player. The command then checks itself. */
        AS_PLAYER
    }

    private static final Pattern RUN = Pattern.compile("\\srun\\s+");
    private static final String VANILLA = "org.bukkit.craftbukkit.command.VanillaCommandWrapper";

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

    /** Operators have every node, unless it was set to false for them. */
    static boolean hasNode(Player player, String node) {
        if (player.isPermissionSet(node)) {
            return player.hasPermission(node);
        }
        return player.isOp() || player.hasPermission(node);
    }

    /** Whether a command may be run for the player. Always with ai.bypass, except for managing tokens. */
    static Answer canRun(Player player, String commandLine) {
        if (isOwnCommand(commandLine)) {
            return Answer.NO; // only the console, whatever permissions someone has
        }
        if (hasNode(player, BYPASS)) {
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
            Answer one = either(player, words, parts.length > 1);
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
     * A plugin can replace one of Minecraft's commands (Essentials' give for give, while minecraft:give stays).
     * Then a permission for either of the two is enough, whichever name was used. Two plugins' commands never count
     * for each other.
     */
    private static Answer either(Player player, String[] words, boolean chained) {
        String name = words[0].toLowerCase(Locale.ROOT);
        Answer answer = one(player, words, chained);
        String other = twin(name);
        if (answer == Answer.YES || other == null) {
            return answer;
        }
        String[] twinWords = words.clone();
        twinWords[0] = other;
        Answer second = one(player, twinWords, chained);
        if (second == Answer.YES || answer == Answer.AS_PLAYER || second == Answer.AS_PLAYER) {
            return second == Answer.YES ? Answer.YES : Answer.AS_PLAYER;
        }
        return Answer.NO;
    }

    /** One command of a line. A plugin's command inside an execute chain can't be checked, so it is run as the player. */
    private static Answer one(Player player, String[] words, boolean chained) {
        Command command = Bukkit.getCommandMap().getCommand(words[0].toLowerCase(Locale.ROOT));
        if (command == null || !command.testPermissionSilent(player)) {
            return Answer.NO;
        }
        if (isVanilla(command)) {
            return inside(player, command, words);
        }
        Answer answer = command instanceof PluginIdentifiableCommand owned
                ? fits(player, owned.getPlugin(), command, words) : Answer.AS_PLAYER;
        return answer == Answer.YES && chained ? Answer.AS_PLAYER : answer;
    }

    /**
     * Some of Minecraft's commands need more for parts of them, like "random reset" when everyone may use random.
     * Reads the command as the console would, then checks each word of it for the player.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Answer inside(Player player, Command command, String[] words) {
        try {
            // Paper has no API for this
            Method source = command.getClass().getMethod("getListener", CommandSender.class);
            Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            Object commands = server.getClass().getMethod("getCommands").invoke(server);
            CommandDispatcher dispatcher = (CommandDispatcher) commands.getClass().getMethod("getDispatcher").invoke(commands);
            Object asPlayer = source.invoke(null, player);
            String[] line = words.clone();
            line[0] = line[0].toLowerCase(Locale.ROOT);
            CommandContextBuilder context = dispatcher.parse(String.join(" ", line),
                    source.invoke(null, Bukkit.getConsoleSender())).getContext();
            boolean first = true; // the command itself was checked already
            for (; context != null; context = context.getChild()) {
                for (ParsedCommandNode node : (List<ParsedCommandNode>) context.getNodes()) {
                    if (!first && !node.getNode().canUse(asPlayer)) {
                        return Answer.NO;
                    }
                    first = false;
                }
            }
            return Answer.YES;
        } catch (ReflectiveOperationException | RuntimeException e) {
            JavaPlugin.getPlugin(ConnectorPlugin.class).getSLF4JLogger().warn("Could not check {}", words[0], e);
            return Answer.AS_PLAYER;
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
     * luckperms.user.permission.set. Yes only if the player has all that fit and all that are about this command,
     * because plugins also check some inside the command.
     */
    private static Answer fits(Player player, Plugin plugin, Command command, String[] words) {
        String prefix = plugin.getName().toLowerCase(Locale.ROOT) + ".";
        Set<String> names = new HashSet<>();
        names.add(command.getName().toLowerCase(Locale.ROOT));
        command.getAliases().forEach(alias -> names.add(alias.toLowerCase(Locale.ROOT)));
        List<String> args = Arrays.stream(words).skip(1).map(word -> word.toLowerCase(Locale.ROOT)).toList();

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

        boolean anyFits = false;
        boolean hasOne = false;
        boolean hasAll = true;
        for (String node : known) {
            if (node.endsWith("*")) {
                continue;
            }
            String[] path = node.substring(prefix.length()).split("\\.");
            if (path.length == 0) {
                continue;
            }
            boolean has = hasNode(player, node);
            boolean about = names.contains(path[0]);
            boolean fits = about ? inOrder(path, 1, args)
                    : !args.isEmpty() && path[0].equals(args.getFirst()) && inOrder(path, 0, args);
            if (fits) {
                anyFits = true;
                hasOne |= has;
            }
            if (fits || about) {
                hasAll &= has; // others like essentials.gamemode.others may be checked inside
            }
        }
        if (!anyFits) {
            return Answer.AS_PLAYER;
        }
        if (!hasOne) {
            return Answer.NO;
        }
        return hasAll && !namesOthers(player, args) ? Answer.YES : Answer.AS_PLAYER;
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

    /** Commands about other people usually need more, which cannot always be seen. */
    private static boolean namesOthers(Player player, List<String> args) {
        for (String arg : args) {
            if (arg.contains("@") || arg.contains("*") || arg.equals("all") || arg.length() >= 32
                    || arg.chars().filter(c -> c == '-').count() >= 4) { // a UUID, which can be short (0-0-0-9-1f)
                return true;
            }
            if (!arg.equalsIgnoreCase(player.getName())
                    && (Bukkit.getPlayer(arg) != null || Bukkit.getOfflinePlayerIfCached(arg) != null)) {
                return true;
            }
        }
        return false;
    }
}
