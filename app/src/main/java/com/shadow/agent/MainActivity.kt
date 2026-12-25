package com.shadow.agent

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.shadow.agent.ui.dashboard.DashboardScreen
import com.shadow.agent.ui.models.ModelManagerScreen
import com.shadow.agent.ui.onboarding.OnboardingScreen
import com.shadow.agent.ui.settings.SettingsScreen
import com.shadow.agent.ui.theme.ShadowBackground
import com.shadow.agent.ui.theme.ShadowBorder
import com.shadow.agent.ui.theme.ShadowSurface
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import com.shadow.agent.ui.theme.ShadowTheme

private enum class ShadowTab(
    val label: String,
    val icon: ImageVector
) {
    MODELS("Models", Icons.Filled.List),
    SHADOW("Shadow", Icons.Filled.Home),
    SETTINGS("Settings", Icons.Filled.Settings)
}

/**
 * Single-activity Compose host. First launch routes to onboarding until
 * it is completed; after that, a minimal monochrome bottom bar switches
 * between Models, Shadow and Settings.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as ShadowApplication).container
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
    var onboardingFinished by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableStateOf(ShadowTab.SHADOW) }

    val showOnboarding = preferences != null &&
        !preferences!!.onboardingCompleted &&
        !onboardingFinished

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ShadowBackground)
    ) {
        when {
            preferences == null -> {
                // Brief blank matte screen while DataStore loads; the
                // correct first screen appears as soon as it emits.
            }
            showOnboarding -> {
                OnboardingScreen(
                    container = container,
                    onFinished = { onboardingFinished = true }
                )
            }
            else -> {
                Scaffold(
                    containerColor = ShadowBackground,
                    bottomBar = {
                        NavigationBar(
                            containerColor = ShadowBackground,
                            contentColor = ShadowTextPrimary,
                            modifier = Modifier.border(
                                width = 1.dp,
                                color = ShadowBorder
                            )
                        ) {
                            ShadowTab.entries.forEach { tab ->
                                NavigationBarItem(
                                    selected = tab == selectedTab,
                                    onClick = { selectedTab = tab },
                                    icon = {
                                        Icon(
                                            imageVector = tab.icon,
                                            contentDescription = tab.label
                                        )
                                    },
                                    label = { Text(text = tab.label) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = ShadowTextPrimary,
                                        selectedTextColor = ShadowTextPrimary,
                                        unselectedIconColor = ShadowTextSecondary,
                                        unselectedTextColor = ShadowTextSecondary,
                                        indicatorColor = ShadowSurface
                                    )
                                )
                            }
                        }
                    }
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        when (selectedTab) {
                            ShadowTab.MODELS ->
                                ModelManagerScreen(container = container)
                            ShadowTab.SHADOW -> DashboardScreen(
                                container = container,
                                onOpenModels = {
                                    selectedTab = ShadowTab.MODELS
                                }
                            )
                            ShadowTab.SETTINGS ->
                                SettingsScreen(container = container)
                        }
                    }
                }
            }
        }
    }
}
