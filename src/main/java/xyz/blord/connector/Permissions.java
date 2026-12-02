package xyz.blord.connector;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.regex.Pattern;

/** Answers what a player may do. Call it on the main thread. */
final class Permissions {
    static final String TALK = "ai.talk";
    static final String BYPASS = "ai.bypass";

    private static final Pattern RUN = Pattern.compile("\\srun\\s+");
    private static final String VANILLA = "org.bukkit.craftbukkit.command.VanillaCommandWrapper";

    private Permissions() {
    }

    /** Removes the slash of a typed command. The only place that does, so a check and a run see the same. */
    static String clean(String command) {
        String line = command.strip();
        return line.startsWith("/") ? line.substring(1) : line;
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

    /**
     * Whether a command may be run for the player: always with ai.bypass, otherwise only Minecraft's
     * own commands, and only if they could run them themselves.
     */
    static boolean canRun(Player player, String commandLine) {
        if (isOwnCommand(commandLine)) {
            return false; // only the console, whatever permissions someone has
        }
        if (hasNode(player, BYPASS)) {
            return true;
        }
        String line = clean(commandLine);
        if (line.contains("@") && !hasNode(player, "minecraft.command.selector")) {
            return false; // may be a selector, also inside text
        }
        // "execute ... run seed" needs both execute and seed
        for (String part : RUN.split(line)) {
            String label = part.strip().split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
            Command command = Bukkit.getCommandMap().getCommand(label);
            // Only Minecraft's own commands can be checked. Plugins and aliases check inside the command,
            // or not at all, and the command would run with the power of the console.
            if (command == null || !command.getClass().getName().equals(VANILLA) || !command.testPermissionSilent(player)) {
                return false;
            }
        }
        return true;
    }
}
