// Copies a finished Wayland frame from the shared-memory file written by
// intwin-bridge straight into the Android Surface (one memcpy-class pass,
// swapping B<->R because Wayland XRGB8888 is BGRA in memory).
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <fcntl.h>
#include <jni.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

static uint8_t *map;
static size_t maplen;
static int map_w, map_h;

static int ensure_map(const char *path, int w, int h) {
	size_t need = (size_t)w * h * 4 * 2;
	if (map && map_w == w && map_h == h)
		return 1;
	if (map)
		munmap(map, maplen);
	map = NULL;
	int fd = open(path, O_RDONLY | O_CLOEXEC);
	if (fd < 0)
		return 0;
	void *p = mmap(NULL, need, PROT_READ, MAP_SHARED, fd, 0);
	close(fd);
	if (p == MAP_FAILED)
		return 0;
	map = p; maplen = need; map_w = w; map_h = h;
	return 1;
}

JNIEXPORT jboolean JNICALL Java_dev_intwin_Native_blit(
	JNIEnv *env, jclass cls, jobject surface, jstring jpath, jint w, jint h, jint slot) {
	const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
	int ok = ensure_map(path, w, h);
	(*env)->ReleaseStringUTFChars(env, jpath, path);
	if (!ok)
		return JNI_FALSE;
	ANativeWindow *win = ANativeWindow_fromSurface(env, surface);
	if (!win)
		return JNI_FALSE;
	ANativeWindow_Buffer buf;
	if (ANativeWindow_lock(win, &buf, NULL) != 0) {
		ANativeWindow_release(win);
		return JNI_FALSE;
	}
	const uint32_t *src = (const uint32_t *)(map + (size_t)slot * w * h * 4);
	int cw = buf.width < w ? buf.width : w, ch = buf.height < h ? buf.height : h;
	for (int y = 0; y < ch; y++) {
		const uint32_t *s = src + (size_t)y * w;
		uint32_t *d = (uint32_t *)buf.bits + (size_t)y * buf.stride;
		for (int x = 0; x < cw; x++) {
			uint32_t p = s[x];
			d[x] = (p & 0x0000FF00u) | ((p >> 16) & 0xFFu) | ((p & 0xFFu) << 16) | 0xFF000000u;
		}
	}
	ANativeWindow_unlockAndPost(win);
	ANativeWindow_release(win);
	return JNI_TRUE;
}
