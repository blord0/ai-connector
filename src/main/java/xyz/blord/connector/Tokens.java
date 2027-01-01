package xyz.blord.connector;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One token per person. Only their hashes are kept, so the saved file cannot be used to connect. */
final class Tokens {
    /** Long enough that nobody can make another token with the same start. */
    private static final int ID_LENGTH = 32;
    private static final String PREFIX = "Bearer ";
    private static final String DEFAULT_COLOR = "aqua";
    /** Can only do what a normal player could: no files, no chunk loading, commands only as a player who asked. */
    static final String RESTRICTED = "restricted";
    /** Everything the connector allows: console commands, files, chunk loading. */
    static final String ELEVATED = "elevated";
    /** Colors that tokens with these names (in lower case) start with. */
    private static final Map<String, String> DEFAULT_COLORS = Map.of(
            "chat", "#10a37f-#5ce1b8",
            "claude", "#d97757-#f4a261",
            "gemini", "#4285f4-#9b72cb"
    );

    /**
     * Phrase is what players say to talk to the one with this token. Color is that of its name in chat.
     * Mode is restricted or elevated.
     */
    private record Entry(String hash, String phrase, String color, String mode) {
        Entry {
            color = color == null ? DEFAULT_COLOR : color; // files from before there were colors
            mode = mode == null ? RESTRICTED : mode; // tokens from before there were modes
        }

        Entry with(String newPhrase, String newColor, String newMode) {
            return new Entry(hash, newPhrase, newColor, newMode);
        }
    }

    private final Path file;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    /** Name to hash. Replaced as a whole, so it can be read from any thread. */
    private volatile Map<String, Entry> hashes = Map.of();
    /** Name to precompiled phrase pattern, kept in sync with {@link #hashes}. */
    private volatile Map<String, Pattern> patterns = Map.of();
    /** Whether a removed token may still be in the file. */
    private boolean unsaved;

    Tokens(Path file) throws IOException {
        this.file = file;
        if (Files.exists(file)) {
            String text = Files.readString(file);
            Map<String, Entry> saved = parseAndValidate(text);
            publish(saved);
            if (missingFields(text)) {
                try {
                    writeFile(saved); // so the color and mode can be seen in the file
                } catch (IOException e) {
                    // they are loaded right, the next change saves them
                }
            }
        }
    }

    /**
     * Reloads tokens from disk, validating before publishing so a broken file leaves the current tokens untouched.
     * Returns names of tokens that were removed or had their hash replaced.
     * beforeSwitch gets the new and old names of renamed tokens, before they have the new ones.
     */
    synchronized Set<String> reload(Consumer<Map<String, String>> beforeSwitch) throws IOException {
        if (unsaved) {
            throw new IOException("a removed or restricted token could not be saved, change another token first to save it");
        }
        if (!Files.exists(file) && !hashes.isEmpty()) {
            throw new IOException(file + " is missing");
        }
        String text = Files.exists(file) ? Files.readString(file) : null;
        Map<String, Entry> loaded = text != null ? parseAndValidate(text) : Map.of();
        Set<String> removed = new HashSet<>();
        for (Map.Entry<String, Entry> previous : hashes.entrySet()) {
            Entry next = loaded.get(previous.getKey());
            if (next == null || !previous.getValue().hash().equals(next.hash())) {
                removed.add(previous.getKey());
            }
        }
        Map<String, String> renamed = new TreeMap<>();
        loaded.forEach((name, entry) -> hashes.forEach((old, previous) -> {
            if (!name.equals(old) && entry.hash().equals(previous.hash())) {
                renamed.put(name, old);
            }
        }));
        beforeSwitch.accept(renamed);
        publish(loaded);
        try {
            if (text != null && missingFields(text)) {
                writeFile(loaded); // so the color and mode can be seen in the file
            }
        } catch (IOException e) {
            // they are loaded right, the next change saves them
        }
        return removed;
    }

    /** Whether a token in the file has no color or mode yet. Only call it on text that was read without errors. */
    private static boolean missingFields(String text) {
        return JsonParser.parseString(text).getAsJsonObject().asMap().values().stream()
                .anyMatch(entry -> !entry.getAsJsonObject().has("color") || !entry.getAsJsonObject().has("mode"));
    }

    Set<String> names() {
        return hashes.keySet();
    }

