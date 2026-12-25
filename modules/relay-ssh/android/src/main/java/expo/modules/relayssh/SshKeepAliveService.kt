package expo.modules.relayssh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Foreground service that runs while SSH shells are open. Without it Android freezes the app shortly after it
 * leaves the screen, and the connections die. The connections themselves stay in RelaySshModule: this only keeps
 * the process alive, and the CPU awake so that SSH keep-alives are still sent with the screen off.
 */
class SshKeepAliveService : Service() {
  private var wakeLock: PowerManager.WakeLock? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    try {
      val notification = notification(intent?.getIntExtra(EXTRA_COUNT, 1) ?: 1)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
      } else {
        startForeground(NOTIFICATION_ID, notification)
      }
    } catch (e: Exception) {
      // Android refused the foreground state: the sessions still work while the app is on screen.
      Log.w(TAG, "startForeground refused", e)
      stopSelf()
      return START_NOT_STICKY
    }
    if (wakeLock == null) {
      wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hop:ssh")
        .apply { setReferenceCounted(false); acquire() }
    }
    // If the process is killed its connections are gone: nothing to restart.
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    wakeLock?.release()
    wakeLock = null
    super.onDestroy()
  }

  private fun notification(count: Int): Notification {
    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel(CHANNEL, "Sessions SSH ouvertes", NotificationManager.IMPORTANCE_LOW))
      Notification.Builder(this, CHANNEL)
    } else {
      @Suppress("DEPRECATION")
      Notification.Builder(this)
    }
    packageManager.getLaunchIntentForPackage(packageName)?.let {
      builder.setContentIntent(PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }
    return builder
      .setSmallIcon(R.drawable.relay_ssh_notification)
      .setContentTitle(if (count > 1) "$count sessions SSH ouvertes" else "Session SSH ouverte")
      .setContentText("Hop garde la connexion active en arrière-plan.")
      .setOngoing(true)
      .build()
  }

  companion object {
    private const val TAG = "relay-ssh"
    private const val CHANNEL = "ssh-sessions"
    private const val NOTIFICATION_ID = 4022
    private const val EXTRA_COUNT = "count"

    /** Starts, updates or (with 0 open shells) stops the service. */
    fun update(context: Context, count: Int) {
      val intent = Intent(context, SshKeepAliveService::class.java)
      try {
        // startService and not startForegroundService: shells are opened with the app on screen, and the latter
        // crashes the app if the session closes before the service has called startForeground.
        if (count > 0) context.startService(intent.putExtra(EXTRA_COUNT, count)) else context.stopService(intent)
      } catch (e: IllegalStateException) {
        Log.w(TAG, "keep-alive service not started", e)
      }
    }
  }
}
