package ai.openclaw.app

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import androidx.lifecycle.LifecycleOwner

/**
 * Android Application singleton that owns process-wide secure prefs and lazy NodeRuntime startup.
 */
class NodeApp : Application() {
  val prefs: SecurePrefs by lazy { SecurePrefs(this) }

  @Volatile private var runtimeInstance: NodeRuntime? = null
  private val managementActivities = mutableSetOf<Activity>()

  @Volatile var managementUiVisible = false
    private set

  private fun managementVisibility(
    activity: Activity,
    visible: Boolean,
  ) {
    if (activity !is MainActivity) return
    if (visible) managementActivities.add(activity) else managementActivities.remove(activity)
    managementUiVisible = managementActivities.isNotEmpty()
  }

  private val uiOwnership =
    NodeUiOwnership<Activity>(
      canOwn = { it is NodeUiOwner && it is LifecycleOwner },
      onForeground = { peekRuntime()?.setForeground(it) },
      onOwner = { activity ->
        peekRuntime()?.let { runtime ->
          val requester = (activity as? NodeUiOwner)?.nodePermissionRequester
          runtime.camera.attachLifecycleOwner(activity as? LifecycleOwner)
          runtime.camera.attachPermissionRequester(requester)
          runtime.sms.attachPermissionRequester(requester)
        }
      },
    )

  /**
   * Returns the single NodeRuntime for this process, creating it on first use.
   */
  fun ensureRuntime(): NodeRuntime {
    runtimeInstance?.let { return it }
    return synchronized(this) {
      runtimeInstance ?: NodeRuntime(this, prefs).also { runtime ->
        runtimeInstance = runtime
        if (BuildConfig.JINA_KIOSK_MODE) {
          Handler(Looper.getMainLooper()).post { uiOwnership.bind() }
        }
      }
    }
  }

  /**
   * Reads the runtime without forcing startup, used by lifecycle probes and services.
   */
  fun peekRuntime(): NodeRuntime? = runtimeInstance

  override fun onCreate() {
    super.onCreate()
    if (BuildConfig.JINA_KIOSK_MODE) {
      prefs.setVoiceMicEnabled(false)
      registerActivityLifecycleCallbacks(
        object : ActivityLifecycleCallbacks {
          override fun onActivityStarted(activity: Activity) {
            managementVisibility(activity, true)
            uiOwnership.started(activity)
          }

          override fun onActivityStopped(activity: Activity) {
            managementVisibility(activity, false)
            uiOwnership.stopped(activity)
          }

          override fun onActivityCreated(
            activity: Activity,
            state: Bundle?,
          ) = Unit

          override fun onActivityResumed(activity: Activity) = uiOwnership.resumed(activity)

          override fun onActivityPaused(activity: Activity) = Unit

          override fun onActivitySaveInstanceState(
            activity: Activity,
            state: Bundle,
          ) = Unit

          override fun onActivityDestroyed(activity: Activity) {
            managementVisibility(activity, false)
            uiOwnership.stopped(activity)
          }
        },
      )
    }
    if (BuildConfig.DEBUG) {
      StrictMode.setThreadPolicy(
        StrictMode.ThreadPolicy
          .Builder()
          .detectAll()
          .penaltyLog()
          .build(),
      )
      StrictMode.setVmPolicy(
        StrictMode.VmPolicy
          .Builder()
          .detectAll()
          .penaltyLog()
          .build(),
      )
    }
  }
}
