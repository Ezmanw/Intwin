package dev.intwin

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Wire protocol to intwin-bridge. Keep in sync with bridge/protocol.h. */
object Proto {
    const val CONFIG = 1
    const val TOUCH_DOWN = 2
    const val TOUCH_MOVE = 3
    const val TOUCH_UP = 4
    const val TOUCH_FRAME = 5
    const val TOUCH_CANCEL = 6
    const val PTR_REL = 7
    const val PTR_BTN = 8
    const val PTR_AXIS = 9
    const val KEY = 10
    const val FRAME = 100

    const val MSG_SIZE = 20

    fun encode(type: Int, a: Int = 0, b: Int = 0, c: Int = 0, d: Int = 0): ByteArray =
        ByteBuffer.allocate(MSG_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(type).putInt(a).putInt(b).putInt(c).putInt(d).array()
}

enum class Posture(val wire: Int, val label: String) {
    PHONE(0, "Phone"), LAPTOP(1, "Laptop"), BOOK(2, "Book"), TABLET(3, "Tablet")
}
