// SPDX-License-Identifier: MIT
//
// intwin-bridge: the Wayland host that sits between Android and the Linux DE.
//
// The desktop environment (KWin/Plasma) runs *nested* as a normal Wayland
// client of this compositor. The bridge itself is tiny and CPU-composited
// (pixman) - all it does is:
//
//   * expose one fullscreen xdg_toplevel's worth of display, sized to whatever
//     the Android app tells us (phone / tablet / laptop-half of a fold),
//   * forward Android multi-touch as *real* wl_touch events (never emulated
//     through the pointer),
//   * forward the laptop-mode trackpad as wl_pointer and the on-screen keyboard
//     as wl_keyboard,
//   * hand finished frames to the Android app through a shared-memory file and
//     a unix socket, and
//   * publish display geometry + device posture to the session so the shell can
//     switch between phone and laptop layouts.
//
// Built against wlroots 0.18 (Debian trixie).

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <getopt.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include <wayland-server-core.h>
#include <wlr/backend.h>
#include <wlr/backend/headless.h>
#include <wlr/interfaces/wlr_keyboard.h>
#include <wlr/render/allocator.h>
#include <wlr/render/wlr_renderer.h>
#include <wlr/types/wlr_compositor.h>
#include <wlr/types/wlr_data_device.h>
#include <wlr/types/wlr_fractional_scale_v1.h>
#include <wlr/types/wlr_keyboard.h>
#include <wlr/types/wlr_output.h>
#include <wlr/types/wlr_scene.h>
#include <wlr/types/wlr_seat.h>
#include <wlr/types/wlr_subcompositor.h>
#include <wlr/types/wlr_viewporter.h>
#include <wlr/types/wlr_xdg_shell.h>
#include <wlr/util/log.h>
#include <xkbcommon/xkbcommon.h>

#include "protocol.h"

struct bridge {
	struct wl_display *display;
	struct wl_event_loop *loop;
	struct wlr_backend *backend;
	struct wlr_renderer *renderer;
	struct wlr_allocator *allocator;
	struct wlr_scene *scene;
	struct wlr_scene_tree *cursor_tree;
	struct wlr_scene_output *scene_output;
	struct wlr_output *output;
	struct wlr_xdg_shell *xdg_shell;
	struct wlr_seat *seat;

	struct wlr_keyboard keyboard;
	struct xkb_context *xkb;

	struct wlr_xdg_toplevel *toplevel; // the nested DE
	struct wlr_scene_tree *toplevel_tree;

	struct wlr_scene_tree *cursor_node;
	struct wlr_surface *cursor_surface;
	int cursor_hx, cursor_hy;

	double px, py; // pointer position, output pixels

	// Android link
	const char *run_dir;
	const char *sock_path;
	int ctl_fd;
	struct wl_event_source *ctl_src;
	struct wl_event_source *retry_timer;
	uint8_t inbuf[sizeof(struct intwin_msg) * 64];
	size_t inlen;

	// shared framebuffer
	int fb_fd;
	uint8_t *fb;
	size_t fb_size;
	int fb_w, fb_h;
	uint32_t fb_idx;
	uint32_t fb_seq;

	// requested config
	int width, height, scale_pct, posture;

	pid_t child;

	struct wl_listener new_output_frame;
	struct wl_listener output_frame;
	struct wl_listener output_commit;
	struct wl_listener new_xdg_toplevel;
	struct wl_listener new_xdg_popup;
	struct wl_listener request_set_cursor;
	struct wl_listener kb_modifiers;
};

static struct bridge B;

static uint32_t now_msec(void) {
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint32_t)(ts.tv_sec * 1000 + ts.tv_nsec / 1000000);
}

/* ------------------------------------------------------------------ */
/* Session state published for the shell (phone/laptop switching)      */
/* ------------------------------------------------------------------ */

