package ai.openclaw.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JinaMediaOriginTest {
  private val policy = JinaMediaOrigin("https://kiosk.jina.world")

  @Test fun acceptsOnlySameSecureOrigin() {
    assertTrue(policy.allows("https://kiosk.jina.world/?room=kitchen"))
    assertTrue(policy.allows("https://KIOSK.JINA.WORLD:443/path"))
    assertFalse(policy.allows("http://kiosk.jina.world"))
    assertFalse(policy.allows("https://kiosk.jina.world:19150"))
    assertFalse(policy.allows("https://other.kiosk.jina.world"))
    assertFalse(policy.allows("https://kiosk.jina.world.evil.test"))
    assertFalse(policy.allows("https://kiosk.jina.world@evil.test"))
    assertFalse(policy.allows("https://user@kiosk.jina.world"))
    assertFalse(policy.allows("file:///etc/passwd"))
    assertFalse(policy.allows(null))
  }

  @Test fun invalidTrustedOriginFailsClosed() {
    assertFalse(JinaMediaOrigin("http://kiosk.jina.world").allows("https://kiosk.jina.world"))
    assertFalse(JinaMediaOrigin("not a url").allows("https://kiosk.jina.world"))
  }
}
