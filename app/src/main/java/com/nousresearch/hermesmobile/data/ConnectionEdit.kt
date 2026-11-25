package com.nousresearch.hermesmobile.data

import java.net.URI
import java.util.Locale

/**
 * Editing a saved gateway connection in place (Tzvi 2026-11-24: change the port without deleting and re-adding).
 *
 * The connection keeps its id, so everything the phone keys by connection id (drafts, outbox, folders, push accounts,
 * the bot chats) stays with it. The sign-in (session token, cookie, native tokens) and the extra headers follow the
 * new address only when it is the same host and not a downgrade from HTTPS to HTTP: a credential is never sent to a
 * host it was not issued by. A new host signs in again, and only if that server asks for it.
 */
object ConnectionEdit {
    enum class Problem { BAD_ADDRESS, BAD_PORT, PORT_CONFLICT }

    class EditException(val problem: Problem) : IllegalArgumentException(problem.name)

    /** The address the user sees (scheme://host, no port) and the port ("" = the scheme's default). */
    data class Parts(val address: String, val port: String)

    fun split(baseUrl: String): Parts {
        val uri = runCatching { URI(baseUrl.trim()) }.getOrNull()
        val scheme = uri?.scheme
        val host = uri?.host
        if (uri == null || scheme.isNullOrBlank() || host.isNullOrBlank()) return Parts(baseUrl.trim(), "")
        return Parts("$scheme://$host", if (uri.port == -1) "" else uri.port.toString())
    }

    /**
     * The canonical base URL for [address] and [port]. A port typed into the address is used when the port field is
     * blank; both given and different is refused, not guessed. Throws [EditException], or the
     * [GatewayUrlPolicy] refusal (with its message) for an address the app would not connect to.
     */
    fun compose(address: String, port: String): String {
        val portText = port.trim()
        val portNumber = if (portText.isEmpty()) null else portText.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: throw EditException(Problem.BAD_PORT)
        if (portText.isNotEmpty() && !portText.all { it in '0'..'9' }) throw EditException(Problem.BAD_PORT)
        if (address.isBlank()) throw EditException(Problem.BAD_ADDRESS)
        val normalized = GatewayUrlPolicy.normalize(address)
        val uri = runCatching { URI(normalized) }.getOrNull() ?: throw EditException(Problem.BAD_ADDRESS)
        if (uri.host.isNullOrBlank()) throw EditException(Problem.BAD_ADDRESS)
        if (portNumber != null && uri.port != -1 && uri.port != portNumber) throw EditException(Problem.PORT_CONFLICT)
        val finalPort = portNumber ?: uri.port
        val rebuilt = runCatching {
            URI(uri.scheme, uri.userInfo, uri.host, finalPort, uri.path, uri.query, uri.fragment).toString()
        }.getOrElse { throw EditException(Problem.BAD_ADDRESS) }
        return GatewayUrlPolicy.canonical(rebuilt)
    }

    /** Whether [newUrl] points somewhere else than [oldUrl] (compared canonically). */
    fun addressChanged(oldUrl: String, newUrl: String): Boolean = canonicalOrSelf(oldUrl) != canonicalOrSelf(newUrl)

    /** The sign-in may follow the edit: same host, and not HTTPS → HTTP. A different port on the same host keeps it. */
    fun keepsSignIn(oldUrl: String, newUrl: String): Boolean {
        val old = runCatching { URI(oldUrl.trim()) }.getOrNull() ?: return false
        val new = runCatching { URI(newUrl.trim()) }.getOrNull() ?: return false
        val oldHost = old.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        val newHost = new.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (oldHost != newHost) return false
        val downgrade = old.scheme.equals("https", true) && !new.scheme.equals("https", true)
        return !downgrade
    }

    /** [old] with the new name and address, same id and selected profile; the sign-in is dropped per [keepsSignIn]. */
    fun apply(old: GatewayConfig, label: String, newUrl: String): GatewayConfig {
        val named = old.copy(label = label.trim())
        if (!addressChanged(old.baseUrl, newUrl)) return named
        if (keepsSignIn(old.baseUrl, newUrl)) return named.copy(baseUrl = newUrl)
        return named.copy(
            baseUrl = newUrl,
            authMode = GatewayAuthMode.NONE,
            token = "",
            cookieHeader = "",
            nativeTokens = NativeTokenSet(),
            authProvider = "",
            extraHeaders = emptyMap()
        )
    }

    /** /api/status from a Hermes gateway names its version; anything else at that address is not Hermes. */
    fun looksLikeHermes(status: GatewayStatus): Boolean = status.version.isNotBlank()

    private fun canonicalOrSelf(url: String): String = runCatching { GatewayUrlPolicy.canonical(url) }.getOrDefault(url.trim())
}
