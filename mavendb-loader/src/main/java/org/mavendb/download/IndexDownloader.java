package org.mavendb.download;

import module java.base;
import module java.logging;
import module java.net.http;

/// Downloads a Maven repository index into a local folder: the two files the loader reads,
/// [#INDEX_PROPERTIES] and [#INDEX_GZ], plus [#SOURCE_PROPERTIES], the server URL they came from.
///
/// - **No download when nothing changed:** the small properties file comes first. When its [#TIMESTAMP_KEY] is the
///   local copy's, the local `.gz` is the server's file, and the `.gz` (3.4 GB in Nov 2026) is not downloaded.
/// - **Retried:** network errors, `429 Too Many Requests` and `5xx` get a few more attempts, after the server's
///   `Retry-After` when it sends one. A failed attempt downloads the whole file again.
/// - **Checked:** the `.gz` is written to a `.part` file, and must have the size the server announced and decompress
///   to the end before it replaces the previous copy. The properties file is written last: it marks the `.gz` as
///   complete.
public final class IndexDownloader implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(IndexDownloader.class.getName());

    /// Where Maven Central publishes its index.
    public static final URI DEFAULT_URL = URI.create("https://repo.maven.apache.org/maven2/.index/");

    /// The full index.
    public static final String INDEX_GZ = "nexus-maven-repository-index.gz";

    /// The description of the index, with its publish time.
    public static final String INDEX_PROPERTIES = "nexus-maven-repository-index.properties";

    /// Publish time of the index, in [#INDEX_PROPERTIES].
    public static final String TIMESTAMP_KEY = "nexus.index.timestamp";

    /// Written by the downloader next to the index: the URL it was downloaded from, so a load of the local copy
    /// can tell which server the data is from.
    public static final String SOURCE_PROPERTIES = "mavendb-index-source.properties";

    /// The server folder URL of the index, in [#SOURCE_PROPERTIES].
    public static final String URL_KEY = "indexUrl";

    /// Suffix of a file being written.
    static final String PART = ".part";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    /// Until the response headers arrive; the body of the `.gz` takes minutes.
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(60);

    /// The result of [#download()].
    public sealed interface Outcome {

        /// Publish time of the index now in the local folder.
        ///
        /// @return The [#TIMESTAMP_KEY] of the index
        String indexTimestamp();
    }

    /// A new index was downloaded.
    ///
    /// @param indexTimestamp Publish time of the new index
    /// @param bytes Size of the `.gz`
    /// @param took Time of the download and its check
    public record Downloaded(String indexTimestamp, long bytes, Duration took) implements Outcome {
    }

    /// The local copy already is the published index: nothing was downloaded but the properties file.
    ///
    /// @param indexTimestamp Publish time of the local and published index
    public record UpToDate(String indexTimestamp) implements Outcome {
    }

    /// How often a request is tried, and how long to wait between attempts.
    ///
    /// @param attempts Attempts per file, at least 1
    /// @param firstWait Wait after the first failed attempt; doubled after each further one
    /// @param maxWait Longest wait, also for the server's `Retry-After`
    record Retries(int attempts, Duration firstWait, Duration maxWait) {

        /// 3 attempts, waiting 1 min, then 2 min.
        static final Retries DEFAULT = new Retries(3, Duration.ofMinutes(1), Duration.ofMinutes(10));

        Retries {
            if (attempts < 1) {
                throw new IllegalArgumentException("attempts must be at least 1: " + attempts);
            }
            Objects.requireNonNull(firstWait, "firstWait");
            Objects.requireNonNull(maxWait, "maxWait");
        }

        /// The wait after a failed attempt: the server's `Retry-After`, else the backoff; at most [#maxWait].
        ///
        /// @param failed The attempt that failed: 1, 2, ...
        /// @param retryAfter The server's `Retry-After`
        /// @return The wait before the next attempt
        Duration wait(int failed, Optional<Duration> retryAfter) {
            Duration wait = retryAfter.orElseGet(() -> this.firstWait.multipliedBy(1L << (failed - 1)));
            return wait.compareTo(this.maxWait) > 0 ? this.maxWait : wait;
        }
    }

    /// The index files in the local folder.
    ///
    /// @param dir The index folder
    private record LocalIndex(Path dir) {

        Path gz() {
            return this.dir.resolve(INDEX_GZ);
        }

        Path properties() {
            return this.dir.resolve(INDEX_PROPERTIES);
        }

        Path source() {
            return this.dir.resolve(SOURCE_PROPERTIES);
        }

        /// The file next to `file` that is written first, then renamed to `file`.
        static Path part(Path file) {
            return file.resolveSibling(file.getFileName() + PART);
        }

        /// Publish time of the local copy; empty when there is no complete copy.
        Optional<String> timestamp() throws IOException {
            return Files.isRegularFile(gz()) && Files.isRegularFile(properties())
                ? Optional.of(IndexDownloader.timestamp(Files.readAllBytes(properties())))
                : Optional.empty();
        }
    }

    private final URI baseUrl;
    private final LocalIndex local;
    private final Retries retries;
    private final HttpClient client;
    private final String userAgent;

    /// Downloader with [Retries#DEFAULT].
    ///
    /// @param baseUrl Folder URL of the index
    /// @param dir Local folder, created when missing
    public IndexDownloader(URI baseUrl, Path dir) {
        this(baseUrl, dir, Retries.DEFAULT);
    }

    /// Downloader with its own retries.
    ///
    /// @param baseUrl Folder URL of the index
    /// @param dir Local folder, created when missing
    /// @param retries How often a request is tried
    IndexDownloader(URI baseUrl, Path dir, Retries retries) {
        this.baseUrl = baseUrl.toString().endsWith("/") ? baseUrl : URI.create(baseUrl + "/");
        this.local = new LocalIndex(dir);
        this.retries = retries;
        this.client = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
        String version = Optional.ofNullable(IndexDownloader.class.getPackage().getImplementationVersion()).orElse("dev");
        this.userAgent = "mavendb-loader/" + version + " (+https://github.com/classfileviz/mavendb)";
    }

    /// Default folder of a downloaded index: under `<user home>/.mavendb`, the host and path of the index URL, so the
    /// indexes of several servers (Maven Central, a company repository, ...) never mix. One layout on every platform,
    /// outside the dist folder, so a new loader version finds the index of the previous one.
    ///
    /// `https://repo.maven.apache.org/maven2/.index/` gives `.mavendb/repo.maven.apache.org/maven2/.index`; a port is
    /// appended to the host as `_<port>`, since `:` is not allowed in Windows file names.
    ///
    /// @param userHome The user home folder
    /// @param indexUrl Folder URL of the index
    /// @return The index folder
    /// @throws IllegalArgumentException The URL has no host, or a path segment that is not a plain folder name
    public static Path defaultDir(Path userHome, URI indexUrl) {
        String host = indexUrl.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("The index URL has no host: " + indexUrl);
        }
        Path folder = userHome.resolve(".mavendb").resolve(safeName(indexUrl.getPort() < 0 ? host : host + "_" + indexUrl.getPort()));
        for (String segment : Objects.requireNonNullElse(indexUrl.getPath(), "").split("/")) {
            folder = switch (segment) {
                case "" -> folder;
                case ".", ".." -> throw new IllegalArgumentException("The index URL path must not contain . or ..: " + indexUrl);
                default -> folder.resolve(safeName(segment));
            };
        }
        return folder;
    }

    /// The server URL an index folder holds the index of.
    ///
    /// @param indexFolder Folder URI of an index, as the loader reads it
    /// @return For a local folder, the URL in its [#SOURCE_PROPERTIES], empty when it has none (not downloaded by
    ///         `--download`, or by an older version); for any other folder, the folder itself
    public static Optional<URI> sourceUrl(URI indexFolder) {
        if (!"file".equalsIgnoreCase(indexFolder.getScheme())) {
            return Optional.of(indexFolder);
        }
        Path file = Path.of(indexFolder).resolve(SOURCE_PROPERTIES);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        Properties p = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            p.load(reader);
        } catch (IOException | IllegalArgumentException e) {
            LOG.log(Level.WARNING, "Cannot read " + file, e);
            return Optional.empty();
        }
        String url = p.getProperty(URL_KEY);
        try {
            return url == null || url.isBlank() ? Optional.empty() : Optional.of(new URI(url.strip()));
        } catch (URISyntaxException e) {
            LOG.log(Level.WARNING, "Invalid " + URL_KEY + " in " + file, e);
            return Optional.empty();
        }
    }

    /// Record [#baseUrl] in [#SOURCE_PROPERTIES], replacing the file at once.
    private void writeSource() throws IOException {
        String text = "# The index in this folder was downloaded from\n" + URL_KEY + "=" + this.baseUrl + "\n";
        Path part = LocalIndex.part(this.local.source());
        Files.writeString(part, text, StandardCharsets.UTF_8);
        Files.move(part, this.local.source(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /// A URL segment as a folder name on every platform: the characters Windows does not allow become `_`.
    private static String safeName(String segment) {
        return segment.replaceAll("[<>:\"\\\\|?*\\x00-\\x1F]", "_");
    }

    /// Download the index when the published one is not the local copy.
    ///
    /// @return What was done
    /// @throws IOException The download failed after all attempts, or the downloaded file is not a valid gzip file;
    ///                     the previous copy is kept
    /// @throws InterruptedException Interrupted while waiting for a retry
    public Outcome download() throws IOException, InterruptedException {
        Files.createDirectories(this.local.dir());

        byte[] remoteProps = withRetries(INDEX_PROPERTIES, this::fetchProperties);
        String remoteTimestamp = timestamp(remoteProps);
        LOG.log(Level.INFO, "Published index: {0}={1}", new Object[]{TIMESTAMP_KEY, remoteTimestamp});

        if (this.local.timestamp().filter(remoteTimestamp::equals).isPresent()) {
            LOG.log(Level.INFO, "The index in {0} is the published one, nothing to download", this.local.dir());
            // Also for a copy downloaded before the source was recorded
            writeSource();
            return new UpToDate(remoteTimestamp);
        }

        long start = System.nanoTime();
        Path gzPart = LocalIndex.part(this.local.gz());
        long bytes;
        try {
            bytes = withRetries(INDEX_GZ, () -> downloadGz(gzPart));
            verifyGzip(gzPart);
            Files.move(gzPart, this.local.gz(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            // Nothing half done is left behind: a failed download starts over next time
            Files.deleteIfExists(gzPart);
        }

        writeSource();
        // Last: a properties file with the new timestamp says the .gz next to it is complete
        Path propsPart = LocalIndex.part(this.local.properties());
        Files.write(propsPart, remoteProps);
        Files.move(propsPart, this.local.properties(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return new Downloaded(remoteTimestamp, bytes, Duration.ofNanos(System.nanoTime() - start));
    }

    @Override
    public void close() {
        this.client.close();
    }

    /// Publish time of an index, from its properties.
    ///
    /// @param properties Content of [#INDEX_PROPERTIES]
    /// @return The value of [#TIMESTAMP_KEY]
    /// @throws IOException The properties have no timestamp
    static String timestamp(byte[] properties) throws IOException {
        Properties p = new Properties();
        p.load(new StringReader(new String(properties, StandardCharsets.ISO_8859_1)));
        String value = p.getProperty(TIMESTAMP_KEY);
        if (value == null || value.isBlank()) {
            throw new IOException("No " + TIMESTAMP_KEY + " in " + INDEX_PROPERTIES);
        }
        return value.strip();
    }

    private byte[] fetchProperties() throws IOException, InterruptedException {
        var response = this.client.send(request(INDEX_PROPERTIES), HttpResponse.BodyHandlers.ofByteArray());
        HttpStatusException.check(response);
        return response.body();
    }

    /// Download the `.gz` into `part`, replacing what is there, and check its size.
    ///
    /// @return The size of the `.gz`
    private long downloadGz(Path part) throws IOException, InterruptedException {
        LOG.log(Level.INFO, "Downloading {0}", this.baseUrl.resolve(INDEX_GZ));
        // The body goes to the file only for 200: an error page must not end up in the .part file
        var response = this.client.send(request(INDEX_GZ), info -> switch (info.statusCode()) {
            case 200 -> HttpResponse.BodySubscribers.ofFile(part,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            default -> HttpResponse.BodySubscribers.replacing(part);
        });
        HttpStatusException.check(response);

        long size = Files.size(part);
        OptionalLong expected = response.headers().firstValueAsLong("Content-Length");
        if (expected.isPresent() && size != expected.getAsLong()) {
            throw new IOException("%s is incomplete: %d of %d bytes".formatted(INDEX_GZ, size, expected.getAsLong()));
        }
        LOG.log(Level.INFO, "Downloaded {0}: {1} MiB", new Object[]{INDEX_GZ, size >> 20});
        return size;
    }

    /// Read the file through to the end of the gzip data: a truncated or damaged file fails here.
    ///
    /// @param file The `.gz` file
    /// @throws IOException The file is not a complete, valid gzip file
    static void verifyGzip(Path file) throws IOException {
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file), 1 << 20)) {
            long uncompressed = in.transferTo(OutputStream.nullOutputStream());
            LOG.log(Level.INFO, "Checked {0}: {1} MiB uncompressed", new Object[]{file.getFileName(), uncompressed >> 20});
        } catch (IOException e) {
            throw new IOException(file + " is not a valid gzip file: " + e.getMessage(), e);
        }
    }

    private HttpRequest request(String file) {
        return HttpRequest.newBuilder(this.baseUrl.resolve(file))
            .timeout(RESPONSE_TIMEOUT)
            .header("User-Agent", this.userAgent)
            .GET()
            .build();
    }

    /// One attempt at a request.
    @FunctionalInterface
    private interface Attempt<T> {
        T run() throws IOException, InterruptedException;
    }

    /// Run an attempt as often as [#retries] allows. Network errors, `429` and `5xx` are retried, after the server's
    /// `Retry-After` or the backoff; other HTTP errors, like `404`, fail at once.
    private <T> T withRetries(String file, Attempt<T> attempt) throws IOException, InterruptedException {
        for (int i = 1; ; i++) {
            try {
                return attempt.run();
            } catch (IOException e) {
                final int failed = i;
                Duration wait = switch (e) {
                    case HttpStatusException s when !s.retryable() -> throw s;
                    case IOException _ when failed >= this.retries.attempts() -> throw e;
                    case HttpStatusException s -> this.retries.wait(failed, s.retryAfter());
                    default -> this.retries.wait(failed, Optional.empty());
                };
                LOG.log(Level.WARNING, "Attempt {0} of {1} for {2} failed: {3}; retrying in {4} s",
                    new Object[]{failed, this.retries.attempts(), file, e.getMessage(), wait.toSeconds()});
                Thread.sleep(wait);
            }
        }
    }

    /// An HTTP status other than `200`.
    private static final class HttpStatusException extends IOException {
        private static final long serialVersionUID = 1L;
        private final int status;
        private final transient Duration retryAfter;

        /// Flexible constructor body (Java 25): the fields come from the response before `super` builds the message.
        HttpStatusException(HttpResponse<?> response) {
            int code = response.statusCode();
            this.status = code;
            this.retryAfter = response.headers().firstValue("Retry-After").flatMap(HttpStatusException::seconds).orElse(null);
            super("HTTP " + code + " for " + response.uri());
        }

        /// Throw for any status but `200`.
        static void check(HttpResponse<?> response) throws HttpStatusException {
            if (response.statusCode() != 200) {
                throw new HttpStatusException(response);
            }
        }

        /// `Retry-After` in seconds; the HTTP-date form is ignored, the backoff applies instead.
        private static Optional<Duration> seconds(String value) {
            try {
                return Optional.of(Duration.ofSeconds(Long.parseLong(value.strip())));
            } catch (NumberFormatException _) {
                return Optional.empty();
            }
        }

        /// `429` or `5xx`: worth another attempt.
        boolean retryable() {
            return switch (this.status) {
                case 429 -> true;
                default -> this.status >= 500;
            };
        }

        /// The server's `Retry-After`, when it sent one in seconds.
        Optional<Duration> retryAfter() {
            return Optional.ofNullable(this.retryAfter);
        }
    }
}
