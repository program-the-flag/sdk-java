import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

class Play {
    static String digest(Path file) throws Exception {
        var hash = MessageDigest.getInstance("SHA-256");
        try (var input = new DigestInputStream(Files.newInputStream(file), hash)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    public static void main(String[] args) throws Exception {
        var root = Path.of(args[0]).toRealPath();
        var pins = new Properties();
        try (var input = Files.newInputStream(root.resolve("cli-release.properties"))) { pins.load(input); }
        var os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        var platform = os.contains("mac") ? "macos" : os.startsWith("windows") ? "windows" : os;
        var arch = switch (System.getProperty("os.arch")) {
            case "amd64", "x86_64" -> "x64";
            case "aarch64", "arm64" -> "arm64";
            default -> System.getProperty("os.arch");
        };
        var asset = "ptf-" + platform + "-" + arch + (platform.equals("windows") ? ".exe" : "");
        var sha = pins.getProperty(asset, "");
        if (!sha.matches("[0-9a-f]{64}")) throw new IOException("No verified CLI build for " + asset);
        var cache = Path.of(System.getenv().getOrDefault("PTF_CLI_CACHE",
            Path.of(System.getProperty("user.home"), ".cache", "program-the-flag").toString())).resolve(sha);
        Files.createDirectories(cache);
        var binary = cache.resolve(asset);
        if (!Files.exists(binary) || !digest(binary).equals(sha)) {
            var temp = Files.createTempFile(cache, ".download-", ".tmp");
            try {
                var base = System.getenv().getOrDefault("PTF_CLI_ASSETS",
                    root.toUri().resolve("cli-bin/").toString());
                var url = URI.create(base).resolve(asset);
                if (url.getScheme().equals("file")) Files.copy(Path.of(url), temp, StandardCopyOption.REPLACE_EXISTING);
                else {
                    var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
                    var response = client.send(HttpRequest.newBuilder(url).GET().build(), HttpResponse.BodyHandlers.ofFile(temp));
                    if (response.statusCode() != 200) throw new IOException("CLI download failed: HTTP " + response.statusCode());
                }
                if (!digest(temp).equals(sha)) throw new IOException("CLI checksum mismatch");
                if (!platform.equals("windows") && !temp.toFile().setExecutable(true, true)) throw new IOException("Cannot make CLI executable");
                try { Files.move(temp, binary, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (IOException e) { if (!Files.exists(binary) || !digest(binary).equals(sha)) throw e; }
            } finally { Files.deleteIfExists(temp); }
        }
        var command = new ArrayList<>(List.of(binary.toString(), "--controller", root.resolve("bot/Controller.java").toString()));
        // Only "play" is a wrapper command. Forward the game modes to the CLI.
        command.addAll(Arrays.asList(args).subList(args[1].equals("play") ? 2 : 1, args.length));
        System.exit(new ProcessBuilder(command)
            .inheritIO().start().waitFor());
    }
}
