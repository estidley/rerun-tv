package com.rerun.tv.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.rerun.core.plex.Section
import com.rerun.tv.RerunApp
import com.rerun.tv.ui.Screen
import com.rerun.tv.ui.TvController
import com.rerun.tv.ui.common.TvButton
import com.rerun.tv.ui.common.TvStage
import com.rerun.tv.ui.theme.Retro
import kotlinx.coroutines.CancellationException

@Composable
fun AdLibraryScreen(controller: TvController, app: RerunApp = RerunApp.instance) {
    val update by controller.lineupUpdate.collectAsState()
    val first = remember { FocusRequester() }
    var libraries by remember { mutableStateOf<List<Section>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    val busy = update.busy
    var error by remember { mutableStateOf<String?>(null) }
    var count by remember { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    BackHandler { controller.go(Screen.Settings) }
    LaunchedEffect(attempt) {
        try {
            selected = app.settings.adLibrary()
            libraries = app.sync.adLibraries()
            count = app.sync.adCount()
            error = null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = "Couldn't load ad libraries: ${e.message}"
        }
    }
    LaunchedEffect(libraries, error) {
        if (libraries != null || error != null) first.requestFocus()
    }
    LaunchedEffect(update.busy, update.message, update.error) {
        if (!update.busy && update.error == null) {
            try {
                selected = app.settings.adLibrary()
                count = app.sync.adCount()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = "Couldn't load ad catalog: ${e.message}"
            }
        }
    }
    fun save(key: String?) {
        if (busy) return
        error = null
        controller.setAdLibrary(key)
    }
    TvStage("BACK settings") {
        Column(
            modifier = Modifier.widthIn(max = 1600.dp).fillMaxWidth().testTag("ad-library-panel")
                .background(Retro.GuideBlueDeep.copy(alpha = 0.4f))
                .border(1.dp, Retro.Border.copy(alpha = 0.4f)).padding(24.dp),
            horizontalAlignment = Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            BasicText("AD LIBRARY", style = Retro.Title)
            BasicText(
                if (app.settings.isJellyfin) "Choose a Jellyfin video library containing your commercial clips."
                else "Choose a Plex Other Videos or Movies library containing your commercial clips.",
                style = Retro.Caption,
            )
            BasicText("Selecting a library syncs its ad catalog. Clips fill breaks without delaying the next program.", style = Retro.Caption)
            BasicText("Buy Me Maybe plays your ads back-to-back whenever the catalog has clips.", style = Retro.Caption)
            BasicText("The chosen library is excluded from regular imports. Re-sync to remove previously imported clips.", style = Retro.Caption)
            error?.let { BasicText(it, style = Retro.Body.copy(color = Retro.Cyan)) }
            (update.error ?: update.message)?.let { BasicText(it, style = Retro.Body) }
            val available = libraries
            if (available == null) {
                if (error == null) BasicText("Loading libraries...", style = Retro.Body)
                else TvButton("Retry", { attempt++ }, Modifier.focusRequester(first))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvButton("Off", { save(null) }, Modifier.width(640.dp).focusRequester(first), selected = selected == null, enabled = !busy)
                    if (available.isEmpty()) BasicText(
                        if (app.settings.isJellyfin) "No video libraries found. Add a video library in Jellyfin, then reopen this page."
                        else "No video libraries found. Create an Other Videos library in Plex, then reopen this page.",
                        style = Retro.Caption,
                    )
                    if (selected != null && available.none { it.key == selected }) {
                        BasicText("Saved ad library is unavailable. Choose another library or Off.", style = Retro.Caption)
                    }
                    available.forEach { library ->
                        TvButton(
                            library.title, { save(library.key) }, Modifier.width(640.dp),
                            selected = selected == library.key, enabled = !busy,
                        )
                    }
                    BasicText("$count ad clips synced", style = Retro.Caption)
                    TvButton("Force ad sync", { save(selected) }, enabled = !busy && selected != null)
                }
            }
        }
    }
}
