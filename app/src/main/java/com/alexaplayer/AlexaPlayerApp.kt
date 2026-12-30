package com.alexaplayer

import android.app.Application
import com.alexaplayer.di.AppContainer
import com.alexaplayer.util.CrashLog
import com.alexaplayer.util.ErrorLog

class AlexaPlayerApp : Application() {

    /** Created eagerly: it is cheap (everything inside is lazy) and avoids a first-frame hit. */
    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        ErrorLog.init(this)
        ErrorLog.log("app", "startup")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            ErrorLog.log("crash", "uncaught", throwable)
            CrashLog.write(this, throwable, "uncaught")
            previous?.uncaughtException(thread, throwable)
        }
    }
}
