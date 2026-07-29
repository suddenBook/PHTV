package com.phtv.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.phtv.app.ui.PhtvNavHost
import com.phtv.app.ui.theme.PhtvTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // targetSdk 37 draws edge to edge regardless; declaring it keeps the system bars transparent
        // and lets BrowseScreen inset itself. No effect on TV, which has no system bars.
        enableEdgeToEdge()
        // Debug hook: `adb shell am start -n com.phtv.app/.MainActivity --es viewkey <id>`
        // opens the player directly, bypassing UI focus/navigation.
        val startViewkey = intent?.getStringExtra("viewkey")?.takeIf { it.isNotBlank() }
        setContent {
            PhtvTheme {
                PhtvNavHost(startViewkey = startViewkey)
            }
        }
    }
}
