package com.xiaobao.desk.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import kotlin.math.hypot

class NoSwipeCloseDrawerLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : DrawerLayout(context, attrs, defStyleAttr) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(10f)
    private var scrimDownX = 0f
    private var scrimDownY = 0f
    private var scrimTapActive = false

    fun findEndDrawer(): View? {
        val absEnd = Gravity.getAbsoluteGravity(GravityCompat.END, layoutDirection)
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val lp = child.layoutParams as? LayoutParams ?: continue
            val absGrav = Gravity.getAbsoluteGravity(lp.gravity, layoutDirection)
            if ((absGrav and Gravity.HORIZONTAL_GRAVITY_MASK) == absEnd) {
                return child
            }
        }
        return null
    }

    fun closeEndDrawer() {
        setDrawerLockMode(LOCK_MODE_UNLOCKED, GravityCompat.END)
        closeDrawer(GravityCompat.END)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (isDrawerOpen(GravityCompat.END)) {
            val drawer = findEndDrawer()
            if (drawer != null) {
                if (ev.x >= drawer.left.toFloat() && ev.x <= drawer.right.toFloat()) {
                    scrimTapActive = false
                    return false
                }
                if (ev.actionMasked == MotionEvent.ACTION_DOWN && ev.x < drawer.left.toFloat()) {
                    scrimDownX = ev.x
                    scrimDownY = ev.y
                    scrimTapActive = true
                    return true
                }
            }
        } else {
            scrimTapActive = false
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (isDrawerOpen(GravityCompat.END) && scrimTapActive) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> return true
                MotionEvent.ACTION_UP -> {
                    val drawerLeft = findEndDrawer()?.left?.toFloat() ?: Float.MAX_VALUE
                    val dist = hypot(ev.x - scrimDownX, ev.y - scrimDownY)
                    scrimTapActive = false
                    if (ev.x < drawerLeft && dist <= touchSlop * 3f) {
                        closeEndDrawer()
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    scrimTapActive = false
                    return true
                }
            }
        }
        return super.onTouchEvent(ev)
    }
}
