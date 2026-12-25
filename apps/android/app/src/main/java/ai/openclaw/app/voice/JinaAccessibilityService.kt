package ai.openclaw.app.voice

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicReference

/**
 * Lets 지나 (jina-live) drive other apps through standard Android
 * accessibility primitives: read the active window's UI tree, perform
 * clicks / long-clicks / scrolls / text input on visible nodes.
 *
 * Activation:
 *   The user enables this service in the Android Accessibility settings
 *   (`Settings -> Accessibility -> Installed services -> 지나 폰 제어`).
 *   Apps cannot turn themselves on for security reasons.
 *
 * Wire:
 *   The companion `instance` AtomicReference exposes the running service
 *   so the jina-live audio session service can dispatch tool-call
 *   actions into it. Static handle is fine because Android keeps a
 *   single accessibility-service instance per package.
 */
class JinaAccessibilityService : AccessibilityService() {
  companion object {
    private const val TAG = "JinaAccessibilityService"

    private val instanceRef = AtomicReference<JinaAccessibilityService?>(null)

    fun current(): JinaAccessibilityService? = instanceRef.get()

    fun isAvailable(): Boolean = instanceRef.get() != null
  }

  override fun onServiceConnected() {
    super.onServiceConnected()
    instanceRef.set(this)
    Log.i(TAG, "JinaAccessibilityService connected and ready")
  }

  override fun onUnbind(intent: android.content.Intent?): Boolean {
    instanceRef.compareAndSet(this, null)
    return super.onUnbind(intent)
  }

  override fun onDestroy() {
    instanceRef.compareAndSet(this, null)
    super.onDestroy()
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    // Passive observer for now. We don't react to events; we only use
    // the service so we can reach `rootInActiveWindow` and dispatch
    // gestures on demand.
  }

  override fun onInterrupt() {
    Log.i(TAG, "onInterrupt: accessibility actions cancelled")
  }

  // ---------- Public API used by the jina-live tool dispatcher ----------

  /**
   * Snapshot the active window's UI tree as a flat list of "speakable"
   * nodes (anything with text, content description, or a clickable role).
   * Used so the LLM can refer to UI elements by their visible text.
   */
  fun readScreen(maxNodes: Int = 80): UiScreenSnapshot {
    val root = rootInActiveWindow ?: return UiScreenSnapshot(null, emptyList())
    val out = ArrayList<UiNodeSnapshot>(maxNodes)
    val visited = HashSet<AccessibilityNodeInfo>()
    // Capture app identity and nodes from one root; a second root read could describe another window.
    val packageName = root.packageName?.toString()?.takeIf { it.isNotBlank() }
    walk(root, visited, out, maxNodes)
    return UiScreenSnapshot(packageName, out)
  }

  /**
   * Click the first visible node whose text or content description
   * matches `query` (case-insensitive substring). Returns true on success.
   */
  fun clickByText(query: String): Boolean {
    val target = findNode(query) ?: return false
    return target.performClickOrAncestor()
  }

  /**
   * Type `text` into the currently focused editable field. Caller is
   * expected to first clickByText to focus an input field.
   */
  fun setTextOnFocused(text: String): Boolean {
    val node = findFocusedEditable() ?: return false
    val args =
      Bundle().apply {
        putCharSequence(
          AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
          text,
        )
      }
    return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
  }

  /**
   * Scroll the active window vertically by half its height. `direction`
   * may be "up" or "down".
   */
  fun scroll(direction: String): Boolean {
    val display = resources.displayMetrics
    val midX = (display.widthPixels * 0.5f)
    val startY: Float
    val endY: Float
    when (direction.lowercase()) {
      "up" -> {
        startY = display.heightPixels * 0.3f
        endY = display.heightPixels * 0.7f
      }
      "down" -> {
        startY = display.heightPixels * 0.7f
        endY = display.heightPixels * 0.3f
      }
      else -> return false
    }
    val path =
      Path().apply {
        moveTo(midX, startY)
        lineTo(midX, endY)
      }
    val gesture =
      GestureDescription
        .Builder()
        .addStroke(GestureDescription.StrokeDescription(path, 0L, 250L))
        .build()
    return dispatchGesture(gesture, null, null)
  }

