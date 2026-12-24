package android.view

import android.content.Context

/** Stand-ins for the Android view classes: they let UI-touching plugins load and answer their non-UI calls on a PC; nothing is drawn. */
open class View(val ctx: Context? = null) {
    interface OnClickListener { fun onClick(v: View?) }
    interface OnTouchListener { fun onTouch(v: View?, e: MotionEvent?): Boolean }
    interface OnFocusChangeListener { fun onFocusChange(v: View?, hasFocus: Boolean) }
    interface OnLongClickListener { fun onLongClick(v: View?): Boolean }
    open fun getContext(): Context? = ctx
    open fun setOnClickListener(l: OnClickListener?) {}
    open fun setOnTouchListener(l: OnTouchListener?) {}
    open fun setOnFocusChangeListener(l: OnFocusChangeListener?) {}
    open fun setOnLongClickListener(l: OnLongClickListener?) {}
    open fun setVisibility(v: Int) {}
    open fun getVisibility(): Int = 8
    open fun setLayoutParams(p: ViewGroup.LayoutParams?) {}
    open fun getLayoutParams(): ViewGroup.LayoutParams? = null
    open fun getParent(): ViewParent? = null
    open fun post(r: Runnable): Boolean { r.run(); return true }
    open fun dispatchTouchEvent(e: MotionEvent?): Boolean = false
    open fun getWidth(): Int = 0
    open fun getHeight(): Int = 0
    open fun requestFocus(): Boolean = false
    open fun setAlpha(a: Float) {}
    open fun setId(id: Int) {}
    open fun setBackgroundColor(c: Int) {}
    open fun setBackground(d: android.graphics.drawable.Drawable?) {}
    open fun setPadding(l: Int, t: Int, r: Int, b: Int) {}
    open fun setEnabled(e: Boolean) {}
    open fun setFocusable(f: Boolean) {}
    open fun setClickable(f: Boolean) {}
    open fun setTag(t: Any?) {}
    open fun setTranslationX(x: Float) {}
    open fun setTranslationY(y: Float) {}
    companion object { const val VISIBLE = 0; const val INVISIBLE = 4; const val GONE = 8 }
}
interface ViewParent { fun requestDisallowInterceptTouchEvent(d: Boolean) {} }
open class ViewGroup(ctx: Context? = null) : View(ctx) {
    open class LayoutParams(var width: Int = 0, var height: Int = 0) {
        companion object { const val MATCH_PARENT = -1; const val WRAP_CONTENT = -2 }
    }
    open fun addView(v: View?) {}
    open fun addView(v: View?, p: LayoutParams?) {}
    open fun removeView(v: View?) {}
    open fun removeAllViews() {}
    open fun getChildCount(): Int = 0
}
class MotionEvent {
    companion object {
        const val ACTION_DOWN = 0; const val ACTION_UP = 1; const val ACTION_MOVE = 2; const val ACTION_CANCEL = 3
        @JvmStatic fun obtain(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float, meta: Int): MotionEvent = MotionEvent()
    }
    fun recycle() {}
}
open class Window {
    open fun setLayout(w: Int, h: Int) {}
    open fun setBackgroundDrawable(d: android.graphics.drawable.Drawable?) {}
    open fun setBackgroundDrawableResource(r: Int) {}
    open fun addFlags(f: Int) {}
    open fun clearFlags(f: Int) {}
    open fun setFlags(f: Int, m: Int) {}
    open fun setGravity(g: Int) {}
    open fun setDimAmount(a: Float) {}
    open fun getDecorView(): View? = null
    open fun setAttributes(a: WindowManager.LayoutParams?) {}
    open fun getAttributes(): WindowManager.LayoutParams = WindowManager.LayoutParams()
}
interface WindowManager {
    open class LayoutParams(width: Int = 0, height: Int = 0) : ViewGroup.LayoutParams(width, height) {
        @JvmField var flags: Int = 0
        @JvmField var gravity: Int = 0
        @JvmField var x: Int = 0
        @JvmField var y: Int = 0
        companion object { const val FLAG_NOT_FOCUSABLE = 8; const val FLAG_NOT_TOUCHABLE = 16; const val FLAG_LAYOUT_NO_LIMITS = 512 }
    }
}
