package org.mavendb.api;

import java.util.List;

/**
 * A page of the <code>gav</code> table, in <code>seqid</code> order.
 *
 * @param items Rows of this page
 * @param next  Value of <code>after</code> for the next page; null on the last page
 */
public record GavPage(List<Gav> items, Long next) {
}
