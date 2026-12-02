package xyz.blord.connector;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Where tokens and the certificate are kept: outside the server folder, so people who can upload files to the
 * server cannot add their own. If there is no such place, outside is false and nothing saved is trusted.
 */
record PrivateFolder(Path path, boolean outside) {

    /** Can be set with -Daiconnector.secrets=... in the start command. */
    private static final String PROPERTY = "aiconnector.secrets";

    static PrivateFolder find(Path serverFolder, Path dataFolder) throws IOException {
        Path server = serverFolder.toRealPath();
        String chosen = System.getProperty(PROPERTY);
        Path base = chosen != null ? Path.of(chosen) : Path.of(System.getProperty("user.home"), ".ai-connector");
        try {
            Path wanted = base.toAbsolutePath().normalize();
            // checked before making it, and again with links followed
            if (!wanted.startsWith(server)) {
                Files.createDirectories(wanted);
                Credentials.restrict(wanted, "rwx------");
                Path folder = wanted.toRealPath().resolve(id(server));
                if (!folder.startsWith(server)) {
                    Files.createDirectories(folder);
                    Credentials.restrict(folder, "rwx------");
                    if (!folder.toRealPath().startsWith(server)) {
                        return new PrivateFolder(folder.toRealPath(), true);
                    }
                }
            }
        } catch (IOException e) {
            if (chosen != null) {
                throw e; // asked for on purpose, so do not quietly use something weaker
            }
        }
        if (chosen != null) {
            throw new IOException(PROPERTY + " must be outside the server folder");
        }
        Path folder = dataFolder.resolve("untrusted");
        Files.createDirectories(folder);
        Credentials.restrict(folder, "rwx------");
        return new PrivateFolder(folder, false);
    }

    /** Servers on the same machine each get their own. */
    private static String id(Path server) throws IOException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(server.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }
}
