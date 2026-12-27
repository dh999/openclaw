package ai.openclaw.app

import android.app.Application
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JinaPlacementTest {
  @Test
  fun eachPlacementSavesTheServerRoomIdAndReloadsThatRoom() {
    val expected =
      linkedMapOf(
        "아빠 폰" to "dad",
        "엄마 폰" to "mom",
        "지유 폰" to "jiyu",
        "지아 폰" to "jia",
        "주방" to "kitchen",
        "거실" to "living",
        "안방" to "master",
        "지유방" to "jiyu-room",
        "지아방" to "jia-room",
        "현관" to "entrance",
      )
    expected.entries.forEachIndexed { index, (label, room) ->
      val controller = Robolectric.buildActivity(JinaActivity::class.java).setup()
      val activity = controller.get()
      activity.onWindowFocusChanged(true)
      activity.onTopResumedActivityChanged(true)
      JinaActivity::class.java
        .getDeclaredMethod("settings")
        .apply { isAccessible = true }
        .invoke(activity)
      val settings = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
      val menu = settings.listView
      menu.performItemClick(menu.adapter.getView(0, null, menu), 0, 0)
      val choices = requireNotNull(ShadowAlertDialog.getLatestAlertDialog()).listView
      assertEquals(expected.keys.toList(), (0 until choices.count).map { choices.adapter.getItem(it).toString() })
      assertEquals(label, choices.adapter.getItem(index))
      choices.performItemClick(choices.adapter.getView(index, null, choices), index, index.toLong())
      assertEquals(room, activity.getPreferences(Context.MODE_PRIVATE).getString("pendingRoom", null))
      val web = requireNotNull(findWebView(activity.findViewById(android.R.id.content)))
      assertEquals("${BuildConfig.JINA_UI_ORIGIN}/?room=$room", shadowOf(web).lastLoadedUrl)
      controller.pause().stop().destroy()
    }
  }

  private fun findWebView(view: View): WebView? {
    if (view is WebView) return view
    if (view is ViewGroup) {
      for (index in 0 until view.childCount) findWebView(view.getChildAt(index))?.let { return it }
    }
    return null
  }
}
