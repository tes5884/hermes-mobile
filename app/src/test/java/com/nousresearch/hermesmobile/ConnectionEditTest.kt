package com.nousresearch.hermesmobile

import com.nousresearch.hermesmobile.data.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Editing a saved connection in place (Tzvi 2026-11-24): change the port without deleting and re-adding. */
class ConnectionEditTest {
    private val saved = GatewayConfig(
        id = "conn-1",
        label = "16lanc",
        baseUrl = "http://100.107.44.104:9119",
        authMode = GatewayAuthMode.BASIC,
        cookieHeader = "hermes_session=abc",
        nativeTokens = NativeTokenSet(accessToken = "at", refreshToken = "rt", expiresAt = 4_000_000_000L),
        authProvider = "basic",
        selectedProfile = "ezra",
        extraHeaders = mapOf("CF-Access-Client-Id" to "x")
    )

    @Test fun splitShowsAddressAndPortApart() {
        assertEquals(ConnectionEdit.Parts("http://100.107.44.104", "9119"), ConnectionEdit.split("http://100.107.44.104:9119"))
        assertEquals(ConnectionEdit.Parts("https://hermes.example.com", ""), ConnectionEdit.split("https://hermes.example.com"))
        assertEquals(ConnectionEdit.Parts("http://[fd00::1]", "8080"), ConnectionEdit.split("http://[fd00::1]:8080"))
    }

    @Test fun composeJoinsThePortField() {
        assertEquals("http://100.107.44.104:9120", ConnectionEdit.compose("http://100.107.44.104", "9120"))
        // No scheme: a private host gets http, as when adding a connection.
        assertEquals("http://100.107.44.104:9120", ConnectionEdit.compose("100.107.44.104", "9120"))
        // Blank port: the one typed in the address, else the scheme default.
        assertEquals("http://100.107.44.104:9120", ConnectionEdit.compose("100.107.44.104:9120", ""))
        assertEquals("https://hermes.example.com", ConnectionEdit.compose("https://hermes.example.com/", ""))
        assertEquals("http://[fd00::1]:9120", ConnectionEdit.compose("http://[fd00::1]", "9120"))
        // The same port in both places is fine.
        assertEquals("http://100.107.44.104:9120", ConnectionEdit.compose("http://100.107.44.104:9120", "9120"))
    }

    @Test fun composeRefusesBadInputInsteadOfGuessing() {
        fun problem(address: String, port: String) =
            (runCatching { ConnectionEdit.compose(address, port) }.exceptionOrNull() as? ConnectionEdit.EditException)?.problem
        assertEquals(ConnectionEdit.Problem.BAD_PORT, problem("http://100.107.44.104", "0"))
        assertEquals(ConnectionEdit.Problem.BAD_PORT, problem("http://100.107.44.104", "65536"))
        assertEquals(ConnectionEdit.Problem.BAD_PORT, problem("http://100.107.44.104", "91a"))
        assertEquals(ConnectionEdit.Problem.BAD_PORT, problem("http://100.107.44.104", "+80"))
        assertEquals(ConnectionEdit.Problem.PORT_CONFLICT, problem("http://100.107.44.104:9119", "9120"))
        assertEquals(ConnectionEdit.Problem.BAD_ADDRESS, problem("  ", "9120"))
        // The app's URL policy still applies: no public cleartext, no path, no credentials in the URL.
        assertTrue(runCatching { ConnectionEdit.compose("http://8.8.8.8", "80") }.isFailure)
        assertTrue(runCatching { ConnectionEdit.compose("http://100.107.44.104/p/ezra", "9120") }.isFailure)
        assertTrue(runCatching { ConnectionEdit.compose("https://user:pw@hermes.example.com", "") }.isFailure)
    }

    @Test fun aPortChangeKeepsTheSameEntryAndItsSignIn() {
        val edited = ConnectionEdit.apply(saved, " 16lanc gateway ", ConnectionEdit.compose("http://100.107.44.104", "9120"))
        assertEquals("conn-1", edited.id)
        assertEquals("16lanc gateway", edited.label)
        assertEquals("http://100.107.44.104:9120", edited.baseUrl)
        assertEquals(GatewayAuthMode.BASIC, edited.authMode)
        assertEquals("hermes_session=abc", edited.cookieHeader)
        assertEquals("at", edited.nativeTokens.accessToken)
        assertEquals("ezra", edited.selectedProfile)
        assertEquals(saved.extraHeaders, edited.extraHeaders)
        assertTrue(ConnectionEdit.addressChanged(saved.baseUrl, edited.baseUrl))
    }

