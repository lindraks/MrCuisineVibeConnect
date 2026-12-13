package app.toque.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import app.toque.core.i18n.tr

/*
 * Appuis plus sûrs sur l'écran du robot (0.9.20).
 *
 * 1. Défilement : un doigt qui tremble de quelques pixels faisait démarrer un défilement qui annulait le
 *    clic. Les listes ne prennent la main qu'après un vrai glissé. Idée et code de [TapGuard] repris du
 *    fork « Bae best bae cuisine » de rhaiza93 (licence MIT), lui-même dérivé de Toque.
 * 2. Appuis à côté : près des bords (cadre en plastique, dalle moins précise), le doigt tombe souvent
 *    juste à côté du bouton. Un appui qui ne touche aucun élément cliquable est rapproché du plus proche,
 *    s'il est assez près : [TouchAssist].
 */

/** Laisse passer l'appui au bouton tant que le doigt n'a pas glissé de plus de [slop] pixels. */
class TapGuard(private val slop: Int) {
    private var x = 0f
    private var y = 0f

    fun allows(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) { x = ev.x; y = ev.y; return true }
        if (ev.actionMasked != MotionEvent.ACTION_MOVE) return true
        return Math.abs(ev.x - x) > slop || Math.abs(ev.y - y) > slop
    }
}

class TapScrollView(c: Context) : ScrollView(c) {
    private val guard = TapGuard(Ui.u(22))
    override fun onInterceptTouchEvent(ev: MotionEvent) = guard.allows(ev) && super.onInterceptTouchEvent(ev)
}

class TapHScrollView(c: Context) : HorizontalScrollView(c) {
    private val guard = TapGuard(Ui.u(22))
    override fun onInterceptTouchEvent(ev: MotionEvent) = guard.allows(ev) && super.onInterceptTouchEvent(ev)
}

class TapGridView(c: Context) : GridView(c) {
    private val guard = TapGuard(Ui.u(22))
    override fun onInterceptTouchEvent(ev: MotionEvent) = guard.allows(ev) && super.onInterceptTouchEvent(ev)
}

/**
 * Rapproche un appui raté de l'élément cliquable le plus proche. Le décalage est choisi au contact
 * (ACTION_DOWN) puis appliqué à tout le geste, ce qui ne change rien à un glissé.
 */
class TouchAssist(private val root: () -> View?) {
    private var dx = 0f
    private var dy = 0f
    /** Nombre d'appuis rattrapés depuis le démarrage (affiché dans l'écran de test). */
    var rescued = 0
        private set

    fun adjust(ev: MotionEvent) {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            dx = 0f; dy = 0f
            val r = root() ?: return
            val x = ev.rawX.toInt()
            val y = ev.rawY.toInt()
            val targets = ArrayList<Pair<View, Rect>>()
            collect(r, targets)
            if (targets.isEmpty() || targets.any { it.second.contains(x, y) }) return
            val w = r.width
            val h = r.height
            val edge = Ui.u(70)
            val nearEdge = x < edge || y < edge || x > w - edge || y > h - edge
            val reach = if (nearEdge) Ui.u(46) else Ui.u(24)
            var best: Rect? = null
            var bestD = Int.MAX_VALUE
            for ((_, rect) in targets) {
                val ddx = if (x < rect.left) rect.left - x else if (x > rect.right) x - rect.right else 0
                val ddy = if (y < rect.top) rect.top - y else if (y > rect.bottom) y - rect.bottom else 0
                val d = Math.max(ddx, ddy)
                if (d < bestD) { bestD = d; best = rect }
            }
            val b = best ?: return
            if (bestD > reach) return
            val inset = Math.min(Ui.u(6), Math.min(b.width(), b.height()) / 3)
            val tx = Math.max(b.left + inset, Math.min(x, b.right - inset))
            val ty = Math.max(b.top + inset, Math.min(y, b.bottom - inset))
            dx = (tx - x).toFloat()
            dy = (ty - y).toFloat()
            rescued++
        }
        if (dx != 0f || dy != 0f) ev.offsetLocation(dx, dy)
    }

    private fun collect(v: View, out: ArrayList<Pair<View, Rect>>) {
        if (v.visibility != View.VISIBLE || v.alpha < 0.05f) return
        if ((v.isClickable || v.isLongClickable) && v.isEnabled) {
            val rect = Rect()
            if (v.getGlobalVisibleRect(rect) && rect.width() > 0 && rect.height() > 0) out += v to rect
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i), out)
    }
}

/**
 * Test des appuis (Réglages › Outils) : chaque appui laisse un point ; des cibles aux quatre coins et au
 * milieu des bords montrent si l'écran est décalé près du cadre.
 */
class TouchTestScreen(a: MainActivity) : Screen(a) {
    override val title = tr("Test des appuis")

    override fun build(): View {
        val root = FrameLayout(c)
        root.addView(Board(c), FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
        return root
    }

    private inner class Board(c: Context) : View(c) {
        private val touches = ArrayList<FloatArray>()
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Ui.uf(2f); color = Ui.TEXT2 }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.TEXT2; textSize = Ui.uf(20f) }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                touches += floatArrayOf(e.x, e.y)
                if (touches.size > 60) touches.removeAt(0)
                invalidate()
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            val m = Ui.uf(34f)
            val r = Ui.uf(22f)
            val w = width.toFloat()
            val h = height.toFloat()
            for ((x, y) in listOf(m to m, w / 2 to m, w - m to m, m to h / 2, w - m to h / 2, m to h - m, w / 2 to h - m, w - m to h - m)) {
                canvas.drawCircle(x, y, r, ring)
                canvas.drawLine(x - r / 2, y, x + r / 2, y, ring); canvas.drawLine(x, y - r / 2, x, y + r / 2, ring)
            }
            canvas.drawText(tr("Touchez le centre de chaque cible : le point montre où l'écran a senti le doigt."), Ui.uf(90f), h / 2 - Ui.uf(14f), text)
            canvas.drawText(tr("Appuis rattrapés près d'un bouton depuis le démarrage : %d", a.touchRescued()), Ui.uf(90f), h / 2 + Ui.uf(20f), text)
            for (t in touches) canvas.drawCircle(t[0], t[1], Ui.uf(7f), dot)
        }
    }
}
