package ai.openclaw.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.http.SslError
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/** Jina's face is the entry point; node management lives under settings. */
class JinaActivity :
  ComponentActivity(),
  NodeUiOwner {
  private lateinit var nodeRequester: PermissionRequester
  override val nodePermissionRequester: PermissionRequester get() = nodeRequester
  private var web: WebView? = null
  private lateinit var toolbar: LinearLayout
  private lateinit var corner: Button

  private fun hideToolbar() {
    toolbar.visibility = View.GONE
    corner.visibility = View.VISIBLE
  }

  private fun showToolbar() {
    toolbar.visibility = View.VISIBLE
    corner.visibility = View.GONE
  }
  private lateinit var host: FrameLayout
  private lateinit var status: TextView
  private lateinit var permissionButton: Button
  private val origin = JinaMediaOrigin(BuildConfig.JINA_UI_ORIGIN)
  private var topResumed = false
  private var focused = false
  private var started = false
  private var permissionDialog = false
  private var permissionSetupPending = false
  private var permissionSettingsPending = false
  private val isJinaForeground: Boolean get() = started && topResumed && focused && !isFinishing
  private val pendingRoom: String? get() = getPreferences(MODE_PRIVATE).getString("pendingRoom", null)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    // Web audio plays on media even when microphone capture enables communication mode.
    volumeControlStream = android.media.AudioManager.STREAM_MUSIC
    nodeRequester = PermissionRequester(this)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    val root =
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.rgb(19, 28, 27))
      }
    toolbar = LinearLayout(this).apply { visibility = View.GONE }
    toolbar.addView(
      Button(this).apply {
        text = "지나 · 설정"
        setOnClickListener { settings() }
      },
      LinearLayout.LayoutParams(0, 48.dp, 1f),
    )
    toolbar.addView(
      Button(this).apply {
        text = "새로고침"
        setOnClickListener { reload() }
      },
      LinearLayout.LayoutParams(0, 48.dp, 1f),
    )
    toolbar.addView(
      Button(this).apply {
        text = "닫기"
        setOnClickListener { hideToolbar() }
      },
      LinearLayout.LayoutParams(0, 48.dp, 1f),
    )
    root.addView(toolbar)
    status =
      TextView(this).apply {
        setTextColor(Color.WHITE)
        setPadding(16.dp, 8.dp, 16.dp, 8.dp)
        visibility = View.GONE
      }
    root.addView(status)
    permissionButton =
      Button(this).apply {
        text = "마이크·카메라 허용"
        setOnClickListener { askMediaPermissions() }
      }
    root.addView(permissionButton)
    host = FrameLayout(this)
    root.addView(host, LinearLayout.LayoutParams(-1, 0, 1f))
    // A small explicit control keeps settings discoverable without a toolbar
    // covering the face. The outer frame owns insets for both content and control.
    corner = Button(this).apply {
      text = "⚙"
      textSize = 18f
      alpha = 0.45f
      contentDescription = "지나 설정과 새로고침 표시"
      setPadding(0, 0, 0, 0)
      minimumWidth = 0
      minimumHeight = 0
      setOnClickListener { showToolbar() }
    }
    val frame = FrameLayout(this).apply {
      setBackgroundColor(Color.rgb(19, 28, 27))
      fitsSystemWindows = true
      addView(root, FrameLayout.LayoutParams(-1, -1))
      addView(corner, FrameLayout.LayoutParams(48.dp, 48.dp, android.view.Gravity.BOTTOM or android.view.Gravity.END))
    }
    setContentView(frame)
    updatePermissionButton()
  }

  private val Int.dp: Int get() = (this * resources.displayMetrics.density).toInt()

  private fun showStatus(message: String) {
    showToolbar()
    status.text = message
    status.visibility = View.VISIBLE
  }

  private fun hasPermission(permission: String): Boolean = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

  private fun updatePermissionButton() {
    permissionButton.visibility = if (hasPermission(Manifest.permission.RECORD_AUDIO) && hasPermission(Manifest.permission.CAMERA)) View.GONE else View.VISIBLE
  }

  private fun askMediaPermissions() {
    if (permissionDialog) return
    if (!isJinaForeground) {
      permissionSetupPending = true
      return
    }
    permissionSetupPending = false
    val missing = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA).filterNot(::hasPermission)
    if (missing.isEmpty()) {
      syncWeb()
      return
    }
    // Native permission prompts are requested separately, before any WebView grant.
    // There is no active capturing page while the OS prompt is on screen.
    releaseWeb()
    permissionDialog = true
    requestPermissions(missing.toTypedArray(), 41)
  }

  @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // Retain the tested native request-code flow.
  override fun onRequestPermissionsResult(
    requestCode: Int,
    permissions: Array<String>,
    grantResults: IntArray,
  ) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    if (requestCode == 41) {
      permissionDialog = false
      updatePermissionButton()
      syncWeb()
      if (permissions.any { !hasPermission(it) && !shouldShowRequestPermissionRationale(it) }) showPermissionSettings()
    }
  }

  @SuppressLint("SetJavaScriptEnabled") // Kiosk requires JS; native media stays origin- and permission-gated.
  // One profile is intentional: the user-approved companion gateway and kiosk
  // belong to the same authority. The separate applicationId already isolates
  // this session from the general OpenClaw app; Canvas is not an untrusted tenant.
  private fun createWeb(): WebView =
    WebView(this).apply {
      settings.javaScriptEnabled = true
      settings.domStorageEnabled = true
      settings.allowFileAccess = false
      settings.allowContentAccess = false
      settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
      settings.mediaPlaybackRequiresUserGesture = false // Trusted kiosk timers must alert after a view is restored.
      webViewClient =
        object : WebViewClient() {
          override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
          ): Boolean = !origin.allows(request.url.toString())

          override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
          ): WebResourceResponse? {
            // Unlike shouldOverrideUrlLoading this also sees main-frame form POSTs.
            if (request.isForMainFrame && (!origin.allows(request.url.toString()) || request.method !in setOf("GET", "HEAD"))) {
              return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
            return null
          }

          override fun onPageStarted(
            view: WebView,
            url: String?,
            favicon: android.graphics.Bitmap?,
          ) {
            if (web !== view) return
            if (!origin.allows(url)) {
              releaseWeb()
              showStatus("허용된 지나 주소가 아닙니다. 새로고침해 주세요.")
            }
          }

          override fun onPageFinished(
            view: WebView,
            url: String?,
          ) {
            if (web !== view || !origin.allows(url)) return
            val requestedRoom = pendingRoom ?: return
            view.evaluateJavascript("localStorage.getItem('jina-kiosk-room')") { stored ->
              if (web === view && stored == org.json.JSONObject.quote(requestedRoom) && pendingRoom == requestedRoom) {
                getPreferences(MODE_PRIVATE).edit { remove("pendingRoom") }
              }
            }
          }

          override fun onPageCommitVisible(
            view: WebView,
            url: String?,
          ) {
            if (web === view && !origin.allows(url)) {
              releaseWeb()
              showStatus("허용된 지나 주소가 아닙니다. 새로고침해 주세요.")
            }
          }

          override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
          ) {
            if (web === view && request.isForMainFrame) showStatus("지나 서버에 연결하지 못했어요. 네트워크와 서버 주소를 확인한 뒤 새로고침해 주세요.")
          }

          override fun onRenderProcessGone(
            view: WebView,
            detail: android.webkit.RenderProcessGoneDetail,
          ): Boolean {
            if (web === view) {
              releaseWeb()
              showStatus("지나 화면이 종료됐어요. 새로고침을 누르면 다시 연결해요.")
            } else {
              (view.parent as? ViewGroup)?.removeView(view)
              view.destroy()
            }
            return true
          }

          override fun onReceivedSslError(
            view: WebView,
            handler: SslErrorHandler,
            error: SslError,
          ) {
            handler.cancel()
            if (web === view) showStatus("서버 인증서를 확인할 수 없어요. 정식 HTTPS 주소가 준비되면 다시 연결해 주세요.")
          }
        }
      // The kiosk's UI contract uses inline cards/forms, not JS modal dialogs.
      // In-app dialogs retain capture; a real Activity handoff ends capture.
      webChromeClient =
        object : WebChromeClient() {
          override fun onPermissionRequest(request: PermissionRequest) {
            runOnUiThread {
              val permissions =
                request.resources.map {
                  when (it) {
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
                    else -> null
                  }
                }
              val trustedRequest =
                web === this@apply &&
                  origin.allows(request.origin.toString()) &&
                  origin.allows(url) &&
                  permissions.isNotEmpty() &&
                  permissions.all { it != null }
              val missingGrant = trustedRequest && permissions.any { it != null && !hasPermission(it) }
              val allowed = trustedRequest && isJinaForeground && !permissionDialog && !missingGrant
              if (allowed) {
                request.grant(request.resources)
              } else {
                request.deny()
                if (web === this@apply && this@JinaActivity.isJinaForeground && missingGrant) showStatus("마이크·카메라 허용 버튼을 누른 뒤 다시 대화를 시작해 주세요.")
              }
            }
          }
        }
    }

  private fun syncWeb() {
    if (!::host.isInitialized) return
    if (!started || !topResumed || isFinishing || permissionDialog) {
      releaseWeb()
      return
    }
    // HTML selects and native dialogs can take window focus while this activity
    // remains top-resumed. Keep its page; only real activity handoff ends capture.
    if (!focused) return
    if (permissionSettingsPending) {
      permissionSettingsPending = false
      showPermissionSettings()
      return
    }
    if (permissionSetupPending) {
      askMediaPermissions()
      return
    }
    if (web != null) return
    if (status.visibility == View.VISIBLE) {
      hideToolbar()
    }
    status.visibility = View.GONE
    val next = createWeb()
    web = next
    host.addView(next, FrameLayout.LayoutParams(-1, -1))
    val override = pendingRoom?.let { "?room=$it" }.orEmpty()
    next.loadUrl("${BuildConfig.JINA_UI_ORIGIN}/$override")
  }

  private fun releaseWeb() {
    val current = web ?: return
    web = null
    // Destroy rather than navigate: beforeunload must not keep capture alive.
    (current.parent as? ViewGroup)?.removeView(current)
    current.destroy()
  }

  private fun reload() {
    hideToolbar()
    releaseWeb()
    syncWeb()
  }

  private fun showPermissionSettings() {
    if (isFinishing || isDestroyed) return
    if (!isJinaForeground) {
      permissionSettingsPending = true
      return
    }
    AlertDialog
      .Builder(this)
      .setTitle("마이크·카메라 권한")
      .setMessage("권한 요청이 차단돼 있어요. 앱 설정의 권한에서 사용할 마이크·카메라를 허용해 주세요.")
      .setPositiveButton("앱 설정") { _, _ ->
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
      }.setNegativeButton("나중에", null)
      .show()
  }

  private fun settings() {
    AlertDialog
      .Builder(this)
      .setTitle("지나 설정")
      .setItems(arrayOf("놓을 곳 선택", "마이크·카메라 권한", "기기 연결 관리", "오픈소스 안내")) { _, n ->
        when (n) {
          0 ->
            AlertDialog
              .Builder(this)
              .setTitle("놓을 곳")
              .setItems(arrayOf("거실", "주방", "현관")) { _, i ->
                getPreferences(MODE_PRIVATE).edit { putString("pendingRoom", arrayOf("living", "kitchen", "entrance")[i]) }
                reload()
              }.show()
          1 -> askMediaPermissions()
          2 -> startActivity(Intent(this, MainActivity::class.java))
          3 ->
            AlertDialog
              .Builder(this)
              .setTitle("오픈소스 안내")
              .setMessage(assets.open("openclaw-license.txt").bufferedReader().use { it.readText() })
              .setPositiveButton("확인", null)
              .show()
        }
      }.show()
  }

  override fun onStart() {
    super.onStart()
    started = true
    val nodeApp = application as? NodeApp
    if (nodeApp?.prefs?.onboardingCompleted?.value == true) {
      lifecycleScope.launch {
        withContext(Dispatchers.Default) { nodeApp.ensureRuntime() }
        if (!started || isFinishing || isDestroyed) return@launch
        NodeForegroundService.start(this@JinaActivity)
      }
    }
    updatePermissionButton()
    syncWeb()
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    focused = hasFocus
    syncWeb()
  }

  override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
    super.onTopResumedActivityChanged(isTopResumedActivity)
    topResumed = isTopResumedActivity
    syncWeb()
  }

  override fun onStop() {
    hideToolbar()
    started = false
    topResumed = false
    focused = false
    releaseWeb()
    super.onStop()
  }

  override fun onDestroy() {
    releaseWeb()
    super.onDestroy()
  }
}
