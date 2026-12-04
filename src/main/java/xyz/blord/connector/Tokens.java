package xyz.blord.connector;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One token per person. Only their hashes are kept, so the saved file cannot be used to connect. */
final class Tokens {
    /** Long enough that nobody can make another token with the same start. */
    private static final int ID_LENGTH = 32;
    private static final String PREFIX = "Bearer ";
    private static final String DEFAULT_COLOR = "aqua";
    /** Colors that tokens with these names (in lower case) start with. */
    private static final Map<String, String> DEFAULT_COLORS = Map.of("chat", "#10a37f", "claude", "#d97757", "gemini", "#4285f4");

    /** Phrase is what players say to talk to the one with this token. Color is that of its name in chat. */
    private record Entry(String hash, String phrase, String color) {
        Entry {
            color = color == null ? DEFAULT_COLOR : color; // files from before there were colors
        }
    }

    private final Path file;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    /** Name to hash. Replaced as a whole, so it can be read from any thread. */
    private volatile Map<String, Entry> hashes = Map.of();
    /** Name to precompiled phrase pattern, kept in sync with {@link #hashes}. */
    private volatile Map<String, Pattern> patterns = Map.of();

    Tokens(Path file) throws IOException {
        this.file = file;
        if (Files.exists(file)) {
            String text = Files.readString(file);
            Map<String, Entry> saved = gson.fromJson(text, new TypeToken<Map<String, Entry>>() {
            }.getType());
            if (saved == null) {
                throw new IOException(file + " is empty or broken");
            }
            for (Map.Entry<String, Entry> entry : saved.entrySet()) {
                if (!validName(entry.getKey()) || entry.getValue() == null || entry.getValue().hash() == null
                        || !entry.getValue().hash().matches("[0-9a-f]{64}") || !validStoredPhrase(entry.getValue().phrase())
                        || !validNameColor(entry.getValue().color())) {
                    throw new IOException(file + " was changed by something else");
                }
            }
            saved.forEach((name, entry) -> saved.forEach((other, its) -> {
                if (!name.equals(other) && find(entry.phrase(), its.phrase()) >= 0) {
                    throw new IllegalStateException(file + " has clashing phrases: " + name + " and " + other);
                }
            }));
            publish(saved);
            if (!saved.isEmpty() && !text.contains("\"color\"")) {
                writeFile(saved); // so the color can be seen in the file
            }
        }
    }

    /** A color by name, like gold, or as #rrggbb. Null if it is neither. */
    static TextColor color(String color) {
        return color.startsWith("#") ? color.length() == 7 ? TextColor.fromHexString(color) : null
                : NamedTextColor.NAMES.value(color);
    }

    /** A color, or a gradient like #rrggbb-#rrggbb. */
    private static boolean validNameColor(String color) {
        return color.matches("#[0-9a-fA-F]{6}-#[0-9a-fA-F]{6}") || color(color) != null;
    }

    /** Text in the color of a token's name, aqua if the token is gone. */
    Component inNameColor(String name, String text) {
        Entry entry = hashes.get(name);
        String color = entry == null ? DEFAULT_COLOR : entry.color();
        if (!color.contains("-")) {
            return Component.text(text, color(color));
        }
        TextColor from = color(color.substring(0, 7));
        TextColor to = color(color.substring(8));
        TextComponent.Builder line = Component.text();
        for (int i = 0; i < text.length(); i++) {
            line.append(Component.text(text.charAt(i), TextColor.lerp((float) i / Math.max(1, text.length() - 1), from, to)));
        }
        return line.build();
    }

    /** Changes the color right away. */
    synchronized boolean setColor(String name, String color) throws IOException {
        Entry entry = hashes.get(name);
        if (entry == null) {
            return false;
        }
        if (!validNameColor(color)) {
            throw new IllegalStateException("A color is a name like gold or dark_red, #rrggbb, or #rrggbb-#rrggbb for a gradient");
        }
        Map<String, Entry> changed = new TreeMap<>(hashes);
        changed.put(name, new Entry(entry.hash(), entry.phrase(), color));
        save(changed);
        return true;
    }

    /**
     * Gives a token another name, it keeps working. A phrase that was just the name changes with it.
     * beforeSwitch runs once nothing can refuse the new name anymore, but before the token has it.
     */
    synchronized boolean rename(String name, String newName, Runnable beforeSwitch) throws IOException {
        Entry entry = hashes.get(name);
        if (entry == null) {
            return false;
        }
        if (!validName(newName)) {
            throw new IllegalStateException("A name can have up to 32 letters, numbers and _ -");
        }
        if (name.equals(newName) || hashes.keySet().stream().anyMatch(n -> !n.equals(name) && n.equalsIgnoreCase(newName))) {
            throw new IllegalStateException("There already is a token with that name");
        }
        String phrase = entry.phrase().equalsIgnoreCase(name) ? newName : entry.phrase();
        checkPhrase(name, phrase);
        Map<String, Entry> changed = new TreeMap<>(hashes);
        changed.remove(name);
        changed.put(newName, new Entry(entry.hash(), phrase, entry.color()));
        writeFile(changed);
        beforeSwitch.run();
        publish(changed);
        return true;
    }

    static boolean validName(String name) {
        return name.matches("[A-Za-z0-9_-]{1,32}");
    }

    static boolean validPhrase(String phrase) {
        return validStoredPhrase(phrase)
                && phrase.codePoints().anyMatch(Character::isLetterOrDigit);
    }

    private static boolean validStoredPhrase(String phrase) {
        return phrase != null && phrase.length() <= 32
                && phrase.matches("[\\p{L}\\p{N}_'-]+( [\\p{L}\\p{N}_'-]+)*");
    }

