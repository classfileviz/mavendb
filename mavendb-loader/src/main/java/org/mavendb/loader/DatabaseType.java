package org.mavendb.loader;

import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * Supported target database types: both are single-file embedded databases.
 *
 * <p>Leaf type: depends on no other class in this package.
 */
enum DatabaseType {
    /** For mavendb-api and local bulk analysis. */
    SQLITE,
    /** For analysis. */
    DUCKDB;

    /**
     * Lower-case names, comma separated, for help text.
     */
    static String names() {
        return Arrays.stream(DatabaseType.values()).map(e -> e.name().toLowerCase()).collect(Collectors.joining(","));
    }
}