static void publish_state(struct bridge *b) {
	char path[512], tmp[544];
	snprintf(path, sizeof path, "%s/display.env", b->run_dir);
	snprintf(tmp, sizeof tmp, "%s.tmp", path);
	FILE *f = fopen(tmp, "w");
	if (!f) {
		wlr_log(WLR_ERROR, "cannot write %s: %s", tmp, strerror(errno));
		return;
	}
	static const char *names[] = {"phone", "laptop", "book", "tablet"};
	int p = b->posture >= 0 && b->posture < 4 ? b->posture : 0;
	fprintf(f, "INTWIN_WIDTH=%d\nINTWIN_HEIGHT=%d\nINTWIN_SCALE_PCT=%d\n"
	           "INTWIN_POSTURE=%s\n",
	        b->width, b->height, b->scale_pct, names[p]);
	fclose(f);
	rename(tmp, path);
}

/* ------------------------------------------------------------------ */
/* Output / frame handling                                             */
/* ------------------------------------------------------------------ */

static void send_msg(struct bridge *b, uint32_t type, int32_t a, int32_t bb,
                     int32_t c, int32_t d) {
	if (b->ctl_fd < 0)
		return;
	struct intwin_msg m = {type, a, bb, c, d};
	ssize_t n = send(b->ctl_fd, &m, sizeof m, MSG_DONTWAIT | MSG_NOSIGNAL);
	(void)n; // a dropped FRAME notification is harmless; the next one wins
}

static bool ensure_fb(struct bridge *b, int w, int h) {
	if (b->fb && b->fb_w == w && b->fb_h == h)
		return true;
	size_t need = (size_t)w * h * 4 * 2; // two slots
	if (b->fb)
		munmap(b->fb, b->fb_size);
	b->fb = NULL;
	if (b->fb_fd < 0) {
		char path[512];
		snprintf(path, sizeof path, "%s/fb", b->run_dir);
		b->fb_fd = open(path, O_RDWR | O_CREAT | O_CLOEXEC, 0666);
		if (b->fb_fd >= 0)
			fchmod(b->fb_fd, 0666); // app uid differs; dir is app-private
		if (b->fb_fd < 0) {
			wlr_log(WLR_ERROR, "open fb: %s", strerror(errno));
			return false;
		}
	}
	if (ftruncate(b->fb_fd, (off_t)need) < 0) {
		wlr_log(WLR_ERROR, "ftruncate fb: %s", strerror(errno));
		return false;
	}
	void *p = mmap(NULL, need, PROT_READ | PROT_WRITE, MAP_SHARED, b->fb_fd, 0);
	if (p == MAP_FAILED) {
		wlr_log(WLR_ERROR, "mmap fb: %s", strerror(errno));
		return false;
	}
	b->fb = p;
	b->fb_size = need;
	b->fb_w = w;
	b->fb_h = h;
	return true;
}

// A frame was committed to the (headless) output: copy it out for Android.
static void handle_output_commit(struct wl_listener *l, void *data) {
	struct bridge *b = wl_container_of(l, b, output_commit);
	struct wlr_output_event_commit *ev = data;
	if (!(ev->state->committed & WLR_OUTPUT_STATE_BUFFER) || !ev->state->buffer)
		return;

	void *src;
	uint32_t fmt;
	size_t stride;
	if (!wlr_buffer_begin_data_ptr_access(ev->state->buffer,
	                                      WLR_BUFFER_DATA_PTR_ACCESS_READ, &src,
	                                      &fmt, &stride))
		return;

	int w = ev->state->buffer->width, h = ev->state->buffer->height;
	if (ensure_fb(b, w, h)) {
		b->fb_idx ^= 1;
		uint8_t *dst = b->fb + (size_t)b->fb_idx * w * h * 4;
		for (int y = 0; y < h; y++)
			memcpy(dst + (size_t)y * w * 4, (uint8_t *)src + y * stride,
			       (size_t)w * 4);
		send_msg(b, INTWIN_M_FRAME, w, h, (int32_t)b->fb_idx, (int32_t)++b->fb_seq);
	}
	wlr_buffer_end_data_ptr_access(ev->state->buffer);
}

