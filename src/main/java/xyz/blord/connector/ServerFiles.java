package xyz.blord.connector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Resolves and guards relative paths inside the server directory.
 * Always blocks plugins/AIConnector (and the plugin's own data folder) and server.properties,
 * and limits writes to plugin configs, server config files, and plugins/update/*.jar.
 */
final class ServerFiles {
    private static final Set<String> WRITABLE_ROOT_FILES = Set.of(
            "bukkit.yml",
            "spigot.yml",
            "paper.yml",
            "purpur.yml",
            "pufferfish.yml",
            "commands.yml",
            "permissions.yml",
            "help.yml"
    );

    static final class RefusedException extends Exception {
        final int status;

        RefusedException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    record Resolved(String relative, Path path) {
    }

    private final Path serverRoot;
    private final Path pluginDataDir;
    private final Path defaultPluginDir;
    private final Path serverProperties;

    ServerFiles(Path serverRoot, Path pluginDataDir) throws IOException {
        this.serverRoot = serverRoot.toAbsolutePath().toRealPath();
        this.pluginDataDir = pluginDataDir.toAbsolutePath().toRealPath();
        this.defaultPluginDir = this.serverRoot.resolve("plugins").resolve("AIConnector").normalize();
        this.serverProperties = this.serverRoot.resolve("server.properties").normalize();
    }

    /** Resolves a directory path for listing. Empty path means the server root. */
    Resolved resolveDir(String raw) throws RefusedException, IOException {
        List<String> segments = parseSegments(raw, true);
        if (isBlockedLogical(segments)) {
            throw new RefusedException(403, "path is blocked");
        }
        Path target = resolvePath(segments);
        if (!Files.exists(target)) {
            throw new RefusedException(404, "no such directory");
        }
        Path real = target.toRealPath();
        checkInsideAndAllowed(real);
        if (!Files.isDirectory(real)) {
            throw new RefusedException(404, "not a directory");
        }
        return new Resolved(String.join("/", segments), real);
    }

    /** Resolves an existing regular file for reading. */
    Resolved resolveRead(String raw) throws RefusedException, IOException {
        List<String> segments = parseSegments(raw, false);
        if (isBlockedLogical(segments)) {
            throw new RefusedException(403, "path is blocked");
        }
        Path target = resolvePath(segments);
        if (!Files.exists(target)) {
            throw new RefusedException(404, "no such file");
        }
        Path real = target.toRealPath();
        checkInsideAndAllowed(real);
        if (!Files.isRegularFile(real)) {
            throw new RefusedException(404, "not a regular file");
        }
        return new Resolved(String.join("/", segments), real);
    }

    /** Resolves and validates a target file path for writing. Does not create parent directories yet. */
    Resolved resolveWrite(String raw) throws RefusedException, IOException {
        List<String> segments = parseSegments(raw, false);
        if (isBlockedLogical(segments)) {
            throw new RefusedException(403, "path is blocked");
        }
        if (!isWritableLogical(segments)) {
            throw new RefusedException(403, "writing to this path is not allowed");
        }
        Path target = resolvePath(segments);
        // Walk every existing prefix to ensure no symlink escapes the root or enters a blocked area.
        Path current = serverRoot;
        for (int i = 0; i < segments.size(); i++) {
            current = current.resolve(segments.get(i));
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (i == segments.size() - 1 && Files.isSymbolicLink(current)) {
                    throw new RefusedException(403, "cannot write to a symbolic link");
                }
                Path real = current.toRealPath();
                checkInsideAndAllowed(real);
            } else {
                break;
            }
        }
        if (Files.isDirectory(target)) {
            throw new RefusedException(400, "target is a directory");
        }
        Path real = realTarget(target);
        checkWritableReal(real);
        return new Resolved(String.join("/", segments), real);
    }

    /** Creates the parent directories of a validated write target, and returns where it ends up. */
    Path ensureWritableParent(Path target) throws RefusedException, IOException {
        Path parent = target.getParent();
        if (parent == null) {
            throw new RefusedException(403, "invalid target directory");
        }
        Files.createDirectories(parent);
        Path real = parent.toRealPath().resolve(target.getFileName());
        checkWritableReal(real);
        return real;
    }

    /** Where a path really is, also if the end of it does not exist yet. */
    private static Path realTarget(Path target) throws IOException {
        Deque<Path> missing = new ArrayDeque<>();
        Path existing = target;
        while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            missing.addFirst(existing.getFileName());
            existing = existing.getParent();
        }
        Path real = existing.toRealPath();
        for (Path name : missing) {
            real = real.resolve(name);
        }
        return real;
    }

    /** A link must not lead a write somewhere that could not be asked for directly. */
    private void checkWritableReal(Path real) throws RefusedException {
        checkInsideAndAllowed(real);
        List<String> segments = new ArrayList<>();
        serverRoot.relativize(real).forEach(part -> segments.add(part.toString()));
        if (!isWritableLogical(segments)) {
            throw new RefusedException(403, "writing to this path is not allowed");
        }
    }

    /** Lists a resolved directory, omitting blocked entries and symlinks resolving outside the server root. */
    List<Map<String, Object>> list(Resolved dir) throws IOException {
        List<Map<String, Object>> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir.path())) {
            for (Path child : stream.toList()) {
                String name = child.getFileName().toString();
                List<String> childSegments = new ArrayList<>();
                if (!dir.relative().isEmpty()) {
                    childSegments.addAll(List.of(dir.relative().split("/")));
                }
                childSegments.add(name);
                if (isBlockedLogical(childSegments)) {
                    continue;
                }
                Path real;
                try {
                    real = child.toRealPath();
                } catch (IOException e) {
                    continue; // broken symlink or unreadable entry
                }
                if (!isInsideAndAllowed(real)) {
                    continue;
                }
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(real, BasicFileAttributes.class);
                } catch (IOException e) {
                    continue;
                }
                boolean isDir = attrs.isDirectory();
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", name);
                item.put("dir", isDir);
                item.put("size", isDir ? 0L : attrs.size());
                item.put("modified", attrs.lastModifiedTime().toMillis());
                entries.add(item);
            }
        }
        entries.sort(Comparator
                .comparing((Map<String, Object> m) -> !(Boolean) m.get("dir"))
                .thenComparing(m -> ((String) m.get("name")).toLowerCase(Locale.ROOT)));
        return entries;
    }

    private Path resolvePath(List<String> segments) throws RefusedException {
        try {
            Path path = serverRoot;
            for (String segment : segments) {
                path = path.resolve(segment);
            }
            return path;
        } catch (InvalidPathException e) {
            throw new RefusedException(400, "invalid path");
        }
    }

    private void checkInsideAndAllowed(Path real) throws RefusedException {
        if (!isInsideAndAllowed(real)) {
            throw new RefusedException(403, "path is blocked");
        }
    }

    private boolean isInsideAndAllowed(Path real) {
        if (!real.startsWith(serverRoot)) {
            return false;
        }
        if (real.startsWith(pluginDataDir) || isSameOrUnderCaseInsensitive(real, pluginDataDir)) {
            return false;
        }
        if (isSameOrUnderCaseInsensitive(real, defaultPluginDir)) {
            return false;
        }
        if (isSameCaseInsensitive(real, serverProperties)) {
            return false;
        }
        try {
            // server.properties can be a link itself, so also compare the files
            return !Files.exists(serverProperties) || !Files.exists(real) || !Files.isSameFile(real, serverProperties);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isSameOrUnderCaseInsensitive(Path path, Path prefix) {
        if (path.getNameCount() < prefix.getNameCount()) {
            return false;
        }
        if (path.getRoot() != null && prefix.getRoot() != null
                && !path.getRoot().toString().equalsIgnoreCase(prefix.getRoot().toString())) {
            return false;
        }
        for (int i = 0; i < prefix.getNameCount(); i++) {
            if (!path.getName(i).toString().equalsIgnoreCase(prefix.getName(i).toString())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSameCaseInsensitive(Path a, Path b) {
        return a.getNameCount() == b.getNameCount() && isSameOrUnderCaseInsensitive(a, b);
    }

    private static boolean isBlockedLogical(List<String> segments) {
        if (segments.size() == 1 && segments.getFirst().equalsIgnoreCase("server.properties")) {
            return true;
        }
        return segments.size() >= 2
                && segments.get(0).equalsIgnoreCase("plugins")
                && segments.get(1).equalsIgnoreCase("AIConnector");
    }

    /** Names are case sensitive here, since a differently cased one is another file on Linux. */
    private static boolean isWritableLogical(List<String> segments) {
        if (segments.isEmpty()) {
            return false;
        }
        String top = segments.getFirst();
        if (segments.size() == 1) {
            return WRITABLE_ROOT_FILES.contains(top)
                    || (top.startsWith("paper-") && top.endsWith(".yml") && top.length() > "paper-.yml".length());
        }
        String file = segments.getLast();
        boolean jar = file.toLowerCase(Locale.ROOT).endsWith(".jar");
        if (top.equals("config")) {
            return !jar;
        }
        if (!top.equals("plugins") || segments.size() < 3) {
            return false; // never overwrite plugins/<name>.jar directly
        }
        String sub = segments.get(1);
        if (sub.startsWith(".") || sub.equalsIgnoreCase("AIConnector")) {
            return false; // .paper-remapped and the like hold jars that get run
        }
        if (sub.equalsIgnoreCase("update")) {
            return sub.equals("update") && segments.size() == 3 && file.endsWith(".jar") && file.length() > ".jar".length();
        }
        return !jar; // plugins/<other-plugin>/..., but some plugins load jars from there
    }

    static List<String> parseSegments(String raw, boolean allowEmpty) throws RefusedException {
        if (raw == null || raw.isEmpty()) {
            if (allowEmpty) {
                return List.of();
            }
            throw new RefusedException(400, "missing path");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\0' || c == '\\' || c == ':' || Character.isISOControl(c) || c == 0x2028 || c == 0x2029) {
                throw new RefusedException(400, "invalid path");
            }
        }
        if (raw.startsWith("/")) {
            throw new RefusedException(400, "path must be relative");
        }
        String trimmed = allowEmpty && raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
        if (trimmed.isEmpty()) {
            if (allowEmpty) {
                return List.of();
            }
            throw new RefusedException(400, "invalid path");
        }
        String[] parts = trimmed.split("/", -1);
        List<String> segments = new ArrayList<>(parts.length);
        for (String part : parts) {
            // Windows drops trailing dots and spaces, so "update." would be "update"
            if (part.isEmpty() || part.endsWith(".") || part.endsWith(" ")) {
                throw new RefusedException(400, "invalid path");
            }
            segments.add(part);
        }
        return segments;
    }
}
