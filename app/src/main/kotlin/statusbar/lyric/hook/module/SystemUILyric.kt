/*
 * StatusBarLyric
 * Copyright (C) 2021-2022 fkj@fkj233.cn
 * https://github.com/Block-Network/StatusBarLyric
 *
 * This software is free opensource software: you can redistribute it
 * and/or modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either
 * version 3 of the License, or any later version and our eula as
 * published by Block-Network contributors.
 *
 * This software is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * and eula along with this software.  If not, see
 * <https://www.gnu.org/licenses/>
 * <https://github.com/Block-Network/StatusBarLyric/blob/main/LICENSE>.
 */

package statusbar.lyric.hook.module

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Point
import android.graphics.PorterDuff
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Base64
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.toColorInt
import com.hchen.superlyricapi.LyricListener
import com.hchen.superlyricapi.LyricView
import com.hchen.superlyricapi.Receiver
import com.hchen.superlyricapi.SuperLyric
import com.hchen.superlyricapi.model.PlaybackState as LyricPlaybackState
import com.hchen.superlyricapi.model.Stop
import statusbar.lyric.R
import statusbar.lyric.config.XposedOwnSP.config
import statusbar.lyric.hook.AnchorMatcher
import statusbar.lyric.hook.BaseHook
import statusbar.lyric.hook.HookEnv
import statusbar.lyric.hook.HookEnv.moduleRes
import statusbar.lyric.hook.HookFactory
import statusbar.lyric.hook.constructorFinder
import statusbar.lyric.hook.createHook
import statusbar.lyric.hook.loadClassOrNull
import statusbar.lyric.hook.methodFinder
import statusbar.lyric.hook.objectHelper
import statusbar.lyric.hook.module.xiaomi.FocusNotifyController
import statusbar.lyric.hook.module.xiaomi.XiaomiHooks
import statusbar.lyric.tools.BlurTools.cornerRadius
import statusbar.lyric.tools.BlurTools.setBackgroundBlur
import statusbar.lyric.tools.LogTools.log
import statusbar.lyric.tools.LyricViewTools
import statusbar.lyric.tools.LyricViewTools.hideView
import statusbar.lyric.tools.LyricViewTools.randomAnima
import statusbar.lyric.tools.LyricViewTools.showView
import statusbar.lyric.tools.Tools.callMethod
import statusbar.lyric.tools.Tools.existField
import statusbar.lyric.tools.Tools.getObjectField
import statusbar.lyric.tools.Tools.getObjectFieldIfExist
import statusbar.lyric.tools.Tools.goMainThread
import statusbar.lyric.tools.Tools.ifNotNull
import statusbar.lyric.tools.Tools.isLandscape
import statusbar.lyric.tools.Tools.isNot
import statusbar.lyric.tools.Tools.isNotNull
import statusbar.lyric.tools.Tools.observableChange
import statusbar.lyric.tools.Tools.shell
import statusbar.lyric.tools.XiaomiUtils.isHyperOS
import statusbar.lyric.view.LyricSwitchView
import statusbar.lyric.view.TitleDialog
import java.io.File
import kotlin.math.abs
import kotlin.math.min

class SystemUILyric : BaseHook() {
    private val context: Context get() = HookEnv.appContext

    private var lastLyric: String = ""
    private var lastColor: Int by observableChange(Color.WHITE) { oldValue, newValue ->
        if (oldValue == newValue) return@observableChange
        "Changing Color: $newValue".log()
        goMainThread {
            if (config.lyricColor.isEmpty() && config.lyricGradientColor.isEmpty()) {
                lyricView.setTextColor(newValue)
            }
            if (config.iconColor.isEmpty()) {
                iconView.setColorFilter(newValue, PorterDuff.Mode.SRC_IN)
            }
        }
    }
    private var title: String by observableChange("") { _, newValue ->
        if (!config.titleShowWithSameLyric && lastLyric == newValue) return@observableChange
        goMainThread {
            titleDialog.apply {
                if (newValue.isEmpty()) {
                    hideTitle()
                } else {
                    showTitle(newValue.trim())
                }
            }
        }
    }
    private var lastBase64Icon: String by observableChange("") { _, newValue ->
        goMainThread {
            base64ToBitmap(newValue).isNotNull {
                iconView.showView()
                iconView.setImageBitmap(it)
            }.isNot {
                iconView.hideView()
            }
            "Changing Icon".log()
        }
    }
    private var canLoad: Boolean = true
    private var isScreenLocked: Boolean = false
    private var iconSwitch: Boolean = config.iconSwitch

    @Volatile
    var isMusicPlaying: Boolean = false