static void handle_output_frame(struct wl_listener *l, void *data) {
	struct bridge *b = wl_container_of(l, b, output_frame);
	if (!b->scene_output)
		return;
	wlr_scene_output_commit(b->scene_output, NULL);
	struct timespec now;
	clock_gettime(CLOCK_MONOTONIC, &now);
	wlr_scene_output_send_frame_done(b->scene_output, &now);
}

static void apply_output_size(struct bridge *b) {
	struct wlr_output_state st;
	wlr_output_state_init(&st);
	wlr_output_state_set_enabled(&st, true);
	wlr_output_state_set_custom_mode(&st, b->width, b->height, 60000);
	if (!wlr_output_commit_state(b->output, &st))
		wlr_log(WLR_ERROR, "output resize to %dx%d failed", b->width, b->height);
	wlr_output_state_finish(&st);

	if (b->toplevel) {
		wlr_xdg_toplevel_set_size(b->toplevel, b->width, b->height);
		wlr_xdg_toplevel_set_fullscreen(b->toplevel, true);
	}
	if (b->scene_output)
		wlr_scene_output_set_position(b->scene_output, 0, 0);
	if (b->px >= b->width)
		b->px = b->width - 1;
	if (b->py >= b->height)
		b->py = b->height - 1;
	publish_state(b);
	wlr_output_schedule_frame(b->output);
}

/* ------------------------------------------------------------------ */
/* Nested DE (xdg toplevel)                                            */
/* ------------------------------------------------------------------ */

struct tl {
	struct bridge *b;
	struct wlr_xdg_toplevel *xdg;
	struct wlr_scene_tree *tree;
	struct wl_listener commit, map, destroy;
};

static void tl_commit(struct wl_listener *l, void *data) {
	struct tl *t = wl_container_of(l, t, commit);
	if (t->xdg->base->initial_commit) {
		wlr_xdg_toplevel_set_size(t->xdg, t->b->width, t->b->height);
		wlr_xdg_toplevel_set_fullscreen(t->xdg, true);
		wlr_xdg_toplevel_set_activated(t->xdg, true);
	}
}

static void tl_map(struct wl_listener *l, void *data) {
	struct tl *t = wl_container_of(l, t, map);
	struct bridge *b = t->b;
	b->toplevel = t->xdg;
	wlr_scene_node_set_position(&t->tree->node, 0, 0);
	wlr_seat_keyboard_notify_enter(b->seat, t->xdg->base->surface,
	                               b->keyboard.keycodes, b->keyboard.num_keycodes,
	                               &b->keyboard.modifiers);
	wlr_log(WLR_INFO, "nested session mapped (%dx%d)", b->width, b->height);
}

static void tl_destroy(struct wl_listener *l, void *data) {
	struct tl *t = wl_container_of(l, t, destroy);
	if (t->b->toplevel == t->xdg)
		t->b->toplevel = NULL;
	wl_list_remove(&t->commit.link);
	wl_list_remove(&t->map.link);
	wl_list_remove(&t->destroy.link);
	free(t);
}

static void handle_new_toplevel(struct wl_listener *l, void *data) {
	struct bridge *b = wl_container_of(l, b, new_xdg_toplevel);
	struct wlr_xdg_toplevel *xdg = data;
	struct tl *t = calloc(1, sizeof *t);
	t->b = b;
	t->xdg = xdg;
	t->tree = wlr_scene_xdg_surface_create(&b->scene->tree, xdg->base);
	xdg->base->data = t->tree;
	t->commit.notify = tl_commit;
	wl_signal_add(&xdg->base->surface->events.commit, &t->commit);
	t->map.notify = tl_map;
	wl_signal_add(&xdg->base->surface->events.map, &t->map);
	t->destroy.notify = tl_destroy;
	wl_signal_add(&xdg->events.destroy, &t->destroy);
}

static void handle_new_popup(struct wl_listener *l, void *data) {
	struct wlr_xdg_popup *popup = data;
	struct wlr_xdg_surface *parent = NULL;
	if (popup->parent)
		parent = wlr_xdg_surface_try_from_wlr_surface(popup->parent);
	if (parent && parent->data) {
		struct wlr_scene_tree *pt = parent->data;
		popup->base->data = wlr_scene_xdg_surface_create(pt, popup->base);
	}
}

