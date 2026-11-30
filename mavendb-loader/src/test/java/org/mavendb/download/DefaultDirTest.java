package org.mavendb.download;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import module java.base;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/// Unit tests for [IndexDownloader#defaultDir(Path, URI)].
@DisplayName("Default index folder Tests")
class DefaultDirTest {

    private static final Path HOME = Path.of("/home/user");

    @Test
    @DisplayName("The default index folder mirrors the host and path of the index URL")
    void testDefaultDir() {
        assertEquals(HOME.resolve(".mavendb/repo.maven.apache.org/maven2/.index"),
            IndexDownloader.defaultDir(HOME, URI.create("https://repo.maven.apache.org/maven2/.index/")));
        assertEquals(HOME.resolve(".mavendb/repo.spring.io/release/.index"),
            IndexDownloader.defaultDir(HOME, URI.create("https://repo.spring.io/release/.index")));
    }

    @Test
    @DisplayName("A port becomes part of the host folder, without the colon Windows does not allow")
    void testDefaultDirWithPort() {
        assertEquals(HOME.resolve(".mavendb/nexus.corp.example_8443/repository/maven-public/.index"),
            IndexDownloader.defaultDir(HOME, URI.create("https://nexus.corp.example:8443/repository/maven-public/.index/")));
    }

    @Test
    @DisplayName("A URL without a host, or with . or .. in its path, is refused")
    void testDefaultDirRefused() {
        assertThrows(IllegalArgumentException.class, () -> IndexDownloader.defaultDir(HOME, URI.create("file:///data/index/")));
        assertThrows(IllegalArgumentException.class,
            () -> IndexDownloader.defaultDir(HOME, URI.create("https://example.com/maven2/../../.ssh/")));
    }
}
