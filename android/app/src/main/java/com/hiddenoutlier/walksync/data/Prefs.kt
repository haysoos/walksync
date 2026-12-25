package com.hiddenoutlier.walksync.data

import android.content.Context
import androidx.core.content.edit
import com.hiddenoutlier.walksync.core.Counters
import com.hiddenoutlier.walksync.core.Units
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Small settings in SharedPreferences (no backup: see backup rules). */
class Prefs private constructor(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("walksync", Context.MODE_PRIVATE)

    private val _units = MutableStateFlow(Units.valueOf(p.getString("units", Units.KM.name)!!))
    val units: StateFlow<Units> = _units
    fun setUnits(u: Units) { p.edit { putString("units", u.name) }; _units.value = u }

    private val _endAfterMin = MutableStateFlow(p.getInt("end_after_min", 2))
    val endAfterMin: StateFlow<Int> = _endAfterMin
    fun setEndAfterMin(m: Int) { p.edit { putInt("end_after_min", m) }; _endAfterMin.value = m }

    private val _device = MutableStateFlow(p.getString("device_address", null)?.let { it to (p.getString("device_name", null) ?: "Treadmill") })
    /** Remembered treadmill: Bluetooth address to name. Kept only on the phone. */
    val device: StateFlow<Pair<String, String>?> = _device
    fun remember(address: String, name: String) {
        p.edit { putString("device_address", address); putString("device_name", name) }
        _device.value = address to name
    }
    fun forget() {
        p.edit { remove("device_address"); remove("device_name"); remove("last_seen") }
        _device.value = null
    }

    private val _control = MutableStateFlow(p.getBoolean("belt_control", false))
    /** Belt control (SAFETY_PLAN.md rule 1): off by default, switched on after the safety screen. */
    val control: StateFlow<Boolean> = _control
    fun setControl(on: Boolean) { p.edit { putBoolean("belt_control", on) }; _control.value = on }

    private val _maxMph = MutableStateFlow(p.getFloat("max_mph", 0f).toDouble().takeIf { it > 0 })
    /** Owner's speed cap in mph; null = the treadmill's own maximum. */
    val maxMph: StateFlow<Double?> = _maxMph
    fun setMaxMph(mph: Double?) { p.edit { if (mph == null) remove("max_mph") else putFloat("max_mph", mph.toFloat()) }; _maxMph.value = mph }

    /** The treadmill counters last seen, so a resumed treadmill session after a restart is not counted twice. */
    var lastSeen: Counters?
        get() = p.getString("last_seen", null)?.split(',')?.mapNotNull { it.toIntOrNull() }
            ?.takeIf { it.size == 3 }?.let { Counters(it[0], it[1], it[2]) }
        set(v) = p.edit { if (v == null) remove("last_seen") else putString("last_seen", "${v.steps},${v.distanceM},${v.elapsedS}") }

    fun clearAll() {
        p.edit { clear() }
        _units.value = Units.KM; _endAfterMin.value = 2; _device.value = null; _control.value = false; _maxMph.value = null
    }

    companion object {
        @Volatile private var instance: Prefs? = null
        fun get(ctx: Context) = instance ?: synchronized(this) { instance ?: Prefs(ctx).also { instance = it } }
    }
}