/* ------------------------------------------------------------------ */
/* Input injection                                                     */
/* ------------------------------------------------------------------ */

static struct wlr_surface *focus_surface(struct bridge *b) {
	return b->toplevel ? b->toplevel->base->surface : NULL;
}

static void update_cursor_node(struct bridge *b) {
	if (b->cursor_node)
		wlr_scene_node_set_position(&b->cursor_node->node,
		                            (int)b->px - b->cursor_hx,
		                            (int)b->py - b->cursor_hy);
}

static void pointer_motion(struct bridge *b, double dx, double dy) {
	struct wlr_surface *s = focus_surface(b);
	if (!s)
		return;
	b->px += dx;
	b->py += dy;
	if (b->px < 0) b->px = 0;
	if (b->py < 0) b->py = 0;
	if (b->px > b->width - 1) b->px = b->width - 1;
	if (b->py > b->height - 1) b->py = b->height - 1;
	wlr_seat_pointer_notify_enter(b->seat, s, b->px, b->py);
	wlr_seat_pointer_notify_motion(b->seat, now_msec(), b->px, b->py);
	wlr_seat_pointer_notify_frame(b->seat);
	update_cursor_node(b);
	wlr_output_schedule_frame(b->output);
}

static void handle_message(struct bridge *b, const struct intwin_msg *m) {
	struct wlr_surface *s = focus_surface(b);
	uint32_t t = now_msec();
	switch (m->type) {
	case INTWIN_M_CONFIG:
		if (m->a > 0 && m->b > 0 &&
		    (m->a != b->width || m->b != b->height || m->c != b->scale_pct ||
		     m->d != b->posture)) {
			b->width = m->a;
			b->height = m->b;
			b->scale_pct = m->c > 0 ? m->c : 100;
			b->posture = m->d;
			apply_output_size(b);
		} else {
			// Same geometry: app surface was recreated, so force a repaint.
			wlr_scene_node_set_enabled(&b->scene->tree.node, false);
			wlr_scene_node_set_enabled(&b->scene->tree.node, true);
			wlr_output_schedule_frame(b->output);
		}
		break;
	case INTWIN_M_TOUCH_DOWN:
		if (s)
			wlr_seat_touch_notify_down(b->seat, s, t, m->a, m->b, m->c);
		break;
	case INTWIN_M_TOUCH_MOVE:
		if (s)
			wlr_seat_touch_notify_motion(b->seat, t, m->a, m->b, m->c);
		break;
	case INTWIN_M_TOUCH_UP:
		wlr_seat_touch_notify_up(b->seat, t, m->a);
		break;
	case INTWIN_M_TOUCH_FRAME:
		wlr_seat_touch_notify_frame(b->seat);
		break;
	case INTWIN_M_TOUCH_CANCEL:
		if (s) {
			struct wlr_seat_client *sc = wlr_seat_client_for_wl_client(
				b->seat, wl_resource_get_client(s->resource));
			if (sc)
				wlr_seat_touch_notify_cancel(b->seat, sc);
		}
		break;
	case INTWIN_M_PTR_REL:
		pointer_motion(b, m->a / 256.0, m->b / 256.0);
		break;
	case INTWIN_M_PTR_BTN:
		if (s) {
			wlr_seat_pointer_notify_enter(b->seat, s, b->px, b->py);
			wlr_seat_pointer_notify_button(b->seat, t, m->a,
			                               m->b ? WL_POINTER_BUTTON_STATE_PRESSED
			                                    : WL_POINTER_BUTTON_STATE_RELEASED);
			wlr_seat_pointer_notify_frame(b->seat);
		}
		break;
	case INTWIN_M_PTR_AXIS:
		if (s) {
			wlr_seat_pointer_notify_enter(b->seat, s, b->px, b->py);
			if (m->a)
				wlr_seat_pointer_notify_axis(
					b->seat, t, WL_POINTER_AXIS_HORIZONTAL_SCROLL, m->a / 256.0, 0,
					WL_POINTER_AXIS_SOURCE_FINGER,
					WL_POINTER_AXIS_RELATIVE_DIRECTION_IDENTICAL);
			if (m->b)
				wlr_seat_pointer_notify_axis(
					b->seat, t, WL_POINTER_AXIS_VERTICAL_SCROLL, m->b / 256.0, 0,
					WL_POINTER_AXIS_SOURCE_FINGER,
					WL_POINTER_AXIS_RELATIVE_DIRECTION_IDENTICAL);
			wlr_seat_pointer_notify_frame(b->seat);
		}
		break;
	case INTWIN_M_KEY: {
		struct wlr_keyboard_key_event ev = {
			.time_msec = t,
			.keycode = (uint32_t)m->a,
			.update_state = true,
			.state = m->b ? WL_KEYBOARD_KEY_STATE_PRESSED
			              : WL_KEYBOARD_KEY_STATE_RELEASED,
		};
		wlr_keyboard_notify_key(&b->keyboard, &ev);
		if (s) {
			wlr_seat_set_keyboard(b->seat, &b->keyboard);
			wlr_seat_keyboard_notify_key(b->seat, t, ev.keycode, ev.state);
		}
		break;
	}
	default:
		break;
	}
}

