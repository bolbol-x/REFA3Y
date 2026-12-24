package android.app

import android.content.Context
import android.view.Window

open class Dialog(val ctx: Context? = null) {
    open fun show() {}
    open fun dismiss() {}
    open fun hide() {}
    open fun cancel() {}
    open fun isShowing(): Boolean = false
    open fun setCancelable(f: Boolean) {}
    open fun setCanceledOnTouchOutside(f: Boolean) {}
    open fun setContentView(v: android.view.View?) {}
    open fun getWindow(): Window? = Window()
}
