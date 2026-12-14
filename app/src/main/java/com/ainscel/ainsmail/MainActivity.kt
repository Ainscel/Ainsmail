package com.ainscel.ainsmail

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.ainscel.ainsmail.ui.debug.FrameJankOverlay
import com.ainscel.ainsmail.ui.nav.MailApp
import com.ainscel.ainsmail.ui.theme.AinsmailTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AinsmailTheme {
                MailApp(
                    debugOverlay = { FrameJankOverlay() },
                )
            }
        }
    }
}
