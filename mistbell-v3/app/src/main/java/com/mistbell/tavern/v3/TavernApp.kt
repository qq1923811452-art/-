package com.mistbell.tavern.v3

import android.app.Application
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 把未捕获异常写到外部私有目录，宿主机可直接读取排查闪退。 */
class TavernApp : Application() {
    override fun onCreate() {
        super.onCreate()
        com.mistbell.tavern.v3.feature.era.EraStartupLogStore.attach(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val dir = getExternalFilesDir(null) ?: filesDir
                val f = File(dir, "era-crash.log")
                val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
                f.appendText("\n===== $ts ${thread.name} =====\n")
                f.appendText(error.stackTraceToString())
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