static void handle_kb_modifiers(struct wl_listener *l, void *data) {
	struct bridge *b = wl_container_of(l, b, kb_modifiers);
	wlr_seat_set_keyboard(b->seat, &b->keyboard);
	wlr_seat_keyboard_notify_modifiers(b->seat, &b->keyboard.modifiers);
}

static void handle_request_set_cursor(struct wl_listener *l, void *data) {
	struct bridge *b = wl_container_of(l, b, request_set_cursor);
	struct wlr_seat_pointer_request_set_cursor_event *ev = data;
	if (ev->seat_client != b->seat->pointer_state.focused_client)
		return;
	if (b->cursor_node) {
		wlr_scene_node_destroy(&b->cursor_node->node);
		b->cursor_node = NULL;
	}
	b->cursor_surface = ev->surface;
	b->cursor_hx = ev->hotspot_x;
	b->cursor_hy = ev->hotspot_y;
	if (ev->surface) {
		b->cursor_node = wlr_scene_tree_create(b->cursor_tree);
		wlr_scene_surface_create(b->cursor_node, ev->surface);
		update_cursor_node(b);
	}
	wlr_output_schedule_frame(b->output);
}

/* ------------------------------------------------------------------ */
/* Android control socket                                              */
/* ------------------------------------------------------------------ */

static int try_connect(struct bridge *b);

static void ctl_close(struct bridge *b) {
	if (b->ctl_src)
		wl_event_source_remove(b->ctl_src);
	b->ctl_src = NULL;
	if (b->ctl_fd >= 0)
		close(b->ctl_fd);
	b->ctl_fd = -1;
	b->inlen = 0;
}

static int retry_cb(void *data) {
	struct bridge *b = data;
	if (try_connect(b) < 0)
		wl_event_source_timer_update(b->retry_timer, 500);
	return 0;
}

static int ctl_readable(int fd, uint32_t mask, void *data) {
	struct bridge *b = data;
	if (mask & (WL_EVENT_HANGUP | WL_EVENT_ERROR)) {
		wlr_log(WLR_INFO, "android app went away; waiting for reconnect");
		ctl_close(b);
		wl_event_source_timer_update(b->retry_timer, 500);
		return 0;
	}
	ssize_t n = recv(fd, b->inbuf + b->inlen, sizeof b->inbuf - b->inlen, 0);
	if (n <= 0) {
		ctl_close(b);
		wl_event_source_timer_update(b->retry_timer, 500);
		return 0;
	}
	b->inlen += (size_t)n;
	size_t off = 0;
	while (b->inlen - off >= sizeof(struct intwin_msg)) {
		struct intwin_msg m;
		memcpy(&m, b->inbuf + off, sizeof m);
		off += sizeof m;
		handle_message(b, &m);
	}
	memmove(b->inbuf, b->inbuf + off, b->inlen - off);
	b->inlen -= off;
	return 0;
}

