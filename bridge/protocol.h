/* SPDX-License-Identifier: MIT
 *
 * Wire protocol between the Android app and intwin-bridge.
 * Fixed-size little-endian messages over a unix stream socket created by the
 * app at <run-dir>/ctl.sock. Keep in sync with android/.../Protocol.kt.
 */
#ifndef INTWIN_PROTOCOL_H
#define INTWIN_PROTOCOL_H

#include <stdint.h>

struct intwin_msg {
	uint32_t type;
	int32_t a, b, c, d;
};

enum intwin_msg_type {
	/* app -> bridge */
	INTWIN_M_CONFIG = 1,      /* a=width px, b=height px, c=scale %, d=posture */
	INTWIN_M_TOUCH_DOWN = 2,  /* a=slot id, b=x px, c=y px */
	INTWIN_M_TOUCH_MOVE = 3,  /* a=slot id, b=x px, c=y px */
	INTWIN_M_TOUCH_UP = 4,    /* a=slot id */
	INTWIN_M_TOUCH_FRAME = 5, /* end of one atomic touch update */
	INTWIN_M_TOUCH_CANCEL = 6,
	INTWIN_M_PTR_REL = 7,     /* a=dx*256, b=dy*256 (px) */
	INTWIN_M_PTR_BTN = 8,     /* a=evdev button, b=1 down / 0 up */
	INTWIN_M_PTR_AXIS = 9,    /* a=horizontal*256, b=vertical*256 (px) */
	INTWIN_M_KEY = 10,        /* a=evdev keycode, b=1 down / 0 up */

	/* bridge -> app */
	INTWIN_M_FRAME = 100,     /* a=width, b=height, c=slot (0/1), d=seq */
};

/* a: posture values */
enum intwin_posture {
	INTWIN_POSTURE_PHONE = 0,  /* single flat screen, portrait-ish */
	INTWIN_POSTURE_LAPTOP = 1, /* foldable half-open, horizontal hinge */
	INTWIN_POSTURE_BOOK = 2,   /* foldable half-open, vertical hinge */
	INTWIN_POSTURE_TABLET = 3, /* large / fully open / landscape */
};

#endif
