package ai.openclaw.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.whispercpp.whisper.WhisperContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * On-device Korean speech-to-text backend for native push-to-talk, backed by
 * whisper.cpp (`com.whispercpp.whisper.WhisperContext`). Records raw 16 kHz mono
 * PCM while the PTT button is held, then runs a single batch transcription on
 * stop — a natural fit for the bounded begin/end PTT lifecycle, so no streaming
 * VAD is needed.
 *
 * Used as an alternative to the platform [android.speech.SpeechRecognizer] when
 * the multilingual model asset is bundled; falls back transparently (the caller
 * checks [isAvailable]) when the model is absent. The whisper model is loaded
 * once on first use and cached for the process lifetime.
 *
 * Model: `assets/whisper/ggml-small.bin` (multilingual; the bundled JNI build
 * pins the decode language to Korean). Native libs ship in `jniLibs/<abi>/`.
 */
class WhisperSttEngine(
  private val context: Context,
  private val modelAssetPath: String = "whisper/ggml-small.bin",
) {
  companion object {
    private const val TAG = "WhisperStt"
    private const val SAMPLE_RATE_HZ = 16_000
    private const val MAX_RECORD_SECONDS = 60
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val contextMutex = Mutex()

  @Volatile private var whisper: WhisperContext? = null
  @Volatile private var record: AudioRecord? = null
  @Volatile private var readJob: Job? = null
  private val pcm = ByteArrayOutputStream()

  /** True when the bundled model asset is present, so PTT can use whisper. */
  fun isAvailable(): Boolean =
    runCatching {
      context.assets.open(modelAssetPath).use { true }
    }.getOrDefault(false)

  /**
   * Opens the mic and starts buffering 16 kHz mono PCM. Idempotent-safe: a
   * second call cancels the prior recording first. Throws when RECORD_AUDIO is
   * not granted so callers surface the same error as the platform recognizer.
   */
  @Suppress("MissingPermission")
  fun startRecording() {
    val micOk =
      ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    if (!micOk) {
      throw IllegalStateException("MIC_PERMISSION_REQUIRED: grant Microphone permission")
    }
    cancel()
    synchronized(pcm) { pcm.reset() }

    val minBuf =
      AudioRecord.getMinBufferSize(
        SAMPLE_RATE_HZ,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
      )
    val bufBytes = if (minBuf > 0) minBuf * 2 else SAMPLE_RATE_HZ * 2
    val recorder =
      AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        SAMPLE_RATE_HZ,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        bufBytes,
      )
    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
      recorder.release()
      throw IllegalStateException("AUDIO_INIT_FAILED: AudioRecord could not initialize")
    }
    record = recorder
    recorder.startRecording()

    val maxBytes = SAMPLE_RATE_HZ * 2 * MAX_RECORD_SECONDS
    readJob =
      scope.launch {
        val chunk = ByteArray(bufBytes)
        while (isActiveRecording()) {
          val read = recorder.read(chunk, 0, chunk.size)
          if (read > 0) {
            synchronized(pcm) {
              if (pcm.size() < maxBytes) pcm.write(chunk, 0, read)
            }
          }
        }
      }
  }

  private fun isActiveRecording(): Boolean = record?.recordingState == AudioRecord.RECORDSTATE_RECORDING

  /**
   * Stops recording and returns the batch transcription of the captured audio.
   * Empty string when nothing was captured or the model is unavailable.
   */
  suspend fun stopAndTranscribe(): String {
    val bytes = stopRecordingAndDrain() ?: return ""
    if (bytes.isEmpty()) return ""
    val floats = pcm16ToFloat(bytes)
    if (floats.isEmpty()) return ""
    val ctx = ensureWhisper() ?: return ""
    return runCatching {
      val raw = ctx.transcribeData(floats, printTimestamp = false)
      cleanTranscript(raw)
    }.getOrElse { err ->
      Log.w(TAG, "transcribe failed: ${err.message ?: err::class.simpleName}")
      ""
    }
  }

  /** Stops recording and discards the buffered audio without transcribing. */
  fun cancel() {
    readJob?.cancel()
    readJob = null
    record?.let { rec ->
      runCatching { if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop() }
      runCatching { rec.release() }
    }
    record = null
    synchronized(pcm) { pcm.reset() }
  }

  /** Releases the cached whisper model context. */
  suspend fun release() {
    cancel()
    contextMutex.withLock {
      whisper?.let { runCatching { it.release() } }
      whisper = null
    }
  }

  private suspend fun stopRecordingAndDrain(): ByteArray? {
    val job = readJob
    readJob = null
    job?.cancel()
    val rec = record ?: return null
    record = null
    withContext(Dispatchers.IO) {
      runCatching { if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop() }
      runCatching { rec.release() }
    }
    return synchronized(pcm) { pcm.toByteArray() }
  }

  private suspend fun ensureWhisper(): WhisperContext? =
    contextMutex.withLock {
      whisper?.let { return it }
      val loaded =
        runCatching {
          WhisperContext.createContextFromAsset(context.assets, modelAssetPath)
        }.getOrElse { err ->
          Log.w(TAG, "model load failed: ${err.message ?: err::class.simpleName}")
          null
        }
      whisper = loaded
      loaded
    }

  private fun pcm16ToFloat(bytes: ByteArray): FloatArray {
    val sampleCount = bytes.size / 2
    val out = FloatArray(sampleCount)
    var bi = 0
    for (i in 0 until sampleCount) {
      // Little-endian 16-bit PCM -> normalized float in [-1, 1].
      val lo = bytes[bi].toInt() and 0xFF
      val hi = bytes[bi + 1].toInt()
      val sample = (hi shl 8) or lo
      out[i] = sample / 32768.0f
      bi += 2
    }
    return out
  }

  private fun cleanTranscript(raw: String): String =
    raw
      .replace(Regex("\\[[^\\]]*\\]"), "") // drop whisper tags like [BLANK_AUDIO]
      .replace(Regex("\\([^)]*\\)"), "") // drop non-speech parentheticals
      .replace('\n', ' ')
      .trim()
}
