package ai.openclaw.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JinaWakeTest {
  @Test fun asynchronousSubmissionNeedsALiveGrantedAttemptUntilReceipt() {
    val queue = JinaWakeHandoff()
    queue.offer("지나야 불 켜줘", 100)
    val phrase = requireNotNull(queue.peek(101))
    assertTrue(queue.begin(phrase, phrase.receivedAt + 1))
    val id = requireNotNull(queue.token(phrase))
    org.junit.Assert.assertFalse(queue.hasGrantedAttempt())
    org.junit.Assert.assertFalse(queue.maySubmit(id, 102))
    assertTrue(queue.canInvoke(id, 103))
    assertTrue(queue.hasGrantedAttempt())
    assertTrue(queue.maySubmit(id, 104))
    org.junit.Assert.assertFalse(queue.maySubmit(id, 5103))
    org.junit.Assert.assertFalse(queue.maySubmit("old", 104))
    org.junit.Assert.assertFalse(queue.maySubmit(id, 30100))
    assertTrue(queue.releaseAttempt(id))
    org.junit.Assert.assertFalse(queue.maySubmit(id, 30101))
    org.junit.Assert.assertFalse(queue.hasGrantedAttempt())
  }

  @Test fun shortNameWithThreeVoicedFramesProducesAClip() {
    val vad = JinaWakeSegmenter()
    repeat(10) { vad.accept(ShortArray(640)) }
    repeat(3) { assertNull(vad.accept(ShortArray(640) { 12000 })) }
    assertEquals(1, (0..11).mapNotNull { vad.accept(ShortArray(640)) }.size)
  }

  @Test fun aLateGrantCannotExtendTheObserverDeadline() {
    val queue = JinaWakeHandoff()
    queue.offer("지나야", 0)
    val phrase = requireNotNull(queue.peek(100))
    assertTrue(queue.begin(phrase, 100))
    val id = requireNotNull(queue.token(phrase))
    assertEquals(5100L, queue.deadline(id))
    assertTrue(queue.canInvoke(id, 5000))
    assertTrue(queue.maySubmit(id, 5099))
    org.junit.Assert.assertFalse(queue.maySubmit(id, 5100))
    assertEquals(5100L, queue.deadline(id))
  }

  @Test fun releasedOwnConfigCannotHideANewExternalRecorder() {
    org.junit.Assert.assertFalse(jinaOtherRecorder(42, listOf(42)))
    org.junit.Assert.assertFalse(jinaOtherRecorder(42, emptyList()))
    assertTrue(jinaOtherRecorder(42, listOf(42, 77)))
    assertTrue(jinaOtherRecorder(42, listOf(77)))
    assertTrue(jinaOtherRecorder(null, listOf(77)))
  }

  @Test fun recoveryAfterOneVoicedFrameMustWaitForAQuietDelimiter() {
    val vad = JinaWakeSegmenter()
    assertNull(vad.accept(ShortArray(640) { 12000 }))
    vad.resetAfterGap()
    repeat(3) { assertNull(vad.accept(ShortArray(640) { 12000 })) }
    repeat(12) { assertNull(vad.accept(ShortArray(640))) }
    repeat(3) { assertNull(vad.accept(ShortArray(640) { 12000 })) }
    assertEquals(1, (0..11).mapNotNull { vad.accept(ShortArray(640)) }.size)
  }

  @Test fun silenceAndClicksDoNotProduceClips() {
    val vad = JinaWakeSegmenter()
    repeat(200) { assertNull(vad.accept(ShortArray(640))) }
    assertNull(vad.accept(ShortArray(640) { 12000 }))
    repeat(20) { assertNull(vad.accept(ShortArray(640))) }
  }

  @Test fun shortSpeechProducesBoundedLittleEndianPcm() {
    val vad = JinaWakeSegmenter()
    repeat(10) { vad.accept(ShortArray(640)) }
    repeat(10) { assertNull(vad.accept(ShortArray(640) { 12000 })) }
    val clips = (0..11).mapNotNull { vad.accept(ShortArray(640)) }
    assertEquals(1, clips.size)
    assertTrue(clips.single().size <= 96000)
    val speechOffset = 8 * 1280
    assertEquals(12000 and 255, clips.single()[speechOffset].toInt() and 255)
    assertEquals(12000 shr 8, clips.single()[speechOffset + 1].toInt())
  }

  @Test fun longSpeechIsDiscarded() {
    val vad = JinaWakeSegmenter()
    repeat(130) { assertNull(vad.accept(ShortArray(640) { 12000 })) }
    repeat(12) { assertNull(vad.accept(ShortArray(640))) }
  }

  @Test fun acknowledgeCannotClearANewerUtteranceAndOldSpeechExpires() {
    val queue = JinaWakeHandoff()
    queue.offer("지나야 불 켜줘", 10)
    val first = requireNotNull(queue.peek(20))
    queue.offer("지나야 지금 몇 시야", 30)
    queue.acknowledge(first)
    assertEquals("지나야 지금 몇 시야", queue.peek(40)?.text)
    assertNull(queue.peek(30030))
    queue.offer("지나야", 40000)
    val next = requireNotNull(queue.peek(40001))
    queue.acknowledge(next)
    assertNull(queue.peek(40002))
  }

  @Test fun handoffBoundsSpeechAndClearsOnDisable() {
    val queue = JinaWakeHandoff()
    queue.offer("가".repeat(100), 0)
    assertEquals(80, queue.peek(1)?.text?.length)
    queue.clear()
    assertNull(queue.peek(2))
  }

  @Test fun aCompletedSilenceBoundaryDoesNotDiscardTheNextWake() {
    val vad = JinaWakeSegmenter()
    repeat(10) { vad.accept(ShortArray(640)) }
    repeat(40) { assertNull(vad.accept(ShortArray(640) { 12000 })) }
    repeat(12) { assertNull(vad.accept(ShortArray(640))) }
    repeat(10) { assertNull(vad.accept(ShortArray(640) { 12000 })) }
    assertEquals(1, (0..11).mapNotNull { vad.accept(ShortArray(640)) }.size)
  }

  @Test fun onlyOneRendererMayDeliverAPhraseUntilItsReplyArrives() {
    val queue = JinaWakeHandoff()
    queue.offer("지나야 불 켜줘", 0)
    val phrase = requireNotNull(queue.peek(1))
    assertTrue(queue.begin(phrase, phrase.receivedAt + 1))
    org.junit.Assert.assertFalse(queue.begin(phrase, phrase.receivedAt + 1))
    queue.finish(phrase, false)
    assertTrue(queue.begin(phrase, phrase.receivedAt + 1))
    queue.finish(phrase, true)
    org.junit.Assert.assertFalse(queue.begin(phrase, phrase.receivedAt + 1))
    assertNull(queue.peek(2))
  }

  @Test fun anOldActivityCannotResumeCaptureOverANewerFace() {
    val old = Any()
    val next = Any()
    JinaWakeState.foreground(old, true)
    JinaWakeState.foreground(next, true)
    JinaWakeState.foreground(old, false)
    assertTrue(JinaWakeState.foreground.value)
    JinaWakeState.foreground(next, false)
    org.junit.Assert.assertFalse(JinaWakeState.foreground.value)
  }

  @Test fun unknownRendererDeliveryIsAbandonedInsteadOfReplayingAnAction() {
    val queue = JinaWakeHandoff()
    queue.offer("지나야 불 켜줘", 0)
    val first = requireNotNull(queue.peek(1))
    assertTrue(queue.begin(first, first.receivedAt + 1))
    assertTrue(queue.abandonInFlight(first))
    assertNull(queue.peek(2))
    queue.offer("지나야 온도 알려줘", 3)
    queue.finish(first, true)
    assertEquals("지나야 온도 알려줘", queue.peek(4)?.text)
  }

  @Test fun foregroundTransitionObservesAReservedMicrophoneBeforeItStarts() {
    val owner = Any()
    JinaWakeState.foreground(owner, false)
    assertTrue(JinaWakeState.reserveCapture())
    JinaWakeState.foreground(owner, true)
    assertTrue(JinaWakeState.capturing.value)
    org.junit.Assert.assertFalse(JinaWakeState.reserveCapture())
    JinaWakeState.capturing.value = false
    org.junit.Assert.assertFalse(JinaWakeState.reserveCapture())
    JinaWakeState.foreground(owner, false)
  }

  @Test fun anOldRendererCannotAbandonAnotherRenderersAttempt() {
    val queue = JinaWakeHandoff()
    queue.offer("지나야", 0)
    val old = requireNotNull(queue.peek(1))
    assertTrue(queue.begin(old, old.receivedAt + 1))
    queue.offer("지나야 온도 알려줘", 2)
    val current = requireNotNull(queue.peek(3))
    assertTrue(queue.begin(current, current.receivedAt + 1))
    org.junit.Assert.assertFalse(queue.abandonInFlight(old))
    assertEquals(current, queue.peek(4))
    queue.finish(current, true)
    assertNull(queue.peek(5))
  }

  @Test fun executionGateUsesLiveAttemptAndMonotonicExpiry() {
    val queue = JinaWakeHandoff()
    queue.offer("지나야 불 켜줘", 1000)
    val phrase = requireNotNull(queue.peek(1001))
    assertTrue(queue.begin(phrase, 30998))
    val token = requireNotNull(queue.token(phrase))
    org.junit.Assert.assertFalse(queue.canInvoke("wrong-id", 30998))
    assertTrue(queue.canInvoke(token, 30999))
    org.junit.Assert.assertFalse(queue.canInvoke(token, 30999))
    queue.offer("지나야", 1000)
    val expires = requireNotNull(queue.peek(1001))
    assertTrue(queue.begin(expires, expires.receivedAt + 1))
    val expiryToken = requireNotNull(queue.token(expires))
    org.junit.Assert.assertFalse(queue.canInvoke(expiryToken, 31000))
    queue.offer("지나야", 32000)
    val next = requireNotNull(queue.peek(32001))
    assertTrue(queue.begin(next, next.receivedAt + 1))
    val clearedToken = requireNotNull(queue.token(next))
    queue.clear()
    org.junit.Assert.assertFalse(queue.canInvoke(clearedToken, 32002))
  }

  @Test fun rejectedOldCredentialCannotEraseANewCredential() {
    JinaWakeState.key = "new-test-key"
    org.junit.Assert.assertFalse(JinaWakeState.rejectKey("old-test-key"))
    assertEquals("new-test-key", JinaWakeState.key)
    assertTrue(JinaWakeState.rejectKey("new-test-key"))
    assertNull(JinaWakeState.key)
  }

  @Test fun unexecutedAttemptCanRetryButGrantedUnknownAttemptCannot() {
    val queue = JinaWakeHandoff()
    queue.offer("지나야", 0)
    val phrase = requireNotNull(queue.peek(1))
    assertTrue(queue.begin(phrase, phrase.receivedAt + 1))
    val old = requireNotNull(queue.token(phrase))
    org.junit.Assert.assertFalse(queue.releaseAttempt(old))
    assertEquals(phrase, queue.peek(2))
    assertTrue(queue.begin(phrase, phrase.receivedAt + 1))
    val current = requireNotNull(queue.token(phrase))
    org.junit.Assert.assertFalse(queue.canInvoke(old, 3))
    queue.finishAttempt(old, true)
    assertTrue(queue.canInvoke(current, 4))
    assertTrue(queue.releaseAttempt(current))
    assertNull(queue.peek(5))
  }

  @Test fun recorderRecoveryCannotUploadTheTailOfDiscardedSpeech() {
    val vad = JinaWakeSegmenter()
    repeat(70) { assertNull(vad.accept(ShortArray(640) { 12000 })) }
    vad.resetAfterGap()
    repeat(8) { assertNull(vad.accept(ShortArray(640) { 12000 })) }
    repeat(12) { assertNull(vad.accept(ShortArray(640))) }
    repeat(8) { assertNull(vad.accept(ShortArray(640) { 12000 })) }
    assertEquals(1, (0..11).mapNotNull { vad.accept(ShortArray(640)) }.size)
  }

  @Test fun expiryRetainsAGrantedAttemptUntilItsOutcomeIsKnown() {
    val queue = JinaWakeHandoff()
    queue.offer("지나야 불 켜줘", 0)
    val phrase = requireNotNull(queue.peek(1))
    assertTrue(queue.begin(phrase, 29998))
    val token = requireNotNull(queue.token(phrase))
    assertTrue(queue.canInvoke(token, 29999))
    assertNull(queue.peek(30000))
    assertTrue(queue.releaseAttempt(token))
    queue.offer("지나야", 40000)
    val next = requireNotNull(queue.peek(40001))
    assertTrue(queue.begin(next, 69998))
    val nextToken = requireNotNull(queue.token(next))
    assertTrue(queue.canInvoke(nextToken, 69999))
    assertNull(queue.peek(70000))
    queue.finishAttempt(nextToken, true)
    org.junit.Assert.assertFalse(queue.releaseAttempt(nextToken))
  }
}
