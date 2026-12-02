package xyz.blord.connector;

import com.google.gson.GsonBuilder;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** The tokens and the TLS certificate. The certificate is made on the first start. */
record Credentials(Path folder, Tokens tokens, String fingerprint, SSLContext tls) {

    static Credentials loadOrCreate(PrivateFolder privateFolder) throws Exception {
        Path folder = privateFolder.path();
        Path passwordFile = folder.resolve("keystore-password.txt");
        String password = secret(passwordFile);
        Path keystore = folder.resolve("keystore.p12");
        if (!Files.exists(keystore)) {
            createCertificate(keystore, passwordFile);
        }
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            store.load(in, password.toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password.toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(store.getCertificate("connector").getEncoded());
        return new Credentials(folder, new Tokens(folder.resolve("tokens.json"), privateFolder.outside()), HexFormat.of().formatHex(hash), tls);
    }

    /** Makes a token and the file its owner connects with. Returns null if the name is taken. */
    Path addConnection(String name, String phrase, String host, int port) throws IOException {
        String token = tokens.add(name, phrase);
        if (token == null) {
            return null;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("host", host);
        data.put("port", port);
        data.put("token", token);
        data.put("fingerprint", fingerprint);
        Path connections = folder.resolve("connections");
        Path file = connectionFile(name);
        try {
            Files.createDirectories(connections);
            restrict(connections, "rwx------");
            write(file, new GsonBuilder().setPrettyPrinting().create().toJson(data));
        } catch (IOException e) {
            tokens.remove(name); // nobody has it, so it must not stay usable
            throw e;
        }
        return file;
    }

    Path connectionFile(String name) {
        return folder.resolve("connections").resolve(name + ".json");
    }

    @Override
    public String toString() {
        return "Credentials[hidden]";
    }

    private static String secret(Path file) throws IOException {
        if (!Files.exists(file)) {
            byte[] bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            Path unfinished = file.resolveSibling(file.getFileName() + ".tmp");
            write(unfinished, Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
            Files.move(unfinished, file);
        }
        String value = Files.readString(file).strip();
        if (value.length() < 32) {
            throw new IOException(file + " is too short, delete it to make a new one");
        }
        return value;
    }

    static void write(Path file, String text) throws IOException {
        if (!Files.exists(file)) {
            Files.createFile(file);
        }
        restrict(file, "rw-------");
        Files.writeString(file, text);
    }

    static void restrict(Path path, String permissions) throws IOException {
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        }
    }

    private static void createCertificate(Path keystore, Path passwordFile) throws Exception {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", windows ? "keytool.exe" : "keytool");
        Path unfinished = keystore.resolveSibling("keystore.tmp");
        Files.deleteIfExists(unfinished);
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "connector",
                "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=connector", "-validity", "36500",
                "-storetype", "PKCS12", "-keystore", unfinished.toString(), "-storepass:file", passwordFile.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("keytool took too long");
        }
        if (process.exitValue() != 0) {
            throw new IOException("keytool failed with code " + process.exitValue());
        }
        restrict(unfinished, "rw-------");
        Files.move(unfinished, keystore);
    }
}
