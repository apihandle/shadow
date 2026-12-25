package com.shadow.agent

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.shadow.agent.core.LaunchRoute
import com.shadow.agent.core.OnboardingLogic
import com.shadow.agent.ui.home.HomeScreen
import com.shadow.agent.ui.onboarding.OnboardingScreen
import com.shadow.agent.ui.settings.SettingsScreen
import com.shadow.agent.ui.splash.SplashScreen
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowTheme

private enum class RootScreen { SPLASH, ONBOARDING, HOME, SETTINGS }

/**
 * Single-activity Compose host (v1.2.0): Splash -> smart routing ->
 * Onboarding (first launch) or Home; Settings overlays Home.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as ShadowApplication).container
        // 6h-throttled, non-blocking, silent offline.
        container.appUpdateManager.autoCheckOnLaunch()
        setContent {
            ShadowTheme {
                ShadowRoot(container = container)
            }
        }
    }
}

@Composable
private fun ShadowRoot(container: AppContainer) {
    val preferences by container.preferencesStore.preferences
        .collectAsState(initial = null)
    var screen by remember { mutableStateOf(RootScreen.SPLASH) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ShadowBackground)
    ) {
        when (screen) {
            RootScreen.SPLASH -> SplashScreen(
                onFinished = {
                    screen = when (
                        OnboardingLogic.launchRoute(
                            preferences?.onboardingCompleted ?: false
                        )
                    ) {
                        LaunchRoute.HOME -> RootScreen.HOME
                        LaunchRoute.ONBOARDING_API_KEY ->
                            RootScreen.ONBOARDING
                    }
                }
            )
            RootScreen.ONBOARDING -> OnboardingScreen(
                container = container,
                onFinished = { screen = RootScreen.HOME }
            )
            RootScreen.HOME -> HomeScreen(
                container = container,
                onOpenSettings = { screen = RootScreen.SETTINGS },
                onOpenApiKeySettings = { screen = RootScreen.SETTINGS }
            )
            RootScreen.SETTINGS -> SettingsScreen(
                container = container,
                onBack = { screen = RootScreen.HOME }
            )
        }
    }
}
