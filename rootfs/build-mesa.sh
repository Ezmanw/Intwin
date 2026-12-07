#!/bin/bash
# Runs inside the chroot. Builds a private Mesa (/opt/intwin/mesa) containing
# Turnip + freedreno with the KGSL backend, plus Zink for OpenGL on top.
set -euo pipefail
cd /root
curl -fsSL "https://archive.mesa3d.org/mesa-${MESA_VERSION}.tar.xz" | tar xJ
cd "mesa-${MESA_VERSION}"
meson setup build --prefix=/opt/intwin/mesa --libdir=lib --buildtype=release \
  -Dplatforms=wayland -Dglx=disabled -Dllvm=disabled -Dshared-llvm=disabled \
  -Dgallium-drivers=zink,freedreno -Dvulkan-drivers=freedreno \
  -Dfreedreno-kmds=msm,kgsl -Dgbm=disabled -Degl=enabled -Dgles2=enabled \
  -Dglvnd=enabled -Dvulkan-layers= -Dlmsensors=disabled -Dvalgrind=disabled \
  -Dbuild-tests=false -Dxmlconfig=disabled
ninja -C build install
cd /root && rm -rf "mesa-${MESA_VERSION}"