    @Volatile
    var isHiding: Boolean = false
    private var isRandomAnima: Boolean = false
    private var autoHideController: Any? = null
    private val isReady: Boolean get() = this@SystemUILyric::clockView.isInitialized

    private var theoreticalWidth: Int = 0
    private lateinit var point: Point


    private val displayMetrics: DisplayMetrics by lazy { context.resources.displayMetrics }
    private val displayWidth: Int by lazy { displayMetrics.widthPixels }
    private val displayHeight: Int by lazy { displayMetrics.heightPixels }


    private lateinit var clockView: TextView
    private lateinit var targetView: ViewGroup


    private val lyricView: LyricSwitchView by lazy {
        object : LyricSwitchView(context) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (config.lyricGradientColor.isNotEmpty()) {
                    config.lyricGradientColor.trim().split(",").map { it.trim().toColorInt() }
                        .let { colors ->
                            if (colors.isEmpty()) {
                                setTextColor(Color.WHITE)
                            } else if (colors.size < 2) {
                                setTextColor(colors[0])
                            } else {
                                val textShader = LinearGradient(
                                    0f, 0f, width.toFloat(),
                                    0f, colors.toIntArray(), null, Shader.TileMode.CLAMP
                                )
                                setLinearGradient(textShader)
                            }
                        }
                }
            }
        }.apply {
            if (!isReady) return@apply
            setTypeface(clockView.typeface)
            setSingleLine(true)
            setMaxLines(1)
        }
    }
    private val iconView: ImageView by lazy {
        ImageView(context).apply {
            visibility = View.GONE
        }
    }
    private val lyricLayout: LinearLayout by lazy {
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            addView(iconView)
            addView(lyricView)
            visibility = View.GONE
        }
    }
    private val titleDialog by lazy {
        TitleDialog(context)
    }

    //////////////////////////////Hook//////////////////////////////////////
    private var defaultDisplay: Any? = null
    private var centralSurfacesImpl: Any? = null
    private var notificationIconArea: View? = null
    private var statusBatteryContainer: View? = null

    @SuppressLint("DiscouragedApi", "NewApi")
    override fun init() {
        "Initializing Hook".log()
        // init() already runs inside Application.attach, which is where this used to be registered.
        registerSuperLyric(context)

        loadClassOrNull(config.textViewClassName).isNotNull {
            TextView::class.java.methodFinder().filterByName("onLayout").single()
                .createHook {
                    after { hookParam ->
                        if (!canLoad) return@after

                        val view = (hookParam.thisObject as View)
                        if (AnchorMatcher.isTargetView(view)) captureAnchor(view as TextView)
                    }
                }

            View::class.java.methodFinder().filterByName("onDetachedFromWindow").single()
                .createHook {
                    after { hookParam ->
                        val view = (hookParam.thisObject as View)
                        // Only the clock actually in use matters; look-alike clocks detaching must not reset it.
                        if (isReady && !canLoad && view === clockView) {
                            "Running onDetachedFromWindow".log()
                            canLoad = true
                            updateLyricState(showLyric = false, showFocus = false)
                            scheduleAnchorRescan()
                        }
                    }
                }

            View::class.java.methodFinder().filterByName("setVisibility").single()
                .createHook {
                    before { param ->
                        val view = param.thisObject as View
                        if (statusBatteryContainer.isNotNull()) {
                            if (statusBatteryContainer != view) return@before
                            if (!isMusicPlaying) return@before

                            val visibility = param.args[0] == View.VISIBLE
                            if (visibility) {
                                updateLyricState()
                            } else {
                                updateLyricState(showLyric = false)
                            }
                        } else {
                            val idName =
                                runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
                            if (idName.isNotNull() && idName == "system_icons") {
                                statusBatteryContainer = view
                            }
                        }
                    }
                }
        }.isNot {
            moduleRes.getString(R.string.load_class_empty).log()
            return
        }

        if (config.limitVisibilityChange) {
            moduleRes.getString(R.string.limit_visibility_change).log()
            View::class.java.methodFinder().filterByName("setVisibility").single().createHook {
                before { hookParam ->
                    if (isMusicPlaying && !isHiding) {
                        if (hookParam.args[0] == View.VISIBLE) {
                            val view = hookParam.thisObject as View
                            if (
                                (isReady && clockView == view && config.hideTime) ||
                                (notificationIconArea == view && config.hideNotificationIcon) ||
                                (XiaomiHooks.getCarrierLabel() == view && config.hideCarrier) ||
                                (XiaomiHooks.getMiuiNetworkSpeedView() == view && config.mMiuiHideNetworkSpeed) ||
                                (XiaomiHooks.getPadClockView() == view && config.hideTime)
                            ) {
                                hookParam.args[0] = View.GONE
                            }
                        }
                    }
                }
            }
        }

        // 状态栏图标颜色更改
        loadClassOrNull("com.android.systemui.statusbar.phone.DarkIconDispatcherImpl").isNotNull {
            it.methodFinder().filterByName("applyDarkIntensity").filterNonAbstract().single().createHook {
                after { hookParam ->
                    if (!isMusicPlaying) return@after

                    val mIconTint =
                        hookParam.thisObject.objectHelper().getObjectOrNullAs<Int>("mIconTint")
                    lastColor = mIconTint ?: Color.BLACK
                }
            }
        }

        if (config.hideNotificationIcon) {
            moduleRes.getString(R.string.hide_notification_icon).log()
            fun HookFactory.hideNoticeIcon(mode: Int) {
                after { hookParam ->
                    val clazz = hookParam.thisObject::class.java
                    val name =
                        if (mode == 0) "NotificationIconAreaController" else "CollapsedStatusBarFragment"
                    val method =
                        if (mode == 0) "mNotificationIconArea" else "mNotificationIconAreaInner"
                    if (clazz.simpleName == name) {
                        hookParam.thisObject.objectHelper {
                            notificationIconArea = this.getObjectOrNullAs<View>(method)!!
                        }
                    } else {
                        notificationIconArea =
                            clazz.superclass.getField(method).get(hookParam.thisObject) as View
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                loadClassOrNull("com.android.systemui.statusbar.phone.fragment.CollapsedStatusBarFragment").isNotNull {
                    it.methodFinder().filterByName("onViewCreated").single().createHook {
                        hideNoticeIcon(1)
                    }
                }
            } else {
                loadClassOrNull("com.android.systemui.statusbar.phone.NotificationIconAreaController").isNotNull {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        it.constructorFinder().single().createHook {
                            hideNoticeIcon(0)
                        }
                    } else {
                        it.methodFinder().filterByName("initializeNotificationAreaViews").single()
                            .createHook {
                                hideNoticeIcon(0)
                            }
                    }
                }
            }
        }

        // 触摸监听
        loadClassOrNull("com.android.systemui.statusbar.phone.PhoneStatusBarView").isNotNull {
            it.methodFinder().filterByName("onTouchEvent").single().createHook {
                before { hookParam ->
                    val motionEvent = hookParam.args[0] as MotionEvent
                    when (motionEvent.action) {
                        MotionEvent.ACTION_DOWN -> {
                            point = Point(motionEvent.rawX.toInt(), motionEvent.rawY.toInt())
                        }

                        MotionEvent.ACTION_MOVE -> {
                        }

                        MotionEvent.ACTION_UP -> {
                            val isMove =
                                abs(point.y - motionEvent.rawY.toInt()) > 50 || abs(point.x - motionEvent.rawX.toInt()) > 50
                            val isLongChick = motionEvent.eventTime - motionEvent.downTime > 500
                            when (isMove) {
                                true -> {
                                    if (config.slideStatusBarCutSongs) {
                                        if (isMusicPlaying) {
                                            if (isHiding) return@before

                                            if (abs(point.y - motionEvent.rawY.toInt()) <= config.slideStatusBarCutSongsYRadius) {
                                                val i = point.x - motionEvent.rawX.toInt()
                                                if (abs(i) > config.slideStatusBarCutSongsXRadius) {
                                                    moduleRes.getString(R.string.slide_status_bar_cut_songs)
                                                        .log()
                                                    if (i > 0) {
                                                        shell("input keyevent 87", false)
                                                    } else {
                                                        shell("input keyevent 88", false)
                                                    }
                                                    hookParam.result = true
                                                }
                                            }
                                        }
                                    }
                                }

                                false -> {
                                    when (isLongChick) {
                                        true -> {
                                            if (config.longClickStatusBarStop) {
                                                if (isHiding) return@before

                                                moduleRes.getString(R.string.long_click_status_bar_stop)
                                                    .log()
                                                shell("input keyevent 85", false)
                                                hookParam.result = true
                                            }
                                        }

                                        false -> {
                                            if (config.clickStatusBarToHideLyric || FocusNotifyController.isOS2FocusNotifyShowing) {
                                                if (!isMusicPlaying) return@before
                                                if (FocusNotifyController.isOS1FocusNotifyShowing) return@before

                                                moduleRes.getString(R.string.click_status_bar_to_hide_lyric)
                                                    .log()
                                                if (isHiding) {
                                                    if (FocusNotifyController.canControlFocusNotify()) {
                                                        if (FocusNotifyController.shouldOpenFocusNotify(
                                                                motionEvent
                                                            )
                                                        ) {
                                                            "Should open focus notify".log()
                                                            return@before
                                                        }
                                                    }
                                                    FocusNotifyController.isInteraction = false
                                                    hookParam.result = true
                                                    updateLyricState()
                                                    autoHideStatusBarInFullScreenModeIfNeed()
                                                } else {
                                                    val x = motionEvent.x.toInt()
                                                    val y = motionEvent.y.toInt()
                                                    val left = lyricLayout.left
                                                    val top = lyricLayout.top
                                                    val right = lyricLayout.right
                                                    val bottom = lyricLayout.bottom
                                                    if (x in left..right && y in top..bottom) {
                                                        FocusNotifyController.isInteraction = true
                                                        hookParam.result = true
                                                        updateLyricState(showLyric = false)
                                                        autoHideStatusBarInFullScreenModeIfNeed()
                                                    }
                                                    "Change to hide LyricView: $isHiding".log()
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 屏幕状态
        loadClassOrNull("com.android.systemui.statusbar.phone.CentralSurfacesImpl").isNotNull {
            it.constructorFinder().singleOrNull().ifNotNull { constructor ->
                constructor.createHook {
                    after { hook ->
                        centralSurfacesImpl = hook.thisObject
                        autoHideController = hook.thisObject.getObjectField("mAutoHideController")
                        val mStatusBarModeRepository = hook.thisObject.getObjectFieldIfExist("mStatusBarModeRepository")
                        defaultDisplay = mStatusBarModeRepository?.getObjectFieldIfExist("defaultDisplay")
                    }
                }
            }
        }

        // 全屏时状态栏的隐藏、下拉临时呼出与恢复
        loadClassOrNull("com.android.systemui.statusbar.CommandQueue").isNotNull { clazz ->
            listOf("showTransient", "abortTransient", "onSystemBarAttributesChanged").forEach { name ->
                clazz.methodFinder().filterByName(name).toList().forEach { method ->
                    method.createHook {
                        // Binder thread. The state itself only changes once CommandQueue's own handler
                        // message runs on main, so post behind it (see postStatusBarStateCheck).
                        after { handler.post { postStatusBarStateCheck() } }
                    }
                }
            }
        }

        loadClassOrNull("com.android.systemui.SystemUIApplication").isNotNull { clazz ->
            clazz.methodFinder().filterByName("onConfigurationChanged").single().createHook {
                after { hookParam ->
                    "onConfigurationChanged".log()
                    val newConfig = hookParam.args[0] as Configuration

                    if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE ||
                        newConfig.orientation == Configuration.ORIENTATION_PORTRAIT
                    ) {
                        if (!isReady) return@after
                        updateLyricState()
                    }
                }
            }
        }

        XiaomiHooks.init(this)
    }

    private fun captureAnchor(view: TextView) {
        clockView = view
        targetView = (view.parent as LinearLayout).apply {
            gravity = Gravity.CENTER
        }
        canLoad = false
        handler.removeCallbacks(anchorRescanRunnable)
        "Anchor captured, parent layoutTransition=${targetView.layoutTransition != null}".log()
        lyricInit()
    }

    private val anchorRescanDelays = longArrayOf(500L, 1500L, 3000L, 10000L, 30000L)
    private var anchorRescanAttempt = 0

    // After a status bar rebuild the new clock may already be laid out before the old one detached,
    // and an unchanged-width clock can go a long time without another onLayout, so go look for it.
    private val anchorRescanRunnable = object : Runnable {
        override fun run() {
            if (!canLoad) return
            val view = AnchorMatcher.findInWindows()
            if (view != null) {
                "Anchor recovered by window scan".log()
                captureAnchor(view)
                return
            }
            anchorRescanAttempt++
            if (anchorRescanAttempt < anchorRescanDelays.size) {
                handler.postDelayed(this, anchorRescanDelays[anchorRescanAttempt])
            } else {
                "Anchor not found after window scans".log()
            }
        }
    }

    private fun scheduleAnchorRescan() {
        anchorRescanAttempt = 0
        handler.removeCallbacks(anchorRescanRunnable)
        handler.postDelayed(anchorRescanRunnable, anchorRescanDelays[0])
    }

    private fun lyricInit() {
        goMainThread(1) {
            "LyricView init".log()
            runCatching { (lyricLayout.parent as ViewGroup).removeView(lyricLayout) }
            if (config.viewLocation == 0) {
                targetView.addView(lyricLayout, 0)
            } else {
                targetView.addView(lyricLayout)
            }
            if (isHyperOS && config.mHyperOSTexture) {
                val blurRadio = config.mHyperOSTextureRadio
                val cornerRadius = cornerRadius(config.mHyperOSTextureCorner.toFloat())
                val blendModes = arrayOf(
                    intArrayOf(106, config.mHyperOSTextureBgColor.toColorInt()),
                    intArrayOf(3, config.mHyperOSTextureBgColor.toColorInt())
                )
                lyricLayout.setBackgroundBlur(blurRadio, cornerRadius, blendModes)
            }
        }

        updateConfig(1)
    }

    private var statusBarShowing: Boolean = true
    private var statusBarHidden: Boolean = false

    // isInFullscreenMode is a flow derived from the CommandQueue callbacks and may settle in a
    // coroutine dispatched while those callbacks run, so read it one more main-loop turn later.
    private fun postStatusBarStateCheck() {
        handler.removeCallbacks(statusBarStateRunnable)
        handler.post(statusBarStateRunnable)
    }

    // A fullscreen app hides the status bar; the lyric gets hidden by the next line arriving meanwhile,
    // and nothing brought it back on reveal until yet another line came in.
    private val statusBarStateRunnable = Runnable {
        if (!isReady) return@Runnable
        runCatching {
            val hidden = isInFullScreenMode() && !statusBarShowing
            if (hidden == statusBarHidden) return@Runnable
            statusBarHidden = hidden
            "StatusBar hidden by fullscreen: $hidden".log()
            if (!hidden && isHiding && !isScreenLocked && canShowLyric() && lastLyric.isNotEmpty()) {
                updateLyricState()
            }
        }.onFailure { it.log() }
    }

    // 适合考虑状态的更新
    fun updateLyricState(showLyric: Boolean = true, showFocus: Boolean = true, delay: Int = 0) {
        if (
            isInFullScreenMode() &&
            (context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
                context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
        ) {
            if (statusBarShowing && showLyric && canShowLyric()) {
                showLyric(lastLyric, delay)
                FocusNotifyController.hideFocusNotifyIfNeed()
                "StatusBar state is showing".log()
            } else {
                hideLyric()
                if (showFocus)
                    FocusNotifyController.showFocusNotifyIfNeed()
                if (!statusBarShowing) "StatusBar state is hiding".log()
            }
        } else {
            if (showLyric && canShowLyric()) {
                showLyric(lastLyric, delay)
                FocusNotifyController.hideFocusNotifyIfNeed()
            } else {
                hideLyric()
                if (showFocus)
                    FocusNotifyController.showFocusNotifyIfNeed()
            }
        }
    }

    private fun canShowLyric(): Boolean {
        return isMusicPlaying && !FocusNotifyController.isOS1FocusNotifyShowing && !FocusNotifyController.isInteraction
    }

    private fun isInFullScreenMode(): Boolean {
        var isInFullScreenMode = false

        if (centralSurfacesImpl.existField("mIsFullscreen")) {
            isInFullScreenMode = centralSurfacesImpl?.getObjectField("mIsFullscreen") as Boolean
            statusBarShowing = centralSurfacesImpl?.getObjectField("mTransientShown") as Boolean
        } else if (defaultDisplay.existField("isInFullscreenMode")) {
            val isInFullscreenMode = defaultDisplay?.getObjectField("isInFullscreenMode")
            isInFullScreenMode = isInFullscreenMode?.getObjectField("$\$delegate_0")
                ?.callMethod("getValue") as Boolean

            val isTransientShown = defaultDisplay?.getObjectField("isTransientShown")
            statusBarShowing =
                isTransientShown?.getObjectField("$\$delegate_0")?.callMethod("getValue") as Boolean
        }

        return isInFullScreenMode
    }

    private fun autoHideStatusBarInFullScreenModeIfNeed() {
        if (autoHideController == null) return
        if (!isInFullScreenMode()) return

        autoHideController!!.callMethod("touchAutoHide")
    }

    private var lastTrackId: String = ""
    private var playingApp: String = ""
    private var updateConfig: UpdateConfig = UpdateConfig()
    private var screenLockReceiver: ScreenLockReceiver = ScreenLockReceiver()
    // Not 0: Runnables posted to this handler are messages with what == 0, and removeMessages(0)
    // used to drop them too (queued lyric/pause events, the title runnable, anchor rescans).
    private val timeoutRestore: Int = 1
    private val handler: Handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (msg.what == timeoutRestore && config.timeoutRestore) {
                lastLyric = ""
                playingApp = ""
                updateLyricState(showLyric = false)
                "Timeout restore".log()
            }
        }
    }
    private var lastRunnable: Runnable? = null
    private val configChangedRunnable = Runnable { if (isReady) updateConfig() }

    // Held in a field: SharedPreferences implementations may only keep weak references to listeners.
    private val configChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        handler.post { AnchorMatcher.invalidate() }
        handler.removeCallbacks(configChangedRunnable)
        handler.postDelayed(configChangedRunnable, 300)
    }
    private fun showTitle(trackTitle: String, publisher: String) {
        if (!isMusicPlaying) return
        if (playingApp != publisher) return

        this@SystemUILyric.title = trackTitle
    }

    // SuperLyricApi 4.x may call back on binder or library worker threads, so everything hops to main.
    private val lyricListener = object : LyricListener {
        override fun onLyric(view: LyricView) {
            handler.post { onLyricChanged(view) }
        }

        override fun onStop(stop: Stop) {
            handler.post { onLyricStopped(stop.publisher) }
        }
    }

    private fun onLyricChanged(view: LyricView) {
        if (canLoad && !handler.hasCallbacks(anchorRescanRunnable)) scheduleAnchorRescan()
        if (!isReady) return
        when (view.state) {
            LyricPlaybackState.BUFFERING -> return
            // 4.x no longer sends onStop on pause; old SuperLyric did, and hiding on pause is the expected behavior.
            LyricPlaybackState.PAUSED, LyricPlaybackState.STOPPED, LyricPlaybackState.ERROR -> {
                onLyricStopped(view.publisher)
                return
            }

            else -> {}
        }

        val publisher = view.publisher.orEmpty()
        val lyric = view.lyric
        playingApp = publisher
        if (config.titleSwitch && lastTrackId != lyric.id) {
            lastTrackId = lyric.id
            val trackTitle = lyric.title
            if (lastRunnable.isNotNull()) handler.removeCallbacks(lastRunnable!!)
            lastRunnable = Runnable { showTitle(trackTitle, publisher) }

            ("Title: " + lyric.title + ", Artist: " + lyric.artist + ", Album: " + lyric.album).log()
        }
        val line = view.line ?: return
        if (line.text.isEmpty()) return
        isMusicPlaying = true
        lastLyric = line.text
        if (lastRunnable.isNotNull()) handler.postDelayed(lastRunnable!!, 800)

        changeIcon(publisher)
        val speed = if (view.speed > 0f) view.speed else 1f
        val lineDuration = ((line.end - line.start) / speed).toInt().coerceAtLeast(0)
        updateLyricState(delay = lineDuration)
        if (handler.hasMessages(timeoutRestore)) {
            handler.removeMessages(timeoutRestore)
            handler.sendEmptyMessageDelayed(timeoutRestore, 10000L)
        } else handler.sendEmptyMessageDelayed(timeoutRestore, 10000L)
    }

    private fun onLyricStopped(publisher: String?) {
        if (!isReady) return
        if (playingApp.isNotEmpty() && publisher != null && playingApp != publisher) return

        lastLyric = ""
        playingApp = ""
        isMusicPlaying = false
        if (lastRunnable.isNotNull()) handler.removeCallbacks(lastRunnable!!)
        if (handler.hasMessages(timeoutRestore)) handler.removeMessages(timeoutRestore)
        updateLyricState(showLyric = false)
    }

    private fun registerLyricReceiver(attempt: Int = 0) {
        val result = try {
            SuperLyric.receiver().register(lyricListener)
        } catch (t: Throwable) {
            t.log()
            Receiver.RegisterResult.SERVICE_UNAVAILABLE
        }
        "Register SuperLyric: $result, server API: ${SuperLyric.serverApiVersion()}".log()
        // The SuperLyric service lives in system_server; retry a while in case it is not up yet.
        if (result == Receiver.RegisterResult.SERVICE_UNAVAILABLE && attempt < 10) {
            handler.postDelayed({ registerLyricReceiver(attempt + 1) }, 3000L)
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerSuperLyric(context: Context) {
        registerLyricReceiver()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(
                updateConfig,
                IntentFilter("updateConfig"),
                Context.RECEIVER_EXPORTED
            )
        } else {
            context.registerReceiver(updateConfig, IntentFilter("updateConfig"))
        }
        config.registerChangeListener(configChangeListener)

        if (config.hideLyricWhenLockScreen) {
            val screenLockFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(
                    screenLockReceiver,
                    screenLockFilter,
                    Context.RECEIVER_EXPORTED
                )
            } else {
                context.registerReceiver(screenLockReceiver, screenLockFilter)
            }
        }

        "Register SuperLyric".log()
    }

    // 适用于直接显示歌词，不需要考虑其他类似焦点通知的状态
    private fun showLyric(lyric: String, delay: Int = 0) {
        if (!isReady || !isMusicPlaying || lyric.isEmpty() || isScreenLocked) return

        "Showing LyricView".log()
        // Must flip before posting: a hideLyric() queued ahead of this block checks isHiding and
        // would otherwise skip itself, leaving the lyric shown after a quick resume→pause.
        isHiding = false
        goMainThread {
            lastColor = clockView.currentTextColor
            applyVisibility(
                lyricLayout to true,
                (if (config.hideTime) clockView else null) to false,
                (if (config.hideTime) XiaomiHooks.getPadClockView() else null) to false,
                (if (config.hideNotificationIcon) notificationIconArea else null) to false,
                XiaomiHooks.getMiuiNetworkSpeedView() to false,
                XiaomiHooks.getCarrierLabel() to false,
            )

            lyricView.apply {
                val lyricWidth = getLyricWidth(lyric)
                width = lyricWidth
                val i = theoreticalWidth - lyricWidth
                "Lyric width: $lyricWidth, Theoretical width: $theoreticalWidth, i: $i".log()
                if (i > 0) {
                    if (delay > 0) {
                        val durationInSeconds = delay / 1000f
                        if (durationInSeconds > 0) {
                            val speed = 0.3f + (i.toFloat() / lyricWidth) * (5f / durationInSeconds)
                            val boundedSpeed = speed.coerceIn(0.3f, 5.0f)
                            setScrollSpeed(boundedSpeed)
                            "Delay mode - Duration: ${durationInSeconds}, Speed: $boundedSpeed".log()
                        }
                    } else if (config.dynamicLyricSpeed) {
                        val proportion = i / lyricWidth
                        val speed = 10 * proportion + 0.7f
                        setScrollSpeed(speed)
                        "Dynamic mode - Proportion: $proportion, Speed: $speed".log()
                    }
                } else {
                    setScrollSpeed(config.lyricSpeed.toFloat())
                }
                if (isRandomAnima) {
                    val animation = randomAnima
                    val interpolator = config.lyricInterpolator
                    val duration = config.animationDuration
                    inAnimation =
                        LyricViewTools.switchViewInAnima(animation, interpolator, duration)
                    outAnimation = LyricViewTools.switchViewOutAnima(animation, duration)
                }
                setText(lyric)
            }
        }
    }

    // 更改图标
    // SuperLyricApi 4.x no longer ships an app icon, so only the user override and built-in icons remain.
    private fun changeIcon(packageName: String) {
        if (!iconSwitch) return
        if (!isMusicPlaying) return

        lastBase64Icon = config.changeAllIcons.ifEmpty { config.getDefaultIcon(packageName) }
    }

    private fun base64ToBitmap(base64: String): Bitmap? {
        if (base64.isEmpty()) return null
        return try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            null
        }
    }

    // The status bar containers may animate layout changes (animateLayoutChanges). That turns a swap
    // into a fade-out, a gap that neighbouring icons slide into, then a delayed slide-in of the clock,
    // so detach those transitions for the duration of the swap. Views already in place are skipped.
    private fun applyVisibility(vararg changes: Pair<View?, Boolean>) {
        val pending = changes.mapNotNull { (view, show) ->
            if (view != null && (view.visibility == View.VISIBLE) != show) view to show else null
        }
        if (pending.isEmpty()) return
        val transitions = pending.mapNotNull { it.first.parent as? ViewGroup }.distinct()
            .mapNotNull { parent -> parent.layoutTransition?.let { parent to it } }
        transitions.forEach { (parent, _) -> parent.layoutTransition = null }
        pending.forEach { (view, show) -> if (show) view.showView() else view.hideView() }
        transitions.forEach { (parent, transition) -> parent.layoutTransition = transition }
    }

    // 适用于不考虑状态的隐藏
    private fun hideLyric() {
        if (!isReady) return
        if (isHiding) return
        isHiding = true

        "Hiding LyricView".log()
        goMainThread {
            applyVisibility(
                lyricLayout to false,
                clockView to true,
                notificationIconArea to true,
                XiaomiHooks.getPadClockView() to true,
                XiaomiHooks.getCarrierLabel() to true,
                XiaomiHooks.getMiuiNetworkSpeedView() to true,
            )
            lyricView.setText("")
            if (config.titleSwitch) titleDialog.hideTitle()
            XiaomiHooks.getNotificationBigTime()?.visibility = View.VISIBLE
        }
    }

    private fun updateConfig(delay: Long = 0L) {
        "Updating Config".log()
        config.update()
        goMainThread(delay) {
            lyricView.apply {
                setTextSize(
                    TypedValue.COMPLEX_UNIT_SHIFT,
                    if (config.lyricSize == 0) clockView.textSize else config.lyricSize.toFloat()
                )
                setMargins(
                    config.lyricStartMargins,
                    config.lyricTopMargins,
                    config.lyricEndMargins,
                    config.lyricBottomMargins
                )
                if (config.lyricGradientColor.isEmpty()) {
                    if (config.lyricColor.isEmpty()) {
                        setTextColor(clockView.currentTextColor)
                    } else {
                        setTextColor(config.lyricColor.toColorInt())
                    }
                }
                setLetterSpacings(config.lyricLetterSpacing / 100f)
                setStrokeWidth(config.lyricStrokeWidth / 100f)
                if (!config.dynamicLyricSpeed) setScrollSpeed(config.lyricSpeed.toFloat())
                if (config.lyricBackgroundColor.isNotEmpty()) {
                    if (config.lyricBackgroundColor.split(",").size < 2) {
                        if (config.lyricBackgroundRadius != 0) {
                            setBackgroundColor(Color.TRANSPARENT)
                            background = GradientDrawable().apply {
                                cornerRadius = config.lyricBackgroundRadius.toFloat()
                                setColor(config.lyricBackgroundColor.toColorInt())
                            }
                        } else {
                            setBackgroundColor(config.lyricBackgroundColor.toColorInt())
                        }
                    } else {
                        config.lyricBackgroundColor.trim().split(",").map { it.trim().toColorInt() }
                            .let { colors ->
                                val gradientDrawable = GradientDrawable(
                                    GradientDrawable.Orientation.LEFT_RIGHT, colors.toIntArray()
                                ).apply {
                                    if (config.lyricBackgroundRadius != 0) {
                                        cornerRadius = config.lyricBackgroundRadius.toFloat()
                                    }
                                }
                                background = gradientDrawable
                            }
                    }
                }

                val animation = config.lyricAnimation
                isRandomAnima = animation == 11
                if (!isRandomAnima) {
                    val interpolator = config.lyricInterpolator
                    val duration = config.animationDuration
                    inAnimation =
                        LyricViewTools.switchViewInAnima(animation, interpolator, duration)
                    outAnimation = LyricViewTools.switchViewOutAnima(animation, duration)
                }
                runCatching {
                    val file = File("${context.filesDir.path}/font")
                    if (file.exists() && file.canRead()) {
                        setTypeface(Typeface.createFromFile(file))
                    }
                }
            }
            if (!config.iconSwitch) {
                iconView.hideView()
                iconSwitch = false
            } else {
                iconView.showView()
                iconSwitch = true
                iconView.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.MATCH_PARENT
                    ).apply {
                        setMargins(
                            config.iconStartMargins,
                            config.iconTopMargins,
                            0,
                            config.iconBottomMargins
                        )
                        if (config.iconSize == 0) {
                            width = clockView.height / 2
                            height = clockView.height / 2
                        } else {
                            width = config.iconSize
                            height = config.iconSize
                        }
                    }
                    if (config.iconColor.isEmpty()) {
                        setColorFilter(clockView.currentTextColor, PorterDuff.Mode.SRC_IN)
                    } else {
                        setColorFilter(config.iconColor.toColorInt(), PorterDuff.Mode.SRC_IN)
                    }
                    if (config.iconBgColor.isEmpty()) {
                        setBackgroundColor(Color.TRANSPARENT)
                    } else {
                        setBackgroundColor(config.iconBgColor.toColorInt())
                    }
                }
            }
        }
    }

    private fun getLyricWidth(lyric: String): Int {
        "Getting Lyric Width".log()
        val textView = TextView(context).apply {
            setTextSize(
                TypedValue.COMPLEX_UNIT_SHIFT,
                if (config.lyricSize == 0) clockView.textSize else config.lyricSize.toFloat()
            )
            setTypeface(clockView.typeface)
            letterSpacing = config.lyricLetterSpacing / 100f
            paint.strokeWidth = config.lyricStrokeWidth / 100f
        }
        val textWidth = textView.paint.measureText(lyric).toInt()
        theoreticalWidth = textWidth
        return if (config.lyricWidth == 0) {
            min(textView.paint.measureText(lyric).toInt(), targetView.width - config.lyricStartMargins - config.lyricEndMargins)
        } else {
            if (config.fixedLyricWidth) {
                scaleWidth()
            } else {
                min(textView.paint.measureText(lyric).toInt(), scaleWidth())
            }
        }
    }

    private fun scaleWidth(): Int {
        "Scale Width".log()
        return (config.lyricWidth / 100f * if (context.isLandscape()) displayHeight else displayWidth).toInt()
    }

    inner class UpdateConfig : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getStringExtra("type")) {
                "normal" -> {
                    if (!isReady) return
                    updateConfig()
                }

                "change_font" -> {}
                "reset_font" -> {}
            }
        }
    }

    inner class ScreenLockReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            isScreenLocked = intent.action == Intent.ACTION_SCREEN_OFF
            "isScreenLocked: $isScreenLocked".log()
            if (isScreenLocked) {
                updateLyricState(showLyric = false)
            } else {
                if (isMusicPlaying && lastLyric.isNotEmpty()) {
                    updateLyricState()
                }
            }
        }
    }
}
