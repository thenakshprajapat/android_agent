package com.example.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume

class AgentService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AgentService? = null
        var debugOverlap: Boolean = false
        private val TILE_ALIASES = mapOf(
            "mobile data" to listOf("mobile data", "cellular data"),
            "airplane mode" to listOf("airplane mode", "aeroplane mode"),
            "flashlight" to listOf("flashlight", "torch"),
        )
        private val STATE_TOKEN_RE =
            Regex("""\b(on|off|enabled|disabled|connected|not connected|disconnected)\b""", RegexOption.IGNORE_CASE)
    }

    @Volatile var lastQuickTileStatus: String = ""
    @Volatile private var lastBmpW = 0
    @Volatile private var lastBmpH = 0
    @Volatile private var lastDispW = 0
    @Volatile private var lastDispH = 0

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private fun walk(node: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Boolean): Boolean {
        if (visit(node)) return true
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (walk(child, visit)) return true
        }
        return false
    }

    fun dumpScreen(): String {
        val root = rootInActiveWindow ?: return ""
        val sb = StringBuilder()
        val r = Rect()
        walk(root) { n ->
            val text = n.text?.toString().orEmpty()
            val desc = n.contentDescription?.toString().orEmpty()
            if (n.isClickable || n.isEditable || text.isNotEmpty() || desc.isNotEmpty()) {
                n.getBoundsInScreen(r)
                sb.append(n.className?.toString()?.substringAfterLast('.') ?: "?")
                    .append(" | text=\"").append(text.take(80))
                    .append("\" | desc=\"").append(desc.take(80))
                    .append("\" | bounds=").append(r.flattenToString())
                if (n.isClickable) sb.append(" | clickable")
                if (n.isEditable) sb.append(" | editable")
                sb.append('\n')
            }
            false
        }
        return sb.toString()
    }

    private fun isSwitchNode(n: AccessibilityNodeInfo): Boolean {
        val cls = n.className?.toString().orEmpty()
        return n.isCheckable || cls.contains("Switch", ignoreCase = true) ||
            cls.contains("Toggle", ignoreCase = true)
    }

    private fun switchStateOf(node: AccessibilityNodeInfo): Boolean? {
        if (node.isCheckable) return node.isChecked
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            when (node.stateDescription?.toString()?.trim()?.lowercase()) {
                "on", "checked" -> return true
                "off", "not checked", "unchecked" -> return false
            }
        }
        return null
    }

    private fun rowAncestor(
        node: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo,
        maxSwitches: Int = Int.MAX_VALUE,
    ): AccessibilityNodeInfo {
        val nr = Rect().also { node.getBoundsInScreen(it) }
        val pr = Rect()
        var row = node
        repeat(3) {
            val p = row.parent ?: return row
            if (p.isScrollable || p == root) return row
            p.getBoundsInScreen(pr)
            if (!nr.isEmpty && !pr.contains(nr)) return row
            if (maxSwitches != Int.MAX_VALUE) {
                var count = 0
                walk(p) { d -> if (isSwitchNode(d)) count++; count > maxSwitches }
                if (count > maxSwitches) return row
            }
            row = p
        }
        return row
    }

    private fun logOverlapIfDebug(
        nodes: List<AccessibilityNodeInfo>,
        targetRect: Rect,
        onLog: (String) -> Unit,
    ) {
        if (!debugOverlap) return
        val r = Rect()
        val m = resources.displayMetrics
        val bandTop = targetRect.top - targetRect.height() / 2
        val bandBot = targetRect.bottom + targetRect.height() / 2
        for (n in nodes) {
            n.getBoundsInScreen(r)
            if (r.height() > 0 && r.bottom > bandTop && r.top < bandBot && r.height() < m.heightPixels / 2) {
                val cls = n.className?.toString()?.substringAfterLast('.') ?: "?"
                val txt = (n.text?.toString().orEmpty().ifBlank { n.contentDescription?.toString().orEmpty() }).take(40)
                onLog("debug overlap: $cls text=\"$txt\" clickable=${n.isClickable} bounds=${r.flattenToString()}")
            }
        }
    }

    fun clickableLabels(onAmbiguous: (String) -> Unit = {}): String {
        val root = rootInActiveWindow ?: return ""
        val allNodes = ArrayList<AccessibilityNodeInfo>()
        walk(root) { allNodes.add(it); false }

        fun validSwitchLabel(s: String?) =
            s?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in setOf("on", "off") }

        fun primaryText(node: AccessibilityNodeInfo): String? {
            validSwitchLabel(node.text?.toString())?.let { return it }
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                if (!c.isClickable) primaryText(c)?.let { return it }
            }
            validSwitchLabel(node.contentDescription?.toString())?.let { return it }
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                if (!c.isClickable) validSwitchLabel(c.contentDescription?.toString())?.let { return it }
            }
            return null
        }
        fun descendantState(node: AccessibilityNodeInfo): Boolean? {
            switchStateOf(node)?.let { return it }
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                descendantState(c)?.let { return it }
            }
            return null
        }

        val out = LinkedHashSet<String>()
        fun addWithState(base: String, state: Boolean?) {
            val suffix = when (state) {
                true -> " [on]"
                false -> " [off]"
                null -> ""
            }
            if (suffix.isNotEmpty()) out.remove(base)
            if (suffix.isEmpty() && ("$base [on]" in out || "$base [off]" in out)) return
            out += base + suffix
        }

        val sr = Rect()
        for (n in allNodes) {
            if (n.isClickable && !isSwitchNode(n)) {
                val state = descendantState(n)
                primaryText(n)?.let { addWithState(it, state) }
            }
            if (isSwitchNode(n)) {
                val state = switchStateOf(n) ?: n.isChecked
                val own = validSwitchLabel(n.text?.toString()) ?: validSwitchLabel(n.contentDescription?.toString())
                val base = if (own != null) {
                    own
                } else {
                    val row = rowAncestor(n, root, maxSwitches = 1)
                    val rowTexts = ArrayList<String>()
                    walk(row) { d ->
                        if (d != n) validSwitchLabel(d.text?.toString())?.let { rowTexts.add(it) }
                        false
                    }
                    if (rowTexts.isNotEmpty()) {
                        // First non-blank text node in tree order inside the switch's row is the title
                        rowTexts.first()
                    } else {
                        n.getBoundsInScreen(sr)
                        val bandSwitches = allNodes.count { other ->
                            isSwitchNode(other) && Rect().also { other.getBoundsInScreen(it) }.let { r2 ->
                                r2.bottom > sr.top && r2.top < sr.bottom
                            }
                        }
                        val bandTexts = if (sr.height() > 0 && bandSwitches == 1) {
                            allNodes.mapNotNull { d ->
                                if (d == n) null
                                else validSwitchLabel(d.text?.toString())?.takeIf {
                                    val r2 = Rect().also { rr -> d.getBoundsInScreen(rr) }
                                    r2.height() > 0 && r2.bottom > sr.top && r2.top < sr.bottom
                                }
                            }.distinct()
                        } else emptyList()
                        when {
                            bandTexts.isEmpty() -> "Unlabeled switch"
                            bandTexts.size == 1 -> bandTexts[0]
                            else -> {
                                onAmbiguous("switch title candidates: ${bandTexts.joinToString(" / ")}")
                                bandTexts.first()
                            }
                        }
                    }
                }
                addWithState(base, state)
            }
        }
        return out.take(40).joinToString(" | ")
    }

    private fun norm(s: CharSequence?): String =
        s?.toString()?.trim()?.lowercase()
            ?.replace('\u2010', '-')
            ?.replace('\u2011', '-')
            ?.replace('\u2012', '-')
            ?.replace('\u2013', '-')
            ?.replace('\u2212', '-')
            .orEmpty()

    fun tapText(label: String, onLog: (String) -> Unit = {}, exact: Boolean = false): Boolean {
        var raw = label.trim()
        var impliedWantOn: Boolean? = null
        val eqIdx = raw.lastIndexOf('=')
        if (eqIdx > 0) {
            when (raw.substring(eqIdx + 1).trim().lowercase()) {
                "on" -> { impliedWantOn = true; raw = raw.substring(0, eqIdx).trim() }
                "off" -> { impliedWantOn = false; raw = raw.substring(0, eqIdx).trim() }
            }
        }
        val clean = raw
            .removeSuffix(" [on]").removeSuffix(" [off]").trim()
            .removeSuffix(" (switch)").trim()
        val cleanNorm = norm(clean)
        if (cleanNorm.isEmpty()) return false
        val root = rootInActiveWindow ?: run { onLog("tap '$clean': no active window"); return false }
        val nodes = ArrayList<AccessibilityNodeInfo>()
        walk(root) { nodes.add(it); false }
        fun text(n: AccessibilityNodeInfo) = n.text?.toString().orEmpty()
        fun desc(n: AccessibilityNodeInfo) = n.contentDescription?.toString().orEmpty()
        val seen = nodes.mapNotNull { text(it).ifBlank { desc(it) }.takeIf { s -> s.isNotBlank() } }
            .distinct().take(15).joinToString(", ")

        fun clickContainingAncestor(
            start: AccessibilityNodeInfo,
            mustContain: Rect,
            withinBounds: Rect? = null,
        ): Boolean {
            val cr = Rect()
            var cur: AccessibilityNodeInfo? = start
            while (cur != null) {
                if (cur.isClickable) {
                    cur.getBoundsInScreen(cr)
                    val containsTarget = mustContain.isEmpty || cr.contains(mustContain)
                    val insideCard = withinBounds == null || withinBounds.isEmpty || withinBounds.contains(cr)
                    if (containsTarget && insideCard && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true
                    }
                }
                cur = cur.parent
            }
            return false
        }

        fun clickSwitchInRow(sw: AccessibilityNodeInfo, rowBounds: Rect): Boolean {
            if (impliedWantOn != null) {
                val curState = if (sw.isCheckable) sw.isChecked else switchStateOf(sw)
                if (curState == null) {
                    onLog("'$clean' state unknown, tapping")
                } else if (curState == impliedWantOn) {
                    onLog("'$clean' already ${if (impliedWantOn) "on" else "off"}")
                    return true
                }
            }
            val swRect = Rect().also { sw.getBoundsInScreen(it) }
            if (sw.isClickable && sw.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            if (clickContainingAncestor(sw, swRect, withinBounds = rowBounds)) return true
            return sw.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }

        if (cleanNorm == "unlabeled switch" || cleanNorm == "switch") {
            for (sw in nodes.filter { isSwitchNode(it) }) {
                val swRect = Rect().also { sw.getBoundsInScreen(it) }
                if (clickSwitchInRow(sw, swRect)) return true
            }
        }

        val nr = Rect()
        val rr = Rect()
        val sr = Rect()
        fun tryClickMatch(n: AccessibilityNodeInfo): Boolean {
            n.getBoundsInScreen(nr)
            if (isSwitchNode(n)) {
                return clickSwitchInRow(n, nr)
            }
            val row = rowAncestor(n, root, maxSwitches = 1)
            row.getBoundsInScreen(rr)
            if (nr.isEmpty || rr.contains(nr)) {
                val switches = ArrayList<AccessibilityNodeInfo>()
                walk(row) { d ->
                    if (isSwitchNode(d)) {
                        d.getBoundsInScreen(sr)
                        if (rr.isEmpty || rr.contains(sr)) switches.add(d)
                    }
                    false
                }
                if (switches.size == 1 && clickSwitchInRow(switches[0], rr)) return true
            }
            if (clickContainingAncestor(n, nr)) return true
            logOverlapIfDebug(nodes, nr, onLog)
            return false
        }

        val exactMatches = (
            nodes.filter { norm(it.text) == cleanNorm } +
                nodes.filter { norm(it.contentDescription) == cleanNorm }
            ).distinct()
        if (exactMatches.isNotEmpty()) {
            for (n in exactMatches) if (tryClickMatch(n)) return true
            onLog("tap '$clean': no clickable row contains it (section header?) [seen: $seen]")
            return false
        }
        if (exact) {
            onLog("tap failed, no match for '$clean' [seen: $seen]")
            return false
        }

        val fuzzyMatches = (
            nodes.filter { norm(it.text).contains(cleanNorm) } +
                nodes.filter { norm(it.contentDescription).contains(cleanNorm) }
            ).distinct()
        if (fuzzyMatches.isNotEmpty()) {
            for (n in fuzzyMatches) if (tryClickMatch(n)) return true
            onLog("tap '$clean': no clickable row contains it (section header?) [seen: $seen]")
            return false
        }
        onLog("tap failed, no match for '$clean' [seen: $seen]")
        return false
    }

    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        var target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
        if (target == null) walk(root) { n -> if (n.isEditable) { target = n; true } else false }
        target?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) ?: false
    }

    suspend fun scroll(direction: String, onLog: (String) -> Unit = {}): Boolean {
        val root = rootInActiveWindow ?: run { onLog("scroll: failed (no active window)"); return false }
        val forward = direction.lowercase() in setOf("down", "forward", "next", "right")
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        var found = false
        var nodeOk = false
        walk(root) { n ->
            if (n.isScrollable) { found = true; nodeOk = n.performAction(action); true } else false
        }
        if (nodeOk) { onLog("scroll: node ok"); return true }

        val m = resources.displayMetrics
        val x = m.widthPixels / 2f
        val (from, to) = if (forward) m.heightPixels * 0.75f to m.heightPixels * 0.25f
        else m.heightPixels * 0.25f to m.heightPixels * 0.75f
        val path = Path().apply { moveTo(x, from); lineTo(x, to) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 600)).build()
        val failure: String? = suspendCancellableCoroutine { cont ->
            val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    if (cont.isActive) cont.resume(null)
                }
                override fun onCancelled(g: GestureDescription?) {
                    if (cont.isActive) cont.resume("gesture cancelled")
                }
            }, null)
            if (!accepted && cont.isActive) cont.resume("gesture rejected")
        }
        if (failure == null) { onLog("scroll: gesture ok"); return true }
        onLog("scroll: failed (${if (found) "" else "no scrollable node, "}$failure)")
        return false
    }

    fun tapFloatingButton(onLog: (String) -> Unit = {}): Boolean {
        val root = rootInActiveWindow ?: run { onLog("tap ADD_BUTTON: no active window"); return false }
        val m = resources.displayMetrics
        val r = Rect()
        val nodes = ArrayList<AccessibilityNodeInfo>()
        walk(root) { nodes.add(it); false }
        fun clickUp(n: AccessibilityNodeInfo): Boolean {
            var cur: AccessibilityNodeInfo? = n
            while (cur != null) {
                if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                cur = cur.parent
            }
            return false
        }
        val exactAdd = nodes.filter { n ->
            val d = n.contentDescription?.toString().orEmpty()
            d.equals("add timer", ignoreCase = true) || d.equals("add alarm", ignoreCase = true)
        }
        for (n in exactAdd) if (clickUp(n)) return true
        val keys = listOf("add alarm", "add timer", "new alarm", "new timer", "add", "create", "new", "+")
        val byLabel = nodes.filter { n ->
            val s = "${n.text ?: ""} ${n.contentDescription ?: ""}"
            val id = n.viewIdResourceName.orEmpty()
            id.contains("fab", true) || keys.any { s.contains(it, ignoreCase = true) }
        }.sortedBy { n ->
            val s = "${n.text ?: ""} ${n.contentDescription ?: ""}"
            keys.indexOfFirst { s.contains(it, ignoreCase = true) }.let { if (it < 0) keys.size else it }
        }
        for (n in byLabel) if (clickUp(n)) return true
        val corner = nodes.filter { n ->
            n.getBoundsInScreen(r)
            n.isClickable && r.centerX() > m.widthPixels / 2 && r.centerY() > m.heightPixels / 2
        }.sortedByDescending { n -> n.getBoundsInScreen(r); r.centerX() + r.centerY() }
        for (n in corner) if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        val seen = nodes.filter { it.isClickable }.mapNotNull { n ->
            listOfNotNull(
                n.text?.toString()?.takeIf { it.isNotBlank() },
                n.contentDescription?.toString()?.takeIf { it.isNotBlank() },
                n.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() },
            ).joinToString("/").takeIf { it.isNotBlank() }
        }.distinct().take(12).joinToString(", ")
        onLog("tap failed, no floating button found [seen: $seen]")
        return false
    }

    fun tapFirstAlarmTime(onLog: (String) -> Unit = {}): Boolean {
        val root = rootInActiveWindow ?: run { onLog("tap FIRST_ALARM_TIME: no active window"); return false }
        val re = Regex("""\d{1,2}:\d{2}[\s\u202F\u00A0]?(AM|PM)""", RegexOption.IGNORE_CASE)
        var hit: AccessibilityNodeInfo? = null
        walk(root) { n -> if (n.text?.let { re.containsMatchIn(it) } == true) { hit = n; true } else false }
        var cur = hit
        while (cur != null) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
        }
        onLog("tap failed, no alarm time found")
        return false
    }

    fun tapTimeInputMode(onLog: (String) -> Unit = {}): Boolean {
        val root = rootInActiveWindow ?: run { onLog("tap TIME_INPUT_MODE: no active window"); return false }
        val nodes = ArrayList<AccessibilityNodeInfo>()
        walk(root) { nodes.add(it); false }
        nodes.firstOrNull { it.isEditable }?.let { ed ->
            ed.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            return true
        }
        val keys = listOf("text input", "keyboard", "switch to text", "input mode", "type time", "enter time")
        val tiers = listOf(
            nodes.filter {
                val id = it.viewIdResourceName.orEmpty()
                id.contains("timepicker_mode_button", true) || id.contains("toggle_mode", true)
            },
            nodes.filter { n ->
                val s = "${n.text ?: ""} ${n.contentDescription ?: ""}"
                keys.any { s.contains(it, ignoreCase = true) }
            },
        )
        for (tier in tiers) for (n in tier) {
            var cur: AccessibilityNodeInfo? = n
            while (cur != null) {
                if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                cur = cur.parent
            }
        }
        val seen = nodes.filter { it.isClickable }.mapNotNull { n ->
            listOfNotNull(
                n.text?.toString()?.takeIf { it.isNotBlank() },
                n.contentDescription?.toString()?.takeIf { it.isNotBlank() },
                n.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() },
            ).joinToString("/").takeIf { it.isNotBlank() }
        }.distinct().take(12).joinToString(", ")
        onLog("tap failed, no time-input toggle on dialog [seen: $seen]")
        return false
    }

    fun tapTimerCard(label: String, onLog: (String) -> Unit = {}): Boolean {
        val root = rootInActiveWindow ?: run { onLog("tap_timer '$label': no active window"); return false }
        val nodes = ArrayList<AccessibilityNodeInfo>()
        walk(root) { nodes.add(it); false }
        fun text(n: AccessibilityNodeInfo) = n.text?.toString().orEmpty()
        fun desc(n: AccessibilityNodeInfo) = n.contentDescription?.toString().orEmpty()
        val match = nodes.firstOrNull { text(it).contains(label, ignoreCase = true) }
        if (match != null) {
            var card: AccessibilityNodeInfo = match
            repeat(4) {
                val p = card.parent ?: return@repeat
                if (!p.isScrollable) card = p
            }
            val cardRect = Rect().also { card.getBoundsInScreen(it) }
            val cx = cardRect.centerX()
            val cy = cardRect.centerY()
            val candidates = ArrayList<AccessibilityNodeInfo>()
            walk(card) { n ->
                if (n != card && n.isClickable && text(n).isBlank()) candidates.add(n)
                false
            }
            val r = Rect()
            val sorted = candidates.sortedBy { n ->
                n.getBoundsInScreen(r)
                val dx = (r.centerX() - cx).toLong()
                val dy = (r.centerY() - cy).toLong()
                dx * dx + dy * dy
            }
            for (cand in sorted) {
                var cur: AccessibilityNodeInfo? = cand
                while (cur != null && cur != card) {
                    if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                    cur = cur.parent
                }
            }
        }
        val seen = nodes.mapNotNull { text(it).ifBlank { desc(it) }.takeIf { s -> s.isNotBlank() } }
            .distinct().take(15).joinToString(", ")
        onLog("timer card '$label' not found [seen: $seen]")
        return false
    }

    suspend fun captureScreenJpegBase64(onLog: (String) -> Unit = {}): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onLog("screenshot failed: requires API 30+")
            return null
        }
        val executor: Executor = mainExecutor
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, executor, object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hb: HardwareBuffer = screenshot.hardwareBuffer
                        var hwBmp: Bitmap? = null
                        var soft: Bitmap? = null
                        var scaled: Bitmap? = null
                        try {
                            hwBmp = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                            if (hwBmp == null) {
                                onLog("screenshot failed: null hardware bitmap")
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            val rawW = hwBmp.width
                            val rawH = hwBmp.height
                            soft = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                            if (soft == null) {
                                onLog("screenshot failed: software copy failed")
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            val longest = maxOf(soft.width, soft.height)
                            scaled = if (longest > 768) {
                                val s = 768f / longest
                                Bitmap.createScaledBitmap(
                                    soft,
                                    (soft.width * s).toInt().coerceAtLeast(1),
                                    (soft.height * s).toInt().coerceAtLeast(1),
                                    true,
                                )
                            } else soft
                            lastBmpW = scaled.width
                            lastBmpH = scaled.height
                            lastDispW = rawW
                            lastDispH = rawH
                            val out = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
                            val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                            if (cont.isActive) cont.resume(b64)
                        } catch (e: Exception) {
                            onLog("screenshot failed: ${e.message}")
                            if (cont.isActive) cont.resume(null)
                        } finally {
                            if (scaled != null && scaled !== soft) scaled.recycle()
                            soft?.recycle()
                            hwBmp?.recycle()
                            hb.close()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        onLog("screenshot failed: code=$errorCode")
                        if (cont.isActive) cont.resume(null)
                    }
                })
            } catch (e: Exception) {
                onLog("screenshot failed: ${e.message}")
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private suspend fun tapNormalizedXy(nx: Int, ny: Int, onLog: (String) -> Unit): Boolean {
        if (nx !in 0..1000 || ny !in 0..1000) {
            onLog("tap_xy invalid coords ($nx,$ny)")
            return false
        }
        val (dispW, dispH) = if (lastDispW > 0 && lastDispH > 0) {
            lastDispW to lastDispH
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = (getSystemService(WINDOW_SERVICE) as WindowManager).currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = resources.displayMetrics
            m.widthPixels to m.heightPixels
        }
        val bmpW = if (lastBmpW > 0) lastBmpW else dispW
        val bmpH = if (lastBmpH > 0) lastBmpH else dispH
        val bx = (nx / 1000f) * bmpW
        val by = (ny / 1000f) * bmpH
        val px = ((bx * dispW) / bmpW).toInt().coerceIn(0, dispW - 1)
        val py = ((by * dispH) / bmpH).toInt().coerceIn(0, dispH - 1)
        onLog("tap_xy ($nx,$ny) -> ($px,$py) [bmp=${bmpW}x${bmpH} disp=${dispW}x${dispH}]")
        val path = Path().apply {
            moveTo(px.toFloat(), py.toFloat())
            lineTo(px.toFloat(), py.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 100))
            .build()
        return suspendCancellableCoroutine { cont ->
            val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(g: GestureDescription?) {
                    onLog("tap_xy gesture cancelled")
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
            if (!accepted && cont.isActive) {
                onLog("tap_xy gesture rejected")
                cont.resume(false)
            }
        }
    }

    suspend fun quickTile(value: String, onLog: (String) -> Unit = {}): Boolean {
        lastQuickTileStatus = ""
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            onLog("quick_tile failed: requires API 31+")
            return false
        }
        var clean = value.trim()
        var wantOn: Boolean? = null
        val eq = clean.lastIndexOf('=')
        if (eq > 0) {
            when (clean.substring(eq + 1).trim().lowercase()) {
                "on" -> { wantOn = true; clean = clean.substring(0, eq).trim() }
                "off" -> { wantOn = false; clean = clean.substring(0, eq).trim() }
            }
        }
        val primaryNorm = norm(clean)
        if (primaryNorm.isEmpty()) return false
        if (primaryNorm in setOf("wi-fi", "wifi", "internet")) {
            onLog("quick_tile: '$clean' uses panel action, not shade")
            return false
        }
        val primaryCompact = primaryNorm.replace("-", "")
        val terms = TILE_ALIASES[primaryNorm] ?: listOf(primaryNorm)

        if (!performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)) {
            onLog("quick_tile failed: could not open shade")
            return false
        }
        onLog("quick_tile: opened shade")
        try {
            fun collectTree(): Pair<AccessibilityNodeInfo, List<AccessibilityNodeInfo>>? {
                val root = rootInActiveWindow ?: return null
                val list = ArrayList<AccessibilityNodeInfo>()
                walk(root) { list.add(it); false }
                return root to list
            }
            fun seenOf(nodes: List<AccessibilityNodeInfo>): String =
                nodes.mapNotNull { n ->
                    (n.text?.toString().orEmpty().ifBlank { n.contentDescription?.toString().orEmpty() })
                        .takeIf { it.isNotBlank() }
                }.distinct().take(15).joinToString(", ")

            fun findTile(nodes: List<AccessibilityNodeInfo>): Pair<AccessibilityNodeInfo, String>? {
                for (term in terms) {
                    nodes.firstOrNull { norm(it.text) == term }?.let { return it to term }
                    nodes.firstOrNull { norm(it.contentDescription) == term }?.let { return it to term }
                }
                for (term in terms) {
                    nodes.firstOrNull { norm(it.text).contains(term) }?.let { return it to term }
                    nodes.firstOrNull { norm(it.contentDescription).contains(term) }?.let { return it to term }
                }
                return null
            }

            fun clickContaining(node: AccessibilityNodeInfo): Boolean {
                val nr = Rect().also { node.getBoundsInScreen(it) }
                val cr = Rect()
                var cur: AccessibilityNodeInfo? = node
                while (cur != null) {
                    if (cur.isClickable) {
                        cur.getBoundsInScreen(cr)
                        if ((nr.isEmpty || cr.contains(nr)) &&
                            cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        ) return true
                    }
                    cur = cur.parent
                }
                return false
            }

            fun tileContainer(n: AccessibilityNodeInfo): AccessibilityNodeInfo {
                val nr = Rect().also { n.getBoundsInScreen(it) }
                val pr = Rect()
                var cur: AccessibilityNodeInfo? = n
                while (cur != null) {
                    if (cur.isClickable) {
                        cur.getBoundsInScreen(pr)
                        if (nr.isEmpty || pr.contains(nr)) return cur
                    }
                    cur = cur.parent
                }
                return n
            }

            fun readTileTextState(tileNode: AccessibilityNodeInfo): Pair<String?, Boolean?> {
                val box = tileContainer(tileNode)
                val pieces = ArrayList<String>()
                var checkBool: Boolean? = null
                walk(box) { n ->
                    if (checkBool == null) checkBool = switchStateOf(n)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        n.stateDescription?.toString()?.takeIf { it.isNotBlank() }?.let { pieces += it }
                    }
                    n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { pieces += it }
                    n.text?.toString()?.takeIf { it.isNotBlank() }?.let { pieces += it }
                    false
                }
                val joined = pieces.distinct().joinToString(", ")
                val match = STATE_TOKEN_RE.find(joined)
                val tokenBool = when (match?.value?.lowercase()) {
                    "on", "enabled", "connected" -> true
                    "off", "disabled", "not connected", "disconnected" -> false
                    else -> null
                }
                val summary = if (match != null) joined.take(80)
                else checkBool?.let { if (it) "on" else "off" }
                return summary to (checkBool ?: tokenBool)
            }

            suspend fun pollForTile(): Pair<List<AccessibilityNodeInfo>, Pair<AccessibilityNodeInfo, String>?> {
                var last = emptyList<AccessibilityNodeInfo>()
                repeat(10) {
                    delay(300)
                    val (_, nodes) = collectTree() ?: return@repeat
                    last = nodes
                    val hit = findTile(nodes)
                    if (hit != null) return nodes to hit
                }
                return last to null
            }

            var (shadeNodes, found) = pollForTile()
            if (found == null) {
                val tileMarkers = listOf(
                    "airplane mode", "aeroplane mode", "bluetooth", "internet",
                    "wi-fi", "flashlight", "torch", "do not disturb", "location",
                )
                val hasAnyTiles = shadeNodes.any { n ->
                    val s = "${norm(n.text)} ${norm(n.contentDescription)}"
                    tileMarkers.any { s.contains(it) }
                }
                if (!hasAnyTiles) {
                    onLog("quick_tile: expanding shade")
                    performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
                    val polled = pollForTile()
                    shadeNodes = polled.first
                    found = polled.second
                }
            }

            if (found == null) {
                onLog("quick_tile: not found [seen: ${seenOf(shadeNodes)}]")
                return false
            }
            val (matchedNode, matchedTerm) = found
            if (matchedTerm != primaryNorm) {
                onLog("quick_tile '$clean' matched alias '$matchedTerm'")
            }

            val (initialText, _) = readTileTextState(matchedNode)
            if (initialText != null) {
                onLog("quick_tile '$clean' state: $initialText")
            }

            if (!clickContaining(matchedNode)) {
                onLog("quick_tile '$clean' not clickable")
                return false
            }
            onLog("quick_tile '$clean' tapped")

            val targetOn = wantOn
            if (targetOn == null) {
                delay(800)
                val afterText = collectTree()?.second?.let { findTile(it)?.first }?.let { readTileTextState(it).first }
                if (afterText != null) {
                    onLog("quick_tile '$clean' final state: $afterText")
                    lastQuickTileStatus = "state: $afterText"
                } else {
                    onLog("quick_tile '$clean' tapped, state unverified")
                    lastQuickTileStatus = "tapped, state unverified"
                }
                return true
            }

            fun findPanelSwitch(
                root: AccessibilityNodeInfo,
                nodes: List<AccessibilityNodeInfo>,
            ): AccessibilityNodeInfo? {
                val hasPanelCue = nodes.any { n ->
                    val id = n.viewIdResourceName.orEmpty().lowercase()
                    val t = norm(n.text)
                    t == "done" || id.contains("dialog") || id.contains("panel") || id.contains("wifi_toggle")
                }
                val switches = nodes.filter { n ->
                    val cls = n.className?.toString().orEmpty()
                    val isRealSwitch = cls.contains("Switch", true) || cls.contains("Toggle", true)
                    val id = n.viewIdResourceName.orEmpty().lowercase()
                    // Avoid treating quick-settings tiles themselves as panel switches
                    !id.contains("qs_tile") && (hasPanelCue || !id.contains("tile")) &&
                        (n.isCheckable || isRealSwitch)
                }
                if (switches.isEmpty()) return null
                fun matchesTarget(s: String): Boolean {
                    val ns = norm(s)
                    if (ns.isEmpty()) return false
                    return ns == primaryNorm || ns.contains(primaryNorm) ||
                        ns.replace("-", "").contains(primaryCompact)
                }
                val sr = Rect()
                for (sw in switches) {
                    val own = "${sw.text ?: ""} ${sw.contentDescription ?: ""} ${sw.viewIdResourceName?.substringAfterLast('/') ?: ""}"
                    if (matchesTarget(own)) return sw
                    val row = rowAncestor(sw, root, maxSwitches = 1)
                    var rowHit = false
                    walk(row) { d ->
                        if (d != sw && (matchesTarget(d.text?.toString().orEmpty()) ||
                                matchesTarget(d.contentDescription?.toString().orEmpty()))
                        ) {
                            rowHit = true
                            true
                        } else false
                    }
                    if (rowHit) return sw
                    sw.getBoundsInScreen(sr)
                    if (sr.height() > 0) {
                        val bandHit = nodes.any { d ->
                            d != sw && matchesTarget(d.text?.toString().orEmpty()) &&
                                Rect().also { d.getBoundsInScreen(it) }.let { r2 ->
                                    r2.height() > 0 && r2.bottom > sr.top && r2.top < sr.bottom
                                }
                        }
                        if (bandHit) return sw
                    }
                }
                return if (hasPanelCue && switches.size == 1) switches[0] else null
            }

            var panelSwitch: AccessibilityNodeInfo? = null
            delay(350)
            repeat(7) {
                val pair = collectTree()
                if (pair != null) {
                    panelSwitch = findPanelSwitch(pair.first, pair.second)
                    if (panelSwitch != null) return@repeat
                }
                delay(250)
            }

            val wantWord = if (targetOn) "on" else "off"
            val sw = panelSwitch
            if (sw != null) {
                onLog("quick_tile: panel opened for '$clean'")
                val curChecked = if (sw.isCheckable) sw.isChecked else (switchStateOf(sw) ?: sw.isChecked)
                if (curChecked == targetOn) {
                    onLog("quick_tile '$clean' already $wantWord")
                    lastQuickTileStatus = "already $wantWord"
                } else {
                    val clicked = (sw.isClickable && sw.performAction(AccessibilityNodeInfo.ACTION_CLICK)) ||
                        clickContaining(sw) ||
                        sw.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (!clicked) {
                        onLog("quick_tile '$clean' panel switch not clickable")
                        return false
                    }
                    onLog("quick_tile '$clean' set $wantWord")
                    lastQuickTileStatus = "set $wantWord"
                }
                delay(800)
                val finalSw = collectTree()?.let { findPanelSwitch(it.first, it.second) }
                val finalChecked = finalSw?.let { if (it.isCheckable) it.isChecked else switchStateOf(it) }
                if (finalChecked != null) {
                    onLog("quick_tile '$clean' final state: ${if (finalChecked) "on" else "off"}")
                    lastQuickTileStatus = "state: ${if (finalChecked) "on" else "off"}"
                } else {
                    onLog("quick_tile '$clean' final state: $wantWord")
                }
                return true
            }

            // Strict direct-toggle fallback when no detail panel appeared after 2s poll
            val latestNodes = collectTree()?.second.orEmpty()
            val tileAfter = findTile(latestNodes)?.first
            if (tileAfter == null) {
                onLog("quick_tile: not found [seen: ${seenOf(latestNodes)}]")
                return false
            }
            val (afterSummary, afterBool) = readTileTextState(tileAfter)
            if (afterBool != null && afterBool == targetOn) {
                onLog("quick_tile '$clean' final state: ${afterSummary ?: wantWord}")
                lastQuickTileStatus = "state: $wantWord"
                return true
            }
            onLog("quick_tile '$clean' state unverified [seen: ${seenOf(latestNodes)}]")
            return false
        } finally {
            withContext(NonCancellable) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(400)
                if (rootInActiveWindow?.packageName?.toString() == "com.android.systemui") {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
            }
        }
    }

    data class PanelResult(val ok: Boolean, val verifiedState: Boolean?)

    suspend fun home(onLog: (String) -> Unit = {}): Boolean {
        val ok = performGlobalAction(GLOBAL_ACTION_HOME)
        delay(800)
        onLog(if (ok) "home: ok" else "home: failed")
        return ok
    }

    suspend fun openPanel(value: String, onLog: (String) -> Unit = {}): PanelResult {
        lastQuickTileStatus = ""
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onLog("panel: not supported on this device")
            return PanelResult(false, null)
        }
        var clean = value.trim()
        var wantOn: Boolean? = null
        val eq = clean.lastIndexOf('=')
        if (eq > 0) {
            when (clean.substring(eq + 1).trim().lowercase()) {
                "on" -> { wantOn = true; clean = clean.substring(0, eq).trim() }
                "off" -> { wantOn = false; clean = clean.substring(0, eq).trim() }
            }
        }
        val key = norm(clean)
        val (panelName, actionStr) = when (key) {
            "wifi", "wi-fi" -> "wifi" to Settings.Panel.ACTION_WIFI
            "internet" -> "internet" to Settings.Panel.ACTION_INTERNET_CONNECTIVITY
            else -> {
                onLog("panel: unknown panel '$clean'")
                return PanelResult(false, null)
            }
        }
        try {
            startActivity(Intent(actionStr).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            onLog("panel: not supported on this device")
            return PanelResult(false, null)
        }
        onLog("panel: opened $panelName")
        try {
            fun collectTree(): Pair<AccessibilityNodeInfo, List<AccessibilityNodeInfo>>? {
                val root = rootInActiveWindow ?: return null
                val list = ArrayList<AccessibilityNodeInfo>()
                walk(root) { list.add(it); false }
                return root to list
            }
            fun matchesWifi(s: CharSequence?): Boolean {
                val ns = norm(s)
                return ns.contains("wi-fi") || ns.replace("-", "").contains("wifi")
            }
            fun findWifiSwitch(
                root: AccessibilityNodeInfo,
                nodes: List<AccessibilityNodeInfo>,
            ): AccessibilityNodeInfo? {
                val switches = nodes.filter { n ->
                    n.isCheckable || n.className?.toString()?.contains("Switch", ignoreCase = true) == true
                }
                if (switches.isEmpty()) return null
                for (sw in switches) {
                    if (matchesWifi(sw.text) || matchesWifi(sw.contentDescription) ||
                        matchesWifi(sw.viewIdResourceName?.substringAfterLast('/'))
                    ) return sw
                    val row = rowAncestor(sw, root, maxSwitches = 1)
                    var hit = false
                    walk(row) { d ->
                        if (d != sw && (matchesWifi(d.text) || matchesWifi(d.contentDescription))) {
                            hit = true
                            true
                        } else false
                    }
                    if (hit) return sw
                }
                return if (switches.size == 1) switches[0] else null
            }

            delay(800)
            var latestNodes = emptyList<AccessibilityNodeInfo>()
            var sw: AccessibilityNodeInfo? = null
            repeat(4) { attempt ->
                if (attempt > 0) delay(250)
                val pair = collectTree() ?: return@repeat
                latestNodes = pair.second
                sw = findWifiSwitch(pair.first, pair.second)
                if (sw != null) return@repeat
            }

            val targetSwitch = sw
            if (targetSwitch == null) {
                val seen = latestNodes.mapNotNull { n ->
                    (n.text?.toString().orEmpty().ifBlank { n.contentDescription?.toString().orEmpty() })
                        .takeIf { it.isNotBlank() }
                }.distinct().take(15).joinToString(", ")
                onLog("panel: no switch [seen: $seen]")
                return PanelResult(false, null)
            }

            fun clickContaining(node: AccessibilityNodeInfo): Boolean {
                val nr = Rect().also { node.getBoundsInScreen(it) }
                val cr = Rect()
                var cur: AccessibilityNodeInfo? = node
                while (cur != null) {
                    if (cur.isClickable) {
                        cur.getBoundsInScreen(cr)
                        if ((nr.isEmpty || cr.contains(nr)) &&
                            cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        ) return true
                    }
                    cur = cur.parent
                }
                return false
            }

            val curChecked = if (targetSwitch.isCheckable) targetSwitch.isChecked
            else (switchStateOf(targetSwitch) ?: targetSwitch.isChecked)
            val targetOn = wantOn ?: !curChecked
            val wantWord = if (targetOn) "on" else "off"

            if (wantOn != null && curChecked == wantOn) {
                onLog("panel: Wi-Fi already $wantWord")
                lastQuickTileStatus = "already $wantWord"
                return PanelResult(true, curChecked)
            }

            val clicked = (targetSwitch.isClickable &&
                targetSwitch.performAction(AccessibilityNodeInfo.ACTION_CLICK)) ||
                clickContaining(targetSwitch) ||
                targetSwitch.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!clicked) {
                onLog("panel: switch not clickable")
                return PanelResult(false, null)
            }
            onLog("panel: Wi-Fi set $wantWord")
            lastQuickTileStatus = "set $wantWord"

            delay(800)
            var afterChecked = collectTree()?.let { findWifiSwitch(it.first, it.second) }?.let {
                if (it.isCheckable) it.isChecked else switchStateOf(it)
            }
            if (wantOn != null && afterChecked != null && afterChecked != wantOn) {
                delay(400)
                afterChecked = collectTree()?.let { findWifiSwitch(it.first, it.second) }?.let {
                    if (it.isCheckable) it.isChecked else switchStateOf(it)
                }
            }
            if (afterChecked != null) {
                val finalWord = if (afterChecked) "on" else "off"
                onLog("panel: Wi-Fi state $finalWord")
                lastQuickTileStatus = "state: $finalWord"
            }
            return PanelResult(true, afterChecked)
        } finally {
            withContext(NonCancellable) {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
        }
    }

    suspend fun execute(action: String, value: String, onLog: (String) -> Unit): Boolean = when (action) {
        "tap" -> when (value) {
            "ADD_BUTTON" -> tapFloatingButton(onLog)
            "FIRST_ALARM_TIME" -> tapFirstAlarmTime(onLog)
            "TIME_INPUT_MODE" -> tapTimeInputMode(onLog)
            else -> if (value.startsWith("=")) tapText(value.drop(1), onLog, exact = true) else tapText(value, onLog)
        }
        "panel" -> openPanel(value, onLog).ok
        "quick_tile" -> quickTile(value, onLog)
        "tap_xy" -> {
            val parts = value.split(',')
            val x = parts.getOrNull(0)?.trim()?.toIntOrNull()
            val y = parts.getOrNull(1)?.trim()?.toIntOrNull()
            if (x == null || y == null) {
                onLog("tap_xy invalid value '$value'")
                false
            } else tapNormalizedXy(x, y, onLog)
        }
        "tap_timer" -> tapTimerCard(value, onLog)
        "type" -> typeText(value)
        "open" -> openApp(value, onLog)
        "scroll" -> scroll(value, onLog)
        "back" -> back()
        "home" -> home(onLog)
        "wait" -> { delay(1000); true }
        else -> false
    }
    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun openApp(target: String, onLog: (String) -> Unit = {}): Boolean {
        val pm = packageManager
        val pkg = if (pm.getLaunchIntentForPackage(target) != null) target
        else pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        ).firstOrNull { it.loadLabel(pm).toString().equals(target, ignoreCase = true) }
            ?.activityInfo?.packageName
        if (pkg == null) { onLog("open failed: no app matches '$target'"); return false }
        val intent = pm.getLaunchIntentForPackage(pkg) ?: run {
            onLog("open failed: no launch intent for '$pkg'"); return false
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        return true
    }
}