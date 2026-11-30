package org.mavendb.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.Properties;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mavendb.download.IndexDownloader;

/**
 * Unit tests for the index settings of {@link ConfigurationManager}.
 */
@DisplayName("Configuration Tests")
class ConfigurationManagerTest {

    @Test
    @DisplayName("org.mavendb.index.dir wins over the default; the default follows org.mavendb.index.url")
    void testIndexDirSettings() {
        Properties config = new Properties();
        config.setProperty("org.mavendb.index.url", "https://repo.spring.io/release/.index/");
        Path home = Path.of(System.getProperty("user.home"));
        assertEquals(home.resolve(".mavendb/repo.spring.io/release/.index"), new ConfigurationManager(config).getIndexDir());

        config.setProperty("org.mavendb.index.dir", "/data/maven-index");
        assertEquals(Path.of("/data/maven-index"), new ConfigurationManager(config).getIndexDir());

        assertEquals(IndexDownloader.DEFAULT_URL, new ConfigurationManager(new Properties()).getIndexUrl());
    }
}
