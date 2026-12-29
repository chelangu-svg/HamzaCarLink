package fakecarwith

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.View

/** 谷歌地图的替身：单实例、四角不同颜色、触摸处画白块。 */
class FakeMapsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(object : View(this) {
            var mark: Pair<Float, Float>? = null
            val p = Paint()
            override fun onDraw(c: Canvas) {
                val w = width / 2f; val h = height / 2f
                p.color = Color.RED; c.drawRect(0f, 0f, w, h, p)
                p.color = Color.GREEN; c.drawRect(w, 0f, 2 * w, h, p)
                p.color = Color.BLUE; c.drawRect(0f, h, w, 2 * h, p)
                p.color = Color.DKGRAY; c.drawRect(w, h, 2 * w, 2 * h, p)
                mark?.let { (x, y) -> p.color = Color.WHITE; c.drawRect(x - 30, y - 30, x + 30, y + 30, p) }
                postInvalidateOnAnimation()
            }
            override fun onTouchEvent(e: MotionEvent): Boolean {
                Log.i("FakeMaps", "touch ${e.actionMasked} n=${e.pointerCount} ${e.x},${e.y} display=${display.displayId}")
                mark = e.x to e.y
                return true
            }
        })
    }
}
