package com.rerun.tv.ui.onboarding

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.rerun.core.jellyfin.Jellyfin
import com.rerun.core.jellyfin.Jellyfin.text
import com.rerun.core.jellyfin.Jellyfin.flag
import com.rerun.tv.RerunApp
import com.rerun.tv.data.MediaService
import com.rerun.tv.data.JellyfinApi
import com.rerun.tv.ui.TvController
import com.rerun.tv.ui.common.TvButton
import com.rerun.tv.ui.common.TvStage
import com.rerun.tv.ui.theme.Retro
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject

@Composable
fun OnboardingScreen(controller: TvController, app: RerunApp = RerunApp.instance) {
    var service by remember { mutableStateOf(app.settings.mediaService) }
    var authenticated by remember { mutableStateOf(app.settings.isSignedIn) }
    var resetting by remember { mutableStateOf(false) }
    var resetError by remember { mutableStateOf<String?>(null) }
    var resetAttempt by remember { mutableStateOf(0) }
    LaunchedEffect(resetting, resetAttempt) {
        if (resetting) try { controller.signOut(); resetting = false } catch (e: Exception) {
            if (e is CancellationException) throw e
            resetError = "Couldn't sign out. Try again before switching services."
        }
    }
    if (resetting) {
        TvStage("") { BasicText(resetError ?: "Signing out…", style = Retro.Title)
            if (resetError != null) TvButton("Try again", { resetError = null; resetAttempt++ }) }
        return
    }
    if (service == null) {
        val first = remember { FocusRequester() }
        TvStage("Choose one media service. You can sign out and choose the other later.") {
            BasicText("Where is your library?", style = Retro.Title)
            Spacer(Modifier.height(24.dp))
            for (choice in MediaService.entries) {
                TvButton(choice.label, {
                    app.settings.mediaService = choice
                    service = choice
                }, Modifier.width(500.dp).let { if (choice == MediaService.PLEX) it.focusRequester(first) else it })
                Spacer(Modifier.height(16.dp))
            }
        }
        LaunchedEffect(Unit) { first.requestFocus() }
        return
    }
    Box(Modifier.fillMaxSize()) {
        if (service == MediaService.JELLYFIN && !authenticated) JellyfinLogin(app) { authenticated = true }
        else PlexOnboardingScreen(controller, app)
        TvButton("Choose another service", {
            // Disposing the old setup cancels its login/scan before sign-out takes the sync mutex.
            service = null
            authenticated = false
            resetting = true
        }, Modifier.align(Alignment.TopStart).padding(24.dp))
    }
}

@Composable
private fun JellyfinLogin(app: RerunApp, onAuthenticated: () -> Unit) {
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    // Passwords and Quick Connect secrets are intentionally not saveable/persisted.
    var password by remember { mutableStateOf("") }
    var info by remember { mutableStateOf<JsonObject?>(null) }
    var connectedBase by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var actionJob by remember { mutableStateOf<Job?>(null) }
    val first = remember { FocusRequester() }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        actionJob = scope.launch {
            try { block() } catch (e: Exception) {
                if (e is CancellationException) throw e
                error = e.message ?: "Couldn't connect to Jellyfin. Check the address and sign-in."
            } finally { busy = false; code = null }
        }
    }
    suspend fun accept(auth: JsonObject) {
        currentCoroutineContext().ensureActive()
        val user = (auth["User"] as? JsonObject)?.text("Id")?.let(Jellyfin::id) ?: error("Jellyfin login returned no user")
        val token = requireNotNull(auth.text("AccessToken")) { "Jellyfin login returned no access token" }
        val server = requireNotNull(info)
        app.settings.setServerId("jf:${server.text("Id")}:$user")
        app.settings.setServerName(server.text("ServerName") ?: "Jellyfin")
        app.settings.jellyfinUserId = user
        app.settings.serverToken = token
        app.settings.accountToken = token
        password = ""
        onAuthenticated()
    }
    TvStage("Connect to your Jellyfin server. Your viewing history stays untouched.") {
        Column(Modifier.width(850.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            BasicText("JELLYFIN", style = Retro.Title)
            if (info == null) {
                LoginField("Server address (include http:// or https://)", address, { address = it.take(2048) }, Modifier.focusRequester(first))
                BasicText("Example: http://192.168.1.50:8096 or https://media.example.com/jellyfin", style = Retro.Caption)
                TvButton("Connect", { action {
                    val base = JellyfinApi.normalizeBase(address)
                    app.settings.setServerBase(base)
                    val server = app.jellyfin.server(base)
                    connectedBase = base
                    info = server
                } }, enabled = !busy && address.isNotBlank())
                TvButton("Find servers on this network", { action {
                    val servers = app.jellyfin.discover()
                    require(servers.isNotEmpty()) { "No servers found. Enter the server address manually." }
                    address = servers.first()
                    error = if (servers.size > 1) "Found ${servers.size} servers. Showing the first address; edit it to choose another." else "Server found. Choose Connect."
                } }, enabled = !busy)
                LaunchedEffect(Unit) { first.requestFocus() }
            } else {
                BasicText("${info?.text("ServerName")} · ${info?.text("Version").orEmpty()}", style = Retro.Body)
                TvButton("Quick Connect", { action {
                    val base = requireNotNull(connectedBase)
                    require(app.jellyfin.quickEnabled(base)) { "Quick Connect is disabled. Use username and password below." }
                    val start = app.jellyfin.quickStart(base)
                    val secret = requireNotNull(start.text("Secret"))
                    code = requireNotNull(start.text("Code"))
                    val auth = withTimeoutOrNull(120_000) {
                        while (!app.jellyfin.quickState(base, secret).flag("Authenticated")) delay(5_000)
                        app.jellyfin.quickLogin(base, secret)
                    } ?: error("Quick Connect expired. Try again.")
                    accept(auth)
                } }, enabled = !busy)
                code?.let {
                    BasicText(it, style = Retro.Huge)
                    BasicText("In an already signed-in Jellyfin app: Settings → Quick Connect → enter this code.", style = Retro.Caption)
                    TvButton("Use password instead", { val previous = actionJob; scope.launch { previous?.cancelAndJoin(); code = null; busy = false } })
                }
                LoginField("Username", username, { username = it.take(256) })
                LoginField("Password", password, { password = it.take(4096) }, secret = true)
                TvButton("Sign in", { action { accept(app.jellyfin.login(requireNotNull(connectedBase), username, password)) } }, enabled = !busy && username.isNotBlank())
                TvButton("Change server", { info = null; password = "" }, enabled = !busy)
            }
            if (busy) BasicText(if (code != null) "Waiting for approval…" else "Connecting…", style = Retro.Body)
            error?.let { BasicText(it, style = Retro.Body) }
        }
    }
}

@Composable
private fun LoginField(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, secret: Boolean = false) {
    BasicText(label, style = Retro.Caption)
    BasicTextField(value, onChange, modifier.fillMaxWidth().background(Retro.BannerBg).border(1.dp, Retro.Cyan).padding(12.dp),
        textStyle = Retro.Body, singleLine = true, visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
}
