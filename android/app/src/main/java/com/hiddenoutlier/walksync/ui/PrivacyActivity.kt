package com.hiddenoutlier.walksync.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Shown by Health Connect when you ask why the app wants its permissions (required to request them). */
class PrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AppTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.systemBarsPadding().padding(24.dp)) {
                        Text("Walk Sync privacy", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            "Walk Sync writes your treadmill walks (steps, distance and a walking session) to Health Connect " +
                                "so other apps you choose can use them. It never reads your health data. It has no internet " +
                                "access, no accounts and no analytics: walks stay on this phone and in Health Connect. You can " +
                                "remove them any time in Walk Sync's Settings or in Health Connect.",
                            Modifier.padding(top = 16.dp),
                        )
                    }
                }
            }
        }
    }
}
