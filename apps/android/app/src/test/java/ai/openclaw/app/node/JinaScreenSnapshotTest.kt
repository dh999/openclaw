package ai.openclaw.app.node

import ai.openclaw.app.voice.JinaAccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class JinaScreenSnapshotTest {
  private lateinit var service: JinaAccessibilityService

  @Before
  fun setUp() {
    service = Robolectric.buildService(JinaAccessibilityService::class.java).create().get()
    JinaAccessibilityService::class.java
      .getDeclaredMethod("onServiceConnected")
      .apply { isAccessible = true }
      .invoke(service)
  }

  @After
  fun tearDown() {
    service.onDestroy()
  }

  @Test
  fun noActiveWindowDoesNotInventAnApp() {
    val result = AccessibilityHandler().handleScreenRead(null)
    assertTrue(result.ok)
    val payload = JSONObject(result.payloadJson!!)
    assertSame(JSONObject.NULL, payload.get("packageName"))
    assertEquals(0, payload.getJSONArray("nodes").length())
  }

  @Test
  fun duplicateLabelsHaveDifferentScreenBoundsAndIndices() {
    val root = node().apply { packageName = "example.app" }
    val first = node("확인", Rect(10, 20, 110, 70))
    val second = node("확인", Rect(10, 120, 110, 170))
    shadowOf(root).addChild(first)
    shadowOf(root).addChild(second)
    shadowOf(service).setRootInActiveWindow(root)

    val payload = JSONObject(AccessibilityHandler().handleScreenRead(null).payloadJson!!)
    assertEquals("example.app", payload.getString("packageName"))
    val nodes = payload.getJSONArray("nodes")
    assertEquals(2, nodes.length())
    for (index in 0..1) {
      val item = nodes.getJSONObject(index)
      assertEquals(index, item.getInt("index"))
      assertEquals("확인", item.getString("text"))
      assertTrue(item.getBoolean("clickable"))
      val bounds = item.getJSONObject("bounds")
      assertEquals(10, bounds.getInt("left"))
      assertEquals(20 + 100 * index, bounds.getInt("top"))
      assertEquals(110, bounds.getInt("right"))
      assertEquals(70 + 100 * index, bounds.getInt("bottom"))
    }
  }

  @Test
  fun emptyEditableFieldIsNotOmitted() {
    val root = node().apply { packageName = "example.editor" }
    val input =
      node().apply {
        isEditable = true
        setBoundsInScreen(Rect(5, 6, 105, 46))
      }
    shadowOf(root).addChild(input)
    shadowOf(service).setRootInActiveWindow(root)
    val nodes = service.readScreen().nodes
    assertEquals(1, nodes.size)
    assertTrue(nodes.single().editable)
    assertEquals(Rect(5, 6, 105, 46), nodes.single().bounds)
  }

  @Test
  fun identityComesFromRootRatherThanEmbeddedChild() {
    val root = node().apply { packageName = "example.owner" }
    val child = node("Embedded").apply { packageName = "example.embedded" }
    shadowOf(root).addChild(child)
    shadowOf(service).setRootInActiveWindow(root)
    val snapshot = service.readScreen()
    assertEquals("example.owner", snapshot.packageName)
    assertEquals("Embedded", snapshot.nodes.single().text)
  }

  @Test
  fun capAndMagnifiedNegativeCoordinatesArePreserved() {
    val root = node().apply { packageName = "example.app" }
    shadowOf(root).addChild(node("First", Rect(-180, -180, 0, 0)))
    shadowOf(root).addChild(node("Second", Rect(0, 0, 20, 20)))
    shadowOf(service).setRootInActiveWindow(root)
    val snapshot = service.readScreen(maxNodes = 1)
    assertEquals(1, snapshot.nodes.size)
    assertEquals(Rect(-180, -180, 0, 0), snapshot.nodes.single().bounds)
  }

  @Test
  fun disconnectedAccessibilityStillReturnsTheExistingError() {
    service.onDestroy()
    val result = AccessibilityHandler().handleScreenRead(null)
    assertFalse(result.ok)
    assertEquals("ACCESSIBILITY_NOT_ENABLED", result.error?.code)
  }

  @Suppress("DEPRECATION")
  private fun node(
    text: String? = null,
    bounds: Rect? = null,
  ): AccessibilityNodeInfo =
    AccessibilityNodeInfo.obtain().apply {
      this.text = text
      if (text != null) isClickable = true
      if (bounds != null) setBoundsInScreen(bounds)
    }
}
