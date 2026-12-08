package ai.openclaw.companion

import android.app.Application

class ClawApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        @Volatile
        var instance: ClawApp? = null
            private set

        const val DEFAULT_PORT = 18790
        const val DEFAULT_FRAME_PORT = 18791
        const val DEFAULT_INPUT_PORT = 18792
    }
}
