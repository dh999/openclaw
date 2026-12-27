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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import kotlin.coroutines.resume

/** Jina's face is the entry point; node management lives under settings. */
class JinaActivity :
  ComponentActivity(),
  NodeUiOwner {
  private lateinit var nodeRequester: PermissionRequester
  override val nodePermissionRequester: PermissionRequester get() = nodeRequester
  private var web: WebView? = null
  private var wakeDelivery: Job? = null
  private var wakeMicRelease: Job? = null
  private var wakeAudioRelease: Job? = null
  private val deferredWakeAudio = mutableMapOf<PermissionRequest, WebView>()
  private var wakeAttempt: String? = null

  @Volatile private var wakeGateForeground = false
  private var wakeAuthMonitor: Job? = null
  private val wakeAuthReads = mutableSetOf<Job>()
  private val wakeAuthMutex = Mutex()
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
    corner =
      Button(this).apply {
        text = "⚙"
        textSize = 18f
        alpha = 0.45f
        contentDescription = "지나 설정과 새로고침 표시"
        setPadding(0, 0, 0, 0)
        minimumWidth = 0
        minimumHeight = 0
        setOnClickListener { showToolbar() }
      }
    val frame =
      FrameLayout(this).apply {
        setBackgroundColor(Color.rgb(19, 28, 27))
        fitsSystemWindows = true
        addView(root, FrameLayout.LayoutParams(-1, -1))
        addView(corner, FrameLayout.LayoutParams(48.dp, 48.dp, android.view.Gravity.BOTTOM or android.view.Gravity.END))
      }
    setContentView(frame)
    lifecycleScope.launch {
      JinaWakeState.capturing.collect { capturing -> if (!capturing) syncWeb() }
    }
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
      // Boolean invocation gate only: cannot enable capture, execute actions, or reveal secrets.
      // Unpredictable per-phrase IDs bind queued scripts to the live native handoff and monotonic TTL.
      addJavascriptInterface(
        object {
          @android.webkit.JavascriptInterface
          fun isAllowed(id: String): Boolean {
            if (!JinaWakeService.enabled(this@JinaActivity) || !JinaWakeService.canRun(this@JinaActivity)) {
              JinaWakeService.setEnabled(this@JinaActivity, false)
              JinaWakeService.stop(this@JinaActivity)
              return false
            }
            val audio = getSystemService(android.media.AudioManager::class.java)
            val nodeCapturing = (application as? NodeApp)?.peekRuntime()?.let { it.hasExternalAudioCapture || it.hasCameraCapture } == true
            return wakeGateForeground &&
              getSystemService(android.os.PowerManager::class.java).isInteractive &&
              audio.mode == android.media.AudioManager.MODE_NORMAL &&
              !nodeCapturing &&
              JinaWakeState.pending.canInvoke(id, android.os.SystemClock.elapsedRealtime())
          }

          @android.webkit.JavascriptInterface
          fun maySubmit(id: String): Boolean =
            wakeGateForeground &&
              JinaWakeService.enabled(this@JinaActivity) &&
              JinaWakeService.canRun(this@JinaActivity) &&
              getSystemService(android.media.AudioManager::class.java).mode == android.media.AudioManager.MODE_NORMAL &&
              getSystemService(android.os.PowerManager::class.java).isInteractive &&
              (application as? NodeApp)?.peekRuntime()?.let { !it.hasExternalAudioCapture && !it.hasCameraCapture } != false &&
              JinaWakeState.pending.maySubmit(id, android.os.SystemClock.elapsedRealtime())
        },
        "JinaWakeGate",
      )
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
            watchWakeAuthentication(view)
            showWakeUncertainty()
            deliverWake(view)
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
          override fun onPermissionRequestCanceled(request: PermissionRequest) {
            runOnUiThread { deferredWakeAudio.remove(request) }
          }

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
                if (request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) && JinaWakeState.pending.peek(android.os.SystemClock.elapsedRealtime()) != null) {
                  deferWakeAudio(this@apply, request)
                } else {
                  request.grant(request.resources)
                }
              } else {
                request.deny()
                if (web === this@apply && this@JinaActivity.isJinaForeground && missingGrant) showStatus("마이크·카메라 허용 버튼을 누른 뒤 다시 대화를 시작해 주세요.")
              }
            }
          }
        }
    }

  private fun deferWakeAudio(
    view: WebView,
    request: PermissionRequest,
  ) {
    deferredWakeAudio[request] = view
    if (wakeAudioRelease?.isActive == true) return
    wakeAudioRelease =
      lifecycleScope.launch {
        while (deferredWakeAudio.isNotEmpty() && started && !isFinishing) {
          val runtime = (application as? NodeApp)?.peekRuntime()
          val audioFree =
            getSystemService(android.media.AudioManager::class.java).mode == android.media.AudioManager.MODE_NORMAL &&
              runtime?.hasExternalAudioCapture != true &&
              runtime?.hasCameraCapture != true
          val grantBatch =
            isJinaForeground &&
              !permissionDialog &&
              getSystemService(android.os.PowerManager::class.java).isInteractive &&
              audioFree &&
              JinaWakeState.pending.peek(android.os.SystemClock.elapsedRealtime()) == null
          for ((pending, owner) in deferredWakeAudio.toMap()) {
            val trusted = web === owner && origin.allows(owner.url) && origin.allows(pending.origin.toString())
            val permitted =
              pending.resources.all {
                when (it) {
                  PermissionRequest.RESOURCE_AUDIO_CAPTURE -> hasPermission(Manifest.permission.RECORD_AUDIO)
                  PermissionRequest.RESOURCE_VIDEO_CAPTURE -> hasPermission(Manifest.permission.CAMERA)
                  else -> false
                }
              }
            if (!trusted || !permitted) {
              deferredWakeAudio.remove(pending)
              pending.deny()
            } else if (grantBatch) {
              deferredWakeAudio.remove(pending)
              pending.grant(pending.resources)
            }
          }
          if (deferredWakeAudio.isNotEmpty()) delay(100)
        }
      }
  }

  private fun syncWeb() {
    wakeGateForeground = isJinaForeground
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
    if (JinaWakeState.capturing.value) {
      if (wakeMicRelease?.isActive != true) {
        wakeMicRelease =
          lifecycleScope.launch {
            JinaWakeState.capturing.first { !it }
            syncWeb()
          }
      }
      return
    }
    if (status.visibility == View.VISIBLE) {
      hideToolbar()
    }
    status.visibility = View.GONE
    // A replacement renderer must authenticate independently of the page it replaces.
    JinaWakeState.key = null
    val next = createWeb()
    web = next
    host.addView(next, FrameLayout.LayoutParams(-1, -1))
    val override = pendingRoom?.let { "?room=$it" }.orEmpty()
    next.loadUrl("${BuildConfig.JINA_UI_ORIGIN}/$override")
  }

  private fun releaseWeb() {
    wakeGateForeground = false
    wakeAudioRelease?.cancel()
    wakeAudioRelease = null
    deferredWakeAudio.keys.toList().forEach { it.deny() }
    deferredWakeAudio.clear()
    wakeMicRelease?.cancel()
    wakeMicRelease = null
    wakeDelivery?.cancel()
    wakeDelivery = null
    wakeAuthMonitor?.cancel()
    wakeAuthMonitor = null
    wakeAuthReads.toList().forEach { it.cancel() }
    wakeAuthReads.clear()
    // Abandon only this renderer's attempt; another Activity may already own a newer one.
    wakeAttempt?.let { if (JinaWakeState.pending.releaseAttempt(it)) JinaWakeState.uncertainDelivery = true }
    wakeAttempt = null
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

  private fun prepareBackgroundWake(
    view: WebView,
    ready: () -> Unit = {},
  ): Job =
    lifecycleScope
      .launch {
        wakeAuthMutex.withLock {
          if (web !== view || !origin.allows(view.url) || !started || !topResumed) return@withLock
          // One outstanding trusted renderer evaluation; no queue grows while the page is stalled.
          suspendCancellableCoroutine<Unit> { continuation ->
            val script = "typeof window.__jinaNativeSession === 'function' ? window.__jinaNativeSession() : null"
            view.evaluateJavascript(script) { encoded ->
              if (!continuation.isActive) return@evaluateJavascript
              if (web === view && origin.allows(view.url) && started && topResumed) {
                val session = runCatching { org.json.JSONObject(encoded) }.getOrNull()
                val key = jinaSessionKey(session)
                JinaWakeState.authenticate(key, jinaSessionRole(session))
                if (JinaWakeService.enabled(this@JinaActivity)) {
                  if (!JinaWakeService.canRun(this@JinaActivity)) {
                    JinaWakeService.setEnabled(this@JinaActivity, false)
                    JinaWakeService.stop(this@JinaActivity)
                    showStatus("백그라운드 듣기에 필요한 마이크·알림을 확인해 주세요.")
                  } else if (key != null && !JinaWakeService.running) {
                    JinaWakeService.start(this@JinaActivity)
                  }
                  // Connecting sessions clear the key and pause capture, keeping the return notification.
                }
                ready()
              }
              continuation.resume(Unit)
            }
          }
        }
      }.also { read ->
        wakeAuthReads.add(read)
        read.invokeOnCompletion { wakeAuthReads.remove(read) }
      }

  private fun watchWakeAuthentication(view: WebView) {
    wakeAuthMonitor?.cancel()
    wakeAuthMonitor = null
    if (!JinaWakeService.enabled(this)) return
    wakeAuthMonitor =
      lifecycleScope.launch {
        while (JinaWakeService.enabled(this@JinaActivity) && web === view && started && topResumed && !isFinishing && origin.allows(view.url)) {
          if (JinaWakeService.enabled(this@JinaActivity)) prepareBackgroundWake(view).join()
          delay(1000)
        }
      }
  }

  private fun deliverWake(view: WebView) {
    // Focus and page-finished can both request delivery for the same live renderer.
    if (wakeDelivery?.isActive == true) return
    wakeDelivery?.cancel()
    wakeDelivery =
      lifecycleScope.launch {
        var ownedAttempt: String? = null
        try {
          while (web === view && isJinaForeground && origin.allows(view.url)) {
            if (!JinaWakeService.enabled(this@JinaActivity) || !JinaWakeService.canRun(this@JinaActivity)) {
              JinaWakeService.setEnabled(this@JinaActivity, false)
              JinaWakeService.stop(this@JinaActivity)
              break
            }
            val phrase = JinaWakeState.pending.peek(android.os.SystemClock.elapsedRealtime()) ?: break
            if (!JinaWakeState.pending.begin(phrase, android.os.SystemClock.elapsedRealtime())) {
              delay(500)
              continue
            }
            val attemptId = JinaWakeState.pending.token(phrase) ?: break
            wakeAttempt = attemptId
            ownedAttempt = attemptId
            val deadline = JinaWakeState.pending.deadline(attemptId) ?: break

            // Dispatch is not acknowledgment: wake() still awaits microphone setup before ws.send.
            suspend fun evaluate(script: String): String =
              kotlinx.coroutines.withTimeoutOrNull(maxOf(1L, deadline - android.os.SystemClock.elapsedRealtime())) {
                suspendCancellableCoroutine { continuation ->
                  view.evaluateJavascript(script) { result ->
                    if (continuation.isActive) continuation.resume(result)
                  }
                }
              } ?: "null"
            val dispatched = evaluate(jinaWakeScript(phrase.text, attemptId))
            var receipt = dispatched
            if (dispatched == "true") {
              receipt = "null"
              while (web === view && started && topResumed && android.os.SystemClock.elapsedRealtime() < deadline) {
                receipt = evaluate("window.__jinaWakeReceipt(${org.json.JSONObject.quote(attemptId)})")
                if (receipt == "true" || receipt == "false") break
                delay(100)
              }
            }
            when {
              receipt == "true" -> JinaWakeState.pending.finishAttempt(attemptId, true)
              dispatched == "false" -> JinaWakeState.pending.finishAttempt(attemptId, false)
              receipt == "false" -> {
                // A false receipt guarantees no ws.send; reconnect can safely retry the same goal.
                JinaWakeState.pending.finishAttempt(attemptId, false)
              }
              else -> {
                if (JinaWakeState.pending.releaseAttempt(attemptId)) {
                  JinaWakeState.uncertainDelivery = true
                  if (web === view && isJinaForeground) {
                    showStatus("방금 부른 말이 처리됐는지 확인하지 못했어요. 결과를 확인하고 다시 말씀해 주세요.")
                    JinaWakeState.uncertainDelivery = false
                  }
                }
              }
            }
            if (wakeAttempt == attemptId) wakeAttempt = null
            ownedAttempt = null
            if (receipt != "true") delay(500)
          }
        } finally {
          ownedAttempt?.let { id ->
            if (JinaWakeState.pending.releaseAttempt(id)) JinaWakeState.uncertainDelivery = true
            if (wakeAttempt == id) wakeAttempt = null
          }
        }
      }
  }

  private fun configureBackgroundWake() {
    if (JinaWakeService.enabled(this)) {
      JinaWakeService.setEnabled(this, false)
      wakeAuthMonitor?.cancel()
      wakeAuthMonitor = null
      JinaWakeService.stop(this)
      JinaWakeState.pending.clear()
      showStatus("백그라운드 듣기를 껐어요.")
      return
    }
    if (!JinaWakeService.canRun(this)) {
      showStatus("백그라운드 듣기에는 마이크 권한과 지나 알림이 필요해요. 폰 설정에서 확인해 주세요.")
      return
    }
    val current = web ?: return
    prepareBackgroundWake(current) {
      if (JinaWakeState.key == null) {
        showStatus("지나 화면을 먼저 연결해 주세요.")
        return@prepareBackgroundWake
      }
      AlertDialog
        .Builder(this)
        .setTitle("다른 앱에서도 ‘지나야’ 듣기")
        .setMessage("앱이 뒤에 있어도 마이크를 사용해요. 짧은 말소리는 지나를 부르지 않은 대화도 최대 3초씩 집 서버로 보내 호출어인지 확인해요. 이 앱은 녹음 파일이나 받아쓴 말을 보관하지 않아요. 알림의 ‘듣기 끄기’로 중지할 수 있어요. 화면이 켜져 있고 잠금이 풀렸을 때만 동작해요. 지나 접근성이 연결돼 있어야 자동으로 앞으로 나와요. 연결이 없으면 알림을 눌러 돌아와 주세요.")
        .setPositiveButton("켜기") { _, _ ->
          val confirmedView = web?.takeIf { started && topResumed && origin.allows(it.url) }
          if (confirmedView == null) {
            showStatus("지나 화면을 다시 연결한 뒤 듣기를 켜 주세요.")
            return@setPositiveButton
          }
          prepareBackgroundWake(confirmedView) {
            if (JinaWakeService.canRun(this) && JinaWakeState.key != null) {
              JinaWakeService.setEnabled(this, true)
              JinaWakeService.start(this)
              watchWakeAuthentication(confirmedView)
            } else {
              showStatus("지나 연결과 마이크·알림 권한을 다시 확인해 주세요. 듣기는 켜지지 않았어요.")
            }
          }
        }.setNegativeButton("나중에", null)
        .show()
    }
  }

  private fun settings() {
    // These room IDs route the conversation; choosing a place does not establish its owner's identity.
    val placements =
      arrayOf(
        "dad" to "아빠 폰",
        "mom" to "엄마 폰",
        "jiyu" to "지유 폰",
        "jia" to "지아 폰",
        "kitchen" to "주방",
        "living" to "거실",
        "master" to "안방",
        "jiyu-room" to "지유방",
        "jia-room" to "지아방",
        "entrance" to "현관",
      )
    AlertDialog
      .Builder(this)
      .setTitle("지나 설정")
      .setItems(arrayOf("놓을 곳 선택", "마이크·카메라 권한", "기기 연결 관리", "오픈소스 안내", "다른 앱에서도 이름 듣기 (${if (JinaWakeService.enabled(this)) "켜짐" else "꺼짐"})")) { _, n ->
        when (n) {
          4 -> configureBackgroundWake()
          0 ->
            AlertDialog
              .Builder(this)
              .setTitle("놓을 곳")
              .setItems(placements.map { it.second }.toTypedArray()) { _, i ->
                getPreferences(MODE_PRIVATE).edit { putString("pendingRoom", placements[i].first) }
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

  private fun showWakeUncertainty() {
    if (!isJinaForeground || !JinaWakeState.uncertainDelivery) return
    JinaWakeState.uncertainDelivery = false
    android.widget.Toast
      .makeText(this, "앞선 용건이 전달됐는지 확인하지 못했어요. 결과를 확인해 주세요.", android.widget.Toast.LENGTH_LONG)
      .show()
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    focused = hasFocus
    syncWeb()
    if (hasFocus) {
      showWakeUncertainty()
      web?.let {
        if (wakeDelivery?.isActive != true) deliverWake(it)
        if (wakeAuthMonitor?.isActive != true) watchWakeAuthentication(it)
      }
    }
  }

  override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
    super.onTopResumedActivityChanged(isTopResumedActivity)
    topResumed = isTopResumedActivity
    if (!isTopResumedActivity) releaseWeb()
    JinaWakeState.foreground(this, isTopResumedActivity)
    syncWeb()
  }

  override fun onStop() {
    hideToolbar()
    started = false
    topResumed = false
    focused = false
    releaseWeb()
    JinaWakeState.foreground(this, false)
    super.onStop()
  }

  override fun onDestroy() {
    releaseWeb()
    JinaWakeState.foreground(this, false)
    super.onDestroy()
  }
}
