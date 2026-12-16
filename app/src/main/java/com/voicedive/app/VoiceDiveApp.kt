package com.voicedive.app

import android.app.Application
import android.os.Build
import java.io.PrintWriter
import java.io.StringWriter

/** Saves any crash so the app can show it (and you can copy it) next time it opens. */
class VoiceDiveApp : Application() {
    override fun onCreate() {
        super.onCreate()
        RunLog.init(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                val report = "VoiceDive ${BuildConfigInfo.version(this)} on ${Build.MANUFACTURER} ${Build.MODEL}, " +
                    "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), thread ${t.name}\n$sw"
                getSharedPreferences("voicedive", MODE_PRIVATE).edit()
                    .putString("last_crash", report.take(6000)).commit()
            } catch (x: Exception) {
            }
            previous?.uncaughtException(t, e)
        }
    }
}

object BuildConfigInfo {
    fun version(app: Application): String = try {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }
}
