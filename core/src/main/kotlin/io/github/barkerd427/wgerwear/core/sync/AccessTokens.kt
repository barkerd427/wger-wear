package io.github.barkerd427.wgerwear.core.sync

import io.ktor.client.statement.HttpResponse
import java.io.IOException

/** The app's wger access token (F17). Task 8's `TokenManager` implements it. */
interface AccessTokens {
    /** The current access token, refreshed when it is about to expire. May throw when signed out. */
    suspend fun get(): String

    /** Refreshes now, whatever the expiry, and returns the new token. */
    suspend fun forceRefresh(): String

    /**
     * The server refused [rejected]: refresh unless the current token already differs from it (another
     * queue refreshed meanwhile), so concurrent 401s on one token cause one refresh (M5).
     */
    suspend fun forceRefresh(rejected: String): String = forceRefresh()

    /** The server refused a freshly refreshed token: the user has to sign in again. */
    fun needsSignIn()

    /** Like [needsSignIn], naming the refused token, so a refusal of an already replaced token is ignored. */
    fun needsSignIn(rejected: String) = needsSignIn()
}

/**
 * Thrown when an upload queue is paused until the user signs in again (F17). Nothing was completed.
 * `TokenManager` throws its subclasses from [AccessTokens.get] while signed out or waiting for sign-in.
 */
open class SignInRequiredException(message: String = "wger refused a fresh access token; sign-in needed") : IOException(message)

/**
 * One queue's view of [AccessTokens] (F17). Each upload queue (PowerSync CRUD via [WgerConnector],
 * the HR queue via `HrSink`, routine refreshes) owns one, so pausing one never pauses another.
 *
 * A 401 (or any of [authStatuses]) gets exactly one [AccessTokens.forceRefresh] and a retry. A second one calls
 * [AccessTokens.needsSignIn] once, remembers the refused token and throws [SignInRequiredException];
 * from then on nothing is sent until [AccessTokens.get] returns a different token (the next successful
 * get after sign-in), which clears the pause.
 */
class TokenGate(
    private val tokens: AccessTokens,
    /** Statuses that mean "token not accepted"; the upload queues add 403 (T7-403). */
    private val authStatuses: Set<Int> = setOf(401),
) {
    @Volatile private var refused: String? = null

    val paused: Boolean get() = refused != null

    suspend fun send(request: suspend (token: String) -> HttpResponse): HttpResponse = send({ it.status.value }, request)

    /** The same logic for any answer type; [statusOf] reads its HTTP status. */
    suspend fun <R> send(statusOf: (R) -> Int, request: suspend (token: String) -> R): R {
        val token = tokens.get()
        refused?.let { dead ->
            if (token == dead) throw SignInRequiredException()
            refused = null
        }
        val first = request(token)
        if (statusOf(first) !in authStatuses) return first
        val fresh = tokens.forceRefresh(rejected = token)
        val second = request(fresh)
        if (statusOf(second) !in authStatuses) return second
        refused = fresh
        tokens.needsSignIn(rejected = fresh)
        throw SignInRequiredException()
    }
}
