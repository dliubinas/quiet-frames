package com.cy01.link

import java.net.HttpURLConnection
import java.net.URL

/**
 * Test-only connection factories for [HttpMediaSyncService].
 *
 * The required `connectionFactory` parameter prevents callers from falling back to an
 * unbound connection over the default network by omitting an argument.
 *
 * These live in the test source set, so production code cannot reach them at all. That is a
 * stronger guarantee than removing the default alone: there is no unbound factory anywhere on
 * the production classpath to call by accident.
 */

/**
 * An explicitly unbound connection, for tests that talk to a loopback fake server where
 * interface binding is meaningless. Naming it makes the choice visible at each call site
 * rather than implied by an omitted argument.
 *
 * **Never valid in production.** Real transfers must bind per request via
 * `AndroidTransferNetwork::openConnection`.
 */
internal val unboundLoopbackConnectionFactory: (TransferSession, URL) -> HttpURLConnection =
    { _, url -> url.openConnection() as HttpURLConnection }

/**
 * Fails loudly if a connection is ever opened. For tests whose session acquisition is
 * expected to fail, where opening a connection at all would mean the code under test got
 * further than it should have.
 */
internal val neverOpenedConnectionFactory: (TransferSession, URL) -> HttpURLConnection =
    { _, url -> throw AssertionError("connectionFactory must not be called, but was, for $url") }
