package com.example.carwithin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.core.graphics.createBitmap

internal enum class CarLifeCanvasPreset(val title: String, val width: Int, val height: Int) {
    ULTRAWIDE_1200("1200×544（赛600超宽满屏）", 1200, 544),
    ULTRAWIDE_1600("1600×724（高清超宽满屏）", 1600, 724),
    ULTRAWIDE_1060("1060×480（标准超宽）", 1060, 480),
    NATIVE_800("800×362（仪表 1:1）", 800, 362),
    COMPAT_848("848×480（通用兼容）", 848, 480),
    COMPAT_800("800×480（5:3 仪表 1:1）", 800, 480);
}

internal enum class InstrumentModel(val title: String, val profile: StreamProfile) {
    NINEBOT_FIVE("九号 5 寸", StreamProfile.defaults()),
    NINEBOT_SEVEN("九号 7 寸（实验）", StreamProfile.sevenInch()),
    TAILING("台铃 4.3 寸", StreamProfile.tailing43()),
    ZEEHO("极核 6.2 寸", StreamProfile.zeeho62()),
    NINEBOT_JPEG("九号 4.3 寸（实验）", StreamProfile.jpeg43()),
    EASYCONN_PXC("亿连 PXC（钱江/春风等）", StreamProfile.easyConnDefault()),
    DAYANG_VRX150("大阳 VRX150（亿连）", StreamProfile.easyConnDefault());

    val isEasyConn: Boolean get() = this == EASYCONN_PXC || this == DAYANG_VRX150
    fun requestWidth(preset: CarLifeCanvasPreset): Int = if (isEasyConn) preset.width else InstrumentOutput.WIDTH
    fun requestHeight(preset: CarLifeCanvasPreset): Int = if (isEasyConn) preset.height else InstrumentOutput.HEIGHT

    fun matches(name: String?) = when (this) {
        EASYCONN_PXC, DAYANG_VRX150 -> DeviceCatalog.easyConnCandidate(name)
        NINEBOT_SEVEN -> name?.matches(NINEBOT_SEVEN_PATTERN) == true
        TAILING -> DeviceCatalog.tailingCandidate(name)
        ZEEHO -> DeviceCatalog.zeehoCandidate(name)
        else -> DeviceCatalog.ninebotCandidate(name)
    }

    private companion object {
        val NINEBOT_SEVEN_PATTERN = Regex("DIRECT-[A-Za-z0-9]{8}")
    }
}

/** The decoder owns its input bitmap. Copy once only for an active instrument output. */
internal class VideoPreview {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var bitmap: Bitmap? = null
    private var serial = 0L
    @Volatile var scaleMode: StreamProfile.Scale = StreamProfile.Scale.FIT
        set(value) {
            if (field != value) {
                field = value
                synchronized(this) { serial++ }
            }
        }

    @Synchronized
    fun update(frame: Bitmap) {
        val previous = bitmap
        val target = if (previous?.width == frame.width && previous.height == frame.height) {
            previous
        } else {
            previous?.recycle()
            createBitmap(frame.width, frame.height).also { bitmap = it }
        }
        Canvas(target).drawBitmap(frame, 0f, 0f, paint)
        serial++
    }

    @Synchronized
    fun clear() {
        bitmap?.recycle()
        bitmap = null
        serial++
    }

    fun source(): MirrorSession.FrameSource = object : MirrorSession.FrameSource {
        private var drawn = -1L
        private var fresh = false
        private var updates = 0L
        private val area = RectF()

        override fun draw(canvas: Canvas, paint: Paint, frame: Int): Boolean = synchronized(this@VideoPreview) {
            val picture = bitmap ?: return@synchronized false
            if (drawn != serial) {
                val cw = canvas.width.toFloat()
                val ch = canvas.height.toFloat()
                val mode = scaleMode
                when (mode) {
                    StreamProfile.Scale.STRETCH -> area.set(0f, 0f, cw, ch)
                    StreamProfile.Scale.CROP, StreamProfile.Scale.FIT -> {
                        val ratio = if (mode == StreamProfile.Scale.CROP) {
                            maxOf(cw / picture.width, ch / picture.height)
                        } else {
                            minOf(cw / picture.width, ch / picture.height)
                        }
                        val rw = picture.width * ratio
                        val rh = picture.height * ratio
                        area.set((cw - rw) / 2f, (ch - rh) / 2f, (cw + rw) / 2f, (ch + rh) / 2f)
                    }
                }
                canvas.drawColor(Color.BLACK)
                canvas.drawBitmap(picture, null, area, this@VideoPreview.paint)
                drawn = serial
                fresh = true
                updates++
            }
            true
        }

        override fun hasFreshFrame(): Boolean = synchronized(this@VideoPreview) {
            bitmap != null && (drawn != serial || fresh)
        }
        override fun freshFrame() = fresh
        override fun freshFrames() = updates
        override fun submitted() { fresh = false }
    }
}

internal class InstrumentOutput(
    context: Context,
    route: P2pController.Route,
    profile: StreamProfile,
    preview: VideoPreview?,
    onStatus: (String) -> Unit,
    onLog: (String) -> Unit,
    onFinished: () -> Unit,
) {
    private val session = MirrorSession(context, route, null, false, profile, preview?.source(), object : MirrorSession.Listener {
        override fun log(message: String) {
            if (VERBOSE_LOG_PREFIXES.none(message::startsWith)) onLog(message)
        }
        override fun stats(message: String) = onStatus(message)
        override fun finished() = onFinished()
    })

    fun run() = session.run()
    fun stop() = session.stop()

    companion object {
        const val WIDTH = 848
        const val HEIGHT = 480
        const val FPS = 20
        private val VERBOSE_LOG_PREFIXES = listOf("FPS：", "手机耗时", "新来源帧", "封包/发送", "节奏：", "RTCP #", "KCP待确认")
    }
}
