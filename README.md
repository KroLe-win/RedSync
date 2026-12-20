# RedSync

Real-time 3-zone audio-reactive LED sync for the **REDMAGIC 11 Pro** (`aw22xxx_led`).

## Features

- **3-Zone Control:** Independently syncs the **Back Logo**, **Shoulder Triggers**, and **Fan / Subwoofer** LEDs
- **Sync Modes:**
  - **Subwoofer Fan Mode:** Dedicated low-end kick detection (43–129 Hz) with High/Low color splitting
  - **Fan Follows Beat:** 1:1 mirror of the triggers' color and beat
  - **Vocal / Lyric Mode:** Isolates vocal frequencies (520–1900 Hz) for the back logo
  - **Rave Mode:** Auto-cycles spectrum and multi-color fan effects on beats
  - **Dual-Color (A/B):** Beat-alternating or frequency-split color pairs per zone
  - **Overwrite Gaming & Default Lighting:** Periodically asserts RedSync over stock/Game Space presets
- **One-Tap Quick Presets:** Cyberpunk, Bloodline, Acid Rave, Stealth Ice, Neon Riot, and Overdrive
- **Audio & Brightness Tuning:**
  - 3 brightness response curves (*Realistic*, *Middle*, *Off / Instant Snap*)
  - 3 bass sensitivity levels (*Heavy*, *Middle*, *Sensitive*)
  - 5 genre presets (*Off*, *Rock*, *Classical*, *Pop*, *Hardstyle*)
- **Clean Shutdown & Reset:** Properly zeros all LED zones and restores `brightness`/`imax` on stop, with a one-tap reset button

## Requirements

- **Device:** REDMAGIC 11 Pro (uses `/sys/class/leds/aw22xxx_led`)
- **Root (`su`) access:** Required to write to the `aw22xxx_led` driver
- Root Tutorial: [Here](https://www.reddit.com/r/RedMagic/s/oVffm9pAvj) 
- **`RECORD_AUDIO` permission:** Required for real-time Android `Visualizer` FFT/waveform capture
- **Battery Optimization:** Set to **Unrestricted** so the system doesn't kill sync in the background

## Installation

1. Download **`RedSync-release.apk`** from the [Releases](https://github.com/KroLe-win/RedSync/releases) page.
2. Enable **Install unknown apps** if prompted and install the APK.
3. Open **RedSync**, grant **Root (`su`)**, approve **`RECORD_AUDIO`**, and disable **Battery Optimization** for the app.
4. Tap **START SYNC** and play some music.

## Building from Source

Release signing credentials are kept out of version control. To build your own signed release APK:

1. Generate a keystore (`redsync-release.jks`) and place it in `app/`.
2. Create a `keystore.properties` file in the project root:
   ```properties
   storePassword=YOUR_PASSWORD
   keyPassword=YOUR_PASSWORD
   keyAlias=YOUR_ALIAS
   storeFile=redsync-release.jks
