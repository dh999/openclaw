package ai.openclaw.app

import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONObject
import kotlin.math.sqrt

internal data class JinaWakeAuth(
  val key: String,
  val roleGeneration: String,
)

/** Process-only handoff: credentials and heard speech never become URLs or files. */
internal object JinaWakeState {
  val foreground = MutableStateFlow(true)
  private val owners = mutableSetOf<Any>()

  @Synchronized fun foreground(
    owner: Any,
    active: Boolean,
  ) {
    if (active) owners.add(owner) else owners.remove(owner)
    foreground.value = owners.isNotEmpty()
  }

  val capturing = MutableStateFlow(false)

  @Volatile var session: Long = 0
    private set

  @Volatile var uncertainDelivery = false

  @Synchronized fun reserveCapture(): Boolean {
    if (foreground.value || capturing.value) return false
    capturing.value = true
    return true
  }

  @Synchronized fun pauseCapture() {
    session++
  }

  @Synchronized fun invalidate() {
    pauseCapture()
    pending.clear()
    roleRefresh = false
    // Toggling the microphone must not renew the process-wide upload budget.
  }

  private var credential: String? = null
  private var roleGeneration: String? = null
  private var roleRefresh = false
  val roleRefreshRequired: Boolean
    @Synchronized get() = roleRefresh

  @Synchronized fun authenticate(
    key: String?,
    role: String?,
  ) {
    val valid = key?.takeIf { it.isNotBlank() && it.length <= 512 } != null && role?.matches(Regex("[A-Za-z0-9_-]{16}")) == true
    credential = if (valid) key else null
    roleGeneration = if (valid) role else null
    if (valid) roleRefresh = false
  }

  @Synchronized fun authentication(): JinaWakeAuth? {
    val key = credential ?: return null
    val role = roleGeneration ?: return null
    return JinaWakeAuth(key, role)
  }

  @Synchronized fun rejectRole(rejected: JinaWakeAuth): Boolean {
    if (authentication() != rejected) return false
    credential = null
    roleGeneration = null
    roleRefresh = true
    return true
  }

  var key: String?
    @Synchronized get() = credential

    @Synchronized set(value) {
      if (value == null || value != credential) roleGeneration = null
      credential = value
    }

  @Synchronized fun rejectKey(rejected: String): Boolean {
    if (key != rejected) return false
    key = null
    roleRefresh = false
    return true
  }

  val pending = JinaWakeHandoff()
  val uploads = JinaWakeUploadLimiter()
}

internal class JinaWakeHandoff {
  data class Phrase(
    val text: String,
    val receivedAt: Long,
    val handoffId: String? = null,
    val id: String =
      java.util.UUID
        .randomUUID()
        .toString(),
  )

  private var phrase: Phrase? = null
  private var inFlight: Phrase? = null
  private var attemptToken: String? = null
  private var granted = false
  private var submissionDeadline = 0L

  @Synchronized fun offer(
    text: String,
    now: Long,
    handoffId: String? = null,
  ) {
    val trimmed = text.trim().take(80)
    if (trimmed.isNotEmpty()) {
      phrase = Phrase(trimmed, now, handoffId)
      inFlight = null
      attemptToken = null
      granted = false
    }
  }

  @Synchronized fun peek(now: Long): Phrase? {
    if (phrase?.let { now - it.receivedAt >= 30_000 } == true) {
      // Expiry prevents a new grant, but must not erase the outcome of an existing grant.
      phrase = null
      if (!granted) {
        inFlight = null
        attemptToken = null
      }
    }
    return phrase
  }

  @Synchronized fun begin(
    received: Phrase,
    now: Long,
  ): Boolean {
    if (peek(now) !== received || inFlight != null) return false
    inFlight = received
    val nonce =
      java.util.UUID
        .randomUUID()
        .toString()
    attemptToken = received.handoffId?.let { "t.$it.$nonce" } ?: nonce
    granted = false
    submissionDeadline = now + 5000
    return true
  }

  @Synchronized fun deadline(id: String): Long? = if (attemptToken == id) submissionDeadline else null

  @Synchronized fun finish(
    received: Phrase,
    accepted: Boolean,
  ) {
    if (accepted && phrase === received) phrase = null
    if (inFlight === received) {
      inFlight = null
      attemptToken = null
      granted = false
    }
  }

  @Synchronized fun token(received: Phrase): String? = if (inFlight === received) attemptToken else null

  @Synchronized fun canInvoke(
    id: String,
    now: Long,
  ): Boolean {
    val current = peek(now) ?: return false
    if (granted || now >= submissionDeadline || attemptToken != id || inFlight !== current) return false
    granted = true
    return true
  }

  @Synchronized fun hasGrantedAttempt(): Boolean = granted && attemptToken != null

  /** Rechecked immediately before the page submits after asynchronous microphone setup. */
  @Synchronized fun maySubmit(
    id: String,
    now: Long,
  ): Boolean = peek(now) != null && granted && now < submissionDeadline && attemptToken == id && inFlight === phrase

  @Synchronized fun finishAttempt(
    id: String,
    accepted: Boolean,
  ) {
    if (attemptToken != id) return
    inFlight?.let { finish(it, accepted) }
  }

  /** Only a granted invocation with unknown outcome must be abandoned instead of replayed. */
  @Synchronized fun releaseAttempt(id: String): Boolean {
    if (attemptToken != id) return false
    if (granted) {
      clear()
      return true
    }
    inFlight?.let { finish(it, false) }
    return false
  }

