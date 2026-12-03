package xyz.blord.connector;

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

    /** Phrase is what players say to talk to the one with this token. */
    private record Entry(String hash, String phrase) {
    }

    private final Path file;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    /** Name to hash. Replaced as a whole, so it can be read from any thread. */
    private volatile Map<String, Entry> hashes = Map.of();
    /** Tokens from a file that others could have changed. They do not work until the console approves them. */
    private volatile Map<String, Entry> waiting = Map.of();

    Tokens(Path file, boolean trusted) throws IOException {
        this.file = file;
        if (Files.exists(file)) {
            Map<String, Entry> saved = gson.fromJson(Files.readString(file), new TypeToken<Map<String, Entry>>() {
            }.getType());
            if (saved == null) {
                throw new IOException(file + " is empty or broken");
            }
            for (Map.Entry<String, Entry> entry : saved.entrySet()) {
                if (!validName(entry.getKey()) || entry.getValue() == null || entry.getValue().hash() == null
                        || !entry.getValue().hash().matches("[0-9a-f]{64}") || !validPhrase(entry.getValue().phrase())) {
                    throw new IOException(file + " was changed by something else");
                }
            }
            saved.forEach((name, entry) -> saved.forEach((other, its) -> {
                if (!name.equals(other) && find(entry.phrase(), its.phrase()) >= 0) {
                    throw new IllegalStateException(file + " has clashing phrases: " + name + " and " + other);
                }
            }));
            if (trusted) {
                hashes = Map.copyOf(saved);
            } else {
                waiting = Map.copyOf(saved);
            }
        }
    }

    static boolean validName(String name) {
        return name.matches("[A-Za-z0-9_-]{1,32}");
    }

    static boolean validPhrase(String phrase) {
        return phrase != null && phrase.length() <= 32 && phrase.matches("[\\p{L}\\p{N}_'-]+( [\\p{L}\\p{N}_'-]+)*");
    }

    /** Where the phrase is said as its own words, or -1. "bob" is not in "bobby" or "bob-2". */
    private static int find(String said, String phrase) {
        Matcher matcher = Pattern.compile("(?<!\\w)(?<!\\w-)" + Pattern.quote(phrase.toLowerCase(Locale.ROOT)) + "(?!\\w|-\\w)",
                Pattern.UNICODE_CHARACTER_CLASS).matcher(said.toLowerCase(Locale.ROOT));
        return matcher.find() ? matcher.start() : -1;
    }

    /** Whose message this is: the one whose phrase comes first. Null if there is no phrase in it. */
    String addressee(String said) {
        String first = null;
        int start = Integer.MAX_VALUE;
        for (Map.Entry<String, Entry> entry : hashes.entrySet()) {
            int found = find(said, entry.getValue().phrase());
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
        needDecision();
        if (!hashes.containsKey(name)) {
            return false;
        }
        checkPhrase(name, phrase);
        Map<String, Entry> changed = new TreeMap<>(hashes);
        changed.put(name, new Entry(changed.get(name).hash(), phrase));
        save(changed);
        return true;
    }

    /** The phrase of a token, or its name if the token is gone. */
    String phrase(String name) {
        Entry entry = hashes.get(name);
        return entry == null ? name : entry.phrase();
    }

    private void needDecision() {
        if (!waiting.isEmpty()) {
            throw new IllegalStateException("approve or discard the saved tokens first");
        }
    }

    /** Makes a token and returns it. This is the only time it can be seen. Null if the name is taken. */
    synchronized String add(String name, String phrase) throws IOException {
        if (!waiting.isEmpty()) {
            throw new IllegalStateException("approve or discard the saved tokens first");
        }
        if (hashes.keySet().stream().anyMatch(name::equalsIgnoreCase)) {
            return null;
        }
        checkPhrase(name, phrase);
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Map<String, Entry> changed = new TreeMap<>(hashes);
        changed.put(name, new Entry(hash(token), phrase));
        save(changed);
        return token;
    }

    /** Removes a token. It stops working right away. */
    synchronized boolean remove(String name) throws IOException {
        if (!waiting.isEmpty()) {
            throw new IllegalStateException("approve or discard the saved tokens first");
        }
        Map<String, Entry> changed = new TreeMap<>(hashes);
        if (changed.remove(name) == null) {
            return false;
        }
        hashes = Map.copyOf(changed); // first, so it stops working even if saving fails
        save(changed);
        return true;
    }

    /** Names with the start of each hash, to tell tokens apart. */
    boolean exists(String name) {
        return hashes.containsKey(name);
    }

    List<String> list() {
        return describe(hashes);
    }

    List<String> waiting() {
        return describe(waiting);
    }

    /** The start of the hash, which is safe to show. */
    String id(String name) {
        return hashes.get(name).hash().substring(0, ID_LENGTH);
    }

    /** Lets the waiting tokens work until the server stops. */
    synchronized void approve() {
        needWaiting();
        hashes = waiting;
        waiting = Map.of();
    }

    private void needWaiting() {
        if (waiting.isEmpty()) {
            throw new IllegalStateException("there are no tokens waiting for approval");
        }
    }

    synchronized void discard() throws IOException {
        needWaiting();
        waiting = Map.of();
        save(Map.of());
    }

    private static List<String> describe(Map<String, Entry> tokens) {
        return new TreeMap<>(tokens).entrySet().stream()
                .map(e -> e.getKey() + " (\"" + e.getValue().phrase() + "\") [" + e.getValue().hash().substring(0, ID_LENGTH) + "]").toList();
    }

    /** Whose token this is, or null if it is wrong. */
    String owner(String authorization) {
        if (authorization == null || !authorization.startsWith(PREFIX)) {
            return null;
        }
        byte[] given = hash(authorization.substring(PREFIX.length())).getBytes(StandardCharsets.US_ASCII);
        String owner = null;
        for (Map.Entry<String, Entry> entry : hashes.entrySet()) {
            if (MessageDigest.isEqual(given, entry.getValue().hash().getBytes(StandardCharsets.US_ASCII))) {
                owner = entry.getKey();
            }
        }
        return owner;
    }

    private void save(Map<String, Entry> changed) throws IOException {
        Path unfinished = file.resolveSibling(file.getFileName() + ".tmp");
        Credentials.write(unfinished, gson.toJson(changed));
        try {
            Files.move(unfinished, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(unfinished, file, StandardCopyOption.REPLACE_EXISTING);
        }
        hashes = Map.copyOf(changed);
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
