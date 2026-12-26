import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Downloads the latest release for an app to ship in its assets, checked
 * against its manifest. Needs Java 17 or later, and nothing else.
 *
 *     java scripts/BundleRelease.java path/to/your/app/src/main/assets/ocdb
 *
 * It writes manifest.json and ocdb.sqlite.packed. The second is the release's
 * ocdb.sqlite.gz, under a name the Android build leaves packed.
 */
public class BundleRelease {
    private static final URI MANIFEST = URI.create("https://github.com/opencampingdb/data/releases/latest/download/manifest.json");

    // As Places.SUPPORTED_FORMAT_VERSION and Places.SUPPORTED_LAYOUT_VERSIONS.
    private static final long FORMAT_VERSION = 13;
    private static final long LAYOUT_VERSION = 3;

    // Follows redirects, but never from https to http.
    private static final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(30)).build();

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 1) {
            System.err.println("usage: java scripts/BundleRelease.java <folder in the app's assets, such as app/src/main/assets/ocdb>");
            System.exit(2);
        }
        Path folder = Path.of(arguments[0]);
        // Not in the app's folder, so what fails its checks is never in reach of a build.
        Path workspace = Files.createTempDirectory("ocdb-bundle");
        Path temporary = workspace.resolve("ocdb.sqlite.gz");
        boolean succeeded = false;
        try {
            byte[] manifest = get(MANIFEST, HttpResponse.BodyHandlers.ofByteArray());
            String json = new String(manifest, StandardCharsets.UTF_8);
            // The database's entry holds no objects of its own, and the versions are the manifest's alone.
            String database = find(json, "\"database\"\\s*:\\s*(\\{[^{}]*\\})");
            long format = Long.parseLong(find(json, "\"format_version\"\\s*:\\s*(\\d+)"));
            long layout = Long.parseLong(find(json, "\"layout_version\"\\s*:\\s*(\\d+)"));
            if (format > FORMAT_VERSION || layout != LAYOUT_VERSION) {
                throw new IOException("the latest release is of format " + format + " and layout " + layout + ", which this version of the package does not read");
            }
            URI url = URI.create(find(database, "\"url\"\\s*:\\s*\"(https://[^\"\\\\]+)\""));
            get(url, HttpResponse.BodyHandlers.ofFile(temporary));
            check(temporary, database);

            // The manifest goes first and comes back last, so a run that stops half way never leaves two that do not match.
            Files.createDirectories(folder);
            Path target = folder.resolve("manifest.json");
            Files.deleteIfExists(target);
            Files.move(temporary, folder.resolve("ocdb.sqlite.packed"), StandardCopyOption.REPLACE_EXISTING);
            Files.write(target, manifest);
            System.out.println("wrote " + find(json, "\"data_version\"\\s*:\\s*\"([^\"]+)\"") + " to " + folder);
            succeeded = true;
        } catch (IOException error) {
            System.err.println("the release was not written: " + error);
        } finally {
            Files.deleteIfExists(temporary);
            Files.deleteIfExists(workspace);
        }
        // Not above, as it would skip the clearing up.
        if (!succeeded) System.exit(1);
    }

    private static <T> T get(URI url, HttpResponse.BodyHandler<T> body) throws IOException, InterruptedException {
        // The request's own timeout would end once the headers came, and a download can stall after them.
        CompletableFuture<HttpResponse<T>> sent = client.sendAsync(HttpRequest.newBuilder(url).build(), body);
        HttpResponse<T> response;
        try {
            response = sent.get(10, TimeUnit.MINUTES);
        } catch (ExecutionException error) {
            throw new IOException(url + ": " + error.getCause());
        } catch (TimeoutException error) {
            sent.cancel(true);
            throw new IOException(url + " took over ten minutes");
        }
        if (response.statusCode() != 200) throw new IOException(url + ": HTTP " + response.statusCode());
        return response.body();
    }

    private static String find(String json, String pattern) throws IOException {
        Matcher matcher = Pattern.compile(pattern).matcher(json);
        if (!matcher.find()) throw new IOException("the manifest has nothing that matches " + pattern);
        return matcher.group(1);
    }

    /** Checks a downloaded file's size, SHA-256 and what it unpacks to. */
    private static void check(Path file, String entry) throws Exception {
        if (Files.size(file) != Long.parseLong(find(entry, "\"bytes\"\\s*:\\s*(\\d+)"))) throw new IOException("the database's size is not the manifest's");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] chunk = new byte[1 << 16];
        try (InputStream input = Files.newInputStream(file)) {
            for (int count = input.read(chunk); count >= 0; count = input.read(chunk)) digest.update(chunk, 0, count);
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(find(entry, "\"sha256\"\\s*:\\s*\"([0-9a-f]{64})\""))) {
            throw new IOException("the database's SHA-256 is not the manifest's");
        }
        try (InputStream input = new GZIPInputStream(Files.newInputStream(file), chunk.length)) {
            byte[] start = input.readNBytes(16);
            if (!Arrays.equals(start, "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII))) throw new IOException("the database is not SQLite");
            long unpacked = start.length;
            for (int count = input.read(chunk); count >= 0; count = input.read(chunk)) unpacked += count;
            if (unpacked != Long.parseLong(find(entry, "\"unpacked_bytes\"\\s*:\\s*(\\d+)"))) throw new IOException("the database's unpacked size is not the manifest's");
        }
    }
}
