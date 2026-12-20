package com.krole.rgbbeatsync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioManager
import android.media.audiofx.Visualizer
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.DataOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private object Led {
        const val DIR = "/sys/class/leds/aw22xxx_led"
        const val EFFECT = "$DIR/effect"
        const val CFG = "$DIR/cfg"
        const val BRIGHTNESS = "$DIR/brightness"
        const val IMAX = "$DIR/imax"
        const val HWEN = "$DIR/hwen"

        const val ZONE_LOGO = "0x100200%d"
        const val ZONE_TRIG = "0x200200%d"
        const val ZONE_FAN  = "0x3002%03d"

        val IMAX_LEVELS = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c')
        const val DEFAULT_IMAX = '6' // 15mA

        data class Swatch(val name: String, val id: Int, val hex: String)

        // Exact left-to-right hardware order from Start-up light settings (1..8)
        val SOLID_COLORS = listOf(
            Swatch("Red", 1, "#FF0000"),
            Swatch("Pink", 2, "#FF007E"),
            Swatch("Orange", 3, "#FF8000"),
            Swatch("Yellow", 4, "#FFD700"),
            Swatch("Green", 5, "#00FF7E"),
            Swatch("Cyan", 6, "#00FFFF"),
            Swatch("Blue", 7, "#0054FF"),
            Swatch("Magenta", 8, "#FF00FF")
        )

        fun hexForId(id: Int): Int =
            Color.parseColor(SOLID_COLORS.firstOrNull { it.id == id }?.hex ?: "#00FFFF")

        val RAVE_LOGO = intArrayOf(1, 4, 3, 8, 6, 2, 5)
        val RAVE_TRIG = intArrayOf(3, 1, 4, 6, 8, 2)
        val FAN_MULTI = intArrayOf(101, 102, 103, 104, 105, 106, 107, 108)
    }

    // Frequency tuning profile for each music genre preset
    private data class GenreProfile(
        val name: String,
        val subThrScale: Float,
        val subAdaptiveScale: Float,
        val subRiseMin: Float,
        val midThr: Float,
        val midMult: Float,
        val bassCdOffset: Long,
        val midCdOffset: Long,
        val fanHoldOffset: Long,
        val minRms: Float
    )

    private val genreProfiles = listOf(
        // 0: Off (Default) — balanced with upgraded independent sub kick detection
        GenreProfile("Off",       1.00f, 1.00f, 2.2f, 9.0f,  1.05f,   0L,   0L,   0L, 3.0f),
        // 1: Rock — crisp drum kick, guitar/snare mids, natural dynamics
        GenreProfile("Rock",      0.95f, 1.02f, 2.8f, 10.0f, 1.06f,   5L,   0L,  15L, 2.8f),
        // 2: Classical — sensitive to soft lows and swelling strings
        GenreProfile("Classical", 0.55f, 0.90f, 1.0f, 5.5f,  1.00f,  25L,  20L,  65L, 1.8f),
        // 3: Pop — tight punchy bass and bright clap/vocal separation
        GenreProfile("Pop",       0.90f, 0.98f, 2.0f, 8.5f,  1.04f,   0L,  -5L,   0L, 2.6f),
        // 4: Hardstyle — fast kick recovery & transient punch for Hardstyle/Frenchcore/Hardtekk
        GenreProfile("Hardstyle", 0.78f, 0.92f, 1.6f, 8.0f,  1.01f, -15L, -10L, -15L, 2.5f)
    )

    private data class LedFrame(
        val logo: Int,
        val trig: Int,
        val fan: Int,
        val bri: Int,
        val imaxIdx: Int,
        val writeLogo: Boolean,
        val writeTrig: Boolean,
        val writeFan: Boolean,
        val forceOverwrite: Boolean
    )

    private class QuadColorCircle(context: Context, private val colors: IntArray) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#88FFFFFF")
            strokeWidth = 2.2f
        }
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val pad = 3f
            rect.set(pad, pad, width - pad, height - pad)
            for (i in 0 until 4) {
                paint.color = colors[i % colors.size]
                canvas.drawArc(rect, (i * 90f) - 90f, 90f, true, paint)
            }
            canvas.drawOval(rect, strokePaint)
        }
    }

    // UI Palette
    private val bgDark = Color.parseColor("#0B0D12")
    private val cardBg = Color.parseColor("#141720")
    private val cardStroke = Color.parseColor("#252A38")
    private val cardBBg = Color.parseColor("#1B1729")
    private val cardBStroke = Color.parseColor("#5A4691")
    private val presetActiveBg = Color.parseColor("#152E22")
    private val presetActiveStroke = Color.parseColor("#00E676")
    private val accentCyan = Color.parseColor("#00E5FF")
    private val accentPurple = Color.parseColor("#B388FF")
    private val accentRed = Color.parseColor("#FF3B5C")
    private val accentRedTrack = Color.parseColor("#66FF3B5C")
    private val offThumb = Color.parseColor("#6E768A")
    private val offTrack = Color.parseColor("#262B38")
    private val textPrimary = Color.parseColor("#F5F7FA")
    private val textMuted = Color.parseColor("#8B92A5")

    private var visualizer: Visualizer? = null
    private var audioThread: Thread? = null
    private var writerThread: Thread? = null
    private var suProcess: Process? = null
    private var suStream: DataOutputStream? = null
    private val latestFrame = AtomicReference<LedFrame?>(null)
    @Volatile private var running = false

    // Default startup toggles
    @Volatile private var logoEnabled = true
    @Volatile private var triggersEnabled = true
    @Volatile private var logoLyricMode = false
    @Volatile private var fanFollowsBeat = false
    @Volatile private var subwooferMode = true
    @Volatile private var raveMode = false
    @Volatile private var overwriteSystemLights = false

    // Independent Dual-Color (A/B) toggles
    @Volatile private var dualLogoMode = false
    @Volatile private var dualTrigMode = false
    @Volatile private var dualSubMode = true
    @Volatile private var dualSplitMode = false

    // Brightness Mode: 0 = Realistic, 1 = Middle, 2 = Off (Instant Snap)
    @Volatile private var brightnessPreset = 0
    @Volatile private var activePresetIndex = -1
    @Volatile private var forceRefresh = false
    @Volatile private var presetJustSwitched = false

    // Bass Sensitivity Mode: 0 = Heavy, 1 = Middle, 2 = Sensitive
    @Volatile private var bassSensMode = 1
    private val bassThresholds = floatArrayOf(30f, 18f, 10f)
    private val bassAdaptiveMult = floatArrayOf(1.12f, 1.03f, 0.94f)

    // Music Genre EQ Mode: 0 = Off (Default), 1 = Rock, 2 = Classical, 3 = Pop, 4 = Hardstyle
    @Volatile private var genreMode = 0

    // Color presets (1=Red, 2=Pink, 3=Orange, 4=Yellow, 5=Green, 6=Cyan, 7=Blue, 8=Magenta)
    @Volatile private var logoPresetA = 6
    @Volatile private var logoPresetB = 8
    @Volatile private var trigPresetA = 1
    @Volatile private var trigPresetB = 4
    @Volatile private var subPresetA = 1 // High bass default: Red
    @Volatile private var subPresetB = 7 // Low bass default: Blue

    // Saved manual state
    private var manualLogoA = 6; private var manualLogoB = 8
    private var manualTrigA = 1; private var manualTrigB = 4
    private var manualSubA = 1;  private var manualSubB = 7
    private var manualDualLogo = false; private var manualDualTrig = false
    private var manualDualSub = true;   private var manualDualSplit = false
    private var manualFanSub = true;    private var manualFanFol = false
    private var manualRave = false;     private var manualBri = 0
    private var manualLyric = false;    private var manualLogoEn = true; private var manualTrigEn = true

    // UI References
    private lateinit var permBanner: LinearLayout
    private lateinit var permBannerText: TextView
    private lateinit var batteryFixBtn: Button
    private lateinit var rootFixBtn: Button
    private lateinit var statusText: TextView
    private lateinit var meterText: TextView
    private lateinit var bassBar: ProgressBar
    private lateinit var toggleButton: Button
    private lateinit var presetTiles: MutableList<LinearLayout>
    private lateinit var briTiles: MutableList<LinearLayout>
    private lateinit var bassSensTiles: MutableList<LinearLayout>
    private lateinit var genreTiles: MutableList<LinearLayout>
    private lateinit var dualModeTiles: MutableList<LinearLayout>

    private lateinit var triggersTile: LinearLayout
    private lateinit var triggersSwitch: Switch
    private lateinit var logoTile: LinearLayout
    private lateinit var logoSwitch: Switch
    private lateinit var lyricTile: LinearLayout
    private lateinit var lyricSwitch: Switch
    private lateinit var overwriteTile: LinearLayout
    private lateinit var overwriteSwitch: Switch
    private lateinit var fanFollowTile: LinearLayout
    private lateinit var subwooferTile: LinearLayout
    private lateinit var raveTile: LinearLayout
    private lateinit var fanFollowSwitch: Switch
    private lateinit var subwooferSwitch: Switch
    private lateinit var raveSwitch: Switch

    private lateinit var logoColorATile: LinearLayout
    private lateinit var trigColorATile: LinearLayout
    private lateinit var subColorATile: LinearLayout
    private lateinit var logoColorBTile: LinearLayout
    private lateinit var trigColorBTile: LinearLayout
    private lateinit var subColorBTile: LinearLayout
    private lateinit var logoDualBtn: LinearLayout
    private lateinit var trigDualBtn: LinearLayout
    private lateinit var subDualBtn: LinearLayout
    private lateinit var dualBehaviorRow: LinearLayout

    private lateinit var logoColorARefresh: (Int) -> Unit
    private lateinit var logoColorBRefresh: (Int) -> Unit
    private lateinit var trigColorARefresh: (Int) -> Unit
    private lateinit var trigColorBRefresh: (Int) -> Unit
    private lateinit var subColorARefresh: (Int) -> Unit
    private lateinit var subColorBRefresh: (Int) -> Unit
    private lateinit var logoDualRefresh: (Boolean) -> Unit
    private lateinit var trigDualRefresh: (Boolean) -> Unit
    private lateinit var subDualRefresh: (Boolean) -> Unit

    private var updatingUiProgrammatically = false
    private var lastToastMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Lock to portrait so auto-rotate never recreates the Activity or stops sync
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgDark)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(28))
        }
        scroll.addView(root)

        // Header
        root.addView(TextView(this).apply {
            text = "REDSYNC"
            textSize = 26f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.14f
            setTextColor(textPrimary); gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(2))
        })
        root.addView(TextView(this).apply {
            text = "REDMAGIC 11 Pro  •  AW22XXX Audio Sync"
            textSize = 11.5f; setTextColor(textMuted); gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(16))
        })

        // Startup Permissions Disclaimer Banner
        permBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(Color.parseColor("#2A181D"), dp(14), accentRed, dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        permBannerText = TextView(this).apply {
            textSize = 12f; setTextColor(textPrimary); setPadding(0, 0, 0, dp(8))
        }
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        batteryFixBtn = Button(this).apply {
            text = "Disable Battery Opt."; textSize = 11.5f; setTextColor(Color.WHITE)
            background = roundRect(Color.parseColor("#3B242B"), dp(10), accentRed, dp(1))
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(8) }
            setOnClickListener { openBatteryOptimizationSettings() }
        }
        rootFixBtn = Button(this).apply {
            text = "Grant Root (su)"; textSize = 11.5f; setTextColor(Color.WHITE)
            background = roundRect(Color.parseColor("#3B242B"), dp(10), accentRed, dp(1))
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
            setOnClickListener { checkPermissionsBanner(forcePromptRoot = true) }
        }
        btnRow.addView(batteryFixBtn); btnRow.addView(rootFixBtn)
        permBanner.addView(permBannerText); permBanner.addView(btnRow)
        root.addView(permBanner)

        // Hero Telemetry Card
        val heroCard = makeCard().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        statusText = TextView(this).apply {
            text = "STOPPED  •  Fan RPM & Preset Untouched"
            textSize = 11.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(textMuted)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(5), dp(14), dp(5))
            background = roundRect(Color.parseColor("#1D212D"), dp(20), cardStroke, dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        meterText = TextView(this).apply {
            text = "SUB 0  •  MID 0  •  BRI 0  •  IMAX 6"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(accentCyan)
            gravity = Gravity.CENTER
            maxLines = 1
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(22)
            ).apply { bottomMargin = dp(10) }
        }
        bassBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
            progressDrawable = makeGradientProgressDrawable()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(10)).apply {
                bottomMargin = dp(16)
            }
        }
        toggleButton = Button(this).apply {
            text = "START SYNC"; textSize = 14f; typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setTextColor(Color.parseColor("#081018"))
            background = roundRect(accentCyan, dp(12), Color.TRANSPARENT, 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
            setOnClickListener { if (running) stopSync() else checkPermissionAndStart() }
        }
        heroCard.addView(statusText); heroCard.addView(meterText); heroCard.addView(bassBar); heroCard.addView(toggleButton)
        root.addView(heroCard)

        // Section: Brightness Dynamics
        root.addView(sectionHeader("BRIGHTNESS RESPONSE"))
        val briRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        briTiles = mutableListOf()
        listOf(
            Triple("🌙", "Realistic", "Deep dim"),
            Triple("🌗", "Middle", "Balanced"),
            Triple("☀️", "Off (Snap)", "Full blink gap")
        ).forEachIndexed { idx, (icon, label, sub) ->
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding(dp(8), dp(14), dp(8), dp(14))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < 2) marginEnd = dp(8)
                }
                addView(TextView(this@MainActivity).apply { text = icon; textSize = 22f; gravity = Gravity.CENTER })
                addView(TextView(this@MainActivity).apply {
                    text = label; textSize = 13f; typeface = Typeface.DEFAULT_BOLD
                    setTextColor(textPrimary); gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0)
                })
                addView(TextView(this@MainActivity).apply {
                    text = sub; textSize = 10.5f; setTextColor(textMuted); gravity = Gravity.CENTER
                })
            }
            tile.setOnClickListener {
                if (guardPresetLock()) return@setOnClickListener
                brightnessPreset = idx; forceRefresh = true; updateTileGroup(briTiles, idx)
            }
            briTiles.add(tile); briRow.addView(tile)
        }
        updateTileGroup(briTiles, brightnessPreset)
        root.addView(briRow)

        // Section: One-Tap Quick Presets (2x3 Grid)
        root.addView(sectionHeader("QUICK PRESETS"))
        presetTiles = mutableListOf()
        fun makeRow() = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val presetRow1 = makeRow()
        val presetRow2 = makeRow()
        val presetRow3 = makeRow()

        val cyberpunkBtn = makePresetTile("Cyberpunk", "Cyan • Magenta", intArrayOf(6, 8, 8, 6)) {
            applyPreset(0, lA = 6, lB = 8, tA = 8, tB = 6, sA = 8, sB = 6, dL = true, dT = true, dS = true, split = true, fanSub = true, fanFol = false, rave = false, bri = 0)
        }
        val bloodlineBtn = makePresetTile("Bloodline", "Red • Pink", intArrayOf(1, 2, 1, 2)) {
            applyPreset(1, lA = 1, lB = 2, tA = 1, tB = 2, sA = 1, sB = 2, dL = true, dT = true, dS = true, split = false, fanSub = true, fanFol = false, rave = false, bri = 0)
        }
        val acidBtn = makePresetTile("Acid Rave", "Green • Yellow", intArrayOf(5, 4, 5, 6)) {
            applyPreset(2, lA = 5, lB = 4, tA = 5, tB = 6, sA = 4, sB = 5, dL = true, dT = true, dS = true, split = false, fanSub = false, fanFol = true, rave = false, bri = 1)
        }
        val iceBtn = makePresetTile("Stealth Ice", "Blue • Cyan", intArrayOf(7, 6, 6, 7)) {
            applyPreset(3, lA = 7, lB = 6, tA = 6, tB = 7, sA = 6, sB = 7, dL = true, dT = true, dS = true, split = true, fanSub = true, fanFol = false, rave = false, bri = 1)
        }
        val riotBtn = makePresetTile("Neon Riot", "Multi Chaos", intArrayOf(8, 5, 4, 6)) {
            applyPreset(4, lA = 8, lB = 5, tA = 4, tB = 6, sA = 8, sB = 5, dL = true, dT = true, dS = true, split = true, fanSub = true, fanFol = false, rave = true, bri = 1)
        }
        val overdriveBtn = makePresetTile("Overdrive", "Snap Strobe", intArrayOf(1, 3, 4, 6)) {
            applyPreset(5, lA = 1, lB = 4, tA = 3, tB = 6, sA = 1, sB = 3, dL = true, dT = true, dS = true, split = true, fanSub = true, fanFol = false, rave = true, bri = 2)
        }

        (cyberpunkBtn.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        (acidBtn.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        (riotBtn.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        presetRow1.addView(cyberpunkBtn); presetRow1.addView(bloodlineBtn)
        presetRow2.addView(acidBtn); presetRow2.addView(iceBtn)
        presetRow3.addView(riotBtn); presetRow3.addView(overdriveBtn)
        presetTiles.addAll(listOf(cyberpunkBtn, bloodlineBtn, acidBtn, iceBtn, riotBtn, overdriveBtn))
        root.addView(presetRow1); root.addView(presetRow2); root.addView(presetRow3)
        root.addView(TextView(this).apply {
            text = "Switching presets performs a clean light & cache refresh so nothing bleeds over."
            textSize = 10.5f; setTextColor(textMuted); gravity = Gravity.CENTER
            setPadding(dp(8), dp(2), dp(8), dp(6))
        })

        // Section: Zones & Sync Modes
        root.addView(sectionHeader("ZONES & SYNC MODES"))

        triggersTile = makeToggleTile(
            "Triggers Enabled", "React shoulder triggers to mid/snare energy (172–430 Hz)", triggersEnabled,
            guard = { guardPresetLock() }
        ) {
            if (updatingUiProgrammatically) return@makeToggleTile
            triggersEnabled = it
            updateLockoutUI()
            forceRefresh = true
        }
        triggersSwitch = triggersTile.getChildAt(1) as Switch
        root.addView(triggersTile)

        logoTile = makeToggleTile(
            "Logo Enabled", "React back logo to audio (follows triggers unless Lyric is on)", logoEnabled,
            guard = { guardPresetLock() }
        ) {
            if (updatingUiProgrammatically) return@makeToggleTile
            logoEnabled = it
            updateLockoutUI()
            forceRefresh = true
        }
        logoSwitch = logoTile.getChildAt(1) as Switch
        root.addView(logoTile)

        lyricTile = makeToggleTile(
            "Logo: Vocal / Lyric Mode", "On: isolates 520–1900 Hz vocals  •  Off: follows triggers", logoLyricMode,
            guard = {
                if (guardPresetLock()) true
                else if (!logoEnabled) { showToast("Enable Logo first"); true } else false
            }
        ) {
            if (updatingUiProgrammatically) return@makeToggleTile
            logoLyricMode = it
            forceRefresh = true
        }
        lyricSwitch = lyricTile.getChildAt(1) as Switch
        root.addView(lyricTile)

        overwriteTile = makeToggleTile(
            "Overwrite Gaming & Default Lighting",
            "Periodically asserts RedSync over Game Space / stock LED presets",
            overwriteSystemLights
        ) {
            if (updatingUiProgrammatically) return@makeToggleTile
            overwriteSystemLights = it
            forceRefresh = true
        }
        overwriteSwitch = overwriteTile.getChildAt(1) as Switch
        root.addView(overwriteTile)

        fanFollowTile = makeToggleTile(
            "Fan Follows Beat", "1:1 mirror of triggers color & beat (off keeps preset)", fanFollowsBeat,
            guard = { guardPresetLock() }
        ) { checked ->
            if (updatingUiProgrammatically) return@makeToggleTile
            if (checked && subwooferMode) {
                updatingUiProgrammatically = true
                subwooferMode = false; subwooferSwitch.isChecked = false
                updatingUiProgrammatically = false
            }
            fanFollowsBeat = checked; updateLockoutUI(); forceRefresh = true
        }
        fanFollowSwitch = fanFollowTile.getChildAt(1) as Switch
        root.addView(fanFollowTile)

        subwooferTile = makeToggleTile(
            "Subwoofer Fan Mode", "Dedicated kick punch (43–129 Hz): High = A, Low = B", subwooferMode,
            guard = { guardPresetLock() }
        ) { checked ->
            if (updatingUiProgrammatically) return@makeToggleTile
            if (checked && fanFollowsBeat) {
                updatingUiProgrammatically = true
                fanFollowsBeat = false; fanFollowSwitch.isChecked = false
                updatingUiProgrammatically = false
            }
            subwooferMode = checked; updateLockoutUI(); forceRefresh = true
        }
        subwooferSwitch = subwooferTile.getChildAt(1) as Switch
        root.addView(subwooferTile)

        raveTile = makeToggleTile(
            "Rave Mode", "Auto-cycles full spectrum & 101–108 multi-colors on beats", raveMode,
            guard = { guardPresetLock() }
        ) { checked ->
            if (updatingUiProgrammatically) return@makeToggleTile
            raveMode = checked; updateLockoutUI(); forceRefresh = true
        }
        raveSwitch = raveTile.getChildAt(1) as Switch
        root.addView(raveTile)

        // Section: Color Presets
        root.addView(sectionHeader("COLOR PRESETS (MANUAL)"))

        val (lACard, lARefresh) = makeColorPickerTile("Back Logo", logoPresetA, isSecondary = false, zoneGuard = {
            if (!logoEnabled) { showToast("Enable Logo first"); true } else false
        }) { logoPresetA = it; forceRefresh = true }
        logoColorATile = lACard; logoColorARefresh = lARefresh

        val (tACard, tARefresh) = makeColorPickerTile("Triggers", trigPresetA, isSecondary = false, zoneGuard = {
            if (!triggersEnabled) { showToast("Enable Triggers first"); true } else false
        }) { trigPresetA = it; forceRefresh = true }
        trigColorATile = tACard; trigColorARefresh = tARefresh

        val (sACard, sARefresh) = makeColorPickerTile("Subwoofer (High Bass)", subPresetA, isSecondary = false, zoneGuard = {
            if (!subwooferMode) { showToast("Enable Subwoofer Mode first"); true } else false
        }) { subPresetA = it; forceRefresh = true }
        subColorATile = sACard; subColorARefresh = sARefresh

        dualBehaviorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = if (dualLogoMode || dualTrigMode) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        dualModeTiles = mutableListOf()
        listOf("🔁" to "Beat Alternate", "⚡" to "Freq Split").forEachIndexed { idx, (ico, title) ->
            val t = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding(dp(8), dp(12), dp(8), dp(12))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx == 0) marginEnd = dp(8)
                }
                addView(TextView(this@MainActivity).apply { text = ico; textSize = 20f; gravity = Gravity.CENTER })
                addView(TextView(this@MainActivity).apply {
                    text = title; textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD
                    setTextColor(textPrimary); gravity = Gravity.CENTER; setPadding(0, dp(3), 0, 0)
                })
            }
            t.setOnClickListener {
                if (guardPresetLock() || guardRaveLock()) return@setOnClickListener
                dualSplitMode = (idx == 1); forceRefresh = true; updateTileGroup(dualModeTiles, idx)
            }
            dualModeTiles.add(t); dualBehaviorRow.addView(t)
        }
        updateTileGroup(dualModeTiles, if (dualSplitMode) 1 else 0)

        val (lBCard, lBRefresh) = makeColorPickerTile("Back Logo", logoPresetB, isSecondary = true, zoneGuard = {
            if (!logoEnabled) { showToast("Enable Logo first"); true } else false
        }) { logoPresetB = it; forceRefresh = true }
        logoColorBTile = lBCard.apply { visibility = if (dualLogoMode) View.VISIBLE else View.GONE }
        logoColorBRefresh = lBRefresh

        val (tBCard, tBRefresh) = makeColorPickerTile("Triggers", trigPresetB, isSecondary = true, zoneGuard = {
            if (!triggersEnabled) { showToast("Enable Triggers first"); true } else false
        }) { trigPresetB = it; forceRefresh = true }
        trigColorBTile = tBCard.apply { visibility = if (dualTrigMode) View.VISIBLE else View.GONE }
        trigColorBRefresh = tBRefresh

        val (sBCard, sBRefresh) = makeColorPickerTile("Subwoofer (Low Bass)", subPresetB, isSecondary = true, zoneGuard = {
            if (!subwooferMode) { showToast("Enable Subwoofer Mode first"); true } else false
        }) { subPresetB = it; forceRefresh = true }
        subColorBTile = sBCard.apply { visibility = if (dualSubMode) View.VISIBLE else View.GONE }
        subColorBRefresh = sBRefresh

        val dualToggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val (lDBtn, lDRef) = makeCompactDualToggle("Logo A/B", dualLogoMode, zoneGuard = {
            if (!logoEnabled) { showToast("Enable Logo first"); true } else false
        }) { on ->
            dualLogoMode = on
            logoColorBTile.visibility = if (on) View.VISIBLE else View.GONE
            dualBehaviorRow.visibility = if (dualLogoMode || dualTrigMode) View.VISIBLE else View.GONE
            forceRefresh = true
        }
        logoDualBtn = lDBtn; logoDualRefresh = lDRef

        val (tDBtn, tDRef) = makeCompactDualToggle("Trig A/B", dualTrigMode, zoneGuard = {
            if (!triggersEnabled) { showToast("Enable Triggers first"); true } else false
        }) { on ->
            dualTrigMode = on
            trigColorBTile.visibility = if (on) View.VISIBLE else View.GONE
            dualBehaviorRow.visibility = if (dualLogoMode || dualTrigMode) View.VISIBLE else View.GONE
            forceRefresh = true
        }
        trigDualBtn = tDBtn; trigDualRefresh = tDRef

        val (sDBtn, sDRef) = makeCompactDualToggle("Sub A/B", dualSubMode, zoneGuard = {
            if (!subwooferMode) { showToast("Enable Subwoofer Mode first"); true } else false
        }) { on ->
            dualSubMode = on
            subColorBTile.visibility = if (on) View.VISIBLE else View.GONE
            forceRefresh = true
        }
        subDualBtn = sDBtn; subDualRefresh = sDRef

        (logoDualBtn.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6)
        (trigDualBtn.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6)
        dualToggleRow.addView(logoDualBtn); dualToggleRow.addView(trigDualBtn); dualToggleRow.addView(subDualBtn)

        root.addView(logoColorATile); root.addView(trigColorATile); root.addView(subColorATile)
        root.addView(sectionHeader("DUAL-COLOR (A / B) SWITCHES"))
        root.addView(dualToggleRow); root.addView(dualBehaviorRow)
        root.addView(logoColorBTile); root.addView(trigColorBTile); root.addView(subColorBTile)

        // Section: 3-Mode Bass Sensitivity
        root.addView(sectionHeader("BASS SENSITIVITY"))
        val sensRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        bassSensTiles = mutableListOf()
        listOf(
            Triple("💥", "Heavy", "Bass boosted"),
            Triple("🎚️", "Middle", "Balanced"),
            Triple("🪶", "Sensitive", "Light bass")
        ).forEachIndexed { idx, (icon, label, sub) ->
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding(dp(8), dp(14), dp(8), dp(14))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < 2) marginEnd = dp(8)
                }
                addView(TextView(this@MainActivity).apply { text = icon; textSize = 20f; gravity = Gravity.CENTER })
                addView(TextView(this@MainActivity).apply {
                    text = label; textSize = 13f; typeface = Typeface.DEFAULT_BOLD
                    setTextColor(textPrimary); gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0)
                })
                addView(TextView(this@MainActivity).apply {
                    text = sub; textSize = 10.5f; setTextColor(textMuted); gravity = Gravity.CENTER
                })
            }
            tile.setOnClickListener {
                if (!subwooferMode && !fanFollowsBeat) {
                    showToast("Enable Subwoofer or Fan Follows Beat")
                    return@setOnClickListener
                }
                bassSensMode = idx
                updateTileGroup(bassSensTiles, idx)
            }
            bassSensTiles.add(tile); sensRow.addView(tile)
        }
        updateTileGroup(bassSensTiles, bassSensMode)
        root.addView(sensRow)

        // Section: Music Genre Frequency Presets (Off default, Rock, Classical, Pop, Hardstyle)
        root.addView(sectionHeader("MUSIC GENRE TUNING"))
        genreTiles = mutableListOf()
        val genreRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val genreRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        listOf(
            Triple("⚖️", "Off", "Default"),
            Triple("🎸", "Rock", "Punch & mids"),
            Triple("🎻", "Classical", "Soft swells"),
            Triple("🎤", "Pop", "Vocals & clap"),
            Triple("⚡", "Hardstyle", "Fast kicks")
        ).forEachIndexed { idx, (icon, label, sub) ->
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding(dp(6), dp(12), dp(6), dp(12))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx != 2 && idx != 4) marginEnd = dp(8)
                }
                addView(TextView(this@MainActivity).apply { text = icon; textSize = 18f; gravity = Gravity.CENTER })
                addView(TextView(this@MainActivity).apply {
                    text = label; textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD
                    setTextColor(textPrimary); gravity = Gravity.CENTER; setPadding(0, dp(3), 0, 0)
                })
                addView(TextView(this@MainActivity).apply {
                    text = sub; textSize = 10f; setTextColor(textMuted); gravity = Gravity.CENTER
                })
            }
            tile.setOnClickListener {
                genreMode = idx
                forceRefresh = true
                updateTileGroup(genreTiles, idx)
            }
            genreTiles.add(tile)
            if (idx < 3) genreRow1.addView(tile) else genreRow2.addView(tile)
        }
        updateTileGroup(genreTiles, genreMode)
        root.addView(genreRow1)
        root.addView(genreRow2)

        // Safety Reset Button
        root.addView(Button(this).apply {
            text = "RESET APP TO DEFAULTS"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.05f
            setTextColor(accentRed)
            background = roundRect(Color.parseColor("#211419"), dp(12), accentRed, dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)
            ).apply { topMargin = dp(18) }
            setOnClickListener { resetAppToDefaults() }
        })

        // Watermark & Fair-Use Copyright Notice
        root.addView(TextView(this).apply {
            text = "App by KroLe  •  REDMAGIC 11 Pro"
            textSize = 11.5f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.05f
            setTextColor(Color.parseColor("#6E768A")); gravity = Gravity.CENTER; setPadding(0, dp(22), 0, dp(2))
        })
        root.addView(TextView(this).apply {
            text = "© 2026 KroLe  •  RedSync  •  Free for personal, non-commercial use."
            textSize = 10f; setTextColor(Color.parseColor("#4D5364")); gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(8))
        })

        updateLockoutUI()
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        checkPermissionsBanner()
    }

    private fun refreshAllColorPickersUI() {
        logoColorARefresh(logoPresetA); logoColorBRefresh(logoPresetB)
        trigColorARefresh(trigPresetA); trigColorBRefresh(trigPresetB)
        subColorARefresh(subPresetA);   subColorBRefresh(subPresetB)
        logoDualRefresh(dualLogoMode);  trigDualRefresh(dualTrigMode); subDualRefresh(dualSubMode)
    }

    private fun resetAppToDefaults() {
        if (running) stopSync()

        Thread {
            try {
                val p = Runtime.getRuntime().exec("su")
                DataOutputStream(p.outputStream).apply {
                    writeBytes("echo 1 > ${Led.HWEN}\n")
                    writeBytes("echo 0x1002000 > ${Led.EFFECT}\n")
                    writeBytes("echo 0x2002000 > ${Led.EFFECT}\n")
                    writeBytes("echo 0x3002000 > ${Led.EFFECT}\n")
                    writeBytes("echo 1 > ${Led.CFG}\n")
                    writeBytes("echo 0 > ${Led.BRIGHTNESS}\n")
                    writeBytes("echo ${Led.DEFAULT_IMAX} > ${Led.IMAX}\n")
                    writeBytes("echo 128 > ${Led.BRIGHTNESS}\nexit\n")
                    flush(); close()
                }
                p.waitFor()
            } catch (_: Exception) {}
        }.start()

        latestFrame.set(null)
        logoEnabled = true; triggersEnabled = true; logoLyricMode = false
        fanFollowsBeat = false; subwooferMode = true; raveMode = false
        overwriteSystemLights = false
        dualLogoMode = false; dualTrigMode = false; dualSubMode = true; dualSplitMode = false
        brightnessPreset = 0; bassSensMode = 1; genreMode = 0; activePresetIndex = -1
        logoPresetA = 6; logoPresetB = 8; trigPresetA = 1; trigPresetB = 4
        subPresetA = 1; subPresetB = 7

        manualLogoA = 6; manualLogoB = 8; manualTrigA = 1; manualTrigB = 4
        manualSubA = 1; manualSubB = 7
        manualDualLogo = false; manualDualTrig = false; manualDualSub = true; manualDualSplit = false
        manualFanSub = true; manualFanFol = false; manualRave = false; manualBri = 0
        manualLyric = false; manualLogoEn = true; manualTrigEn = true

        updatingUiProgrammatically = true
        triggersSwitch.isChecked = true
        logoSwitch.isChecked = true
        lyricSwitch.isChecked = false
        overwriteSwitch.isChecked = false
        fanFollowSwitch.isChecked = false
        subwooferSwitch.isChecked = true
        raveSwitch.isChecked = false
        updatingUiProgrammatically = false

        refreshAllColorPickersUI()
        updateTileGroup(briTiles, 0)
        updateTileGroup(bassSensTiles, 1)
        updateTileGroup(genreTiles, 0)
        updateTileGroup(dualModeTiles, 0)
        logoColorBTile.visibility = View.GONE
        trigColorBTile.visibility = View.GONE
        subColorBTile.visibility = View.VISIBLE
        dualBehaviorRow.visibility = View.GONE
        meterText.text = "SUB 0  •  MID 0  •  BRI 0  •  IMAX 6"
        bassBar.progress = 0
        updateLockoutUI()
        showToast("RedSync reset to defaults")
    }

    private fun makeGradientProgressDrawable(): LayerDrawable {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(6).toFloat()
            setColor(Color.parseColor("#1D2230"))
        }
        val fg = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(accentCyan, accentPurple, accentRed)
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(6).toFloat()
        }
        val clip = ClipDrawable(fg, Gravity.START, ClipDrawable.HORIZONTAL)
        return LayerDrawable(arrayOf(bg, clip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
    }

    private fun isBatteryOptIgnored(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun openBatteryOptimizationSettings() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                showToast("Open Settings → Apps → RedSync → Battery")
            }
        }
    }

    private fun checkPermissionsBanner(forcePromptRoot: Boolean = false) {
        val batOk = isBatteryOptIgnored()
        Thread {
            val rootOk = try {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
                p.waitFor() == 0
            } catch (_: Exception) { false }

            runOnUiThread {
                if (batOk && rootOk) {
                    permBanner.visibility = View.GONE
                } else {
                    val missing = mutableListOf<String>()
                    if (!batOk) missing.add("Battery Optimization (Unrestricted)")
                    if (!rootOk) missing.add("Superuser / Root (ReSukiSU)")
                    permBannerText.text = "Missing required setup:\n• " + missing.joinToString("\n• ")
                    batteryFixBtn.visibility = if (batOk) View.GONE else View.VISIBLE
                    rootFixBtn.visibility = if (rootOk) View.GONE else View.VISIBLE
                    permBanner.visibility = View.VISIBLE
                    if (forcePromptRoot && !rootOk) {
                        showToast("Approve RedSync inside ReSukiSU / your root manager")
                    }
                }
            }
        }.start()
    }

    private fun applyPreset(
        index: Int,
        lA: Int, lB: Int, tA: Int, tB: Int, sA: Int, sB: Int,
        dL: Boolean, dT: Boolean, dS: Boolean, split: Boolean,
        fanSub: Boolean, fanFol: Boolean, rave: Boolean, bri: Int
    ) {
        if (!running) {
            showToast("Start Sync to enable presets")
            return
        }

        // Flush previous frame & trigger clean zone reset so nothing bleeds over
        latestFrame.set(null)
        presetJustSwitched = true
        forceRefresh = true

        if (activePresetIndex == index) {
            activePresetIndex = -1
            logoPresetA = manualLogoA; logoPresetB = manualLogoB
            trigPresetA = manualTrigA; trigPresetB = manualTrigB
            subPresetA = manualSubA;   subPresetB = manualSubB
            dualLogoMode = manualDualLogo; dualTrigMode = manualDualTrig
            dualSubMode = manualDualSub;   dualSplitMode = manualDualSplit
            subwooferMode = manualFanSub;  fanFollowsBeat = manualFanFol
            raveMode = manualRave;         brightnessPreset = manualBri
            logoLyricMode = manualLyric;   logoEnabled = manualLogoEn; triggersEnabled = manualTrigEn

            updatingUiProgrammatically = true
            triggersSwitch.isChecked = triggersEnabled
            logoSwitch.isChecked = logoEnabled
            lyricSwitch.isChecked = logoLyricMode
            subwooferSwitch.isChecked = subwooferMode
            fanFollowSwitch.isChecked = fanFollowsBeat
            raveSwitch.isChecked = raveMode
            updatingUiProgrammatically = false

            refreshAllColorPickersUI()
            updateTileGroup(briTiles, brightnessPreset)
            updateTileGroup(dualModeTiles, if (dualSplitMode) 1 else 0)
            logoColorBTile.visibility = if (dualLogoMode) View.VISIBLE else View.GONE
            trigColorBTile.visibility = if (dualTrigMode) View.VISIBLE else View.GONE
            subColorBTile.visibility = if (dualSubMode) View.VISIBLE else View.GONE
            dualBehaviorRow.visibility = if (dualLogoMode || dualTrigMode) View.VISIBLE else View.GONE
            updateLockoutUI()
            showToast("Returned to manual mode")
            return
        }

        if (activePresetIndex == -1) {
            manualLogoA = logoPresetA; manualLogoB = logoPresetB
            manualTrigA = trigPresetA; manualTrigB = trigPresetB
            manualSubA = subPresetA;   manualSubB = subPresetB
            manualDualLogo = dualLogoMode; manualDualTrig = dualTrigMode
            manualDualSub = dualSubMode;   manualDualSplit = dualSplitMode
            manualFanSub = subwooferMode;  manualFanFol = fanFollowsBeat
            manualRave = raveMode;         manualBri = brightnessPreset
            manualLyric = logoLyricMode;   manualLogoEn = logoEnabled; manualTrigEn = triggersEnabled
        }

        activePresetIndex = index
        triggersEnabled = true; logoEnabled = true; logoLyricMode = false
        raveMode = rave
        logoPresetA = lA; logoPresetB = lB
        trigPresetA = tA; trigPresetB = tB
        subPresetA = sA;  subPresetB = sB
        dualLogoMode = dL; dualTrigMode = dT; dualSubMode = dS; dualSplitMode = split
        subwooferMode = fanSub; fanFollowsBeat = fanFol
        brightnessPreset = bri

        updatingUiProgrammatically = true
        triggersSwitch.isChecked = true
        logoSwitch.isChecked = true
        lyricSwitch.isChecked = false
        subwooferSwitch.isChecked = fanSub
        fanFollowSwitch.isChecked = fanFol
        raveSwitch.isChecked = rave
        updatingUiProgrammatically = false

        refreshAllColorPickersUI()
        updateTileGroup(briTiles, bri)
        updateTileGroup(dualModeTiles, if (split) 1 else 0)
        logoColorBTile.visibility = if (dL) View.VISIBLE else View.GONE
        trigColorBTile.visibility = if (dT) View.VISIBLE else View.GONE
        subColorBTile.visibility = if (dS) View.VISIBLE else View.GONE
        dualBehaviorRow.visibility = if (dL || dT) View.VISIBLE else View.GONE
        updateLockoutUI()
    }

    private fun makePresetTile(
        title: String, sub: String, colorIds: IntArray, onClick: () -> Unit
    ): LinearLayout {
        val hexColors = colorIds.map { Led.hexForId(it) }.toIntArray()
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = roundRect(cardBg, dp(12), cardStroke, dp(1))
            setPadding(dp(12), dp(12), dp(10), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(QuadColorCircle(this@MainActivity, hexColors).apply {
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) }
            })
            val col = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = title; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setTextColor(textPrimary)
                })
                addView(TextView(this@MainActivity).apply {
                    text = sub; textSize = 10f; setTextColor(textMuted)
                })
            }
            addView(col); setOnClickListener { onClick() }
        }
    }

    private fun updateLockoutUI() {
        val presetActive = activePresetIndex != -1

        presetTiles.forEachIndexed { idx, tile ->
            val isSel = running && idx == activePresetIndex
            tile.alpha = if (!running) 0.42f else 1.0f
            tile.background = roundRect(
                if (isSel) presetActiveBg else cardBg, dp(12),
                if (isSel) presetActiveStroke else cardStroke, if (isSel) dp(2) else dp(1)
            )
        }

        briTiles.forEach { it.alpha = if (presetActive) 0.45f else 1.0f }

        triggersTile.alpha = if (presetActive) 0.45f else 1.0f
        triggersSwitch.isEnabled = !presetActive
        logoTile.alpha = if (presetActive) 0.45f else 1.0f
        logoSwitch.isEnabled = !presetActive

        lyricTile.alpha = if (!presetActive && logoEnabled) 1.0f else 0.42f
        lyricSwitch.isEnabled = !presetActive && logoEnabled

        val globalColorsLocked = presetActive || raveMode
        val logoColorsLocked = globalColorsLocked || !logoEnabled
        val trigColorsLocked = globalColorsLocked || !triggersEnabled
        val subColorsLocked = globalColorsLocked || !subwooferMode

        logoColorATile.alpha = if (logoColorsLocked) 0.42f else 1.0f
        logoColorBTile.alpha = if (logoColorsLocked) 0.42f else 1.0f
        logoDualBtn.alpha = if (logoColorsLocked) 0.42f else 1.0f

        trigColorATile.alpha = if (trigColorsLocked) 0.42f else 1.0f
        trigColorBTile.alpha = if (trigColorsLocked) 0.42f else 1.0f
        trigDualBtn.alpha = if (trigColorsLocked) 0.42f else 1.0f

        subColorATile.alpha = if (subColorsLocked) 0.42f else 1.0f
        subColorBTile.alpha = if (subColorsLocked) 0.42f else 1.0f
        subDualBtn.alpha = if (subColorsLocked) 0.42f else 1.0f

        dualBehaviorRow.alpha = if (globalColorsLocked || (!logoEnabled && !triggersEnabled)) 0.42f else 1.0f

        fanFollowTile.alpha = if (presetActive || subwooferMode) 0.45f else 1.0f
        subwooferTile.alpha = if (presetActive || fanFollowsBeat) 0.45f else 1.0f
        raveTile.alpha = if (presetActive) 0.45f else 1.0f

        fanFollowSwitch.isEnabled = !presetActive
        subwooferSwitch.isEnabled = !presetActive
        raveSwitch.isEnabled = !presetActive

        val fanAnyOn = subwooferMode || fanFollowsBeat
        bassSensTiles.forEach { it.alpha = if (fanAnyOn) 1.0f else 0.42f }
    }

    private fun guardPresetLock(): Boolean {
        if (activePresetIndex == -1) return false
        showToast("Disable the active preset to customize manually")
        return true
    }

    private fun guardRaveLock(): Boolean {
        if (!raveMode) return false
        showToast("Turn off Rave Mode to customize colors")
        return true
    }

    private fun showToast(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastToastMs > 850L) {
            lastToastMs = now
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun makeCompactDualToggle(
        title: String, initial: Boolean, zoneGuard: (() -> Boolean)? = null, onChange: (Boolean) -> Unit
    ): Pair<LinearLayout, (Boolean) -> Unit> {
        var active = initial
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(12), dp(10), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val label = TextView(this).apply {
            text = title; textSize = 12f; typeface = Typeface.DEFAULT_BOLD; setTextColor(textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val dot = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(11), dp(11)) }
        fun refreshStyle() {
            tile.background = roundRect(
                if (active) cardBBg else cardBg, dp(12),
                if (active) accentPurple else cardStroke, if (active) dp(2) else dp(1)
            )
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(if (active) accentRed else offThumb)
            }
        }
        refreshStyle()
        tile.addView(label); tile.addView(dot)
        tile.setOnClickListener {
            if (guardPresetLock() || guardRaveLock()) return@setOnClickListener
            if (zoneGuard != null && zoneGuard()) return@setOnClickListener
            active = !active; refreshStyle(); onChange(active)
        }
        return tile to { newActive -> active = newActive; refreshStyle() }
    }

    private fun updateTileGroup(tiles: List<LinearLayout>, selectedIndex: Int) {
        tiles.forEachIndexed { idx, tile ->
            val sel = idx == selectedIndex
            tile.background = roundRect(
                if (sel) Color.parseColor("#2A1620") else cardBg, dp(14),
                if (sel) accentRed else cardStroke, if (sel) dp(2) else dp(1)
            )
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun roundRect(fill: Int, radiusPx: Int, strokeColor: Int, strokeW: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE; cornerRadius = radiusPx.toFloat(); setColor(fill)
            if (strokeW > 0) setStroke(strokeW, strokeColor)
        }

    private fun makeCard(bg: Int = cardBg, stroke: Int = cardStroke): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = roundRect(bg, dp(16), stroke, dp(1))
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
    }

    private fun sectionHeader(title: String): TextView = TextView(this).apply {
        text = title; textSize = 11f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.08f
        setTextColor(textMuted); setPadding(dp(4), dp(16), dp(4), dp(8))
    }

    private fun makeToggleTile(
        title: String,
        subtitle: String,
        initial: Boolean,
        guard: (() -> Boolean)? = null,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = roundRect(cardBg, dp(14), cardStroke, dp(1))
            setPadding(dp(16), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
            addView(TextView(this@MainActivity).apply {
                text = title; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setTextColor(textPrimary)
            })
            addView(TextView(this@MainActivity).apply {
                text = subtitle; textSize = 11.5f; setTextColor(textMuted); setPadding(0, dp(2), 0, 0)
            })
        }
        val sw = Switch(this).apply {
            isChecked = initial
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked))
            thumbTintList = ColorStateList(states, intArrayOf(accentRed, offThumb))
            trackTintList = ColorStateList(states, intArrayOf(accentRedTrack, offTrack))
            setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        }
        tile.addView(textCol); tile.addView(sw)
        tile.setOnClickListener {
            if (guard != null && guard()) return@setOnClickListener
            sw.toggle()
        }
        return tile
    }

    private fun makeColorPickerTile(
        label: String, selectedId: Int, isSecondary: Boolean, zoneGuard: (() -> Boolean)? = null, onSelect: (Int) -> Unit
    ): Pair<LinearLayout, (Int) -> Unit> {
        val card = if (isSecondary) makeCard(cardBBg, cardBStroke) else makeCard()
        card.setOnClickListener {
            if (guardPresetLock() || guardRaveLock()) return@setOnClickListener
            zoneGuard?.invoke()
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(12))
        }
        val currentSwatch = Led.SOLID_COLORS.firstOrNull { it.id == selectedId } ?: Led.SOLID_COLORS[4]
        val previewDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(Color.parseColor(currentSwatch.hex)); setStroke(dp(2), Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) }
        }
        val titleView = TextView(this).apply {
            text = "$label  •  ${currentSwatch.name}"; textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD; setTextColor(textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val badge = TextView(this).apply {
            text = if (isSecondary) "COLOR B" else "COLOR A"
            textSize = 9.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (isSecondary) accentPurple else accentCyan)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = roundRect(
                if (isSecondary) Color.parseColor("#2E234A") else Color.parseColor("#132C36"),
                dp(8), Color.TRANSPARENT, 0
            )
        }
        header.addView(previewDot); header.addView(titleView); header.addView(badge)
        card.addView(header)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val dotViews = mutableListOf<Pair<Led.Swatch, View>>()

        fun applyVisualSelection(id: Int) {
            val target = Led.SOLID_COLORS.firstOrNull { it.id == id } ?: Led.SOLID_COLORS[0]
            for ((s, v) in dotViews) {
                val sel = s.id == target.id
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(Color.parseColor(s.hex))
                    setStroke(if (sel) dp(3) else dp(1), if (sel) Color.WHITE else Color.parseColor("#33FFFFFF"))
                }
            }
            previewDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(Color.parseColor(target.hex)); setStroke(dp(2), Color.WHITE)
            }
            titleView.text = "$label  •  ${target.name}"
        }

        for (swatch in Led.SOLID_COLORS) {
            val slot = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
            }
            val dot = View(this).apply {
                val isSel = swatch.id == selectedId
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(Color.parseColor(swatch.hex))
                    setStroke(if (isSel) dp(3) else dp(1), if (isSel) Color.WHITE else Color.parseColor("#33FFFFFF"))
                }
                layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
            }
            slot.setOnClickListener {
                if (guardPresetLock() || guardRaveLock()) return@setOnClickListener
                if (zoneGuard != null && zoneGuard()) return@setOnClickListener
                applyVisualSelection(swatch.id)
                onSelect(swatch.id)
            }
            dotViews.add(swatch to dot)
            slot.addView(dot)
            row.addView(slot)
        }
        card.addView(row)
        return card to ::applyVisualSelection
    }

    private fun checkPermissionAndStart() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) startSync()
        else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) startSync()
        else statusText.text = "RECORD_AUDIO permission required"
    }

    private fun startSync() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val proc = Runtime.getRuntime().exec("su")
            suProcess = proc
            suStream = DataOutputStream(proc.outputStream).apply {
                writeBytes("echo 1 > ${Led.HWEN}\n"); flush()
            }

            // Drain stdout & stderr so the su shell never deadlocks
            Thread {
                val buf = ByteArray(1024)
                try {
                    while (running && proc.inputStream.read(buf) != -1) {}
                } catch (_: Exception) {}
            }.start()
            Thread {
                val buf = ByteArray(1024)
                try {
                    while (running && proc.errorStream.read(buf) != -1) {}
                } catch (_: Exception) {}
            }.start()

            val size = Visualizer.getCaptureSizeRange()[1]
            val vis = Visualizer(0).apply { captureSize = size; enabled = true }
            visualizer = vis
            latestFrame.set(null)
            running = true
            forceRefresh = true
            updateLockoutUI()

            // Dedicated WRITER thread with periodic cache clear (~2.5s) ONLY when lights are active
            writerThread = Thread {
                val cmdBuf = StringBuilder(256)
                var lastLogo = -1; var lastTrig = -1; var lastFan = -1
                var lastBri = -1; var lastImaxIdx = -1
                var lastCacheClear = System.currentTimeMillis()

                while (running) {
                    val frame = latestFrame.getAndSet(null)
                    if (frame == null) {
                        try { Thread.sleep(8) } catch (_: Exception) {}
                        continue
                    }

                    val isLit = frame.bri > 0 || frame.logo != 0 || frame.trig != 0 || frame.fan != 0
                    val now = System.currentTimeMillis()
                    val periodicClear = isLit && (now - lastCacheClear >= 2500L)
                    if (frame.forceOverwrite || periodicClear) {
                        lastLogo = -1
                        lastTrig = -1
                        lastFan = -1
                        lastBri = -1
                        lastImaxIdx = -1
                        lastCacheClear = now
                    }

                    cmdBuf.setLength(0)
                    var wroteZone = false

                    if (frame.forceOverwrite || periodicClear) {
                        cmdBuf.append("echo 1 > ").append(Led.HWEN).append('\n')
                    }
                    if (frame.writeLogo && frame.logo != lastLogo) {
                        lastLogo = frame.logo
                        cmdBuf.append("echo ").append(Led.ZONE_LOGO.format(frame.logo)).append(" > ").append(Led.EFFECT).append('\n')
                        wroteZone = true
                    }
                    if (frame.writeTrig && frame.trig != lastTrig) {
                        lastTrig = frame.trig
                        cmdBuf.append("echo ").append(Led.ZONE_TRIG.format(frame.trig)).append(" > ").append(Led.EFFECT).append('\n')
                        wroteZone = true
                    }
                    if (frame.writeFan && frame.fan != lastFan) {
                        lastFan = frame.fan
                        cmdBuf.append("echo ").append(Led.ZONE_FAN.format(frame.fan)).append(" > ").append(Led.EFFECT).append('\n')
                        wroteZone = true
                    }
                    if (wroteZone) {
                        cmdBuf.append("echo 1 > ").append(Led.CFG).append('\n')
                    }
                    if (frame.bri != lastBri) {
                        lastBri = frame.bri
                        cmdBuf.append("echo ").append(frame.bri).append(" > ").append(Led.BRIGHTNESS).append('\n')
                    }
                    if (frame.imaxIdx != lastImaxIdx) {
                        lastImaxIdx = frame.imaxIdx
                        cmdBuf.append("echo ").append(Led.IMAX_LEVELS[frame.imaxIdx]).append(" > ").append(Led.IMAX).append('\n')
                    }

                    if (cmdBuf.isNotEmpty()) {
                        try {
                            suStream?.apply {
                                writeBytes(cmdBuf.toString())
                                flush()
                            }
                        } catch (_: Exception) {
                            if (!running) break
                        }
                    }

                    try { Thread.sleep(20) } catch (_: Exception) {}
                }
            }.apply { start() }

            // Dedicated AUDIO thread with independent subwoofer kick-punch detection + genre tuning
            audioThread = Thread {
                val fft = ByteArray(size)
                val wave = ByteArray(size)

                var li = 0; var ti = 0; var fmi = 0
                var altLogo = false; var altTrig = false
                var lastPitchBin = -1
                var curTrig = 0; var curLogo = 0; var curFan = 0

                var avgSub = 16f; var prevSub = 0f
                var avgMid = 14f
                var avgVox = 6.0f; var prevVox = 0f
                var buildupRms = 12f; var syllMod = 0f

                var lastBass = 0L; var lastMid = 0L; var lastVox = 0L
                var lastOverwrite = 0L; var lastUi = 0L
                var silentSince = 0L
                var sentOff = false

                while (running) {
                    try {
                        val now = System.currentTimeMillis()
                        val genre = genreProfiles[genreMode]

                        // Clean state wipe when user switches presets so nothing bleeds over
                        if (presetJustSwitched) {
                            presetJustSwitched = false
                            curTrig = 0; curLogo = 0; curFan = 0
                            lastBass = 0L; lastMid = 0L; lastVox = 0L
                            altLogo = false; altTrig = false
                            latestFrame.set(
                                LedFrame(
                                    logo = 0, trig = 0, fan = 0, bri = 0, imaxIdx = 0,
                                    writeLogo = true, writeTrig = true, writeFan = true, forceOverwrite = true
                                )
                            )
                            Thread.sleep(16)
                            continue
                        }

                        val musicPlaying = audioManager.isMusicActive

                        if (!musicPlaying) {
                            if (!sentOff) {
                                curLogo = 0; curTrig = 0; curFan = 0
                                latestFrame.set(
                                    LedFrame(
                                        logo = 0, trig = 0, fan = 0, bri = 0, imaxIdx = 0,
                                        writeLogo = true, writeTrig = true, writeFan = true, forceOverwrite = false
                                    )
                                )
                                sentOff = true
                                runOnUiThread {
                                    bassBar.progress = 0
                                    meterText.text = "SUB 0  •  MID 0  •  BRI 0  •  IMAX 0"
                                }
                            }
                            prevVox = 0f; prevSub = 0f
                            Thread.sleep(20)
                            continue
                        }

                        vis.getFft(fft)
                        vis.getWaveForm(wave)

                        var sumSq = 0L
                        for (i in wave.indices step 2) {
                            val s = (wave[i].toInt() and 0xFF) - 128
                            sumSq += (s * s).toLong()
                        }
                        val rms = sqrt(sumSq / (wave.size / 2.0)).toFloat()

                        if (rms < 1.8f) {
                            if (silentSince == 0L) silentSince = now
                            if (now - silentSince >= 80L && !sentOff) {
                                curLogo = 0; curTrig = 0; curFan = 0
                                latestFrame.set(
                                    LedFrame(
                                        logo = 0, trig = 0, fan = 0, bri = 0, imaxIdx = 0,
                                        writeLogo = true, writeTrig = true, writeFan = true, forceOverwrite = false
                                    )
                                )
                                sentOff = true
                                runOnUiThread {
                                    bassBar.progress = 0
                                    meterText.text = "SUB 0  •  MID 0  •  BRI 0  •  IMAX 0"
                                }
                            }
                            Thread.sleep(16)
                            continue
                        } else {
                            silentSince = 0L
                            sentOff = false
                        }

                        if (rms > 2f) buildupRms = buildupRms * 0.985f + rms * 0.015f

                        // Dedicated Subwoofer band: ~43 Hz (low), ~86 Hz (kick), ~129 Hz (punch)
                        val subLow = hypot(fft[2].toDouble(), fft[3].toDouble()).toFloat()
                        val subHigh = hypot(fft[4].toDouble(), fft[5].toDouble()).toFloat()
                        val subPunch = hypot(fft[6].toDouble(), fft[7].toDouble()).toFloat()
                        val trueSub = maxOf(subLow, subHigh, subPunch * 0.92f)
                        val subRise = trueSub - prevSub

                        // Triggers / Mid band shifted up to ~172–430 Hz so it stays distinct from sub kicks
                        var midLow = 0f
                        for (i in 8..12 step 2) midLow += hypot(fft[i].toDouble(), fft[i + 1].toDouble()).toFloat()
                        midLow /= 3f

                        var midHigh = 0f
                        for (i in 14..20 step 2) midHigh += hypot(fft[i].toDouble(), fft[i + 1].toDouble()).toFloat()
                        midHigh /= 4f
                        val mid = (midLow + midHigh) * 0.5f

                        // Vocal band (~520–1900 Hz)
                        var peakVox = 0f; var sumVox = 0f
                        var peakBin = -1; var countVox = 0
                        var voxLowSum = 0f; var voxHighSum = 0f
                        for (i in 24..88 step 2) {
                            val mag = hypot(fft[i].toDouble(), fft[i + 1].toDouble()).toFloat()
                            sumVox += mag; countVox++
                            if (i <= 54) voxLowSum += mag else voxHighSum += mag
                            if (mag > peakVox) { peakVox = mag; peakBin = i }
                        }
                        val avgBandVox = sumVox / maxOf(1, countVox)

                        var hiFizz = 0f
                        for (i in 200..300 step 2) {
                            if (i + 1 < fft.size) hiFizz += hypot(fft[i].toDouble(), fft[i + 1].toDouble()).toFloat()
                        }
                        hiFizz /= 51f

                        val deltaVox = abs(peakVox - prevVox)
                        syllMod = syllMod * 0.88f + deltaVox * 0.12f
                        val isVocal = peakVox > 5.0f && peakVox > avgBandVox * 1.8f &&
                                peakVox > mid * 0.55f && hiFizz < peakVox * 0.72f && syllMod > 0.7f

                        if (trueSub > 5f) avgSub = avgSub * 0.80f + trueSub * 0.20f
                        if (mid > 5f) avgMid = avgMid * 0.84f + mid * 0.16f
                        if (peakVox > 3.2f) avgVox = avgVox * 0.86f + peakVox * 0.14f

                        val isSnap = (brightnessPreset == 2)
                        val bassCd = ((if (isSnap) 65L else 52L) + genre.bassCdOffset).coerceAtLeast(38L)
                        val midCd  = ((if (isSnap) 75L else 60L) + genre.midCdOffset).coerceAtLeast(42L)
                        val voxCd  = if (isSnap) 95L else 80L

                        val subThr = bassThresholds[bassSensMode] * genre.subThrScale
                        val subMult = bassAdaptiveMult[bassSensMode] * genre.subAdaptiveScale
                        val kickAttack = subRise >= genre.subRiseMin && trueSub > subThr * 0.85f
                        val hitBass = rms > genre.minRms &&
                                ((trueSub > subThr && trueSub > avgSub * subMult) || kickAttack) &&
                                now - lastBass > bassCd

                        val hitMid = rms > genre.minRms &&
                                mid > genre.midThr && mid > avgMid * genre.midMult &&
                                now - lastMid > midCd

                        val pitchChanged = lastPitchBin != -1 &&
                                abs(peakBin - lastPitchBin) >= 3 && peakVox > prevVox * 0.90f
                        val syllableAttack = peakVox > prevVox && peakVox > avgVox * 1.08f
                        val hitVocal = isVocal && (syllableAttack || pitchChanged) && now - lastVox > voxCd

                        val forced = forceRefresh
                        forceRefresh = false

                        val trigActive = triggersEnabled
                        val logoActive = logoEnabled
                        val fanActive = subwooferMode || fanFollowsBeat

                        // TRIGGERS (independent mid/snare range)
                        if (trigActive) {
                            if (hitMid || (isSnap && hitBass)) {
                                curTrig = when {
                                    raveMode -> { ti = (ti + 1) % Led.RAVE_TRIG.size; Led.RAVE_TRIG[ti] }
                                    dualTrigMode && dualSplitMode -> if (midLow >= midHigh) trigPresetA else trigPresetB
                                    dualTrigMode -> { altTrig = !altTrig; if (altTrig) trigPresetA else trigPresetB }
                                    else -> trigPresetA
                                }
                                lastMid = now
                            }
                        } else {
                            curTrig = 0
                        }

                        // LOGO
                        if (logoActive) {
                            if (logoLyricMode) {
                                if (hitVocal) {
                                    curLogo = when {
                                        raveMode -> { li = (li + 1) % Led.RAVE_LOGO.size; Led.RAVE_LOGO[li] }
                                        dualLogoMode && dualSplitMode -> if (voxLowSum >= voxHighSum) logoPresetA else logoPresetB
                                        dualLogoMode -> { altLogo = !altLogo; if (altLogo) logoPresetA else logoPresetB }
                                        else -> logoPresetA
                                    }
                                    lastPitchBin = peakBin; lastVox = now
                                }
                            } else if (hitMid || (isSnap && hitBass)) {
                                curLogo = when {
                                    raveMode -> { li = (li + 1) % Led.RAVE_LOGO.size; Led.RAVE_LOGO[li] }
                                    dualLogoMode && dualSplitMode -> if (midLow >= midHigh) logoPresetA else logoPresetB
                                    dualLogoMode -> { altLogo = !altLogo; if (altLogo) logoPresetA else logoPresetB }
                                    else -> logoPresetA
                                }
                                if (!trigActive) lastMid = now
                                lastVox = now
                            }
                        } else {
                            curLogo = 0
                        }

                        // SUBWOOFER FAN: High kick/punch = Color A (Red), Deep low sub = Color B (Blue)
                        if (subwooferMode && hitBass) {
                            curFan = when {
                                raveMode -> { fmi = (fmi + 1) % Led.FAN_MULTI.size; Led.FAN_MULTI[fmi] }
                                dualSubMode -> if (maxOf(subHigh, subPunch) >= subLow) subPresetA else subPresetB
                                else -> subPresetA
                            }
                            lastBass = now
                        } else if (!fanActive) {
                            curFan = 0
                        }

                        // Hold timers
                        val fanHold  = ((if (isSnap) 90L else 155L) + genre.fanHoldOffset).coerceAtLeast(65L)
                        val trigHold = if (isSnap) 85L else 120L
                        val logoHold = if (isSnap) 90L else 135L

                        if (subwooferMode && curFan != 0 && now - lastBass > fanHold) curFan = 0
                        if (trigActive && curTrig != 0 && now - lastMid > trigHold) {
                            curTrig = 0
                            if (logoActive && !logoLyricMode) curLogo = 0
                        }
                        if (logoActive && logoLyricMode && curLogo != 0 && now - lastVox > logoHold) curLogo = 0
                        if (logoActive && !logoLyricMode && !trigActive && curLogo != 0 && now - lastMid > trigHold) curLogo = 0

                        // Exact 1:1 mirror: Fan Follows Beat copies triggers color & beat directly
                        if (fanFollowsBeat && !subwooferMode) {
                            curFan = when {
                                raveMode && (curTrig != 0 || curLogo != 0) -> Led.FAN_MULTI[ti % Led.FAN_MULTI.size]
                                trigActive -> curTrig
                                logoActive -> curLogo
                                else -> 0
                            }
                        }

                        val anyActive = (trigActive && curTrig != 0) || (logoActive && curLogo != 0) || (fanActive && curFan != 0)
                        val normLoudness = (rms / maxOf(10f, buildupRms * 1.45f)).coerceIn(0f, 1f)
                        val (targetBri, targetImaxIdx) = when (brightnessPreset) {
                            0 -> {
                                val curved = normLoudness.toDouble().pow(2.2).toFloat()
                                val bri = if (anyActive) (255 * curved).roundToInt().coerceIn(0, 255) else 0
                                val idx = if (anyActive) (curved * Led.IMAX_LEVELS.lastIndex).roundToInt().coerceIn(0, Led.IMAX_LEVELS.lastIndex) else 0
                                bri to idx
                            }
                            1 -> {
                                val curved = normLoudness.toDouble().pow(1.3).toFloat()
                                val bri = if (anyActive) (85 + 170 * curved).roundToInt().coerceIn(85, 255) else 0
                                val idx = if (anyActive) (5 + curved * 7).roundToInt().coerceIn(5, Led.IMAX_LEVELS.lastIndex) else 0
                                bri to idx
                            }
                            else -> if (anyActive) 255 to Led.IMAX_LEVELS.lastIndex else 0 to 0
                        }

                        val doOverwrite = forced || (overwriteSystemLights && anyActive && (now - lastOverwrite >= 160L))
                        if (doOverwrite) lastOverwrite = now

                        latestFrame.set(
                            LedFrame(
                                logo = curLogo,
                                trig = curTrig,
                                fan = curFan,
                                bri = targetBri,
                                imaxIdx = targetImaxIdx,
                                writeLogo = logoActive || forced,
                                writeTrig = trigActive || forced,
                                writeFan = fanActive || forced,
                                forceOverwrite = doOverwrite
                            )
                        )

                        if (now - lastUi > 48) {
                            lastUi = now
                            val imaxCh = Led.IMAX_LEVELS[targetImaxIdx]
                            runOnUiThread {
                                bassBar.progress = (normLoudness * 100f).toInt().coerceIn(0, 100)
                                meterText.text = "SUB ${trueSub.toInt()}  •  MID ${mid.toInt()}  •  BRI $targetBri  •  IMAX $imaxCh"
                            }
                        }

                        prevVox = peakVox
                        prevSub = trueSub
                        Thread.sleep(16)
                    } catch (_: Exception) {
                        if (!running) break
                    }
                }
            }.apply { start() }

            statusText.text = "LIVE  •  3-Zone AW22XXX Active"
            statusText.setTextColor(accentCyan)
            statusText.background = roundRect(Color.parseColor("#112933"), dp(20), accentCyan, dp(1))
            toggleButton.text = "STOP SYNC"
            toggleButton.setTextColor(Color.WHITE)
            toggleButton.background = roundRect(accentRed, dp(12), Color.TRANSPARENT, 0)
        } catch (e: Exception) {
            statusText.text = "Error: ${e.message}"
            stopSync()
        }
    }

    private fun stopSync() {
        running = false
        activePresetIndex = -1
        latestFrame.set(null)
        try { audioThread?.interrupt(); audioThread?.join(150) } catch (_: Exception) {}
        try { writerThread?.interrupt(); writerThread?.join(150) } catch (_: Exception) {}
        audioThread = null
        writerThread = null

        try { visualizer?.enabled = false; visualizer?.release() } catch (_: Exception) {}
        visualizer = null

        try {
            suStream?.apply {
                writeBytes("echo 0x1002000 > ${Led.EFFECT}\n")
                writeBytes("echo 0x2002000 > ${Led.EFFECT}\n")
                writeBytes("echo 0x3002000 > ${Led.EFFECT}\n")
                writeBytes("echo 1 > ${Led.CFG}\n")
                writeBytes("echo 0 > ${Led.BRIGHTNESS}\n")
                writeBytes("echo ${Led.DEFAULT_IMAX} > ${Led.IMAX}\n")
                writeBytes("echo 128 > ${Led.BRIGHTNESS}\nexit\n")
                flush(); close()
            }
        } catch (_: Exception) {}
        suStream = null
        try { suProcess?.destroy() } catch (_: Exception) {}
        suProcess = null

        statusText.text = "STOPPED  •  Fan RPM & Preset Untouched"
        statusText.setTextColor(textMuted)
        statusText.background = roundRect(Color.parseColor("#1D212D"), dp(20), cardStroke, dp(1))
        meterText.text = "SUB 0  •  MID 0  •  BRI 0  •  IMAX 6"
        bassBar.progress = 0
        toggleButton.text = "START SYNC"
        toggleButton.setTextColor(Color.parseColor("#081018"))
        toggleButton.background = roundRect(accentCyan, dp(12), Color.TRANSPARENT, 0)
        updateLockoutUI()
    }

    override fun onDestroy() {
        stopSync()
        super.onDestroy()
    }
}
