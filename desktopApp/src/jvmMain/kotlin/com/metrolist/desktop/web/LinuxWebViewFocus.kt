package com.metrolist.desktop.web

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.NativeLongByReference
import com.sun.jna.ptr.PointerByReference
import java.awt.Window
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import javax.swing.Timer

private const val GDK_FOCUS_CHANGE = 12
private const val FOCUS_POLL_MS = 300
private const val MAX_TREE_DEPTH = 64

internal object LinuxWebViewFocus {
    @Suppress("FunctionName")
    private interface Gdk : Library {
        fun gdk_display_get_default(): Pointer?

        fun gdk_x11_display_get_xdisplay(display: Pointer): Pointer

        fun gdk_x11_window_get_xid(window: Pointer): NativeLong

        fun gdk_event_new(type: Int): Pointer

        fun gdk_event_free(event: Pointer)

        fun g_object_ref(instance: Pointer): Pointer
    }

    @Suppress("FunctionName")
    private interface Gtk : Library {
        fun gtk_window_list_toplevels(): Pointer?

        fun gtk_widget_get_window(widget: Pointer): Pointer?

        fun gtk_window_is_active(window: Pointer): Int

        fun gtk_widget_send_focus_change(
            widget: Pointer,
            event: Pointer,
        ): Int

        fun g_list_free(list: Pointer)
    }

    @Suppress("FunctionName")
    private interface X11 : Library {
        fun XGetInputFocus(
            display: Pointer,
            focus: NativeLongByReference,
            revertTo: IntByReference,
        ): Int

        fun XQueryTree(
            display: Pointer,
            window: NativeLong,
            root: NativeLongByReference,
            parent: NativeLongByReference,
            children: PointerByReference,
            count: IntByReference,
        ): Int

        fun XFree(data: Pointer): Int
    }

    private val gdk by lazy { Native.load("gdk-3", Gdk::class.java) }
    private val gtk by lazy { Native.load("gtk-3", Gtk::class.java) }
    private val x11 by lazy { Native.load("X11", X11::class.java) }

    fun attach(window: Window): () -> Unit {
        val listener =
            object : WindowFocusListener {
                override fun windowGainedFocus(event: WindowEvent) = sync(window)

                override fun windowLostFocus(event: WindowEvent) = sync(window)
            }
        val timer = Timer(FOCUS_POLL_MS) { sync(window) }
        window.addWindowFocusListener(listener)
        timer.start()
        return {
            timer.stop()
            window.removeWindowFocusListener(listener)
        }
    }

    private fun sync(window: Window) {
        if (!window.isDisplayable) return
        val host = Native.getComponentID(window)
        if (host == 0L) return
        dispatchToGtk { runCatching { syncHostedWebViews(host) } }
    }

    private fun syncHostedWebViews(host: Long) {
        val display = gdk.gdk_display_get_default() ?: return
        val xDisplay = gdk.gdk_x11_display_get_xdisplay(display)
        val focused = NativeLongByReference()
        x11.XGetInputFocus(xDisplay, focused, IntByReference())
        val toplevels = gtk.gtk_window_list_toplevels() ?: return
        try {
            var node: Pointer? = toplevels
            while (node != null) {
                val widget = node.getPointer(0)
                val gdkWindow = widget?.let(gtk::gtk_widget_get_window)
                if (widget != null && gdkWindow != null) {
                    val xid = gdk.gdk_x11_window_get_xid(gdkWindow).toLong()
                    if (isWithin(xDisplay, xid, host)) {
                        val active = isWithin(xDisplay, focused.value.toLong(), xid)
                        if ((gtk.gtk_window_is_active(widget) != 0) != active) sendFocusChange(widget, gdkWindow, active)
                    }
                }
                node = node.getPointer(Native.POINTER_SIZE.toLong())
            }
        } finally {
            gtk.g_list_free(toplevels)
        }
    }

    private fun sendFocusChange(
        widget: Pointer,
        gdkWindow: Pointer,
        active: Boolean,
    ) {
        val event = gdk.gdk_event_new(GDK_FOCUS_CHANGE)
        event.setPointer(Native.POINTER_SIZE.toLong(), gdk.g_object_ref(gdkWindow))
        event.setByte(Native.POINTER_SIZE * 2L, 1)
        event.setShort(Native.POINTER_SIZE * 2L + 2L, if (active) 1 else 0)
        gtk.gtk_widget_send_focus_change(widget, event)
        gdk.gdk_event_free(event)
    }

    private fun isWithin(
        xDisplay: Pointer,
        window: Long,
        ancestor: Long,
    ): Boolean {
        var current = window
        repeat(MAX_TREE_DEPTH) {
            if (current == ancestor) return true
            if (current <= 1L) return false
            val root = NativeLongByReference()
            val parent = NativeLongByReference()
            val children = PointerByReference()
            if (x11.XQueryTree(xDisplay, NativeLong(current), root, parent, children, IntByReference()) == 0) return false
            children.value?.let(x11::XFree)
            if (current == root.value.toLong()) return false
            current = parent.value.toLong()
        }
        return false
    }
}
