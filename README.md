# Intwin

A real Linux desktop (Debian + KDE Plasma, **Wayland only**) for Android, with
GPU acceleration, native multi-touch, and a **foldable-aware laptop mode**.

## For users

1. Install the APK (from the latest [release](../../releases) or the build artifacts).
2. Open **Intwin** and tap the big button. It walks you through:
   - **Device check** – **no root needed**.
   - **GPU check** – shows what acceleration you'll get.
   - **Download & set up Linux** – resumable, checksummed, Wi-Fi aware.
3. Tap **Start Linux**.

**Half-fold your foldable** (hinge horizontal) → laptop mode: the desktop switches to Plasma's
desktop layout on the top half; the bottom half becomes a touchpad and keyboard.
Everything on the top half stays real touch. Press *Back* for the menu (layout mode, UI size, shut down).
On non-foldables you can force the laptop layout from that menu.

### GPU support (honest table)

| Hardware | Path | Status |
|---|---|---|
| Snapdragon / Adreno, stock Android kernel (`/dev/kgsl-3d0`, which normal apps may open) | Mesa **Turnip** (KGSL backend) + **Zink** for GL | Accelerated (built from Mesa 25.3) |
| Any GPU exposing a DRM render node (`/dev/dri/renderD*`: msm, panfrost, panthor) | Debian Mesa | Accelerated |
| Mali with Android's `kbase` driver (`/dev/mali0`) | – | Mesa has no kbase backend yet → software (llvmpipe) |

Frames currently reach Android through shared memory (GPU renders, one CPU copy to present).
A zero-copy `AHardwareBuffer` path is the next step.

## How it works

```
Android app (Kotlin)                          Debian under proot (arm64)
┌──────────────────────┐   unix socket       ┌──────────────────────────────────────┐
│ DesktopActivity       │◄── frames (shm) ───│ intwin-bridge (wlroots, pixman)      │
│  fold sensor→posture  │─── touch/ptr/key ─►│   └─ nested KWin + Plasma (Wayland)  │
│  TouchSurface         │─── config+posture ►│ intwin-moded: phone⇄desktop shell    │
│  Trackpad + Keyboard  │                    │ Mesa: Turnip/Zink (KGSL) or DRM      │
└──────────────────────┘                    └──────────────────────────────────────┘
```

* `android/` – the app (setup wizard, session service, fold + input handling, native blitter).
* `bridge/` – `intwin-bridge`, a ~600-line wlroots compositor: touch → `wl_touch`, trackpad → `wl_pointer`, keys → `wl_keyboard`.
* `rootfs/` – reproducible Debian trixie image build (Plasma, Mobile shell, Mesa+KGSL).
* `.github/workflows/build.yml` – builds APK, bridge and rootfs; releases on tag.

No X11 and no XWayland anywhere.

## Building

CI does everything (push, or *Actions → Build Intwin → Run workflow*). The rootfs needs an arm64 host:
`sudo rootfs/build-rootfs.sh out.tar.zst`.

## Requirements / limits

Android 10+, arm64. **No root.** Linux runs under [proot](https://proot-me.github.io/) (userspace chroot, taken from Termux's Android build);
the app targets SDK 28 on purpose, like Termux, because newer targets may not execute files from app storage — so it's sideloaded, not on Play.
Android 12+ may kill background processes: keep the notification and exempt Intwin from battery optimisation. proot costs some speed on process-heavy work. Not yet tested across devices — please file issues with the app's *Share diagnostics* text.
