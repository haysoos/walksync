package com.hiddenoutlier.walksync.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hiddenoutlier.walksync.ble.LinkState
import com.hiddenoutlier.walksync.core.SpeedMath
import com.hiddenoutlier.walksync.data.Prefs
import com.hiddenoutlier.walksync.service.Live
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private val StopRed = Color(0xFFC62828)

/** Belt control (SAFETY_PLAN.md): giant + / - around the belt's reported speed, hold-to-start, one-tap stop. */
@Composable
fun BeltScreen(onOpenSettings: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs.get(ctx) }
    val enabled by prefs.control.collectAsState()
    val running by Live.running.collectAsState()
    val link by Live.link.collectAsState()
    val s by Live.belt.collectAsState()

    if (!enabled) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Belt control is off", style = MaterialTheme.typography.headlineSmall)
            Text("Walk Sync only records walks unless you switch on belt control in Settings. Your remote keeps working either way.")
            Button(onClick = onOpenSettings) { Text("Open Settings") }
        }
        return
    }

    // Rule 10: keep the screen on while the belt runs.
    val view = LocalView.current
    DisposableEffect(s.moving) {
        view.keepScreenOn = s.moving
        onDispose { view.keepScreenOn = false }
    }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { nowMs = System.currentTimeMillis(); delay(500) } }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(when {
            !running -> "Not tracking: start it on the Connect tab"
            !s.connected -> if (link == LinkState.Connected) "Setting up control…" else "Not connected: use the remote"
            s.message != null -> s.message!!
            s.starting -> "Starting… (watch the countdown on the treadmill)"
            s.stopping -> "Stopping…"
            s.moving -> "Belt running"
            else -> "Belt stopped"
        }, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text("Keep the remote within reach.", style = MaterialTheme.typography.bodySmall)

        StepButton("+", s.speedButtonsEnabled, Modifier.weight(1f)) { Live.nudge(it) }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val mph = s.actualMph
            Text(if (mph == null) "–.–" else fmt(SpeedMath.roundMph(mph)), fontSize = 112.sp, fontWeight = FontWeight.Bold,
                lineHeight = 112.sp)
            Text("mph (belt speed)", style = MaterialTheme.typography.bodyMedium)
            val req = s.requestedMph
            Text(when {
                req == null -> " "
                s.lagging(nowMs) -> "Set to ${fmt(req)} mph · the belt hasn't reached it"
                else -> "Set to ${fmt(req)} mph"
            }, style = MaterialTheme.typography.bodySmall,
                color = if (s.lagging(nowMs)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            s.limitsMph?.let { Text("Range ${fmt(it.start)}–${fmt(it.endInclusive)} mph", style = MaterialTheme.typography.bodySmall) }
        }

        StepButton("−", s.speedButtonsEnabled, Modifier.weight(1f)) { Live.nudge(-it) }

        if (s.moving || s.stopping || s.starting) {
            // Rule 4: one tap, never disabled.
            Button(onClick = { Live.stop() }, Modifier.fillMaxWidth().height(88.dp),
                colors = ButtonDefaults.buttonColors(containerColor = StopRed, contentColor = Color.White),
                shape = RoundedCornerShape(20.dp)) {
                Text("STOP", fontSize = 32.sp, fontWeight = FontWeight.Bold)
            }
        } else {
            HoldToStart(s.canStart) { Live.start() }
        }
    }
}

/** Tap: 0.1 mph. Hold: 0.5 mph now and every 0.6 s while held (rule 6). */
@Composable
private fun StepButton(label: String, enabled: Boolean, modifier: Modifier, step: (Double) -> Unit) {
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.35f).pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                awaitFirstDown()
                pressed = true
                var held = false
                val repeat: Job = scope.launch {
                    delay(500)
                    held = true
                    while (true) { step(0.5); delay(600) }
                }
                waitForUpOrCancellation()
                repeat.cancel()
                pressed = false
                if (!held) step(0.1)
            }
        },
        shape = RoundedCornerShape(28.dp),
        color = if (pressed) colors.primary else colors.primaryContainer,
        contentColor = if (pressed) colors.onPrimary else colors.onPrimaryContainer,
    ) {
        Box(contentAlignment = Alignment.Center) { Text(label, fontSize = 96.sp, fontWeight = FontWeight.Light) }
    }
}

/** Press and hold for 1 s to start (rule 5: no pocket taps). */
@Composable
private fun HoldToStart(enabled: Boolean, onStart: () -> Unit) {
    val scope = rememberCoroutineScope()
    var progress by remember { mutableFloatStateOf(0f) }
    Surface(
        Modifier.fillMaxWidth().height(88.dp).alpha(if (enabled) 1f else 0.35f).pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                awaitFirstDown()
                val fill = scope.launch {
                    val t0 = System.currentTimeMillis()
                    while (true) {
                        progress = ((System.currentTimeMillis() - t0) / 1000f).coerceAtMost(1f)
                        if (progress >= 1f) { onStart(); break }
                        delay(16)
                    }
                }
                waitForUpOrCancellation()
                fill.cancel()
                progress = 0f
            }
        },
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Column(verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (enabled) "Hold to start" else "Start", fontSize = 26.sp, fontWeight = FontWeight.Bold)
            if (progress > 0f) LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth(0.6f).padding(top = 8.dp))
        }
    }
}

/** Rule 9: full-screen red warning over every tab. */
@Composable
fun ConnectionLostOverlay() {
    val s by Live.belt.collectAsState()
    if (!s.lostWhileRunning) return
    Box(Modifier.fillMaxSize().background(StopRed).padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(24.dp)) {
            Text("Connection lost", color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Text("Use the remote to stop the belt.", color = Color.White, fontSize = 26.sp, textAlign = TextAlign.Center)
            Text(when {
                !s.connected -> "Trying to reconnect. The app won't send any command until you press a button."
                s.moving -> "Reconnected. The belt is still running at ${fmt(SpeedMath.roundMph(s.actualMph ?: 0.0))} mph."
                else -> "Reconnected. The belt reports it is stopped."
            }, color = Color.White, fontSize = 18.sp, textAlign = TextAlign.Center)
            Button(onClick = { Live.acknowledgeAlarm() }, Modifier.fillMaxWidth().height(72.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = StopRed)) {
                Text("OK", fontSize = 24.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

private fun fmt(mph: Double) = String.format(Locale.US, "%.1f", mph)
