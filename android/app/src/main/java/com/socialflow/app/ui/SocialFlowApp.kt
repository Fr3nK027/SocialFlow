package com.socialflow.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.compose.*
import com.socialflow.app.ui.screens.*

private data class Tab(val route: String, val label: String, val icon: ImageVector)

@Composable
fun SocialFlowApp() {
    val nav = rememberNavController()
    val tabs = listOf(
        Tab("dashboard", "Dashboard", Icons.Default.Dashboard),
        Tab("publish", "Pubblica", Icons.Default.AddCircle),
        Tab("calendar", "Calendario", Icons.Default.CalendarMonth),
        Tab("analytics", "Analytics", Icons.Default.BarChart),
        Tab("account", "Account", Icons.Default.Person),
    )
    val backStack by nav.currentBackStackEntryAsState()
    val current = backStack?.destination?.route ?: "dashboard"

    SocialFlowTheme {
        Scaffold(
            bottomBar = {
                NavigationBar {
                    tabs.forEach { t ->
                        NavigationBarItem(
                            selected = current == t.route,
                            onClick = { nav.navigate(t.route) { popUpTo("dashboard") { saveState = true }; launchSingleTop = true; restoreState = true } },
                            label = { Text(t.label) },
                            icon = { Icon(t.icon, contentDescription = t.label) },
                        )
                    }
                }
            }
        ) { pad ->
            NavHost(nav, startDestination = "dashboard", Modifier.padding(pad)) {
                composable("dashboard") { DashboardScreen() }
                composable("publish") { PublishScreen() }
                composable("calendar") { CalendarScreen() }
                composable("analytics") { AnalyticsScreen() }
                composable("account") { AccountScreen() }
            }
        }
    }
}