package io.grimoire.desktop

import io.grimoire.reading.sync.HttpCellRemote
import io.grimoire.reading.sync.SyncBootstrap
import io.grimoire.reading.sync.SyncSession

/**
 * `GET /v1/bootstrap` over a connection of its own, which sends nothing in offline mode. The account id
 * is not needed to ask, so the session made for the request has none.
 */
internal fun cellBootstrap(online: () -> Boolean): suspend (String, suspend (Boolean) -> String?) -> SyncBootstrap =
    { endpoint, token ->
        CloudConnection(SyncSession("", endpoint, idToken = token), online).use { connection ->
            HttpCellRemote(connection.session, connection).bootstrap()
        }
    }