  /** Press the system back button. */
  fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

  /** Press the home button. */
  fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

  /** Open the recent apps list. */
  fun pressRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

  /**
   * Launch another installed app by package name (e.g. "com.kakao.talk").
   * Returns true when the launcher intent was dispatched.
   *
   * Requires the target package to be visible to OpenClaw — covered by
   * the existing main/launcher `<queries>` block in the manifest, which
   * lets PackageManager resolve any app the system launcher can show.
   */
  fun launchApp(packageName: String): Boolean {
    val pm = packageManager ?: return false
    val intent =
      runCatching { pm.getLaunchIntentForPackage(packageName.trim()) }.getOrNull()
        ?: return false
    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { startActivity(intent) }.isSuccess
  }

  // ---------- Internals ----------

  private fun walk(
    node: AccessibilityNodeInfo?,
    visited: HashSet<AccessibilityNodeInfo>,
    out: ArrayList<UiNodeSnapshot>,
    cap: Int,
  ) {
    if (node == null || out.size >= cap) return
    if (!visited.add(node)) return
    val text = node.text?.toString()?.takeIf { it.isNotBlank() }
    val desc = node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
    val viewId = node.viewIdResourceName
    val clickable = node.isClickable || node.isLongClickable
    if (text != null || desc != null || clickable || node.isEditable) {
      val bounds = Rect()
      node.getBoundsInScreen(bounds)
      out.add(
        UiNodeSnapshot(
          text = text,
          contentDescription = desc,
          viewId = viewId,
          clickable = clickable,
          editable = node.isEditable,
          className = node.className?.toString(),
          bounds = bounds,
        ),
      )
    }
    for (i in 0 until node.childCount) {
      walk(node.getChild(i), visited, out, cap)
    }
  }

  private fun findNode(query: String): AccessibilityNodeInfo? {
    val root = rootInActiveWindow ?: return null
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return null
    return findNodeRecursive(root, needle, HashSet())
  }

  private fun findNodeRecursive(
    node: AccessibilityNodeInfo?,
    needle: String,
    visited: HashSet<AccessibilityNodeInfo>,
  ): AccessibilityNodeInfo? {
    if (node == null) return null
    if (!visited.add(node)) return null
    val text = node.text?.toString()?.lowercase() ?: ""
    val desc = node.contentDescription?.toString()?.lowercase() ?: ""
    if (text.contains(needle) || desc.contains(needle)) {
      return node
    }
    for (i in 0 until node.childCount) {
      val child = findNodeRecursive(node.getChild(i), needle, visited)
      if (child != null) return child
    }
    return null
  }

  private fun findFocusedEditable(): AccessibilityNodeInfo? {
    val root = rootInActiveWindow ?: return null
    val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    if (focused != null && focused.isEditable) return focused
    return findEditable(root, HashSet())
  }

  private fun findEditable(
    node: AccessibilityNodeInfo?,
    visited: HashSet<AccessibilityNodeInfo>,
  ): AccessibilityNodeInfo? {
    if (node == null) return null
    if (!visited.add(node)) return null
    if (node.isEditable) return node
    for (i in 0 until node.childCount) {
      val child = findEditable(node.getChild(i), visited)
      if (child != null) return child
    }
    return null
  }

  private fun AccessibilityNodeInfo.performClickOrAncestor(): Boolean {
    var n: AccessibilityNodeInfo? = this
    while (n != null) {
      if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
        return true
      }
      n = n.parent
    }
    return false
  }
}

/** App identity and nodes belong to the same active-window read. Null means no app was identified. */
data class UiScreenSnapshot(
  val packageName: String?,
  val nodes: List<UiNodeSnapshot>,
)

/** Lightweight serialisable snapshot of one UI node. */
data class UiNodeSnapshot(
  val text: String?,
  val contentDescription: String?,
  val viewId: String?,
  val clickable: Boolean,
  val editable: Boolean,
  val className: String?,
  val bounds: Rect,
)
