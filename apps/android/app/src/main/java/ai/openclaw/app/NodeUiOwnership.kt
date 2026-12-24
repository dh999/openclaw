package ai.openclaw.app

/** Activity-owned permission seam shared by the kiosk and connection manager. */
interface NodeUiOwner {
  val nodePermissionRequester: PermissionRequester
}

/** Publishes actual foreground transitions and the surviving eligible owner across handoffs. */
internal class NodeUiOwnership<T>(
  private val canOwn: (T) -> Boolean,
  private val onForeground: (Boolean) -> Unit,
  private val onOwner: (T?) -> Unit,
) {
  private val started = linkedSetOf<T>()
  private var bound = false
  private var publishedForeground: Boolean? = null
  private var publishedOwner: T? = null
  private var ownerPublished = false

  fun bind() {
    if (bound) return
    bound = true
    publish()
  }

  fun started(owner: T) {
    started.add(owner)
    publish()
  }

  fun resumed(owner: T) {
    if (!started.remove(owner)) return
    started.add(owner)
    publish()
  }

  fun stopped(owner: T) {
    started.remove(owner)
    publish()
  }

  private fun publish() {
    if (!bound) return
    val foreground = started.isNotEmpty()
    val owner = started.lastOrNull(canOwn)
    // Supply or clear Activity-owned launchers before enabling foreground-only work.
    if (!ownerPublished || publishedOwner != owner) {
      publishedOwner = owner
      ownerPublished = true
      onOwner(owner)
    }
    if (publishedForeground != foreground) {
      publishedForeground = foreground
      onForeground(foreground)
    }
  }
}
