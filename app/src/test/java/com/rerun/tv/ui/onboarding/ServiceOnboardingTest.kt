package com.rerun.tv.ui.onboarding

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.rerun.tv.RerunApp
import com.rerun.tv.data.*
import com.rerun.tv.ui.TvController
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w1920dp-h1080dp-mdpi")
class ServiceOnboardingTest {
    @get:Rule val compose = createComposeRule()
    @Test fun freshStartupOffersBothServicesAndJellyfinDoesNotContactPlex() = runBlocking<Unit> {
        val app = mock(RerunApp::class.java)
        val settings = mock(Settings::class.java)
        val plex = mock(PlexApi::class.java)
        val controller = mock(TvController::class.java)
        `when`(app.settings).thenReturn(settings)
        `when`(app.plex).thenReturn(plex)
        `when`(settings.isSignedIn).thenReturn(false)
        `when`(settings.mediaService).thenReturn(null)
        compose.setContent { OnboardingScreen(controller, app) }
        compose.onNodeWithText("Plex").assertExists()
        compose.onNodeWithText("Jellyfin").performClick()
        compose.onNodeWithText("JELLYFIN").assertExists()
        compose.onNodeWithText("Server address (include http:// or https://)").assertExists()
        verify(settings).mediaService = MediaService.JELLYFIN
        verifyNoInteractions(plex)
        compose.onNodeWithText("Choose another service").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Where is your library?").assertExists()
        verify(controller).signOut()
    }
}