    @Test fun aNewHostNeverGetsTheOldCredentials() {
        val edited = ConnectionEdit.apply(saved, saved.label, ConnectionEdit.compose("http://100.77.1.2", "9120"))
        assertEquals("conn-1", edited.id)
        assertEquals("ezra", edited.selectedProfile)
        assertEquals(GatewayAuthMode.NONE, edited.authMode)
        assertEquals("", edited.cookieHeader)
        assertEquals("", edited.token)
        assertFalse(edited.nativeTokens.usable)
        assertEquals("", edited.nativeTokens.refreshToken)
        assertTrue(edited.extraHeaders.isEmpty())
    }

    @Test fun anHttpsToHttpDowngradeDropsTheSignIn() {
        val tls = saved.copy(baseUrl = "https://hermes.local")
        assertFalse(ConnectionEdit.keepsSignIn(tls.baseUrl, "http://hermes.local:9120"))
        assertTrue(ConnectionEdit.keepsSignIn("http://hermes.local", "https://HERMES.local:9120"))
        assertEquals("", ConnectionEdit.apply(tls, "", "http://hermes.local:9120").cookieHeader)
    }

    @Test fun aNameOnlyEditIsNotAnAddressChange() {
        val edited = ConnectionEdit.apply(saved, "Home", ConnectionEdit.compose("http://100.107.44.104", "9119"))
        assertFalse(ConnectionEdit.addressChanged(saved.baseUrl, edited.baseUrl))
        assertEquals(saved.copy(label = "Home"), edited)
    }

    @Test fun onlyAHermesStatusCounts() {
        assertTrue(ConnectionEdit.looksLikeHermes(GatewayStatus(version = "0.23.4")))
        assertFalse(ConnectionEdit.looksLikeHermes(GatewayStatus()))
    }

    // Source wiring (no device here): the new address is checked before anything is saved, the entry keeps its id,
    // the old backend's cached rooms are cleared, and the open connection reconnects.
    private val vm: String = listOf(
        File("src/main/java/com/nousresearch/hermesmobile/HermesViewModel.kt"),
        File("app/src/main/java/com/nousresearch/hermesmobile/HermesViewModel.kt")
    ).first { it.exists() }.readText()

    private fun body(signature: String): String {
        val start = vm.indexOf(signature)
        assertTrue("missing $signature", start >= 0)
        val open = vm.indexOf('{', start)
        var depth = 0
        for (i in open until vm.length) {
            when (vm[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) return vm.substring(open, i + 1) } }
        }
        error("unbalanced $signature")
    }

    @Test fun theNewAddressIsCheckedBeforeItIsSaved() {
        val save = body("fun saveConnectionEdit(")
        val probe = save.indexOf(".status()")
        val hermes = save.indexOf("looksLikeHermes")
        val lastCommit = save.lastIndexOf("commitConnectionEdit(")
        assertTrue(probe in 0 until hermes)
        assertTrue(hermes < lastCommit)
        // Only a name-only edit commits without the check.
        val firstCommit = save.indexOf("commitConnectionEdit(")
        assertTrue(save.lastIndexOf("addressChanged(previous.baseUrl, newUrl)", firstCommit) in 0 until firstCommit)
        assertFalse(save.contains("store.save("))
    }

    @Test fun theCommitKeepsTheEntryClearsOldBackendStateAndReconnects() {
        val commit = body("private fun commitConnectionEdit(")
        assertTrue(commit.contains("store.save(updated"))
        assertFalse(commit.contains("store.remove("))
        assertTrue(commit.contains("RoomCache(") && commit.contains(".clear()"))
        val disconnect = commit.indexOf("disconnect(clearSaved = false)")
        assertTrue(disconnect >= 0 && commit.indexOf("connect(updated", disconnect) > disconnect)
        assertTrue(commit.contains("connectionUndo"))
    }
}
