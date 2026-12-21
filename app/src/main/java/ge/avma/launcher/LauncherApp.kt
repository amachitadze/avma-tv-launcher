package ge.avma.launcher

import android.app.Application
import kotlin.concurrent.thread

/** Process-wide hook so the web remote works as long as the launcher process is alive. */
object Bus {
    @Volatile
    var onChange: (() -> Unit)? = null

    @Volatile
    var onCities: (() -> Unit)? = null
}

class LauncherApp : Application() {
    override fun onCreate() {
        super.onCreate()
        server = RemoteServer(this)
        thread(isDaemon = true) { server.start() }
    }

    companion object {
        lateinit var server: RemoteServer
    }
}
