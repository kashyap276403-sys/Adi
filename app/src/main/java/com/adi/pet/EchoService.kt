package com.adi.pet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Keeps the app process alive while ECHO is paired, so the pet reconnects on its own as soon as it is
 * in range (Android holds the pending connection, the app does not scan) and keeps getting the time,
 * notification banners and the song. Shows one quiet notification.
 */
class EchoService : Service(), BleClient.Listener {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var app: EchoApp
    private val keepAlive = object : Runnable {
        override fun run() {
            app.ensureConnected()      // picks it up again after Bluetooth was switched off and on
            h.postDelayed(this, 45_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        app = application as EchoApp
        app.mux.add(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ch = NotificationChannel(CHANNEL, "ECHO connection", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        val n = build(describe(app.ble.state))
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(ID, n)
        h.removeCallbacks(keepAlive)
        h.post(keepAlive)
        return START_STICKY
    }

    override fun onDestroy() {
        h.removeCallbacks(keepAlive)
        app.mux.remove(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onState(s: BleClient.State, msg: String) {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(ID, build(describe(s)))
    }

    private fun describe(s: BleClient.State) = when (s) {
        BleClient.State.AUTHED -> "Connected to ECHO"
        BleClient.State.IDLE -> "Not connected"
        else -> "Waiting for ECHO..."
    }

    private fun build(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("ECHO OS")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    companion object {
        private const val CHANNEL = "echo_bg"
        private const val ID = 11

        fun start(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, EchoService::class.java))
            } catch (e: Exception) {
                // not allowed right now (app in background): the next time the screen opens it is tried again
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, EchoService::class.java))
        }
    }
}
