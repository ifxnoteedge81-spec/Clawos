package com.example.sensors

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.view.Display
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class DeviceHealthSnapshot(
    val proximityCm: Float = -1f,
    val isNearPocket: Boolean = false,
    val accelerationG: Float = 1.0f,
    val gyroRadPerSec: Float = 0f,
    val motionTheftAlert: Boolean = false,
    val ambientLightLux: Float = 0f,
    val compassAzimuthDeg: Int = 0,
    val compassCardinal: String = "N",
    val batteryPercent: Int = 100,
    val batteryTempC: Float = 30.0f,
    val isCharging: Boolean = false,
    val isThermalWarning: Boolean = false,
    val pauseHeavyMediaTasks: Boolean = false,
    val ramUsedMb: Long = 0,
    val ramTotalMb: Long = 0,
    val storageFreeGb: Float = 0f,
    val storageTotalGb: Float = 0f,
    val displayResolution: String = "",
    val displayRefreshHz: Int = 60,
    val displayBrightness: Int = 128,
    val canWriteSystemSettings: Boolean = false,
    val formattedLocalTime: String = "",
    val hasProximitySensor: Boolean = false,
    val hasAccelerometer: Boolean = false,
    val hasGyroscope: Boolean = false,
    val hasLightSensor: Boolean = false,
    val hasMagnetometer: Boolean = false
)

class SensorHealthManager(private val context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val proximitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val lightSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)
    private val magnetSensor = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

    private val lastAccel = FloatArray(3)
    private val lastMag = FloatArray(3)
    private var hasAccelSample = false
    private var hasMagSample = false
    private var isListening = false

    private val _health = MutableStateFlow(
        DeviceHealthSnapshot(
            hasProximitySensor = proximitySensor != null,
            hasAccelerometer = accelSensor != null,
            hasGyroscope = gyroSensor != null,
            hasLightSensor = lightSensor != null,
            hasMagnetometer = magnetSensor != null
        )
    )
    val health: StateFlow<DeviceHealthSnapshot> = _health.asStateFlow()

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent != null) {
                updateBatteryFromIntent(intent)
            }
        }
    }

    fun startMonitoring() {
        if (isListening) {
            refreshSystemSnapshot()
            return
        }
        isListening = true
        proximitySensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        accelSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        gyroSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        lightSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        magnetSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }

        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val sticky = context.registerReceiver(batteryReceiver, filter)
        if (sticky != null) {
            updateBatteryFromIntent(sticky)
        }
        refreshSystemSnapshot()
    }

    fun stopMonitoring() {
        if (!isListening) return
        isListening = false
        sensorManager.unregisterListener(this)
        runCatching { context.unregisterReceiver(batteryReceiver) }
    }

    fun refreshSystemSnapshot() {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val availRamMb = memInfo.availMem / (1024L * 1024L)
        val usedRamMb = (totalRamMb - availRamMb).coerceAtLeast(0L)

        val statFs = StatFs(Environment.getDataDirectory().path)
        val totalBytes = statFs.blockCountLong * statFs.blockSizeLong
        val freeBytes = statFs.availableBlocksLong * statFs.blockSizeLong
        val totalGb = totalBytes / (1024f * 1024f * 1024f)
        val freeGb = freeBytes / (1024f * 1024f * 1024f)

        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        val mode = display?.mode
        val resolution = if (mode != null) "${mode.physicalWidth}x${mode.physicalHeight}" else "Unknown"
        val refreshHz = mode?.refreshRate?.roundToInt() ?: 60

        val brightness = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(128)
        val canWrite = Settings.System.canWrite(context)
        val timeText = SimpleDateFormat("HH:mm:ss | EEE, MMM d", Locale.getDefault()).format(Date())

        _health.value = _health.value.copy(
            ramUsedMb = usedRamMb,
            ramTotalMb = totalRamMb,
            storageFreeGb = freeGb,
            storageTotalGb = totalGb,
            displayResolution = resolution,
            displayRefreshHz = refreshHz,
            displayBrightness = brightness,
            canWriteSystemSettings = canWrite,
            formattedLocalTime = timeText
        )
    }

    private fun updateBatteryFromIntent(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = if (level >= 0) ((level * 100f) / scale).roundToInt() else 100
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300)
        val tempC = tempTenths / 10f
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val thermalWarn = tempC >= 42.0f
        val pauseHeavy = pct < 15 && !charging

        _health.value = _health.value.copy(
            batteryPercent = pct,
            batteryTempC = tempC,
            isCharging = charging,
            isThermalWarning = thermalWarn,
            pauseHeavyMediaTasks = pauseHeavy
        )
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_PROXIMITY -> {
                val cm = event.values[0]
                val maxRange = event.sensor.maximumRange.coerceAtLeast(1f)
                val near = cm < maxRange.coerceAtMost(5f)
                _health.value = _health.value.copy(
                    proximityCm = cm,
                    isNearPocket = near
                )
            }
            Sensor.TYPE_ACCELEROMETER -> {
                System.arraycopy(event.values, 0, lastAccel, 0, 3)
                hasAccelSample = true
                val g = sqrt(
                    event.values[0] * event.values[0] +
                        event.values[1] * event.values[1] +
                        event.values[2] * event.values[2]
                ) / SensorManager.GRAVITY_EARTH
                val spike = g > 2.3f || _health.value.gyroRadPerSec > 4.5f
                _health.value = _health.value.copy(
                    accelerationG = g,
                    motionTheftAlert = spike
                )
                updateCompassIfReady()
            }
            Sensor.TYPE_GYROSCOPE -> {
                val omega = sqrt(
                    event.values[0] * event.values[0] +
                        event.values[1] * event.values[1] +
                        event.values[2] * event.values[2]
                )
                val spike = omega > 4.5f || _health.value.accelerationG > 2.3f
                _health.value = _health.value.copy(
                    gyroRadPerSec = omega,
                    motionTheftAlert = spike
                )
            }
            Sensor.TYPE_LIGHT -> {
                _health.value = _health.value.copy(ambientLightLux = event.values[0])
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                System.arraycopy(event.values, 0, lastMag, 0, 3)
                hasMagSample = true
                updateCompassIfReady()
            }
        }
    }

    private fun updateCompassIfReady() {
        if (!hasAccelSample || !hasMagSample) return
        val r = FloatArray(9)
        val i = FloatArray(9)
        if (SensorManager.getRotationMatrix(r, i, lastAccel, lastMag)) {
            val orientation = FloatArray(3)
            SensorManager.getOrientation(r, orientation)
            val deg = ((Math.toDegrees(orientation[0].toDouble()) + 360.0) % 360.0).roundToInt()
            val cardinals = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
            val cardinal = cardinals[((deg + 22) / 45) % 8]
            _health.value = _health.value.copy(
                compassAzimuthDeg = deg,
                compassCardinal = cardinal
            )
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Not required for Phase 1 telemetry
    }
}