    private Map<String, Entry> parseAndValidate(String text) throws IOException {
        Map<String, Entry> saved;
        try {
            saved = gson.fromJson(text, new TypeToken<Map<String, Entry>>() {
            }.getType());
        } catch (JsonParseException e) {
            throw new IOException(file + " is not valid JSON: " + e.getMessage(), e);
        }
        if (saved == null) {
            throw new IOException(file + " is empty or broken");
        }
        Set<String> seenNames = new HashSet<>();
        for (Map.Entry<String, Entry> entry : saved.entrySet()) {
            if (!validName(entry.getKey()) || entry.getValue() == null || entry.getValue().hash() == null
                    || !entry.getValue().hash().matches("[0-9a-f]{64}") || !validStoredPhrase(entry.getValue().phrase())
                    || !validNameColor(entry.getValue().color()) || !validMode(entry.getValue().mode())) {
                throw new IOException(file + " was changed by something else");
            }
            if (!seenNames.add(entry.getKey().toLowerCase(Locale.ROOT))) {
                throw new IOException(file + " has duplicate token names: " + entry.getKey());
            }
        }
        saved.forEach((name, entry) -> saved.forEach((other, its) -> {
            if (!name.equals(other) && find(entry.phrase(), its.phrase()) >= 0) {
                throw new IllegalStateException(file + " has clashing phrases: " + name + " and " + other);
            }
        }));
        return saved;
    }

    /** A color by name, like gold, or as #rrggbb. Null if it is neither. */
    static TextColor color(String color) {
        return color.startsWith("#") ? color.matches("#[0-9a-fA-F]{6}") ? TextColor.fromHexString(color) : null
                : NamedTextColor.NAMES.value(color);
    }

    /** A color, or a gradient like #rrggbb-#rrggbb. */
    static boolean validNameColor(String color) {
        return color.matches("#[0-9a-fA-F]{6}-#[0-9a-fA-F]{6}") || color(color) != null;
    }

    /** Summary of a token for listing. */
    record Info(String name, String phrase, String mode, Component tag) {
    }

    /** Text in the color of a token's name, aqua if the token is gone. */
    Component inNameColor(String name, String text) {
        Entry entry = hashes.get(name);
        return inColor(entry == null ? DEFAULT_COLOR : entry.color(), text);
    }

    private static Component inColor(String color, String text) {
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
        changed.put(name, entry.with(entry.phrase(), color, entry.mode()));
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
        changed.put(newName, entry.with(phrase, entry.color(), entry.mode()));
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
        changed.put(name, changed.get(name).with(phrase, changed.get(name).color(), changed.get(name).mode()));
        save(changed);
        return true;
    }

    static boolean validMode(String mode) {
        return mode.equals(RESTRICTED) || mode.equals(ELEVATED);
    }

    /** Changes the mode right away, the next request already gets it. */
    synchronized boolean setMode(String name, String mode) throws IOException {
        Entry entry = hashes.get(name);
        if (entry == null) {
            return false;
        }
        if (!validMode(mode)) {
            throw new IllegalStateException("The mode is restricted or elevated");
        }
        Map<String, Entry> changed = new TreeMap<>(hashes);
        changed.put(name, entry.with(entry.phrase(), entry.color(), mode));
        if (mode.equals(RESTRICTED)) {
            publish(changed); // first, so it is restricted even if saving fails
            unsaved = true;
        }
        save(changed);
        return true;
    }

    /** The mode of a token. Restricted if the token is gone, so nothing gets more than it should. */
    String mode(String name) {
        Entry entry = hashes.get(name);
        return entry == null ? RESTRICTED : entry.mode();
    }

    boolean restricted(String name) {
        return mode(name).equals(RESTRICTED);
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
                DEFAULT_COLORS.getOrDefault(name.toLowerCase(Locale.ROOT), DEFAULT_COLOR), RESTRICTED));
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
        unsaved = true;
        writeFile(changed);
        return true;
    }

    boolean exists(String name) {
        return hashes.containsKey(name);
    }

    /** Sorted summary of all configured tokens. */
    List<Info> list() {
        return new TreeMap<>(hashes).entrySet().stream()
                .map(e -> new Info(e.getKey(), e.getValue().phrase(), e.getValue().mode(),
                        inColor(e.getValue().color(), "[" + e.getKey() + "]")))
                .toList();
    }

    /** The whole hash, to tell a token from a new one with the same name. Null if there is none. Never show it. */
    String hashOf(String name) {
        Entry entry = hashes.get(name);
        return entry == null ? null : entry.hash();
    }

    /** The start of the hash, which is safe to show. */
    String id(String name) {
        return hashes.get(name).hash().substring(0, ID_LENGTH);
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
        unsaved = false;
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
