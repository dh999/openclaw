package ai.openclaw.app

import ai.openclaw.app.voice.JinaAccessibilityService
import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** Explicit opt-in microphone owner while the kiosk Activity is behind another app. */
class JinaWakeService : Service() {
  private val session = JinaWakeState.session
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private val segmenter = JinaWakeSegmenter()
  private val client =
    OkHttpClient
      .Builder()
      .followRedirects(false)
      .followSslRedirects(false)
      .retryOnConnectionFailure(false)
      .callTimeout(5, TimeUnit.SECONDS)
      .build()

  override fun onCreate() {
    super.onCreate()
    if (!enabled(this) || !canRun(this)) {
      disableWake()
      return
    }
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "지나 백그라운드 듣기", NotificationManager.IMPORTANCE_LOW))
    if (!showNotification("지나 화면에서 듣는 중 · 다른 앱에서는 이름을 기다려요")) {
      stopSelf()
      return
    }
    running = true
    scope.launch {
      // A single owner rearms from current state after every worker exit. It does not depend on
      // a collector seeing a transient foreground=true before StateFlow conflates back to false.
      while (isActive) {
        if (!wakeEligible()) break
        if (JinaWakeState.foreground.value) {
          if (!showNotification("지나 화면에서 듣는 중 · 백그라운드 수집 일시정지")) break
          JinaWakeState.foreground.first { !it }
          continue
        }
        val waiting = JinaWakeState.pending.peek(SystemClock.elapsedRealtime()) != null
        if (!showNotification(if (waiting) "이름을 들었어요 · 눌러서 지나로 돌아오기" else backgroundText())) break
        try {
          awaitPendingHandoff()
          if (JinaWakeState.foreground.value) continue
          if (!showNotification(backgroundText())) break
          capture()
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: WakeRoleChanged) {
          if (!JinaWakeState.roleRefreshRequired) continue
          if (!showNotification(backgroundText())) break
          JinaWakeState.foreground.first { it }
        } catch (_: WakeServerUpdateRequired) {
          if (!showNotification("집 서버의 깨우기 기능 업데이트가 필요해요 · 업데이트 뒤 지나를 다시 열어 주세요")) break
          JinaWakeState.foreground.first { it }
        } catch (_: UnsupportedOperationException) {
          showNotification("이 폰은 호출어용 마이크 형식을 지원하지 않아요 · 눌러서 지나 열기")
          JinaWakeState.foreground.first { it }
        } catch (_: Exception) {
          if (!showNotification("마이크를 사용할 수 없어 듣기를 멈췄어요 · 눌러서 확인")) break
          JinaWakeState.foreground.first { it }
        }
      }
    }
  }

  override fun onStartCommand(
    intent: Intent?,
    flags: Int,
    startId: Int,
  ): Int {
    if (intent?.action == STOP) {
      setEnabled(this, false)
      JinaWakeState.invalidate()
      scope.cancel()
      stopSelf()
    }
    // A process restart must wait for a visible Activity to restore authentication.
    return START_NOT_STICKY
  }

  @SuppressLint("MissingPermission") // Opt-in and runtime permission are checked before creating capture.
  private suspend fun capture() =
    withContext(Dispatchers.IO) {
      val audio = getSystemService(AudioManager::class.java)
      while (isActive && !JinaWakeState.foreground.value) {
        if (JinaWakeState.pending.peek(SystemClock.elapsedRealtime()) != null) return@withContext
        if (!enabled(this@JinaWakeService) || !canRun(this@JinaWakeService)) {
          disableWake()
          return@withContext
        }
        if (JinaWakeState.roleRefreshRequired) throw WakeRoleChanged()
        if (locked() || audio.mode != AudioManager.MODE_NORMAL || nodeCapturing() || anotherRecorderActive() || JinaWakeState.key.isNullOrBlank()) {
          delay(500)
          continue
        }
        val minimum = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum == AudioRecord.ERROR_BAD_VALUE) throw UnsupportedOperationException("Microphone format unavailable")
        if (minimum <= 0) {
          delay(500)
          continue
        }
        val captureAuth = JinaWakeState.authentication()
        if (captureAuth == null) {
          delay(500)
          continue
        }
        if (!JinaWakeState.reserveCapture()) continue
        var reserved: AudioRecord? = null
        var heard: JinaWakeReply.Heard? = null
        var ownSession: Int? = null
        try {
          val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, 6400))
          reserved = recorder
          ownSession = recorder.audioSessionId
          ensureActive()
          if (JinaWakeState.foreground.value) continue
          if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            continue
          }
          if (anotherRecorderActive()) continue
          ensureActive()
          if (!wakeEligible() || session != JinaWakeState.session) return@withContext
          if (JinaWakeState.foreground.value || locked() || audio.mode != AudioManager.MODE_NORMAL || nodeCapturing() || JinaWakeState.key.isNullOrBlank()) {
            continue
          }
          recorder.startRecording()
          if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) continue
          // Recording configuration publication can lag startRecording; do not read speech until
          // ownership is observable, and do not confuse a missing own config with an idle device.
          val ownershipDeadline = SystemClock.elapsedRealtime() + 1000
          while (recorder.activeRecordingConfiguration == null && SystemClock.elapsedRealtime() < ownershipDeadline) {
            ensureActive()
            if (!wakeEligible() || JinaWakeState.foreground.value || locked() || nodeCapturing() || audio.mode != AudioManager.MODE_NORMAL) break
            delay(20)
          }
          if (competingRecorder(recorder)) continue
          coroutineScope {
            val frame = ShortArray(640)
            var filled = 0
            var upload: Deferred<JinaWakeReply>? = null
            var nextPolicyCheck = 0L
            try {
              while (isActive && !JinaWakeState.foreground.value) {
                val policyNow = SystemClock.elapsedRealtime()
                if (policyNow >= nextPolicyCheck) {
                  if (!enabled(this@JinaWakeService) || !canRun(this@JinaWakeService)) {
                    disableWake()
                    throw CancellationException("Wake disabled")
                  }
                  if (locked() || audio.mode != AudioManager.MODE_NORMAL || nodeCapturing() || competingRecorder(recorder) || JinaWakeState.authentication() != captureAuth) break
                  nextPolicyCheck = policyNow + 500
                }
                if (upload?.isCompleted == true) {
                  when (val reply = upload.await()) {
                    is JinaWakeReply.Heard -> {
                      if (competingRecorder(recorder) || nodeCapturing() || audio.mode != AudioManager.MODE_NORMAL || JinaWakeState.authentication() != captureAuth) break
                      heard = reply
                      break
                    }
                    JinaWakeReply.Unauthorized -> {
                      withContext(Dispatchers.Main) {
                        if (JinaWakeState.key == null) showNotification("단말 연결을 다시 확인해 주세요 · 음성 전송 중지")
                      }
                      break
                    }
                    JinaWakeReply.RoleChanged -> throw WakeRoleChanged()
                    JinaWakeReply.ServerMissing -> throw WakeServerUpdateRequired()
                    JinaWakeReply.CaptureInterrupted -> break
                    JinaWakeReply.NotHeard -> upload = null
                  }
                }
                // Non-blocking reads make cancellation independent of hardware producing a frame.
                val count = recorder.read(frame, filled, frame.size - filled, AudioRecord.READ_NON_BLOCKING)
                if (count == AudioRecord.ERROR_DEAD_OBJECT) break
                check(count >= 0) { "Microphone read failed" }
                if (count == 0) {
                  delay(10)
                  continue
                }
                filled += count
                if (filled < frame.size) continue
                filled = 0
                ensureActive()
                // Fresh system-service policy checks happen every 500ms and at upload/reply/launch
                // boundaries; silent 40ms frames perform only local VAD work.
                val pcm = segmenter.accept(frame) ?: continue
                if (upload != null) continue
                if (JinaWakeState.authentication() != captureAuth) break
                ensureActive()
                if (JinaWakeState.foreground.value || locked()) break
                // Keep draining the mic while one classification runs; never queue audio uploads.
                upload = async { classify(captureAuth, pcm, recorder) }
              }
            } finally {
              upload?.cancel()
            }
          }
        } finally {
          runCatching { reserved?.stop() }
          reserved?.release()
          segmenter.resetAfterGap()
          JinaWakeState.capturing.value = false
          // Every recovery path, including continue, backs off after releasing the reservation.
          if (heard == null) delay(250)
        }
        val phrase = heard
        if (phrase != null && isActive) {
          withContext(Dispatchers.Main) {
            // Stop and publication are serialized on main; old sessions cannot restore a cleared phrase.
            if (!wakeEligible()) return@withContext
            if (session == JinaWakeState.session &&
              JinaWakeState.authentication() == captureAuth &&
              !JinaWakeState.foreground.value &&
              !locked() &&
              audio.mode == AudioManager.MODE_NORMAL &&
              !nodeCapturing() &&
              !jinaOtherRecorder(ownSession, audio.activeRecordingConfigurations.map { it.clientAudioSessionId })
            ) {
              JinaWakeState.pending.offer(phrase.text, SystemClock.elapsedRealtime(), phrase.handoffId)
              if (!showNotification("이름을 들었어요 · 눌러서 지나로 돌아오기")) return@withContext
              val service = JinaAccessibilityService.current()
              if (service != null) {
                runCatching {
                  service.startActivity(Intent(service, JinaActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }
              }
            }
          }
          awaitPendingHandoff()
          return@withContext
        }
      }
    }

  private suspend fun awaitPendingHandoff() {
    while (!JinaWakeState.foreground.value && JinaWakeState.pending.peek(SystemClock.elapsedRealtime()) != null) {
      if (!canRun(this) || !enabled(this)) {
        disableWake()
        throw CancellationException("Wake disabled")
      }
      delay(250)
    }
  }

  private fun nodeCapturing(): Boolean {
    val app = application as? NodeApp ?: return false
    // Management ownership exists before onboarding/runtime and excludes a visible split-screen kiosk.
    return app.managementUiVisible || app.peekRuntime()?.let { it.hasExternalAudioCapture || it.hasCameraCapture } == true
  }

  private fun anotherRecorderActive(): Boolean = runCatching { getSystemService(AudioManager::class.java).activeRecordingConfigurations.isNotEmpty() }.getOrDefault(true)

  private fun competingRecorder(recorder: AudioRecord): Boolean =
    runCatching {
      recorder.activeRecordingConfiguration?.isClientSilenced != false || getSystemService(AudioManager::class.java).activeRecordingConfigurations.size > 1
    }.getOrDefault(true)

  private fun wakeEligible(): Boolean {
    if (enabled(this) && canRun(this)) return true
    disableWake()
    return false
  }

  private fun disableWake() {
    setEnabled(this, false)
    JinaWakeState.invalidate()
    stopSelf()
  }

  private fun backgroundText(): String = jinaWakeBackgroundText(JinaWakeState.authentication() != null, JinaWakeState.roleRefreshRequired)

  private fun locked(): Boolean {
    val keyguard = getSystemService(KeyguardManager::class.java)
    return !getSystemService(android.os.PowerManager::class.java).isInteractive || keyguard.isKeyguardLocked || keyguard.isDeviceLocked
  }

  private suspend fun classify(
    auth: JinaWakeAuth,
    pcm: ByteArray,
    recorder: AudioRecord,
  ): JinaWakeReply =
    suspendCancellableCoroutine { continuation ->
      val key = auth.key
      val call = client.newCall(jinaWakeRequest(auth, pcm))
      continuation.invokeOnCancellation { call.cancel() }
      if (continuation.isActive && !wakeEligible()) {
        continuation.resume(JinaWakeReply.CaptureInterrupted)
        return@suspendCancellableCoroutine
      }
      if (!continuation.isActive || JinaWakeState.foreground.value || locked() || nodeCapturing() || competingRecorder(recorder) || getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL || auth != JinaWakeState.authentication() || session != JinaWakeState.session) {
        if (continuation.isActive) continuation.resume(JinaWakeReply.CaptureInterrupted)
        return@suspendCancellableCoroutine
      }
      if (!JinaWakeState.uploads.acquire(SystemClock.elapsedRealtime())) {
        if (continuation.isActive) continuation.resume(JinaWakeReply.NotHeard)
        return@suspendCancellableCoroutine
      }
      call.enqueue(
        object : Callback {
          override fun onFailure(
            call: okhttp3.Call,
            e: IOException,
          ) {
            if (continuation.isActive) continuation.resume(JinaWakeReply.NotHeard)
          }

          override fun onResponse(
            call: okhttp3.Call,
            response: Response,
          ) {
            var result = jinaWakeHttpReply(response)
            if (result === JinaWakeReply.RoleChanged) {
              if (JinaWakeState.rejectRole(auth)) {
                scope.launch {
                  if (JinaWakeState.roleRefreshRequired && !JinaWakeState.foreground.value && enabled(this@JinaWakeService)) showNotification(backgroundText())
                }
              } else {
                result = JinaWakeReply.CaptureInterrupted
              }
            }
            if (result === JinaWakeReply.Unauthorized && JinaWakeState.rejectKey(key)) {
              // The capture coroutine may already be exiting; revoke only the matching key.
              scope.launch {
                if (!JinaWakeState.foreground.value && JinaWakeState.key == null && enabled(this@JinaWakeService)) showNotification(backgroundText())
              }
            }
            if (continuation.isActive) continuation.resume(result)
          }
        },
      )
    }

  private fun showNotification(text: String): Boolean {
    val open = PendingIntent.getActivity(this, 81, Intent(this, JinaActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val stop = PendingIntent.getService(this, 82, Intent(this, JinaWakeService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val notification =
      NotificationCompat
        .Builder(this, CHANNEL)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle("지나 · 백그라운드 듣기 켜짐")
        .setContentText(text)
        .setContentIntent(open)
        .setDeleteIntent(stop)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .addAction(0, "듣기 끄기", stop)
        .build()
    return runCatching { ServiceCompat.startForeground(this, 81, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) }
      .onFailure {
        JinaWakeState.invalidate()
        stopSelf()
      }.isSuccess
  }

  override fun onDestroy() {
    running = false
    scope.cancel()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?) = null

  companion object {
    @Volatile var running = false
      private set

    private const val CHANNEL = "jina-background-wake"
    private const val STOP = "ai.openclaw.app.jina.STOP_WAKE"

    fun enabled(context: Context): Boolean = context.getSharedPreferences("jina-wake", MODE_PRIVATE).getBoolean("enabled", false)

    fun setEnabled(
      context: Context,
      enabled: Boolean,
    ) {
      context.getSharedPreferences("jina-wake", MODE_PRIVATE).edit { putBoolean("enabled", enabled) }
    }

    fun canRun(context: Context): Boolean {
      val manager = context.getSystemService(NotificationManager::class.java)
      return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
        manager.areNotificationsEnabled() &&
        !manager.areNotificationsPaused() &&
        manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun start(context: Context) {
      // Called only from the visible kiosk. Normal start permits a safe abort if permission changes
      // before onCreate; the service promotes itself immediately once eligibility is confirmed.
      runCatching { context.startService(Intent(context, JinaWakeService::class.java)) }
    }

    fun pause(context: Context) {
      JinaWakeState.pauseCapture()
      context.stopService(Intent(context, JinaWakeService::class.java))
    }

    fun stop(context: Context) {
      JinaWakeState.invalidate()
      context.stopService(Intent(context, JinaWakeService::class.java))
    }
  }
}

internal fun jinaWakeBackgroundText(
  ready: Boolean,
  roleChanged: Boolean,
): String =
  when {
    roleChanged -> "집의 대화 모드가 바뀌어 듣기를 멈췄어요 · 지나를 열어 다시 연결하세요"
    !ready -> "단말 연결을 다시 확인해 주세요 · 눌러서 지나 열기"
    else -> "다른 앱에서도 ‘지나야’를 기다려요 · 끄기로 중지"
  }

internal fun jinaWakeRequest(
  auth: JinaWakeAuth,
  pcm: ByteArray,
): Request =
  Request
    .Builder()
    .url("${BuildConfig.JINA_UI_ORIGIN}/wake/private-v1")
    .header("Authorization", "Bearer ${auth.key}")
    .header("X-Jina-Role", auth.roleGeneration)
    .post(jinaWakeBody(pcm))
    .build()

private class WakeServerUpdateRequired : Exception()

private class WakeRoleChanged : Exception()

internal sealed interface JinaWakeReply {
  data class Heard(
    val text: String,
    val handoffId: String,
  ) : JinaWakeReply

  data object CaptureInterrupted : JinaWakeReply

  data object NotHeard : JinaWakeReply

  data object Unauthorized : JinaWakeReply

  data object ServerMissing : JinaWakeReply

  data object RoleChanged : JinaWakeReply
}

internal fun jinaWakeHttpReply(
  code: Int,
  body: String?,
): JinaWakeReply =
  when {
    code == 401 || code == 403 -> JinaWakeReply.Unauthorized
    code == 404 -> JinaWakeReply.ServerMissing
    code == 409 -> JinaWakeReply.RoleChanged
    code !in 200..299 -> JinaWakeReply.NotHeard
    else ->
      runCatching {
        val json = JSONObject(body.orEmpty())
        val heard = (json.opt("heard") as? String)?.trim()?.takeIf { it.isNotEmpty() && it != "null" }?.take(80)
        val handoff = (json.opt("handoff") as? String)?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{12}")) }
        when {
          heard == null -> JinaWakeReply.NotHeard
          handoff == null -> JinaWakeReply.ServerMissing
          else -> JinaWakeReply.Heard(heard, handoff)
        }
      }.getOrDefault(JinaWakeReply.NotHeard)
  }

/** A truncated body is still a completed classification; OkHttp will not invoke onFailure again. */
internal fun jinaWakeHttpReply(response: Response): JinaWakeReply =
  runCatching {
    response.use { jinaWakeHttpReply(it.code, if (it.isSuccessful) it.body.string() else null) }
  }.getOrDefault(JinaWakeReply.NotHeard)
