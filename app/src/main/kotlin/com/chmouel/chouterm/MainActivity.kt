package com.chmouel.chouterm

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModel

internal class TerminalModel : ViewModel() {
    val session = TerminalSession()
    override fun onCleared() = session.close()
}

class MainActivity : ComponentActivity() {
    private val model by viewModels<TerminalModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        setContent {
            AndroidView(
                factory = { TerminalView(it, model.session) },
                modifier = Modifier.fillMaxSize().background(Color(0xff101318))
                    .safeDrawingPadding().imePadding(),
            )
        }
    }
}