    private static Pattern phrasePattern(String phrase) {
        return Pattern.compile("(?<!\\w)(?<!\\w-)" + Pattern.quote(phrase.toLowerCase(Locale.ROOT)) + "(?!\\w|-\\w)",
                Pattern.UNICODE_CHARACTER_CLASS);
    }

    private static Map<String, Pattern> compilePatterns(Map<String, Entry> entries) {
        Map<String, Pattern> compiled = new TreeMap<>();
        entries.forEach((name, entry) -> compiled.put(name, phrasePattern(entry.phrase())));
        return Map.copyOf(compiled);
    }

    /** Where the phrase is said as its own words, or -1. "bob" is not in "bobby" or "bob-2". */
    private static int find(String said, String phrase) {
        return find(said.toLowerCase(Locale.ROOT), phrasePattern(phrase));
    }

    private static int find(String lowerSaid, Pattern pattern) {
        Matcher matcher = pattern.matcher(lowerSaid);
        return matcher.find() ? matcher.start() : -1;
    }

    /** Whose message this is: the one whose phrase comes first. Null if there is no phrase in it. */
    String addressee(String said) {
        String lower = said.toLowerCase(Locale.ROOT);
        String first = null;
        int start = Integer.MAX_VALUE;
        for (Map.Entry<String, Pattern> entry : patterns.entrySet()) {
            int found = find(lower, entry.getValue());
            if (found >= 0 && found < start) {
                start = found;
                first = entry.getKey();
            }
        }
        return first;
    }

    private void checkPhrase(String name, String phrase) {
        if (!validPhrase(phrase)) {
            throw new IllegalStateException("A phrase can have up to 32 letters, numbers, spaces and _ ' -");
        }
        hashes.forEach((other, entry) -> {
            if (!other.equals(name) && (find(phrase, entry.phrase()) >= 0 || find(entry.phrase(), phrase) >= 0)) {
                throw new IllegalStateException("That would also wake up " + other + " (\"" + entry.phrase() + "\")");
            }
        });
    }

    /** Changes the phrase right away. */
    synchronized boolean setPhrase(String name, String phrase) throws IOException {
        if (!hashes.containsKey(name)) {
            return false;
        }
        checkPhrase(name, phrase);
        Map<String, Entry> changed = new TreeMap<>(hashes);
        changed.put(name, new Entry(changed.get(name).hash(), phrase, changed.get(name).color()));
        save(changed);
        return true;
    }

    /** The phrase of a token, or its name if the token is gone. */
    String phrase(String name) {
        Entry entry = hashes.get(name);
        return entry == null ? name : entry.phrase();
    }

    /** Makes a token and returns it. This is the only time it can be seen. Null if the name is taken. */
    synchronized String add(String name, String phrase) throws IOException {
        if (hashes.keySet().stream().anyMatch(name::equalsIgnoreCase)) {
            return null;
        }
        checkPhrase(name, phrase);
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Map<String, Entry> changed = new TreeMap<>(hashes);
        changed.put(name, new Entry(hash(token), phrase,
                DEFAULT_COLORS.getOrDefault(name.toLowerCase(Locale.ROOT), DEFAULT_COLOR)));
        save(changed);
        return token;
    }

    /** Removes a token. It stops working right away. */
    synchronized boolean remove(String name) throws IOException {
        Map<String, Entry> changed = new TreeMap<>(hashes);
        if (changed.remove(name) == null) {
            return false;
        }
        publish(changed); // first, so it stops working even if saving fails
        writeFile(changed);
        return true;
    }

    boolean exists(String name) {
        return hashes.containsKey(name);
    }

    /** Names with the start of each hash, to tell tokens apart. */
    List<String> list() {
        return describe(hashes);
    }

    /** The start of the hash, which is safe to show. */
    String id(String name) {
        return hashes.get(name).hash().substring(0, ID_LENGTH);
    }

    private static List<String> describe(Map<String, Entry> tokens) {
        return new TreeMap<>(tokens).entrySet().stream()
                .map(e -> e.getKey() + " (\"" + e.getValue().phrase() + "\", " + e.getValue().color() + ") [" + e.getValue().hash().substring(0, ID_LENGTH) + "]").toList();
    }

    /** Whose token this is, or null if it is wrong. */
    String owner(String authorization) {
        if (authorization == null || !authorization.startsWith(PREFIX)) {
            return null;
        }
        return ownerByHash(hash(authorization.substring(PREFIX.length())).getBytes(StandardCharsets.US_ASCII));
    }

    /** Whose token hash this is, or null if it is null or wrong. */
    String ownerByHash(byte[] givenHashAscii) {
        if (givenHashAscii == null) {
            return null;
        }
        String owner = null;
        for (Map.Entry<String, Entry> entry : hashes.entrySet()) {
            if (MessageDigest.isEqual(givenHashAscii, entry.getValue().hash().getBytes(StandardCharsets.US_ASCII))) {
                owner = entry.getKey();
            }
        }
        return owner;
    }

    private void save(Map<String, Entry> changed) throws IOException {
        writeFile(changed);
        publish(changed);
    }

    private void writeFile(Map<String, Entry> changed) throws IOException {
        Path unfinished = file.resolveSibling(file.getFileName() + ".tmp");
        Credentials.write(unfinished, gson.toJson(changed));
        try {
            Files.move(unfinished, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(unfinished, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void publish(Map<String, Entry> changed) {
        patterns = compilePatterns(changed);
        hashes = Map.copyOf(changed);
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
