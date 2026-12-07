package dev.intwin

import android.view.KeyEvent

/** Android KeyEvent -> Linux evdev key codes (physical keyboards). */
object Evdev {
    const val ESC = 1; const val BACKSPACE = 14; const val TAB = 15; const val ENTER = 28
    const val LCTRL = 29; const val LSHIFT = 42; const val RSHIFT = 54; const val LALT = 56
    const val SPACE = 57; const val CAPS = 58; const val LMETA = 125
    const val UP = 103; const val LEFT = 105; const val RIGHT = 106; const val DOWN = 108

    private val letters = intArrayOf(30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50, 49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44)
    private val digits = intArrayOf(11, 2, 3, 4, 5, 6, 7, 8, 9, 10)

    fun fromAndroid(code: Int): Int = when (code) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> letters[code - KeyEvent.KEYCODE_A]
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> digits[code - KeyEvent.KEYCODE_0]
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> ENTER
        KeyEvent.KEYCODE_DEL -> BACKSPACE
        KeyEvent.KEYCODE_FORWARD_DEL -> 111
        KeyEvent.KEYCODE_TAB -> TAB
        KeyEvent.KEYCODE_SPACE -> SPACE
        KeyEvent.KEYCODE_ESCAPE -> ESC
        KeyEvent.KEYCODE_MINUS -> 12; KeyEvent.KEYCODE_EQUALS -> 13
        KeyEvent.KEYCODE_LEFT_BRACKET -> 26; KeyEvent.KEYCODE_RIGHT_BRACKET -> 27
        KeyEvent.KEYCODE_BACKSLASH -> 43; KeyEvent.KEYCODE_SEMICOLON -> 39
        KeyEvent.KEYCODE_APOSTROPHE -> 40; KeyEvent.KEYCODE_GRAVE -> 41
        KeyEvent.KEYCODE_COMMA -> 51; KeyEvent.KEYCODE_PERIOD -> 52; KeyEvent.KEYCODE_SLASH -> 53
        KeyEvent.KEYCODE_SHIFT_LEFT -> LSHIFT; KeyEvent.KEYCODE_SHIFT_RIGHT -> RSHIFT
        KeyEvent.KEYCODE_CTRL_LEFT -> LCTRL; KeyEvent.KEYCODE_CTRL_RIGHT -> 97
        KeyEvent.KEYCODE_ALT_LEFT -> LALT; KeyEvent.KEYCODE_ALT_RIGHT -> 100
        KeyEvent.KEYCODE_META_LEFT -> LMETA; KeyEvent.KEYCODE_META_RIGHT -> 126
        KeyEvent.KEYCODE_CAPS_LOCK -> CAPS
        KeyEvent.KEYCODE_DPAD_UP -> UP; KeyEvent.KEYCODE_DPAD_DOWN -> DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> LEFT; KeyEvent.KEYCODE_DPAD_RIGHT -> RIGHT
        KeyEvent.KEYCODE_PAGE_UP -> 104; KeyEvent.KEYCODE_PAGE_DOWN -> 109
        KeyEvent.KEYCODE_MOVE_HOME -> 102; KeyEvent.KEYCODE_MOVE_END -> 107
        KeyEvent.KEYCODE_INSERT -> 110
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F10 -> 59 + (code - KeyEvent.KEYCODE_F1)
        KeyEvent.KEYCODE_F11 -> 87; KeyEvent.KEYCODE_F12 -> 88
        else -> -1
    }
}
