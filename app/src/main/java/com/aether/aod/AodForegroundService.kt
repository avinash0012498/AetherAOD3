package com.aether.aod

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.LocalTime
import kotlin.math.abs
import kotlin.math.sqrt
private const val TYPE_PICK_UP_GESTURE = 25
class AodForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var cfg = AodConfig()
    private lateinit var pm: PowerManager
    private var wake: PowerManager.WakeLock? = null
    private var raiseOn = false
    private var lastRaise = 0L
    private val rx = ScreenStateReceiver { onEvent(it) }
    private var pickup: Sensor? = null
    private val pickupListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            val now = SystemClock.elapsedRealtime()
            if (!pm.isInteractive && !AodState.showing && cfg.enabled && cfg.mode == Mode.RAISE && now - lastRaise > 3000) {
                lastRaise = now
                launch(10, false)
            }
            if (raiseOn) armPickup()
        }
    }
    private fun armPickup() {
        try { pickup?.let { getSystemService(SensorManager::class.java).requestTriggerSensor(pickupListener, it) } } catch (e: Exception) {}
    }

    private val accel = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val mag = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
            val now = SystemClock.elapsedRealtime()
            if (abs(mag - SensorManager.GRAVITY_EARTH) > 3f && now - lastRaise > 5000 && !pm.isInteractive && !AodState.showing) {
                lastRaise = now
                launch(10, false)
            }
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    // If the system/user swipes the app away, schedule an automatic restart of this service.
    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            val pi = PendingIntent.getForegroundService(this, 3, Intent(this, AodForegroundService::class.java),
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
            getSystemService(AlarmManager::class.java).set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 1500, pi)
        } catch (e: Exception) {}
        super.onTaskRemoved(rootIntent)
    }

    override fun onCreate() {
        super.onCreate()
        pm = getSystemService(PowerManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("aod2", "Aether AOD service", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel("aod_launch", "Aether AOD launch", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null); enableVibration(false); lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        })
        val n = Notification.Builder(this, "aod2")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Aether AOD is active").setContentText("Keeping your always-on display ready").setOngoing(true).build()
        ServiceCompat.startForeground(this, 1, n, if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_POWER_CONNECTED); addAction(ScreenStateReceiver.ACTION_NOTIF)
        }
        ContextCompat.registerReceiver(this, rx, f, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch { AodPreferencesRepository(applicationContext).config.collect { cfg = it; syncRaise() } }
    }

    override fun onDestroy() {
        unregisterReceiver(rx); stopRaise(); scope.cancel(); super.onDestroy()
    }

    private fun onEvent(a: String) {
        when (a) {
            Intent.ACTION_SCREEN_OFF -> {
                if (AodState.showing) { AodState.userSleep = true; sendFinish(true); return }
                if (!cfg.enabled || AodState.userSleep) return
                when (cfg.mode) {
                    Mode.ALWAYS, Mode.CHARGING -> launch(0, false)
                    Mode.TAP -> launch(10, false)
                    else -> {}
                }
            }
            Intent.ACTION_SCREEN_ON -> if (!AodState.showing) AodState.userSleep = false
            Intent.ACTION_USER_PRESENT -> { AodState.userSleep = false; sendFinish(false) }
            Intent.ACTION_POWER_CONNECTED ->
                if (cfg.mode == Mode.CHARGING && !pm.isInteractive && !AodState.showing && !AodState.userSleep) launch(0, false)
            ScreenStateReceiver.ACTION_NOTIF ->
                if ((cfg.mode == Mode.NOTIFICATIONS || cfg.edgeOn) && !pm.isInteractive && !AodState.showing) launch(10, true)
        }
    }

    private fun sendFinish(sleep: Boolean) =
        sendBroadcast(Intent(ScreenStateReceiver.ACTION_FINISH).setPackage(packageName).putExtra("sleep", sleep))

    private fun launch(duration: Int, glow: Boolean) {
        val (b, c) = batteryInfo(this)
        val n = LocalTime.now()
        if (!AodRules.allowed(cfg, b, c, n.hour * 60 + n.minute)) return
        handler.postDelayed({
            if (!AodState.showing) {
                val i = Intent(this, AodActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra("duration", duration).putExtra("glow", glow)
                // Briefly wake the screen so the launch is allowed on strict OEM ROMs (ColorOS etc.)
                try {
                    pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "aether:launch").acquire(3000)
                } catch (e: Exception) {}
                try { startActivity(i) } catch (e: Exception) {}
                // Fallback: full-screen-intent notification (works on locked/blank screens)
                try {
                    val pi = PendingIntent.getActivity(this, 2, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    val nt = Notification.Builder(this, "aod_launch")
                        .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                        .setContentTitle("Aether AOD")
                        .setCategory(Notification.CATEGORY_ALARM)
                        .setVisibility(Notification.VISIBILITY_PUBLIC)
                        .setFullScreenIntent(pi, true)
                        .setTimeoutAfter(4000)
                        .setAutoCancel(true)
                        .build()
                    getSystemService(NotificationManager::class.java).notify(2, nt)
                } catch (e: Exception) {}
            }
        }, 300)
    }

    private fun syncRaise() { if (cfg.enabled && cfg.mode == Mode.RAISE) startRaise() else stopRaise() }

    private fun startRaise() {
        if (raiseOn) return
        val sm = getSystemService(SensorManager::class.java)
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(accel, it, SensorManager.SENSOR_DELAY_NORMAL) }
        pickup = sm.getDefaultSensor(TYPE_PICK_UP_GESTURE, true) ?: sm.getDefaultSensor(TYPE_PICK_UP_GESTURE)
        armPickup()
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aether:raise").apply { acquire() }
        raiseOn = true
    }

    private fun stopRaise() {
        if (!raiseOn) return
        getSystemService(SensorManager::class.java).unregisterListener(accel)
        try { pickup?.let { getSystemService(SensorManager::class.java).cancelTriggerSensor(pickupListener, it) } } catch (e: Exception) {}
        wake?.release(); wake = null; raiseOn = false
    }
}
