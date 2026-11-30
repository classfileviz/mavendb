/// Download of the Maven repository index that mavendb-loader reads: the `.gz` and its `.properties` file,
/// only when a newer index is published, retried and checked.
///
/// Uses the JDK only (`java.net.http`): no 3rd party jar.
package org.mavendb.download;
