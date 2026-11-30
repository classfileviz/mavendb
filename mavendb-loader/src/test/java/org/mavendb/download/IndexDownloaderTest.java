package org.mavendb.download;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import module java.base;
import module jdk.httpserver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// Tests [IndexDownloader] against a local HTTP server that serves the two index files.
@DisplayName("Index download Tests")
class IndexDownloaderTest {

    private static final IndexDownloader.Retries RETRIES = new IndexDownloader.Retries(3, Duration.ofMillis(1), Duration.ofMillis(10));

    @TempDir
    Path dir;

    private HttpServer server;
    private URI baseUrl;

    /// What the server serves.
    private volatile byte[] properties;
    private volatile byte[] gz;
    /// Requests for the .gz to answer with 429 before serving it.
    private final AtomicInteger tooManyRequests = new AtomicInteger();

    /// The files the server was asked for, in order.
    private final List<String> requests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        this.properties = properties("20261128110722.000 +0000");
        this.gz = gzip(4 * 1024 * 1024, 1);
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.createContext("/index/", this::handle);
        this.server.start();
        this.baseUrl = URI.create("http://127.0.0.1:" + this.server.getAddress().getPort() + "/index/");
    }

    @AfterEach
    void stopServer() {
        this.server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String file = exchange.getRequestURI().getPath().substring("/index/".length());
        this.requests.add(file);
        try (exchange) {
            if (file.equals(IndexDownloader.INDEX_PROPERTIES)) {
                send(exchange, 200, this.properties);
            } else if (!file.equals(IndexDownloader.INDEX_GZ)) {
                send(exchange, 404, "not found".getBytes(StandardCharsets.UTF_8));
            } else if (this.tooManyRequests.getAndDecrement() > 0) {
                exchange.getResponseHeaders().add("Retry-After", "0");
                send(exchange, 429, "slow down".getBytes(StandardCharsets.UTF_8));
            } else {
                send(exchange, 200, this.gz);
            }
        }
    }

    private static void send(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private IndexDownloader downloader() {
        return new IndexDownloader(this.baseUrl, this.dir, RETRIES);
    }

    private static byte[] properties(String timestamp) {
        return ("nexus.index.id=central\nnexus.index.timestamp=" + timestamp + "\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    /// Random, so it does not compress: the test file is large enough for several reads.
    private static byte[] gzip(int size, long seed) throws IOException {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(bytes)) {
            out.write(data);
        }
        return bytes.toByteArray();
    }

    /// The download got the file the server serves now, with its timestamp and size.
    private void assertDownloaded(IndexDownloader.Outcome outcome) throws IOException {
        if (!(outcome instanceof IndexDownloader.Downloaded(var timestamp, var bytes, var took))) {
            throw new AssertionError("expected a download: " + outcome);
        }
        assertEquals(IndexDownloader.timestamp(this.properties), timestamp);
        assertEquals(this.gz.length, bytes);
        assertFalse(took.isNegative());
    }

    private Path gzFile() {
        return this.dir.resolve(IndexDownloader.INDEX_GZ);
    }

    private Path propertiesFile() {
        return this.dir.resolve(IndexDownloader.INDEX_PROPERTIES);
    }

    private Path partFile() {
        return this.dir.resolve(IndexDownloader.INDEX_GZ + IndexDownloader.PART);
    }

    @Test
    @DisplayName("A first download gets both files, and leaves no part file")
    void testFirstDownload() throws Exception {
        assertDownloaded(downloader().download());
        assertArrayEquals(this.gz, Files.readAllBytes(gzFile()));
        assertArrayEquals(this.properties, Files.readAllBytes(propertiesFile()));
        assertFalse(Files.exists(partFile()));
        assertEquals(Optional.of(this.baseUrl), IndexDownloader.sourceUrl(this.dir.toUri()));
    }

    @Test
    @DisplayName("The source URL: recorded for a local folder, the folder itself for a server")
    void testSourceUrl() throws Exception {
        assertEquals(Optional.empty(), IndexDownloader.sourceUrl(this.dir.toUri()), "not downloaded");
        URI server = URI.create("https://repo.maven.apache.org/maven2/.index/");
        assertEquals(Optional.of(server), IndexDownloader.sourceUrl(server));
    }

    @Test
    @DisplayName("When the published index has not changed, only the properties file is fetched")
    void testUpToDate() throws Exception {
        downloader().download();
        this.requests.clear();
        // A copy downloaded before the source URL was recorded
        Files.delete(this.dir.resolve(IndexDownloader.SOURCE_PROPERTIES));

        assertEquals(new IndexDownloader.UpToDate("20261128110722.000 +0000"), downloader().download());
        assertEquals(List.of(IndexDownloader.INDEX_PROPERTIES), this.requests);
        assertEquals(Optional.of(this.baseUrl), IndexDownloader.sourceUrl(this.dir.toUri()), "recorded for an older copy too");
    }

    @Test
    @DisplayName("A newer published index replaces the local copy")
    void testNewerIndex() throws Exception {
        downloader().download();
        this.properties = properties("20261205110722.000 +0000");
        this.gz = gzip(1024 * 1024, 2);

        assertDownloaded(downloader().download());
        assertArrayEquals(this.gz, Files.readAllBytes(gzFile()));
        assertArrayEquals(this.properties, Files.readAllBytes(propertiesFile()));
    }

    @Test
    @DisplayName("A longer part file left by an earlier run is replaced completely, not overwritten in place")
    void testLeftoverPartFile() throws Exception {
        Files.write(partFile(), new byte[this.gz.length + 1000]);

        assertDownloaded(downloader().download());
        assertArrayEquals(this.gz, Files.readAllBytes(gzFile()));
    }

    @Test
    @DisplayName("429 Too Many Requests is retried after Retry-After")
    void testTooManyRequests() throws Exception {
        this.tooManyRequests.set(2);

        assertDownloaded(downloader().download());
        assertArrayEquals(this.gz, Files.readAllBytes(gzFile()));
        assertEquals(3, this.requests.stream().filter(IndexDownloader.INDEX_GZ::equals).count());
    }

    @Test
    @DisplayName("Too many 429 answers fail the download after the last attempt, and leave nothing behind")
    void testTooManyRequestsGivesUp() {
        this.tooManyRequests.set(10);

        IOException e = assertThrows(IOException.class, () -> downloader().download());
        assertTrue(e.getMessage().contains("HTTP 429"), e.getMessage());
        assertFalse(Files.exists(gzFile()));
        assertFalse(Files.exists(propertiesFile()));
        assertFalse(Files.exists(partFile()));
    }

    @Test
    @DisplayName("A damaged .gz fails the check and keeps the previous copy")
    void testDamagedGzip() throws Exception {
        downloader().download();
        byte[] previousGz = Files.readAllBytes(gzFile());
        byte[] previousProperties = Files.readAllBytes(propertiesFile());
        this.properties = properties("20261205110722.000 +0000");
        byte[] damaged = gzip(1024 * 1024, 3);
        damaged[damaged.length / 2] ^= 0x55;
        this.gz = damaged;

        assertThrows(IOException.class, () -> downloader().download());
        assertArrayEquals(previousGz, Files.readAllBytes(gzFile()), "the previous .gz stays");
        assertArrayEquals(previousProperties, Files.readAllBytes(propertiesFile()), "the previous properties stay");
        assertFalse(Files.exists(partFile()));
    }

    @Test
    @DisplayName("A missing file on the server fails at once, without retries")
    void testNotFound() {
        IndexDownloader wrongFolder = new IndexDownloader(this.baseUrl.resolve("missing/"), this.dir, RETRIES);

        IOException e = assertThrows(IOException.class, wrongFolder::download);
        assertTrue(e.getMessage().contains("HTTP 404"), e.getMessage());
        assertEquals(1, this.requests.size());
    }

    @Test
    @DisplayName("Retries needs at least one attempt")
    void testRetriesValidated() {
        assertThrows(IllegalArgumentException.class, () -> new IndexDownloader.Retries(0, Duration.ZERO, Duration.ZERO));
    }

    @Test
    @DisplayName("The wait doubles after each failed attempt, follows Retry-After, and never exceeds the maximum")
    void testRetriesWait() {
        IndexDownloader.Retries retries = IndexDownloader.Retries.DEFAULT;
        assertEquals(Duration.ofMinutes(1), retries.wait(1, Optional.empty()));
        assertEquals(Duration.ofMinutes(2), retries.wait(2, Optional.empty()));
        assertEquals(Duration.ofMinutes(10), retries.wait(6, Optional.empty()), "capped");
        assertEquals(Duration.ofSeconds(5), retries.wait(1, Optional.of(Duration.ofSeconds(5))), "Retry-After");
        assertEquals(Duration.ofMinutes(10), retries.wait(1, Optional.of(Duration.ofHours(1))), "Retry-After, capped");
    }

    @Test
    @DisplayName("The timestamp is read from the index properties")
    void testTimestamp() throws IOException {
        assertEquals("20261128110722.000 +0000", IndexDownloader.timestamp(properties("20261128110722.000 +0000")));
        assertThrows(IOException.class, () -> IndexDownloader.timestamp("nexus.index.id=central\n".getBytes(StandardCharsets.ISO_8859_1)));
    }
}
