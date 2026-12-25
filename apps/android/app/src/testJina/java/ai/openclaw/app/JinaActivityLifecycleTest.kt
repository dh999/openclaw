package ai.openclaw.app

import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JinaActivityLifecycleTest {
  @Test
  fun focusHandoffUnloadsMediaPageAndReturnReloadsIt() {
    val controller = Robolectric.buildActivity(JinaActivity::class.java).setup()
    val activity = controller.get()
    activity.onWindowFocusChanged(true)
    activity.onTopResumedActivityChanged(true)
    val web = requireNotNull(findWebView(activity.findViewById(android.R.id.content)))
    val home = "${BuildConfig.JINA_UI_ORIGIN}/"
    assertEquals(home, shadowOf(web).lastLoadedUrl)
    activity.onWindowFocusChanged(false)
    org.junit.Assert.assertNotNull(web.parent)
    activity.onWindowFocusChanged(true)
    activity.onTopResumedActivityChanged(false)
    assertNull(web.parent)
    activity.onTopResumedActivityChanged(true)
    val replacement = requireNotNull(findWebView(activity.findViewById(android.R.id.content)))
    org.junit.Assert.assertNotSame(web, replacement)
    assertEquals(home, shadowOf(replacement).lastLoadedUrl)
    controller.pause().stop()
    assertNull(replacement.parent)
    controller.destroy()
  }

  @Test
  fun mediaRequiresNativePermissionAndExactOrigin() {
    val controller = Robolectric.buildActivity(JinaActivity::class.java).setup()
    val activity = controller.get()
    activity.onWindowFocusChanged(true)
    activity.onTopResumedActivityChanged(true)
    val web = requireNotNull(findWebView(activity.findViewById(android.R.id.content)))
    val client = requireNotNull(web.webChromeClient)
    val missing = MediaRequest(BuildConfig.JINA_UI_ORIGIN)
    client.onPermissionRequest(missing)
    shadowOf(android.os.Looper.getMainLooper()).idle()
    org.junit.Assert.assertTrue(missing.denied)
    shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
    val allowed = MediaRequest(BuildConfig.JINA_UI_ORIGIN)
    client.onPermissionRequest(allowed)
    shadowOf(android.os.Looper.getMainLooper()).idle()
    org.junit.Assert.assertTrue(allowed.granted)
    val foreign = MediaRequest("https://untrusted.example")
    client.onPermissionRequest(foreign)
    shadowOf(android.os.Looper.getMainLooper()).idle()
    org.junit.Assert.assertTrue(foreign.denied)
    val unknown = MediaRequest(BuildConfig.JINA_UI_ORIGIN, arrayOf("unknown-resource"))
    client.onPermissionRequest(unknown)
    shadowOf(android.os.Looper.getMainLooper()).idle()
    org.junit.Assert.assertTrue(unknown.denied)
    controller.pause().stop().destroy()
  }

  @Test
  fun mainFramePostIsBlockedEvenWhenInitialOriginIsTrusted() {
    val controller = Robolectric.buildActivity(JinaActivity::class.java).setup()
    val activity = controller.get()
    activity.onWindowFocusChanged(true)
    activity.onTopResumedActivityChanged(true)
    val web = requireNotNull(findWebView(activity.findViewById(android.R.id.content)))
    val request =
      object : android.webkit.WebResourceRequest {
        override fun getUrl() = android.net.Uri.parse("${BuildConfig.JINA_UI_ORIGIN}/submit")

        override fun isForMainFrame() = true

        override fun isRedirect() = false

        override fun hasGesture() = true

        override fun getMethod() = "POST"

        override fun getRequestHeaders(): Map<String, String> = emptyMap()
      }
    assertEquals(403, web.webViewClient.shouldInterceptRequest(web, request)?.statusCode)
    controller.pause().stop().destroy()
  }

  @Test
  fun denialBeforeFocusReturnsRetainsSettingsRecovery() {
    val controller = Robolectric.buildActivity(JinaActivity::class.java).setup()
    val activity = controller.get()
    activity.onRequestPermissionsResult(41, arrayOf(android.Manifest.permission.RECORD_AUDIO), intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED))
    activity.onWindowFocusChanged(true)
    activity.onTopResumedActivityChanged(true)
    val dialog =
      requireNotNull(
        org.robolectric.shadows.ShadowAlertDialog
          .getLatestAlertDialog(),
      )
    org.junit.Assert.assertTrue(dialog.isShowing)
    assertEquals("앱 설정", dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).text.toString())
    dialog.dismiss()
    controller.pause().stop().destroy()
  }

  @Test
  fun expiredGrantCanRequestPermissionAgainDespiteOldRequestHistory() {
    val controller = Robolectric.buildActivity(JinaActivity::class.java).setup()
    val activity = controller.get()
    activity
      .getPreferences(android.content.Context.MODE_PRIVATE)
      .edit()
      .putBoolean("requested:${android.Manifest.permission.RECORD_AUDIO}", true)
      .commit()
    activity.onWindowFocusChanged(true)
    activity.onTopResumedActivityChanged(true)
    val button = findPermissionButton(activity.findViewById(android.R.id.content))
    requireNotNull(button).performClick()
    val request = requireNotNull(shadowOf(activity).lastRequestedPermission)
    assertEquals(41, request.requestCode)
    org.junit.Assert.assertTrue(request.requestedPermissions.contains(android.Manifest.permission.RECORD_AUDIO))
    controller.pause().stop().destroy()
  }

  @Test
  fun pendingWakeDefersForegroundAudioUntilHandoffFinishes() {
    shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
    val controller = Robolectric.buildActivity(JinaActivity::class.java).setup()
    val activity = controller.get()
    activity.onWindowFocusChanged(true)
    activity.onTopResumedActivityChanged(true)
    val web = requireNotNull(findWebView(activity.findViewById(android.R.id.content)))
    val request = MediaRequest(BuildConfig.JINA_UI_ORIGIN)
    JinaWakeState.pending.offer("지나야 불 켜줘", android.os.SystemClock.elapsedRealtime())
    requireNotNull(web.webChromeClient).onPermissionRequest(request)
    shadowOf(android.os.Looper.getMainLooper()).idle()
    org.junit.Assert.assertFalse(request.granted)
    org.junit.Assert.assertFalse(request.denied)
    JinaWakeState.pending.clear()
    shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
    org.junit.Assert.assertTrue(request.granted)
    controller.pause().stop().destroy()
  }

  @Test
  fun nativeSubmissionReceiptReleasesMicrophoneWithoutWaitingForIt() {
    shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
    val controller = Robolectric.buildActivity(JinaActivity::class.java).setup()
    val activity = controller.get()
    activity.onWindowFocusChanged(true)
    activity.onTopResumedActivityChanged(true)
    val web = requireNotNull(findWebView(activity.findViewById(android.R.id.content)))
    val request = MediaRequest(BuildConfig.JINA_UI_ORIGIN)
    val now = android.os.SystemClock.elapsedRealtime()
    JinaWakeState.pending.offer("지나야 불 켜줘", now)
    val phrase = requireNotNull(JinaWakeState.pending.peek(now))
    requireNotNull(web.webChromeClient).onPermissionRequest(request)
    shadowOf(android.os.Looper.getMainLooper()).idle()
    org.junit.Assert.assertFalse(request.granted)
    org.junit.Assert.assertTrue(JinaWakeState.pending.begin(phrase, now))
    val id = requireNotNull(JinaWakeState.pending.token(phrase))
    org.junit.Assert.assertTrue(JinaWakeState.pending.canInvoke(id, now))
    shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
    org.junit.Assert.assertFalse(request.granted)
    org.junit.Assert.assertNotNull(JinaWakeState.pending.peek(android.os.SystemClock.elapsedRealtime()))
    JinaWakeState.pending.finishAttempt(id, true)
    shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
    org.junit.Assert.assertTrue(request.granted)
    controller.pause().stop().destroy()
  }

  @Test
  fun returningFocusShowsUncertainDeliveryWithoutReloadingPage() {
    val controller = Robolectric.buildActivity(JinaActivity::class.java).setup()
    val activity = controller.get()
    activity.onTopResumedActivityChanged(true)
    activity.onWindowFocusChanged(false)
    JinaWakeState.uncertainDelivery = true
    activity.onWindowFocusChanged(true)
    org.junit.Assert.assertFalse(JinaWakeState.uncertainDelivery)
    org.junit.Assert.assertTrue(
      org.robolectric.shadows.ShadowToast
        .getTextOfLatestToast()
        .contains("전달됐는지"),
    )
    controller.pause().stop().destroy()
  }

  @Test
  fun releasingPageDeniesDeferredAudioInsteadOfGrantingLater() {
    shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
    val controller = Robolectric.buildActivity(JinaActivity::class.java).setup()
    val activity = controller.get()
    activity.onWindowFocusChanged(true)
    activity.onTopResumedActivityChanged(true)
    val web = requireNotNull(findWebView(activity.findViewById(android.R.id.content)))
    val request = MediaRequest(BuildConfig.JINA_UI_ORIGIN)
    JinaWakeState.pending.offer("지나야", android.os.SystemClock.elapsedRealtime())
    requireNotNull(web.webChromeClient).onPermissionRequest(request)
    shadowOf(android.os.Looper.getMainLooper()).idle()
    activity.onTopResumedActivityChanged(false)
    JinaWakeState.pending.clear()
    shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
    org.junit.Assert.assertFalse(request.granted)
    org.junit.Assert.assertTrue(request.denied)
    controller.pause().stop().destroy()
  }

  private fun findPermissionButton(view: View): android.widget.Button? {
    if (view is android.widget.Button && view.text == "마이크·카메라 허용") return view
    if (view is ViewGroup) for (index in 0 until view.childCount) findPermissionButton(view.getChildAt(index))?.let { return it }
    return null
  }

  private class MediaRequest(
    private val page: String,
    private val requested: Array<String> = arrayOf(android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE),
  ) : android.webkit.PermissionRequest() {
    var granted = false
    var denied = false

    override fun getOrigin() = android.net.Uri.parse(page)

    override fun getResources() = requested

    override fun grant(resources: Array<out String>) {
      granted = true
    }

    override fun deny() {
      denied = true
    }
  }

  private fun findWebView(view: View): WebView? {
    if (view is WebView) return view
    if (view is ViewGroup) {
      for (index in 0 until view.childCount) {
        findWebView(view.getChildAt(index))?.let { return it }
      }
    }
    return null
  }
}
