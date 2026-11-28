package com.remotepc

import android.view.KeyEvent

/** Windows virtual-key codes, plus a mapping from Android key events. */
object VK {
    const val BACK = 0x08
    const val TAB = 0x09
    const val RETURN = 0x0D
    const val SHIFT = 0x10
    const val CONTROL = 0x11
    const val MENU = 0x12      // Alt
    const val ESCAPE = 0x1B
    const val SPACE = 0x20
    const val PRIOR = 0x21     // Page Up
    const val NEXT = 0x22      // Page Down
    const val END = 0x23
    const val HOME = 0x24
    const val LEFT = 0x25
    const val UP = 0x26
    const val RIGHT = 0x27
    const val DOWN = 0x28
    const val INSERT = 0x2D
    const val DELETE = 0x2E
    const val LWIN = 0x5B

    const val F1 = 0x70
    const val F4 = 0x73
    const val F5 = 0x74
    const val F11 = 0x7A

    /**
     * Android key event -> Windows VK, for the keys a soft keyboard reports as
     * key events rather than as text. Printable characters deliberately are not
     * listed: they go through [Proto.text] as Unicode so the host keyboard
     * layout is irrelevant.
     */
    fun fromAndroid(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_DEL -> BACK
        KeyEvent.KEYCODE_FORWARD_DEL -> DELETE
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> RETURN
        KeyEvent.KEYCODE_TAB -> TAB
        KeyEvent.KEYCODE_ESCAPE -> ESCAPE
        KeyEvent.KEYCODE_DPAD_LEFT -> LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> RIGHT
        KeyEvent.KEYCODE_DPAD_UP -> UP
        KeyEvent.KEYCODE_DPAD_DOWN -> DOWN
        KeyEvent.KEYCODE_MOVE_HOME -> HOME
        KeyEvent.KEYCODE_MOVE_END -> END
        KeyEvent.KEYCODE_PAGE_UP -> PRIOR
        KeyEvent.KEYCODE_PAGE_DOWN -> NEXT
        KeyEvent.KEYCODE_INSERT -> INSERT
        else -> 0
    }

    /** VK for an ASCII letter or digit, used when a sticky modifier is held. */
    fun forChar(c: Char): Int = when (c) {
        in 'a'..'z' -> c.uppercaseChar().code
        in 'A'..'Z' -> c.code
        in '0'..'9' -> c.code
        ' ' -> SPACE
        else -> 0
    }
}
