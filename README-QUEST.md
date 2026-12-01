# FreeSpace 2 VR (Meta Quest and PICO)

**Download, install guide, controls and pictures: [portroyale.online/freespace2.html](https://portroyale.online/freespace2.html)**

FreeSpace 2 running natively on the Meta Quest 3, built on the
[FreeSpace Open](https://github.com/scp-fs2open/fs2open.github.com) engine with
OpenXR on OpenGL ES. Branch: `fs2-vr`.

The APK contains only the engine. You need your own copy of FreeSpace 2
([GOG](https://www.gog.com/game/freespace_2) or
[Steam](https://store.steampowered.com/app/273620/Freespace_2/)); its game files
(about 1.8 GB) go on the headset.

## Install

1. Install `FreeSpace2-VR-<version>.apk` with SideQuest or `adb install -r -g`.
2. Copy the game files to the folder `/sdcard/FS2` on the headset:
   - From an installed game (GOG or Steam install folder on your PC): copy all
     `.vp` files (`root_fs2.vp`, `smarty_fs2.vp`, `sparky_fs2.vp`,
     `sparky_hi_fs2.vp`, `stu_fs2.vp`, `tango1_fs2.vp`, `tango2_fs2.vp`,
     `tango3_fs2.vp`, `warble_fs2.vp`) and the folders `data2` and `data3`
     (cutscenes) to `/sdcard/FS2` with SideQuest. The app moves the cutscenes
     into place on the first start.
   - Or, on a PC with Python 3 and the Quest connected by USB:
     `python3 tools/quest/get_fs2_data.py <game folder or GOG setup_freespace_2_*.exe> --push`
     (the GOG offline installer is unpacked with
     [innoextract](https://constexpr.org/innoextract/)).
3. Start **FreeSpace 2 VR** from *Unknown Sources* and allow
   "access to all files" when asked.

## Mods and campaigns (FSNebula, like Knossos.NET)

**Experimental:** the mod downloader is new. Not every mod has been tested in VR,
and downloads, dependencies or a mod itself can still fail; please report
problems on GitHub (with `/sdcard/FS2/fs2_open.log`).

The app opens with a launcher panel. **Play** starts the game with the mod
shown under the title ("Playing: ..."); the choice is remembered.

- **Get mods (FSNebula)** lists every FreeSpace 2 mod and campaign on
  [FSNebula](https://fsnebula.org), the repository behind
  [Knossos.NET](https://www.hard-light.net/forums/index.php?topic=94068.0)
  (search, picture, version, last update). Tap one for its description and
  packages: required ones are always installed, small recommended ones are
  ticked, big extras (cutscene movies, command briefing animations, advanced
  packs) are left for you to tick. The panel shows what will be downloaded,
  including the dependencies the mod needs (for example the MediaVPs, GOTY
  Missions, mainhalls), and the free space on the headset. **Install**
  downloads and unpacks it all; the mod is then selected.
- **My mods** lists the installed mods. Tap one to select it, hold it for
  *Play*, *Update*, *Packages / repair* and *Delete*. "FreeSpace 2 (no mods)"
  is the original game.
- Mods go into `/sdcard/FS2/<mod id>-<version>` in the Knossos.NET layout
  (archives unpacked as they are, a `mod.json` with the installed packages),
  and the game is started with `-mod` built from the mod's list, like
  Knossos.NET does. Mods still need the FreeSpace 2 game files in `/sdcard/FS2`.
- Big ship, planet and effect textures (2048 pixels and more, not cockpits)
  lose their top mipmap level while unpacking, also inside the mods' `.vp`
  files: half the size on the headset and faster loading.
- Dependencies get the newest version that fits every mod asking for them and
  runs on this app's engine (FreeSpace Open 26.1); extras that need a newer
  engine are left out (for example the MediaVPs' SCPUI package).
- An interrupted installation (headset asleep, Wi-Fi lost, **Cancel**) continues
  where it stopped: press **Continue** on the panel. Keep the headset on and
  connected to Wi-Fi while installing.
- The MediaVPs need about 4.6 GB (download) plus their dependencies; check the
  free space first. Mods that use a lot of effects can run slower in VR than the
  original game.
- **Deferred lighting** is off by default (`-no_deferred`): it costs about
  20 fps on the Quest's GPU (first mission: 50 -> 69 fps retail, 47 -> 61 fps
  with the MediaVPs). The checkbox under the title on the launcher panel
  switches it back on.
- Small draws (HUD gauges, text, effects, nebula lightning) go through a pool
  of small vertex buffers rotated over four frames instead of one shared
  buffer: on the Quest's Adreno driver every write into the shared buffer made
  it copy the whole buffer first. Lightning bolts are also drawn in one batch
  per bolt. Desperation's first mission: about 5 fps before, 34 fps now
  (MediaVPs, deferred lighting off). The nebula fog itself still costs a lot of
  GPU time (retail SM1-05: about 41 fps).

### PICO (untested)

The same APK also runs on PICO 4 / Neo 3 (PICO OS 5.9.0 or newer); the PICO
controllers use the same button layout as the Touch controllers below. PICO
support is new and not tested on PICO hardware yet. Install with
`adb install -r -g` (SideQuest is a Quest tool), copy the game files to
`/sdcard/FS2` the same way, and allow storage access when the app asks on the
first start (it restarts by itself afterwards). If it doesn't start or the
controllers do nothing, `adb logcat -s FS2VR:* QuestVR:*` shows how far it gets.

## Controls

![FreeSpace 2 VR controller mapping](docs/controls.webp)

Menus, briefings and cutscenes are shown on a large screen in front of you.

| Input | Action |
|---|---|
| Laser (either controller) + trigger | Click |
| A | Enter |
| B / left Menu button | Escape (back / pause) |
| A, B, Menu or trigger during a cutscene | Skip it |

Text fields (pilot callsign, chat): a keyboard appears below the menu screen while the
field is active; point at a key and pull the trigger. Hold Back to keep deleting.

Flight (the Touch controllers act as one gamepad; every binding can be changed
in Options > Controls, "Reset to default" restores this layout). The table shows the
Jet stick layout; Classic swaps the two sticks (see below):

| Input | Action |
|---|---|
| Right stick | Pitch and turn |
| Left stick up/down | Throttle (stays where you leave it) |
| Left stick forward again at full throttle (hold) | Afterburner: let the stick back once the throttle is full, then push it forward again |
| Left stick left/right | Roll |
| Right stick click | Match target speed |
| Left stick click (tap) | Autopilot |
| Left stick click (hold 1 s) | Warp out (end mission) |
| Right trigger | Guns |
| Left trigger | Missiles |
| Right grip (hold) + right stick, let go | Comms ring: wingmen orders step by step, see below |
| A | Target nearest enemy (next ship if there is no enemy) |
| B | Target ship in crosshair |
| X | Next missile type |
| Left grip (hold) + X | Missile double fire on/off (the game's Shift-/) |
| Y | Next gun type / link guns (press until both banks are selected) |
| Left Menu button | Pause menu (tap) / controller setup: stick layout (hold) |
| Left grip (hold) + left stick, release the grip | Radial menu above your left hand: shields front / rear, next target, target attacker, next subsystem, countermeasure, nearest friendly, escort ship, bombs / bombers, chase view, comms menu, warp out, balance power, power to engines / shields / weapons |

**Comms ring:** hold the right grip for a moment and the comms menu opens as a ring
above your right hand (ships, wings, all fighters, reinforcements, rearm / repair,
abort rearm). Point the right stick at one and let go of the grip: the next step
(the ship or wing list, then the orders) stays above your hand; hold the grip again,
point, let go. Let go with the stick centred to close the comms menu. Greyed-out
entries can't be used right now. The left stick up/down + A and Y (close) still work
too.

**Stick layout:** in flight, hold the left Menu button for a moment and a *VR controller
setup* panel opens in front of you. Point at **Jet** (right stick flies, left stick is the
throttle lever and rolls; the default) or **Classic** (the old layout: left stick flies, right
stick is the throttle lever and rolls) and pull the trigger; the choice is saved at once. A
Menu tap or B closes the panel. The mission keeps running while it is open (your ship holds
its speed and doesn't steer). The boost push works on whichever stick is the throttle lever.

## Building

Linux host with the Android SDK/NDK: `tools/quest/build_apk.sh --install`.
`tools/quest/run.sh` launches it on a connected headset and
`tools/quest/fps_test.sh` flies the first mission and prints the frame rate.
These scripts start `FS2Activity` directly, which uses the mod last picked in the
launcher; `--es fsoArgs "-mod ..."` overrides it, and
`am start -n com.bilko.fs2vr/.LaunchActivity --es modSearch <text>` opens the
launcher's mod list with a search. `Nebula.java` and `ModInstaller.java` are
plain Java and can be tested on a PC (`javac` with commons-compress, xz and
org.json on the class path).

## License

The FreeSpace Open engine is released under the Volition source code license
(non-commercial use only); see `Copying.md`. FreeSpace 2 game data is not
included; you need your own copy of the game.
