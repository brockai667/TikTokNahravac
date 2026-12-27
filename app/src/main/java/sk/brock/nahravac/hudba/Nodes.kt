package sk.brock.nahravac.hudba

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import sk.brock.nahravac.hudba.logic.Box
import sk.brock.nahravac.hudba.logic.ScreenText

/** Čítanie stromu služby dostupnosti (prevzaté a skrátené z pôvodného nahrávača). */
object Nodes {
    private const val MAX_NODES = 3_000
    private const val MAX_DEPTH = 50

    fun screenSize(ctx: Context): Point {
        val p = Point()
        try {
            @Suppress("DEPRECATION")
            ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
        } catch (e: Exception) {
            // nižšie záloha z displayMetrics
        }
        if (p.x <= 0 || p.y <= 0) {
            val m = ctx.resources.displayMetrics
            p.set(m.widthPixels, m.heightPixels)
        }
        return p
    }

    fun frontPackage(service: AccessibilityService): String? = try {
        service.rootInActiveWindow?.packageName?.toString()
    } catch (e: Exception) {
        null
    }

    /** Je na obrazovke plávajúca karta appky [pkg]? Pôvodný nahrávač ju ukazuje počas celého svojho behu. */
    fun cardOf(service: AccessibilityService, pkg: String): Boolean = try {
        service.windows.any {
            it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && it.root?.packageName?.toString() == pkg
        }
    } catch (e: Exception) {
        false
    }

    private fun roots(service: AccessibilityService, pkg: String): List<AccessibilityNodeInfo> {
        val all = try {
            service.windows.mapNotNull { it.root }.filter { it.packageName?.toString() == pkg }
        } catch (e: Exception) {
            emptyList<AccessibilityNodeInfo>()
        }
        if (all.isNotEmpty()) return all
        val active = try {
            service.rootInActiveWindow
        } catch (e: Exception) {
            null
        }
        return if (active != null && active.packageName?.toString() == pkg) listOf(active) else emptyList()
    }

    /** Uzly okien balíka [pkg], každý obnovený (bez vyrovnávacej pamäte), v poradí stromu. */
    fun appNodes(service: AccessibilityService, pkg: String): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        for (root in roots(service, pkg)) walk(root, 0, out)
        return out
    }

    /** Podstrom uzla vrátane neho. */
    fun subtree(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        walk(node, 0, out)
        return out
    }

    private fun walk(node: AccessibilityNodeInfo, depth: Int, out: MutableList<AccessibilityNodeInfo>) {
        if (out.size >= MAX_NODES || depth > MAX_DEPTH) return
        val alive = try {
            node.refresh()
        } catch (e: Exception) {
            false
        }
        if (!alive) return
        out.add(node)
        for (i in 0 until node.childCount) {
            val child = try {
                node.getChild(i)
            } catch (e: Exception) {
                null
            } ?: continue
            walk(child, depth + 1, out)
        }
    }

    fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also { node.getBoundsInScreen(it) }

    fun box(r: Rect): Box = Box(r.left, r.top, r.right, r.bottom)

    fun label(node: AccessibilityNodeInfo): String =
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: node.contentDescription?.toString()?.trim().orEmpty()

    fun clickableAncestor(node: AccessibilityNodeInfo, maxUp: Int = 6): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var up = 0
        while (current != null && up <= maxUp) {
            if (current.isClickable) return current
            current = try {
                current.parent
            } catch (e: Exception) {
                null
            }
            up++
        }
        return null
    }

    fun screenText(node: AccessibilityNodeInfo): ScreenText = ScreenText(
        text = node.text?.toString(),
        desc = node.contentDescription?.toString(),
        id = node.viewIdResourceName,
        box = box(bounds(node)),
        row = clickableAncestor(node)?.let { box(bounds(it)) },
        editable = node.isEditable,
    )

    /** Po prebudení obrazovky býva zoznam okien starý: sledovanie okien sa vypne a zapne. */
    fun reload(service: AccessibilityService) {
        setTracking(service, false)
        SystemClock.sleep(300)
        setTracking(service, true)
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                service.clearCache()
            } catch (e: Exception) {
            }
        }
        SystemClock.sleep(500)
    }

    private fun setTracking(service: AccessibilityService, on: Boolean) {
        val flag = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        try {
            val info: AccessibilityServiceInfo = service.serviceInfo ?: return
            info.flags = if (on) (info.flags or flag) else (info.flags and flag.inv())
            service.serviceInfo = info
        } catch (e: Exception) {
        }
    }
}
