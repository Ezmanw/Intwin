project('intwin-bridge', 'c',
  version : '0.1.0',
  license : 'MIT',
  default_options : ['c_std=gnu11', 'warning_level=2', 'c_args=-Wno-unused-parameter'])

wlroots = dependency('wlroots-0.18')
wl_server = dependency('wayland-server')
xkb = dependency('xkbcommon')
wl_protocols = dependency('wayland-protocols')
scanner = find_program('wayland-scanner')

# wlroots' public headers include the generated xdg-shell server header.
xdg_xml = join_paths(wl_protocols.get_variable('pkgdatadir'),
                     'stable/xdg-shell/xdg-shell.xml')
xdg_h = custom_target('xdg-shell-protocol.h',
  input : xdg_xml, output : 'xdg-shell-protocol.h',
  command : [scanner, 'server-header', '@INPUT@', '@OUTPUT@'])

add_project_arguments('-DWLR_USE_UNSTABLE', language : 'c')

executable('intwin-bridge', 'intwin-bridge.c', xdg_h,
  dependencies : [wlroots, wl_server, xkb],
  install : true)