static int try_connect(struct bridge *b) {
	int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
	if (fd < 0)
		return -1;
	struct sockaddr_un sa = {.sun_family = AF_UNIX};
	snprintf(sa.sun_path, sizeof sa.sun_path, "%s", b->sock_path);
	if (connect(fd, (struct sockaddr *)&sa, sizeof sa) < 0) {
		close(fd);
		return -1;
	}
	b->ctl_fd = fd;
	b->ctl_src = wl_event_loop_add_fd(b->loop, fd, WL_EVENT_READABLE,
	                                  ctl_readable, b);
	wlr_log(WLR_INFO, "connected to android app");
	b->fb_seq = 0;
	if (b->fb_w) // replay current frame size so the app maps the buffer
		send_msg(b, INTWIN_M_FRAME, b->fb_w, b->fb_h, (int32_t)b->fb_idx,
		         (int32_t)++b->fb_seq);
	wlr_output_schedule_frame(b->output);
	return 0;
}

/* ------------------------------------------------------------------ */
/* Child session process                                               */
/* ------------------------------------------------------------------ */

static void on_sigchld(int sig) { (void)sig; }

static int sig_cb(int sig, void *data) {
	struct bridge *b = data;
	if (sig == SIGCHLD) {
		int st;
		pid_t p;
		while ((p = waitpid(-1, &st, WNOHANG)) > 0) {
			if (p == b->child) {
				wlr_log(WLR_INFO, "session exited (status %d); shutting down",
				        WIFEXITED(st) ? WEXITSTATUS(st) : -1);
				wl_display_terminate(b->display);
			}
		}
	} else {
		wl_display_terminate(b->display);
	}
	return 0;
}

static void usage(void) {
	fprintf(stderr,
	        "usage: intwin-bridge --run-dir DIR [--socket NAME] [--size WxH] "
	        "[-- session-command...]\n");
}

