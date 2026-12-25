package ai.openclaw.app

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import okio.buffer
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JinaWakePolicyTest {
  @Test fun microphoneGrantAndVisibleChannelAreRequired() {
    val app = RuntimeEnvironment.getApplication()
    val manager = app.getSystemService(NotificationManager::class.java)
    assertFalse(JinaWakeService.enabled(app))
    assertFalse(JinaWakeService.canRun(app))
    shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    assertTrue(JinaWakeService.canRun(app))
    manager.createNotificationChannel(NotificationChannel("jina-background-wake", "Wake", NotificationManager.IMPORTANCE_NONE))
    assertFalse(JinaWakeService.canRun(app))
    shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
  }

  @Test fun heardTextIsAJsonLiteralEvenWithQuotesAndLineBreaks() {
    val text = "지나야 \\\"');window.bad();('\\\"\n불 켜줘"
    val script = jinaWakeScript(text, "test-id")
    val argument = script.substringAfter("return window.__jinaWake(").substringBeforeLast(");")
    assertEquals(text, JSONTokener(argument).nextValue())
  }

  @Test fun sessionMustHaveAnAuthenticatedStringKey() {
    assertNull(jinaSessionKey(JSONObject("{\"ready\":true,\"key\":null}")))
    assertNull(jinaSessionKey(JSONObject("{\"ready\":false,\"key\":\"test-key\"}")))
    assertNull(jinaSessionKey(JSONObject("{\"ready\":true,\"key\":123}")))
    assertNull(jinaSessionKey(JSONObject("{\"ready\":true,\"key\":\" \"}")))
    assertEquals("test-key", jinaSessionKey(JSONObject("{\"ready\":true,\"key\":\"test-key\"}")))
  }

  @Test fun uploadCooldownSurvivesAuthenticationPause() {
    val limiter = JinaWakeState.uploads
    limiter.clear()
    for (i in 0..4) assertTrue(limiter.acquire(1000L + i * 2000))
    assertFalse(limiter.acquire(11000))
    JinaWakeState.pauseCapture()
    assertFalse(limiter.acquire(12000))
    assertFalse(limiter.acquire(40999))
    assertTrue(limiter.acquire(41000))
    JinaWakeState.invalidate()
    assertFalse(limiter.acquire(42000))
    assertTrue(limiter.acquire(43000))
    limiter.clear()
  }

  @Test fun explicitStopDoesNotRenewTheProcessUploadQuota() {
    val limiter = JinaWakeState.uploads
    limiter.clear()
    for (i in 0..4) assertTrue(limiter.acquire(1000L + i * 2000))
    JinaWakeState.invalidate()
    assertFalse(limiter.acquire(11000))
    limiter.clear()
  }

  @Test fun aServerReceiptSurvivesTheAttemptWithoutBecomingSpeech() {
    val handoff = JinaWakeHandoff()
    handoff.offer("지나야 불 켜", 100, "abcdefghijkl")
    val phrase = checkNotNull(handoff.peek(101))
    assertEquals("지나야 불 켜", phrase.text)
    assertEquals(true, handoff.begin(phrase, 101))
    val first = checkNotNull(handoff.token(phrase))
    assertEquals(true, first.startsWith("t.abcdefghijkl."))
    assertEquals(true, first.length <= 64)
    handoff.finish(phrase, false)
    assertEquals(true, handoff.begin(phrase, 102))
    val second = checkNotNull(handoff.token(phrase))
    assertEquals(true, second.startsWith("t.abcdefghijkl."))
    assertEquals(false, first == second)
  }

  @Test fun aMissingPrivateEndpointIsNotAnUnrecognizedUtterance() {
    assertEquals(JinaWakeReply.ServerMissing, jinaWakeHttpReply(404, null))
    assertEquals(JinaWakeReply.Unauthorized, jinaWakeHttpReply(401, null))
    assertEquals(JinaWakeReply.NotHeard, jinaWakeHttpReply(503, null))
    assertEquals(JinaWakeReply.Heard("지나야", "abcdefghijkl"), jinaWakeHttpReply(200, "{\"heard\":\"지나야\",\"handoff\":\"abcdefghijkl\"}"))
    assertEquals(JinaWakeReply.ServerMissing, jinaWakeHttpReply(200, "{\"heard\":\"지나야\"}"))
    assertEquals(JinaWakeReply.ServerMissing, jinaWakeHttpReply(200, "{\"heard\":\"지나야\",\"handoff\":\"bad\"}"))
    assertEquals(JinaWakeReply.NotHeard, jinaWakeHttpReply(200, "{\"heard\":null}"))
    assertEquals(JinaWakeReply.NotHeard, jinaWakeHttpReply(200, "{\"heard\":123}"))
    assertEquals(JinaWakeReply.NotHeard, jinaWakeHttpReply(200, "not json"))
  }

  @Test fun truncatedSuccessfulHttpBodyCompletesAsNotHeardAndClosesSource() {
    var closed = false
    val broken =
      object : okio.Source {
        override fun read(
          sink: okio.Buffer,
          byteCount: Long,
        ): Long = throw java.io.IOException("truncated response")

        override fun timeout(): okio.Timeout = okio.Timeout.NONE

        override fun close() {
          closed = true
        }
      }.buffer()
    val body =
      object : okhttp3.ResponseBody() {
        override fun contentType(): okhttp3.MediaType? = null

        override fun contentLength(): Long = 8

        override fun source(): okio.BufferedSource = broken
      }
    val response =
      okhttp3.Response
        .Builder()
        .request(
          okhttp3.Request
            .Builder()
            .url("https://example.test/wake/private-v1")
            .build(),
        ).protocol(okhttp3.Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body)
        .build()
    assertEquals(JinaWakeReply.NotHeard, jinaWakeHttpReply(response))
    assertTrue(closed)
  }

  @Test fun pcmRequestIsOneShotAndPreservesBytes() {
    val pcm = byteArrayOf(0, 1, 2, -1)
    val body = jinaWakeBody(pcm)
    assertTrue(body.isOneShot())
    assertEquals(4L, body.contentLength())
    val sink = okio.Buffer()
    body.writeTo(sink)
    org.junit.Assert.assertArrayEquals(pcm, sink.readByteArray())
  }

  @Test fun cameraOwnershipIncludesVideoWithoutAudioAndClearsOnFailure() {
    val app = RuntimeEnvironment.getApplication()
    val audio = kotlinx.coroutines.flow.MutableStateFlow(false)
    lateinit var handler: ai.openclaw.app.node.CameraHandler
    var observed = false
    handler =
      ai.openclaw.app.node.CameraHandler(
        appContext = app,
        camera =
          ai.openclaw.app.node
            .CameraCaptureManager(app),
        externalAudioCaptureActive = audio,
        showCameraHud = { _, _, _ ->
          observed = handler.captureActive
          assertFalse(audio.value)
          throw IllegalStateException("test capture failure")
        },
        triggerCameraFlash = {},
        invokeErrorFromThrowable = { "UNAVAILABLE" to "test failure" },
      )
    kotlinx.coroutines.runBlocking { handler.handleClip("{\"includeAudio\":false}") }
    assertTrue(observed)
    assertFalse(handler.captureActive)
    assertFalse(audio.value)
  }
}