  @Synchronized fun acknowledge(received: Phrase) {
    finish(received, true)
  }

  @Synchronized fun abandonInFlight(received: Phrase): Boolean {
    if (inFlight !== received) return false
    clear()
    return true
  }

  @Synchronized fun clear() {
    phrase = null
    inFlight = null
    attemptToken = null
    granted = false
  }
}

/** Android 15 anonymizedCopy preserves client session IDs; ignore only our released recorder's lagging config.
 * https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android15-release/media/java/android/media/AudioRecordingConfiguration.java
 */
internal fun jinaOtherRecorder(
  ownSession: Int?,
  activeSessions: List<Int>,
): Boolean = activeSessions.any { it != ownSession }

internal fun jinaSessionRole(session: JSONObject?): String? = (session?.takeIf { it.optBoolean("ready") }?.opt("roleGeneration") as? String)?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{16}")) }

internal fun jinaSessionKey(session: JSONObject?): String? = (session?.takeIf { jinaSessionRole(it) != null }?.opt("key") as? String)?.takeIf { it.isNotBlank() && it.length <= 512 }

internal fun jinaWakeScript(
  phrase: String,
  id: String,
): String =
  """
  (function(){
    const session = typeof window.__jinaNativeSession === 'function' ? window.__jinaNativeSession() : null;
    if (!session || session.ready !== true || typeof session.key !== 'string' || !session.key.trim() || session.key.length > 512 || typeof window.__jinaWake !== 'function' || typeof window.__jinaWakeReceipt !== 'function') return false;
    if (!window.JinaWakeGate || window.JinaWakeGate.isAllowed(${JSONObject.quote(id)}) !== true) return false;
    return window.__jinaWake(${JSONObject.quote(phrase)}, ${JSONObject.quote(id)}, () => window.JinaWakeGate.maySubmit(${JSONObject.quote(id)}));
  })()
  """.trimIndent()

/** Process-owned so a connecting kiosk cannot reset the upload budget by recreating the service. */
internal class JinaWakeUploadLimiter {
  private val sent = ArrayDeque<Long>()
  private var lastSent: Long? = null
  private var pauseUntil = 0L

  @Synchronized fun acquire(now: Long): Boolean {
    while (sent.isNotEmpty() && now - sent.first() >= 30_000) sent.removeFirst()
    if (now < pauseUntil || lastSent?.let { now - it < 2000 } == true) return false
    if (sent.size >= 5) {
      pauseUntil = now + 30_000
      sent.clear()
      return false
    }
    lastSent = now
    sent.addLast(now)
    return true
  }

  @Synchronized fun clear() {
    sent.clear()
    lastSent = null
    pauseUntil = 0L
  }
}

/** Mirrors the kiosk's 40ms VAD frames; sustained conversations are discarded. */
internal class JinaWakeSegmenter {
  private val pre = ArrayDeque<ShortArray>()
  private var segment: MutableList<ShortArray>? = null
  private var floor = 0.004
  private var hot = 0
  private var voiced = 0
  private var quiet = 0
  private var discarding = false

  fun resetAfterGap() {
    // Drop PCM after any capture gap, but never treat the tail of a long utterance as a new clip.
    discarding = discarding || segment != null || hot > 0
    pre.clear()
    segment = null
    hot = 0
    voiced = 0
    quiet = 0
  }

  fun accept(frame: ShortArray): ByteArray? {
    require(frame.size == 640)
    val level =
      sqrt(
        frame.sumOf {
          val x = it.toDouble() / 32768
          x * x
        } / frame.size,
      )
    val loud = level > maxOf(0.02, floor * 4)
    if (discarding) {
      quiet = if (loud) 0 else quiet + 1
      if (quiet >= 12) {
        discarding = false
        quiet = 0
      }
      return null
    }
    val current = segment
    if (current == null) {
      if (!loud) floor = floor * 0.98 + level * 0.02
      pre.addLast(frame.copyOf())
      if (pre.size > 10) pre.removeFirst()
      hot = if (loud) hot + 1 else 0
      if (hot >= 2) {
        segment = pre.toMutableList()
        pre.clear()
        voiced = 2
        quiet = 0
        hot = 0
      }
      return null
    }
    current.add(frame.copyOf())
    if (loud) {
      voiced++
      quiet = 0
    } else {
      quiet++
    }
    if (quiet < 12 && current.size < 60) return null
    segment = null
    if (current.size >= 60) {
      discarding = quiet < 12
      return null
    }
    if (voiced < 3) return null
    val pcm = ByteArray(current.size * 1280)
    var offset = 0
    for (chunk in current) {
      for (sample in chunk) {
        pcm[offset++] = (sample.toInt() and 255).toByte()
        pcm[offset++] = (sample.toInt() shr 8).toByte()
      }
    }
    return pcm
  }
}

/** A PCM segment must never be replayed by an HTTP response follow-up. */
internal fun jinaWakeBody(pcm: ByteArray): RequestBody =
  object : RequestBody() {
    override fun contentType(): okhttp3.MediaType? = null

    override fun contentLength(): Long = pcm.size.toLong()

    override fun isOneShot(): Boolean = true

    override fun writeTo(sink: BufferedSink) {
      sink.write(pcm)
    }
  }