int main(int argc, char **argv) {
	memset(&B, 0, sizeof B);
	struct bridge *b = &B;
	b->ctl_fd = -1;
	b->fb_fd = -1;
	b->width = 1080;
	b->height = 2400;
	b->scale_pct = 100;
	const char *sockname = "intwin-0";
	b->run_dir = "/run/intwin";

	static const struct option opts[] = {{"run-dir", 1, 0, 'r'},
	                                     {"socket", 1, 0, 's'},
	                                     {"size", 1, 0, 'z'},
	                                     {"help", 0, 0, 'h'},
	                                     {0}};
	int c;
	while ((c = getopt_long(argc, argv, "r:s:z:h", opts, NULL)) != -1) {
		switch (c) {
		case 'r': b->run_dir = optarg; break;
		case 's': sockname = optarg; break;
		case 'z': sscanf(optarg, "%dx%d", &b->width, &b->height); break;
		default: usage(); return 1;
		}
	}

	wlr_log_init(WLR_INFO, NULL);
	// The bridge only composites a single fullscreen client; keep it off the
	// GPU so the GPU is free for the desktop and its apps.
	setenv("WLR_RENDERER", "pixman", 1);
	setenv("WLR_BACKENDS", "headless", 1);

	char sockpath[512];
	snprintf(sockpath, sizeof sockpath, "%s/ctl.sock", b->run_dir);
	b->sock_path = sockpath;

	b->display = wl_display_create();
	b->loop = wl_display_get_event_loop(b->display);
	b->backend = wlr_headless_backend_create(b->loop);
	if (!b->backend) {
		wlr_log(WLR_ERROR, "no headless backend");
		return 1;
	}
	b->renderer = wlr_renderer_autocreate(b->backend);
	if (!b->renderer)
		return 1;
	wlr_renderer_init_wl_display(b->renderer, b->display);
	b->allocator = wlr_allocator_autocreate(b->backend, b->renderer);
	if (!b->allocator)
		return 1;

	wlr_compositor_create(b->display, 5, b->renderer);
	wlr_subcompositor_create(b->display);
	wlr_data_device_manager_create(b->display);
	wlr_viewporter_create(b->display);
	wlr_fractional_scale_manager_v1_create(b->display, 1);

	b->scene = wlr_scene_create();
	b->xdg_shell = wlr_xdg_shell_create(b->display, 3);
	b->new_xdg_toplevel.notify = handle_new_toplevel;
	wl_signal_add(&b->xdg_shell->events.new_toplevel, &b->new_xdg_toplevel);
	b->new_xdg_popup.notify = handle_new_popup;
	wl_signal_add(&b->xdg_shell->events.new_popup, &b->new_xdg_popup);

	// Seat: touch + pointer + keyboard, all backed by Android input.
	b->seat = wlr_seat_create(b->display, "seat0");
	wlr_seat_set_capabilities(b->seat, WL_SEAT_CAPABILITY_TOUCH |
	                                       WL_SEAT_CAPABILITY_POINTER |
	                                       WL_SEAT_CAPABILITY_KEYBOARD);
	b->request_set_cursor.notify = handle_request_set_cursor;
	wl_signal_add(&b->seat->events.request_set_cursor, &b->request_set_cursor);

	wlr_keyboard_init(&b->keyboard, NULL, "intwin-keyboard");
	b->xkb = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
	struct xkb_keymap *km =
		xkb_keymap_new_from_names(b->xkb, NULL, XKB_KEYMAP_COMPILE_NO_FLAGS);
	wlr_keyboard_set_keymap(&b->keyboard, km);
	xkb_keymap_unref(km);
	wlr_keyboard_set_repeat_info(&b->keyboard, 25, 600);
	b->kb_modifiers.notify = handle_kb_modifiers;
	wl_signal_add(&b->keyboard.events.modifiers, &b->kb_modifiers);
	wlr_seat_set_keyboard(b->seat, &b->keyboard);

	// The one virtual output.
	b->output = wlr_headless_add_output(b->backend, b->width, b->height);
	wlr_output_init_render(b->output, b->allocator, b->renderer);
	b->scene_output = wlr_scene_output_create(b->scene, b->output);
	b->output_frame.notify = handle_output_frame;
	wl_signal_add(&b->output->events.frame, &b->output_frame);
	b->output_commit.notify = handle_output_commit;
	wl_signal_add(&b->output->events.commit, &b->output_commit);

	b->cursor_tree = wlr_scene_tree_create(&b->scene->tree); // above toplevels

	if (wl_display_add_socket(b->display, sockname) != 0) {
		wlr_log(WLR_ERROR, "cannot create wayland socket %s", sockname);
		return 1;
	}
	if (!wlr_backend_start(b->backend)) {
		wlr_log(WLR_ERROR, "backend start failed");
		return 1;
	}
	apply_output_size(b);
	setenv("WAYLAND_DISPLAY", sockname, 1);
	wlr_log(WLR_INFO, "listening on WAYLAND_DISPLAY=%s", sockname);

	b->retry_timer = wl_event_loop_add_timer(b->loop, retry_cb, b);
	if (try_connect(b) < 0)
		wl_event_source_timer_update(b->retry_timer, 500);

	struct sigaction sa = {.sa_handler = on_sigchld};
	sigaction(SIGCHLD, &sa, NULL);
	wl_event_loop_add_signal(b->loop, SIGCHLD, sig_cb, b);
	wl_event_loop_add_signal(b->loop, SIGTERM, sig_cb, b);
	wl_event_loop_add_signal(b->loop, SIGINT, sig_cb, b);

	if (optind < argc) {
		b->child = fork();
		if (b->child == 0) {
			execvp(argv[optind], &argv[optind]);
			perror("exec session");
			_exit(127);
		}
	}

	wl_display_run(b->display);

	if (b->child > 0)
		kill(b->child, SIGTERM);
	wl_display_destroy_clients(b->display);
	wlr_scene_node_destroy(&b->scene->tree.node);
	wlr_allocator_destroy(b->allocator);
	wlr_renderer_destroy(b->renderer);
	wlr_backend_destroy(b->backend);
	wl_display_destroy(b->display);
	return 0;
}
