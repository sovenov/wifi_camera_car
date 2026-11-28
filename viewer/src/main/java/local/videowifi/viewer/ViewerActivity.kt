package local.videowifi.viewer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.ForegroundServiceStartNotAllowedException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt

class ViewerActivity : Activity() {
    private lateinit var prefs: Preferences
    private lateinit var shell: FrameLayout
    private lateinit var column: LinearLayout
    private lateinit var stage: FrameLayout
    private lateinit var toolbar: LinearLayout
    private lateinit var body: LinearLayout
    private lateinit var title: TextView
    private lateinit var speed: TextView
    private lateinit var status: TextView
    private lateinit var dot: View
    private lateinit var texture: TextureView
    private lateinit var placeholder: LinearLayout
    private lateinit var placeholderTitle: TextView
    private lateinit var placeholderDetail: TextView
    private lateinit var action: TextView
    private lateinit var shot: LinearLayout
    private lateinit var record: LinearLayout
    private lateinit var frameRate: LinearLayout
    private lateinit var settings: LinearLayout
    private lateinit var controls: List<LinearLayout>
    private var service: CameraService? = null
    private var screenSurface: Surface? = null
    private var surfaceOwner: CameraService? = null
    private var bound = false
    private var started = false
    private var resumed = false
    private var vehicleSpeed: VehicleSpeed? = null
    private var state = CameraState()
    private var rail = false
    private val observer: (CameraState) -> Unit = { update(it) }
    private val palette get() = if (prefs.dark) Palette.DARK else Palette.LIGHT

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!bound) return
            val camera = (binder as CameraService.LocalBinder).service
            service = camera
            camera.showTo(observer)
            camera.setPreviewSize(texture.width, texture.height)
            attachPreview()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            update(CameraState())
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Preferences(this)
        window.setDecorFitsSystemWindows(false)
        createScreen()
        applyPreferences()
    }

    override fun onStart() {
        super.onStart()
        started = true
        syncSpeed()
        bound = bindService(Intent(this, CameraService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        ensureService()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && resumed) ensureService()
    }

    override fun onStop() {
        started = false
        vehicleSpeed?.stop()
        service?.hideFrom(observer)
        service = null
        if (bound) unbindService(connection)
        bound = false
        update(state.copy(previewReady = false))
        super.onStop()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == SPEED_LOCATION_PERMISSION) syncSpeed()
    }

    private fun createScreen() {
        shell = FrameLayout(this)
        column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        shell.addView(column, FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(shell)
        shell.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            column.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
        }
        title = text("Камера", 18, true)
        speed = text("· — км/ч", 14, true).apply {
            maxLines = 1
            gravity = Gravity.CENTER_VERTICAL
            tooltipText = "Скорость автомобиля"
            setOnClickListener { requestSpeedLocation() }
        }
        dot = View(this)
        status = text("", 12).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val details = LinearLayout(this).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            addView(dot, LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(7) })
            addView(status, LinearLayout.LayoutParams(WRAP, WRAP))
        }
        bar.addView(title, LinearLayout.LayoutParams(WRAP, WRAP))
        bar.addView(speed, LinearLayout.LayoutParams(WRAP, MATCH).apply { marginStart = dp(7) })
        bar.addView(details, LinearLayout.LayoutParams(0, MATCH, 1f).apply { marginStart = dp(12) })
        column.addView(bar, LinearLayout.LayoutParams(MATCH, dp(38)))

        body = LinearLayout(this)
        column.addView(body, LinearLayout.LayoutParams(MATCH, 0, 1f))
        stage = FrameLayout(this).apply { setBackgroundColor(Color.rgb(5, 6, 6)) }
        texture = TextureView(this).apply {
            alpha = 0f
            surfaceTextureListener = surfaceListener()
        }
        stage.addView(texture, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        createPlaceholder()
        toolbar = LinearLayout(this)
        shot = control("Снимок", Glyph.PHOTO, ::snapshot)
        record = control("Запись", Glyph.RECORD) { service?.toggleRecording() }
        frameRate = control("Фиксированный FPS", Glyph.FRAME_RATE) { setFixedFps(!prefs.fixedFps) }
        settings = control("Настройки", Glyph.SETTINGS, ::openSettings)
        controls = listOf(shot, record, frameRate, settings)
        body.addView(stage)
        body.addView(toolbar)
        controls.forEach { toolbar.addView(it) }
        arrangeControls(false)
        column.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val height = bottom - top - column.paddingTop - column.paddingBottom
            val width = right - left - column.paddingLeft - column.paddingRight
            val useRail = height in dp(190) until dp(296) && width >= dp(380)
            if (rail != useRail) {
                arrangeControls(useRail)
                paint()
            }
        }
        stage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> resizeVideo() }
        shell.requestApplyInsets()
    }

    private fun createPlaceholder() {
        placeholder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        placeholderTitle = text("", 18, true).apply {
            gravity = Gravity.CENTER
            setTextColor(0xffeeeeee.toInt())
        }
        placeholderDetail = text("", 13).apply {
            gravity = Gravity.CENTER
            setTextColor(0xffa6afab.toInt())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        action = text("", 14, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(17), 0, dp(17), 0)
            setTextColor(0xff92e8c7.toInt())
            background = ripple(0xff20362d.toInt(), 0xff2d5947.toInt(), 12)
            setOnClickListener {
                if (state.signal == Signal.PAUSED) {
                    prefs.enabled = true
                    ensureService()
                    service?.settingsChanged()
                } else startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            }
        }
        placeholder.addView(placeholderTitle, LinearLayout.LayoutParams(WRAP, WRAP))
        placeholder.addView(placeholderDetail, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(3) })
        placeholder.addView(action, LinearLayout.LayoutParams(WRAP, dp(42)).apply { topMargin = dp(12) })
        stage.addView(placeholder, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER))
    }

    private fun arrangeControls(vertical: Boolean) {
        rail = vertical
        body.orientation = if (vertical) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        toolbar.orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        toolbar.setPadding(dp(5), dp(3), dp(5), dp(3))
        if (vertical) {
            stage.layoutParams = LinearLayout.LayoutParams(0, MATCH, 1f)
            toolbar.layoutParams = LinearLayout.LayoutParams(dp(57), MATCH)
        } else {
            stage.layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f)
            toolbar.layoutParams = LinearLayout.LayoutParams(MATCH, dp(54))
        }
        for (button in controls) {
            button.layoutParams = if (vertical) LinearLayout.LayoutParams(MATCH, 0, 1f)
                else LinearLayout.LayoutParams(0, MATCH, 1f)
        }
    }

    private fun surfaceListener() = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            service?.setPreviewSize(width, height)
            screenSurface = Surface(surface)
            attachPreview()
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            val target = screenSurface
            val owner = surfaceOwner
            screenSurface = null
            surfaceOwner = null
            if (target != null && owner != null) {
                owner.releasePreview(target, surface)
                return false
            }
            target?.release()
            return true
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            service?.setPreviewSize(width, height)
        }
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    private fun attachPreview() {
        val target = screenSurface ?: return
        val owner = service ?: return
        surfaceOwner = owner
        owner.setPreview(target)
    }

    private fun resizeVideo() {
        val width = stage.width
        val height = stage.height
        if (width == 0 || height == 0) return
        val size = state.size
        val scale = if (size != null) minOf(width.toFloat() / size.width, height.toFloat() / size.height) else 1f
        val (targetWidth, targetHeight) = if (prefs.stretch || size == null) width to height
            else (size.width * scale).roundToInt() to (size.height * scale).roundToInt()
        val params = texture.layoutParams as FrameLayout.LayoutParams
        if (params.width != targetWidth || params.height != targetHeight) {
            params.width = targetWidth
            params.height = targetHeight
            texture.layoutParams = params
        }
    }

    private fun ensureService() {
        if (!resumed || !hasWindowFocus() || !prefs.enabled || service?.isForegroundActive() == true) return
        try {
            startForegroundService(Intent(this, CameraService::class.java))
        } catch (_: ForegroundServiceStartNotAllowedException) {
            // The bound service can show video until Android grants foreground-service startup.
        }
    }

    private fun applyPreferences() {
        if (requestedOrientation != prefs.orientation.request) requestedOrientation = prefs.orientation.request
        texture.scaleX = if (prefs.mirrorX) -1f else 1f
        texture.scaleY = if (prefs.mirrorY) -1f else 1f
        resizeVideo()
        paint()
        service?.settingsChanged()
    }

    private fun syncSpeed() {
        speed.visibility = if (prefs.showSpeed) View.VISIBLE else View.GONE
        if (started && prefs.showSpeed) {
            val precise = hasPreciseLocation()
            if (precise || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                val source = vehicleSpeed ?: VehicleSpeed(this) { kmh ->
                    val label = "· ${kmh ?: "—"} км/ч"
                    if (speed.text != label) speed.text = label
                }.also { vehicleSpeed = it }
                source.start(precise)
                return
            }
        }
        vehicleSpeed?.stop()
    }

    private fun hasPreciseLocation() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun requestSpeedLocation() {
        if (!started || !prefs.showSpeed) return
        if (!hasPreciseLocation()) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                SPEED_LOCATION_PERMISSION,
            )
        } else if (vehicleSpeed?.locationEnabled == false) {
            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }
    }

    private fun update(value: CameraState) {
        state = value
        val shown = value.signal == Signal.LIVE && value.previewReady
        placeholder.visibility = if (shown) View.GONE else View.VISIBLE
        texture.alpha = if (shown) 1f else 0f
        placeholderTitle.text = when (value.signal) {
            Signal.PAUSED -> "Камера на паузе"
            Signal.WIFI -> "Подключитесь к Wi‑Fi камеры"
            Signal.CONNECTING -> "Подключение к камере"
            Signal.RETRYING -> "Восстановление потока"
            Signal.LIVE -> "Ожидаем свежий кадр"
            Signal.PREVIEW_ERROR -> "Нет изображения"
        }
        placeholderDetail.text = value.detail ?: value.endpoint?.host.orEmpty()
        placeholderDetail.visibility = if (placeholderDetail.text.isEmpty()) View.GONE else View.VISIBLE
        action.visibility = when (value.signal) {
            Signal.WIFI, Signal.PAUSED, Signal.RETRYING -> View.VISIBLE
            else -> View.GONE
        }
        action.text = if (value.signal == Signal.PAUSED) "Включить камеру" else "Настройки Wi‑Fi"
        val endpoint = value.endpoint
        status.text = when {
            value.recording == Recording.ACTIVE -> "Идёт запись"
            value.recording == Recording.WAITING -> "Ожидаем кадр для записи"
            shown && endpoint != null -> if (prefs.showTechnicalDetails) endpoint.mode.label + " · " + endpoint.host else ""
            value.signal == Signal.WIFI -> "Ожидание Wi‑Fi"
            value.signal == Signal.PAUSED -> "Пауза"
            shown -> "Прямой эфир"
            else -> "Ожидание видео"
        }
        status.visibility = if (status.text.isEmpty()) View.GONE else View.VISIBLE
        shot.isEnabled = shown
        record.isEnabled = shown || value.recording != Recording.IDLE
        record.contentDescription = if (value.recording == Recording.IDLE) "Запись" else "Остановить запись"
        record.tooltipText = record.contentDescription
        paintStatus()
        paintControls()
        resizeVideo()
    }

    private fun snapshot() {
        val camera = service ?: return
        if (!state.previewReady || !texture.isAvailable || camera.snapshotInProgress()) return
        val ratio = minOf(1f, 1920f / maxOf(texture.width, texture.height))
        val width = (ratio * texture.width).roundToInt().coerceAtLeast(1)
        val height = (ratio * texture.height).roundToInt().coerceAtLeast(1)
        val image = texture.getBitmap(width, height) ?: return
        camera.saveSnapshot(image, prefs.mirrorX, prefs.mirrorY)
    }

    private fun setFixedFps(enabled: Boolean) {
        prefs.fixedFps = enabled
        service?.settingsChanged()
        paintControls()
    }

    private fun openSettings() {
        val builder = dialog()
        val panel = LinearLayout(builder.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(4), dp(15), dp(8))
        }
        val window = builder.setTitle("Настройки").setNegativeButton("Готово", null).setView(
            ScrollView(builder.context).apply { addView(panel) }
        ).create()

        fun choose(label: String, values: List<String>, selected: Int, apply: (Int) -> Unit) {
            window.dismiss()
            dialog().setTitle(label).setSingleChoiceItems(values.toTypedArray(), selected) { child, index ->
                child.dismiss()
                apply(index)
                applyPreferences()
            }.setNegativeButton("Отмена", null).show()
        }
        panel.addView(settingRow("Тема", if (prefs.dark) "Тёмная" else "Светлая") {
            choose("Тема", listOf("Тёмная", "Светлая"), if (prefs.dark) 0 else 1) { prefs.dark = it == 0 }
        })
        panel.addView(settingRow("Ориентация экрана", prefs.orientation.label) {
            choose("Ориентация экрана", Orientation.entries.map { it.label }, prefs.orientation.ordinal) {
                prefs.orientation = Orientation.entries[it]
            }
        })
        panel.addView(settingRow("Масштаб видео", if (prefs.stretch) "На всё окно" else "Исходные пропорции") {
            choose("Масштаб видео", listOf("Исходные пропорции", "Растянуть на всё окно"),
                if (prefs.stretch) 1 else 0) { prefs.stretch = it == 1 }
        })
        panel.addView(switchRow(builder.context, "Показывать технические данные", prefs.showTechnicalDetails) {
            prefs.showTechnicalDetails = it
            update(state)
        })
        val fpsLabel = "Кадров в секунду"
        val fpsRow = settingRow(fpsLabel, prefs.previewFps.toString()) {
            choose(fpsLabel, PREVIEW_FPS_RANGE.map { it.toString() }, prefs.previewFps - PREVIEW_FPS_RANGE.first) {
                prefs.previewFps = PREVIEW_FPS_RANGE.first + it
            }
        }.apply { visibility = if (prefs.fixedFps) View.VISIBLE else View.GONE }
        panel.addView(switchRow(builder.context, "Фиксированный FPS", prefs.fixedFps) {
            setFixedFps(it)
            fpsRow.visibility = if (it) View.VISIBLE else View.GONE
        })
        panel.addView(fpsRow)
        panel.addView(switchRow(builder.context, "Показывать скорость", prefs.showSpeed) {
            prefs.showSpeed = it
            syncSpeed()
            if (it && !hasPreciseLocation()) requestSpeedLocation()
        })
        panel.addView(switchRow(builder.context, "Отражение по горизонтали", prefs.mirrorX) {
            prefs.mirrorX = it
            applyPreferences()
        })
        panel.addView(switchRow(builder.context, "Отражение по вертикали", prefs.mirrorY) {
            prefs.mirrorY = it
            applyPreferences()
        })
        panel.addView(switchRow(builder.context, "Держать соединение в фоне", prefs.keepConnection) {
            prefs.keepConnection = it
            service?.settingsChanged()
        })
        panel.addView(settingRow("Подключение к камере", prefs.camera.mode.label) {
            window.dismiss()
            openConnectionSettings()
        })
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            panel.addView(settingRow("Уведомление о камере", "Состояние потока и кнопка остановки") {
                window.dismiss()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            })
        }
        panel.addView(switchRow(builder.context, "Камера включена", prefs.enabled) {
            prefs.enabled = it
            if (it) ensureService()
            service?.settingsChanged()
        })
        window.show()
    }

    private fun openConnectionSettings() {
        val current = prefs.camera
        dialog().setTitle("Протокол камеры")
            .setSingleChoiceItems(CameraMode.entries.map(CameraMode::label).toTypedArray(), current.mode.ordinal) { dialog, index ->
                dialog.dismiss()
                val mode = CameraMode.entries[index]
                if (mode == CameraMode.AUTO) {
                    prefs.camera = CameraRequest(mode, "")
                    service?.settingsChanged()
                } else openAddress(mode, if (current.mode == mode) current.address else "")
            }.setNegativeButton("Отмена", null).show()
    }

    private fun openAddress(mode: CameraMode, address: String) {
        val builder = dialog()
        val entry = EditText(builder.context).apply {
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            hint = when (mode) {
                CameraMode.RTSP -> "rtsp://192.168.27.1:8080/?action=stream"
                CameraMode.JPEG_UDP -> "192.168.29.1:10900"
                CameraMode.JPEG_TCP -> "192.168.31.1:8080"
                CameraMode.HEVC_TCP -> "192.168.35.1:8080"
                else -> "192.168.32.1:8080"
            }
            setText(address)
            setSelection(text.length)
        }
        val field = LinearLayout(builder.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), 0, dp(18), 0)
            val addressHelp = if (mode == CameraMode.JPEG_UDP) "Адрес камеры и порт приёма на Android"
                else "Пустое поле использует адрес камеры или шлюза Wi‑Fi"
            addView(text(addressHelp, 13).apply {
                setTextColor(palette.secondary)
            })
            addView(entry, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        val window = builder.setTitle(mode.label).setView(field)
            .setPositiveButton("Сохранить", null).setNegativeButton("Отмена", null).create()
        window.setOnShowListener {
            window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val request = CameraRequest(mode, entry.text.toString().trim())
                if (request.valid()) {
                    prefs.camera = request
                    service?.settingsChanged()
                    window.dismiss()
                } else entry.error = if (mode == CameraMode.RTSP) "Укажите RTSP-адрес с IPv4" else "Укажите IPv4 и, при необходимости, порт"
            }
        }
        window.show()
    }

    private fun settingRow(label: String, value: String, click: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        setPadding(dp(8), dp(5), dp(8), dp(5))
        background = ripple(Color.TRANSPARENT, palette.press, 8)
        addView(text(label, 15, true).apply { setTextColor(palette.primary) })
        addView(text(value, 12).apply { setTextColor(palette.secondary) })
        setOnClickListener { click() }
    }

    private fun switchRow(context: Context, label: String, checked: Boolean, change: (Boolean) -> Unit): View =
        Switch(context).apply {
            text = label
            setTextColor(palette.primary)
            textSize = 15f
            minimumHeight = dp(50)
            setPadding(dp(8), 0, dp(8), 0)
            isChecked = checked
            setOnCheckedChangeListener { _, value -> change(value) }
        }

    private fun control(label: String, glyph: Glyph, click: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        contentDescription = label
        tooltipText = label
        isFocusable = true
        addView(View(this@ViewerActivity).apply { background = CameraIcon(glyph) }, LinearLayout.LayoutParams(dp(22), dp(22)))
        setOnClickListener { click() }
    }

    private fun paint() {
        shell.setBackgroundColor(palette.base)
        toolbar.setBackgroundColor(palette.base)
        title.setTextColor(palette.primary)
        speed.setTextColor(palette.secondary)
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (prefs.dark) 0 else light, light)
        update(state)
    }

    private fun paintStatus() {
        val color = when {
            state.recording != Recording.IDLE -> palette.record
            state.previewReady -> palette.accent
            state.signal == Signal.RETRYING -> palette.retry
            else -> palette.secondary
        }
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        status.setTextColor(if (state.recording != Recording.IDLE) palette.record else palette.secondary)
    }

    private fun paintControls() {
        val unlimitedFps = !prefs.fixedFps
        frameRate.isSelected = unlimitedFps
        frameRate.stateDescription = if (unlimitedFps) "Без ограничения" else "Ограничение включено"
        for (button in controls) {
            val activeRecord = button === record && state.recording != Recording.IDLE
            val activeFrameRate = button === frameRate && unlimitedFps
            button.background = ripple(if (activeFrameRate) palette.press else Color.TRANSPARENT, palette.press, 12)
            (button.getChildAt(0).background as CameraIcon).apply {
                ink = when {
                    activeRecord -> palette.record
                    activeFrameRate -> palette.accent
                    else -> palette.primary
                }
                if (button === record) glyph = if (activeRecord) Glyph.STOP else Glyph.RECORD
                invalidateSelf()
            }
            button.alpha = if (button.isEnabled) 1f else .43f
        }
    }

    private fun text(text: String, size: Int, heavy: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size.toFloat()
        if (heavy) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun dialog() = AlertDialog.Builder(this, if (prefs.dark) R.style.Theme_VideoWifi_Dialog
        else R.style.Theme_VideoWifi_Dialog_Light)

    private fun ripple(color: Int, press: Int, radius: Int): RippleDrawable {
        fun rounded(fill: Int) = GradientDrawable().apply {
            cornerRadius = dp(radius).toFloat()
            setColor(fill)
        }
        return RippleDrawable(ColorStateList.valueOf(press), rounded(color), rounded(Color.WHITE))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private data class Palette(
        val base: Int, val primary: Int, val secondary: Int, val accent: Int,
        val press: Int, val record: Int, val retry: Int,
    ) {
        companion object {
            val DARK = Palette(0xff111111.toInt(), 0xfff1f4f2.toInt(), 0xffaeb8b3.toInt(),
                0xff70e2b6.toInt(), 0xff293732.toInt(), 0xffff827d.toInt(), 0xffecc18d.toInt())
            val LIGHT = Palette(0xfff4f6f4.toInt(), 0xff17241e.toInt(), 0xff4d6056.toInt(),
                0xff007653.toInt(), 0xffd9e8df.toInt(), 0xffad252d.toInt(), 0xff815400.toInt())
        }
    }

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        const val SPEED_LOCATION_PERMISSION = 2
    }
}
