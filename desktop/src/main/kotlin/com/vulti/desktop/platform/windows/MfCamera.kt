// The camera on Windows: Media Foundation through JNA and COM vtables, like
// WindowsHello. No helper process.
//
//   MFEnumDeviceSources (MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE = VIDCAP), the
//   first device, IMFActivate::ActivateObject(IMFMediaSource), then
//   MFCreateSourceReaderFromMediaSource with
//   MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING so the reader converts to
//   MFVideoFormat_RGB32 itself. The camera's own (native) type is chosen
//   first: about 640x480 at 15 fps or more (MfModes.rank), because the
//   reader's simple video processor converts colour but does not scale.
//   ReadSample is synchronous; each sample goes through
//   ConvertToContiguousBuffer and IMF2DBuffer::Lock2D (which gives the real
//   pitch: negative for a bottom-up image), else IMFMediaBuffer::Lock with
//   MF_MT_DEFAULT_STRIDE (or MFGetStrideForBitmapInfoHeader). Rgb32 turns
//   the rows into an image; it is pure and tested.
//
// Threads: every MF and COM call runs on one daemon thread of this camera,
// initialised for the MTA (CoInitializeEx) and MFStartup'ed, so the thread
// that calls frame() or close() needs no COM of its own. frame() hands a
// ReadSample to that thread and waits at most WAIT_MS; a read that takes
// longer is picked up by the next frame() call. close() queues the release
// (reader, media source Shutdown + Release, MFShutdown, CoUninitialize)
// behind any read in progress, so no object is released while in use; it is
// idempotent and may be called from any thread.
//
// No camera, Windows' camera privacy switch off for desktop apps
// (E_ACCESSDENIED), the camera busy in another app, Media Foundation absent
// (Windows N without the Media Feature Pack): open() returns null with a
// one-line reason (Cameras.lastProblem). The first frame is read during
// open(), so a camera that cannot stream is found there, not later.
//
// The GUIDs, vtable indices and status codes below were computed from the
// mingw-w64 headers (mfapi.h, mfidl.h, mfreadwrite.h, mfobjects.h, mferror.h)
// by compiling offsetof(<Interface>Vtbl, <Method>) / sizeof(void*) and the
// DEFINE_GUIDs for x86_64-windows; MfCameraTest checks them.
//
// Written on a Mac: nothing here has run on Windows yet
// (desktop/PLATFORM-TESTING.md, W9).
package com.vulti.desktop.platform.windows

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.vulti.desktop.platform.Camera
import com.vulti.desktop.platform.common.Cameras
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** mfplat.dll. */
internal interface MfPlat : Library {
    fun MFStartup(version: Int, flags: Int): Int
    fun MFShutdown(): Int
    fun MFCreateAttributes(attributes: PointerByReference, initialSize: Int): Int
    fun MFCreateMediaType(type: PointerByReference): Int
    fun MFGetStrideForBitmapInfoHeader(format: Int, width: Int, stride: IntByReference): Int

    companion object {
        val INSTANCE: MfPlat by lazy { Native.load("mfplat", MfPlat::class.java) }
    }
}

/** mf.dll. */
internal interface MfDll : Library {
    fun MFEnumDeviceSources(attributes: Pointer, activates: PointerByReference, count: IntByReference): Int

    companion object {
        val INSTANCE: MfDll by lazy { Native.load("mf", MfDll::class.java) }
    }
}

/** mfreadwrite.dll. */
internal interface MfReadWrite : Library {
    fun MFCreateSourceReaderFromMediaSource(source: Pointer, attributes: Pointer?, reader: PointerByReference): Int

    companion object {
        val INSTANCE: MfReadWrite by lazy { Native.load("mfreadwrite", MfReadWrite::class.java) }
    }
}

/** ole32.dll. */
internal interface Ole32Com : Library {
    fun CoInitializeEx(reserved: Pointer?, coInit: Int): Int
    fun CoUninitialize()
    fun CoTaskMemFree(p: Pointer?)

    companion object {
        val INSTANCE: Ole32Com by lazy { Native.load("ole32", Ole32Com::class.java) }
        const val COINIT_MULTITHREADED = 0
    }
}

/** Media Foundation's numbers. */
internal object Mf {
    const val MF_VERSION = 0x00020070 // MF_SDK_VERSION 0x0002 << 16 | MF_API_VERSION 0x0070
    const val MFSTARTUP_LITE = 1 // no sockets
    const val FIRST_VIDEO_STREAM = 0xFFFFFFFC.toInt() // MF_SOURCE_READER_FIRST_VIDEO_STREAM
    const val ALL_STREAMS = 0xFFFFFFFE.toInt() // MF_SOURCE_READER_ALL_STREAMS
    const val READERF_ERROR = 0x1
    const val READERF_ENDOFSTREAM = 0x2
    const val READERF_CURRENTMEDIATYPECHANGED = 0x20
    const val READERF_STREAMTICK = 0x100
    const val D3DFMT_X8R8G8B8 = 22 // MFVideoFormat_RGB32's Data1

    const val MF_E_NO_MORE_TYPES = 0xC00D36B9.toInt()
    const val MF_E_SHUTDOWN = 0xC00D3E85.toInt()
    const val MF_E_HW_MFT_FAILED_START_STREAMING = 0xC00D3704.toInt()
    const val MF_E_VIDEO_RECORDING_DEVICE_INVALIDATED = 0xC00D3EA2.toInt()
    const val MF_E_INVALIDMEDIATYPE = 0xC00D36B4.toInt()
    const val E_ACCESSDENIED = 0x80070005.toInt()
    const val SHARING_VIOLATION = 0x80070020.toInt() // HRESULT_FROM_WIN32(ERROR_SHARING_VIOLATION)

    val SOURCE_TYPE: UUID = UUID.fromString("c60ac5fe-252a-478f-a0ef-bc8fa5f7cad3") // MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE
    val SOURCE_TYPE_VIDCAP: UUID = UUID.fromString("8ac3587a-4ae7-42d8-99e0-0a6013eef90f") // MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID
    val FRIENDLY_NAME: UUID = UUID.fromString("60d0e559-52f8-4fa2-bbce-acdb34a8ec01") // MF_DEVSOURCE_ATTRIBUTE_FRIENDLY_NAME
    val ENABLE_VIDEO_PROCESSING: UUID = UUID.fromString("fb394f3d-ccf1-42ee-bbb3-f9b845d5681d") // MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING
    val MT_MAJOR_TYPE: UUID = UUID.fromString("48eba18e-f8c9-4687-bf11-0a74c9f96a8f")
    val MT_SUBTYPE: UUID = UUID.fromString("f7e34c9a-42e8-4714-b74b-cb29d72c35e5")
    val MT_FRAME_SIZE: UUID = UUID.fromString("1652c33d-d6b2-4012-b834-72030849a37d") // UINT64 width << 32 | height
    val MT_FRAME_RATE: UUID = UUID.fromString("c459a2e8-3d2c-4e44-b132-fee5156c7bb0") // UINT64 numerator << 32 | denominator
    val MT_DEFAULT_STRIDE: UUID = UUID.fromString("644b4e48-1e02-4516-b0eb-c01ca9d49ac6") // UINT32 holding an INT32
    val MEDIATYPE_VIDEO: UUID = UUID.fromString("73646976-0000-0010-8000-00aa00389b71") // 'vids'
    val VIDEOFORMAT_RGB32: UUID = UUID.fromString("00000016-0000-0010-8000-00aa00389b71")
    val IID_IMFMEDIASOURCE: UUID = UUID.fromString("279a808d-aec7-40c8-9c6b-a6b492c78a66")
    val IID_IMF2DBUFFER: UUID = UUID.fromString("7dc9d5f9-9ed9-44ec-9bbf-0600bb589fbb")

    // Vtable indices (IUnknown is 0-2).
    const val ATTR_GET_UINT32 = 7
    const val ATTR_GET_UINT64 = 8
    const val ATTR_GET_ALLOCATED_STRING = 13
    const val ATTR_SET_UINT32 = 21
    const val ATTR_SET_GUID = 24
    const val ACTIVATE_ACTIVATE_OBJECT = 33
    const val SOURCE_SHUTDOWN = 12 // IMFMediaSource: IMFMediaEventGenerator 3-6, then 7-12
    const val READER_SET_STREAM_SELECTION = 4
    const val READER_GET_NATIVE_MEDIA_TYPE = 5
    const val READER_GET_CURRENT_MEDIA_TYPE = 6
    const val READER_SET_CURRENT_MEDIA_TYPE = 7
    const val READER_READ_SAMPLE = 9
    const val SAMPLE_CONVERT_TO_CONTIGUOUS_BUFFER = 41
    const val BUFFER_LOCK = 3
    const val BUFFER_UNLOCK = 4
    const val BUFFER2D_LOCK2D = 3
    const val BUFFER2D_UNLOCK2D = 4

    /** A short, user-facing reason for a failed call. */
    fun reason(hr: Int): String = when (hr) {
        E_ACCESSDENIED -> "access denied (Settings > Privacy & security > Camera: let desktop apps use the camera)"
        MF_E_HW_MFT_FAILED_START_STREAMING, SHARING_VIOLATION -> "the camera is in use by another app"
        MF_E_VIDEO_RECORDING_DEVICE_INVALIDATED -> "the camera was removed"
        else -> "Media Foundation error 0x%08x".format(hr)
    }
}

/** A camera mode (one native media type). */
internal data class MfMode(val index: Int, val width: Int, val height: Int, val fps: Double)

/** Which native mode to use, and the UINT64 packings. Pure; tested in MfCameraTest. */
internal object MfModes {
    fun hi(v: Long): Int = (v ushr 32).toInt()
    fun lo(v: Long): Int = v.toInt()
    fun unsigned(v: Int): Long = v.toLong() and 0xffffffffL

    /**
     * Best first: 15 fps or more before slower; then the smallest that is
     * at least [w]x[h], then the largest of those below; then the camera's
     * own order. Modes with no size are dropped.
     */
    fun rank(modes: List<MfMode>, w: Int, h: Int): List<MfMode> = modes
        .filter { it.width > 0 && it.height > 0 }
        .sortedWith(compareBy<MfMode>(
            { if (it.fps >= 15.0 || it.fps == 0.0) 0 else 1 },
            { if (it.width >= w && it.height >= h) 0 else 1 },
            { if (it.width >= w && it.height >= h) it.width.toLong() * it.height else -(it.width.toLong() * it.height) },
            { it.index },
        ))
}

/** MFVideoFormat_RGB32 rows (B, G, R, X per pixel) to an image. Pure; tested in MfCameraTest. */
internal object Rgb32 {
    /**
     * The memory the rows span, relative to scanline 0 (the top row), for
     * [pitch] bytes from one row to the next (negative: bottom-up, the top
     * row is last in memory): (start, length). Null when the pitch cannot
     * hold a row.
     */
    fun span(pitch: Int, width: Int, height: Int): Pair<Long, Int>? {
        if (width <= 0 || height <= 0 || Math.abs(pitch.toLong()) < 4L * width) return null
        val reach = Math.abs(pitch.toLong()) * (height - 1) + 4L * width
        if (reach > Int.MAX_VALUE) return null
        val start = if (pitch < 0) pitch.toLong() * (height - 1) else 0L
        return start to reach.toInt()
    }

    /** [data] holds the rows; the top row starts at [top]; each next row is [pitch] bytes further (negative: earlier). */
    fun toImage(data: ByteArray, top: Int, pitch: Int, width: Int, height: Int): BufferedImage? {
        if (width <= 0 || height <= 0 || Math.abs(pitch.toLong()) < 4L * width) return null
        val last = top.toLong() + pitch.toLong() * (height - 1)
        if (top < 0 || last < 0 || maxOf(top.toLong(), last) + 4L * width > data.size) return null
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val px = (img.raster.dataBuffer as DataBufferInt).data
        for (y in 0 until height) {
            var i = top + y * pitch
            var o = y * width
            for (x in 0 until width) {
                val b = data[i].toInt() and 0xff
                val g = data[i + 1].toInt() and 0xff
                val r = data[i + 2].toInt() and 0xff
                px[o++] = (r shl 16) or (g shl 8) or b
                i += 4
            }
        }
        return img
    }

    /** The layout of a contiguous buffer (IMFMediaBuffer::Lock) with default stride [stride]: (top, pitch). */
    fun contiguous(stride: Int, height: Int): Pair<Int, Int> =
        if (stride < 0) (-stride) * (height - 1) to stride else 0 to stride
}

internal class MfCamera private constructor(private val lease: Cameras.Lease) : Camera {
    private val thread = Executors.newSingleThreadExecutor { r -> Thread(r, "vulti-camera-mf").apply { isDaemon = true } }
    private val closed = AtomicBoolean(false)
    private var pending: Future<BufferedImage?>? = null // guarded by this
    @Volatile private var first: BufferedImage? = null
    @Volatile private var label = "Media Foundation camera"

    // Owned by `thread`.
    private var coInit = false
    private var mfStarted = false
    private var source: Pointer? = null
    private var reader: Pointer? = null
    private var width = 0
    private var height = 0
    private var stride = 0

    private val plat get() = MfPlat.INSTANCE

    // ------------------------------------------------------- on `thread`

    private fun start() {
        val hr = Ole32Com.INSTANCE.CoInitializeEx(null, Ole32Com.COINIT_MULTITHREADED)
        if (hr < 0) throw WinError("CoInitializeEx", hr)
        coInit = true
        Com.check(plat.MFStartup(Mf.MF_VERSION, Mf.MFSTARTUP_LITE), "MFStartup")
        mfStarted = true

        val attrs = attributes()
        val arr = PointerByReference()
        val count = IntByReference()
        try {
            Com.check(Com.call(attrs, Mf.ATTR_SET_GUID, Com.guid(Mf.SOURCE_TYPE), Com.guid(Mf.SOURCE_TYPE_VIDCAP)), "SetGUID(SOURCE_TYPE)")
            Com.check(MfDll.INSTANCE.MFEnumDeviceSources(attrs, arr, count), "MFEnumDeviceSources")
        } finally {
            Com.release(attrs)
        }
        val list = arr.value
        try {
            if (count.value <= 0 || list == null) throw NoCamera("no camera")
            val activate = list.getPointer(0)
            friendlyName(activate)?.let { label = it }
            val src = PointerByReference()
            Com.check(Com.call(activate, Mf.ACTIVATE_ACTIVATE_OBJECT, Com.guid(Mf.IID_IMFMEDIASOURCE), src), "ActivateObject")
            source = src.value
        } finally {
            if (list != null) {
                for (i in 0 until count.value) Com.release(list.getPointer(i.toLong() * Native.POINTER_SIZE))
                Ole32Com.INSTANCE.CoTaskMemFree(list)
            }
        }

        val readerAttrs = attributes()
        try {
            Com.check(Com.call(readerAttrs, Mf.ATTR_SET_UINT32, Com.guid(Mf.ENABLE_VIDEO_PROCESSING), 1), "SetUINT32(ENABLE_VIDEO_PROCESSING)")
            val r = PointerByReference()
            Com.check(MfReadWrite.INSTANCE.MFCreateSourceReaderFromMediaSource(source!!, readerAttrs, r), "MFCreateSourceReaderFromMediaSource")
            reader = r.value
        } finally {
            Com.release(readerAttrs)
        }
        val rd = reader!!
        Com.call(rd, Mf.READER_SET_STREAM_SELECTION, Mf.ALL_STREAMS, 0)
        Com.check(Com.call(rd, Mf.READER_SET_STREAM_SELECTION, Mf.FIRST_VIDEO_STREAM, 1), "SetStreamSelection")
        chooseType(rd)
        readType(rd)

        // The first frame: a camera that cannot stream (busy, blocked) fails here, inside open().
        val deadline = System.nanoTime() + FIRST_FRAME_MS * 1_000_000
        while (first == null && System.nanoTime() < deadline) first = readOnce()
    }

    private fun attributes(): Pointer {
        val ref = PointerByReference()
        Com.check(plat.MFCreateAttributes(ref, 1), "MFCreateAttributes")
        return ref.value
    }

    private fun friendlyName(activate: Pointer): String? = try {
        val s = PointerByReference()
        val len = IntByReference()
        if (Com.call(activate, Mf.ATTR_GET_ALLOCATED_STRING, Com.guid(Mf.FRIENDLY_NAME), s, len) >= 0 && s.value != null) {
            try { s.value.getWideString(0).take(80) } finally { Ole32Com.INSTANCE.CoTaskMemFree(s.value) }
        } else null
    } catch (e: Throwable) {
        null
    }

    /** Picks the camera's own mode, then asks for RGB32 on top of it. */
    private fun chooseType(rd: Pointer) {
        val modes = mutableListOf<MfMode>()
        var i = 0
        while (i < MAX_TYPES) {
            val t = PointerByReference()
            val hr = Com.call(rd, Mf.READER_GET_NATIVE_MEDIA_TYPE, Mf.FIRST_VIDEO_STREAM, i, t)
            if (hr == Mf.MF_E_NO_MORE_TYPES) break
            Com.check(hr, "GetNativeMediaType")
            try {
                val size = LongByReference()
                val rate = LongByReference()
                val w = if (Com.call(t.value, Mf.ATTR_GET_UINT64, Com.guid(Mf.MT_FRAME_SIZE), size) >= 0) MfModes.hi(size.value) else 0
                val h = if (w > 0) MfModes.lo(size.value) else 0
                val fps = if (Com.call(t.value, Mf.ATTR_GET_UINT64, Com.guid(Mf.MT_FRAME_RATE), rate) >= 0 && MfModes.lo(rate.value) != 0) {
                    MfModes.unsigned(MfModes.hi(rate.value)).toDouble() / MfModes.unsigned(MfModes.lo(rate.value))
                } else 0.0
                modes += MfMode(i, w, h, fps)
            } finally {
                Com.release(t.value)
            }
            i++
        }
        for (m in MfModes.rank(modes, WIDTH, HEIGHT).take(TRIES)) {
            if (setNative(rd, m.index) && setRgb32(rd) >= 0) return
        }
        // The camera's current mode, whatever it is.
        Com.check(setRgb32(rd), "SetCurrentMediaType(RGB32)")
    }

    private fun setNative(rd: Pointer, index: Int): Boolean {
        val t = PointerByReference()
        if (Com.call(rd, Mf.READER_GET_NATIVE_MEDIA_TYPE, Mf.FIRST_VIDEO_STREAM, index, t) < 0) return false
        try {
            return Com.call(rd, Mf.READER_SET_CURRENT_MEDIA_TYPE, Mf.FIRST_VIDEO_STREAM, null, t.value) >= 0
        } finally {
            Com.release(t.value)
        }
    }

    private fun setRgb32(rd: Pointer): Int {
        val t = PointerByReference()
        Com.check(plat.MFCreateMediaType(t), "MFCreateMediaType")
        try {
            Com.check(Com.call(t.value, Mf.ATTR_SET_GUID, Com.guid(Mf.MT_MAJOR_TYPE), Com.guid(Mf.MEDIATYPE_VIDEO)), "SetGUID(MAJOR_TYPE)")
            Com.check(Com.call(t.value, Mf.ATTR_SET_GUID, Com.guid(Mf.MT_SUBTYPE), Com.guid(Mf.VIDEOFORMAT_RGB32)), "SetGUID(SUBTYPE)")
            return Com.call(rd, Mf.READER_SET_CURRENT_MEDIA_TYPE, Mf.FIRST_VIDEO_STREAM, null, t.value)
        } finally {
            Com.release(t.value)
        }
    }

    /** The size and default stride of what the reader now gives. */
    private fun readType(rd: Pointer) {
        val t = PointerByReference()
        Com.check(Com.call(rd, Mf.READER_GET_CURRENT_MEDIA_TYPE, Mf.FIRST_VIDEO_STREAM, t), "GetCurrentMediaType")
        try {
            val size = LongByReference()
            Com.check(Com.call(t.value, Mf.ATTR_GET_UINT64, Com.guid(Mf.MT_FRAME_SIZE), size), "GetUINT64(FRAME_SIZE)")
            width = MfModes.hi(size.value)
            height = MfModes.lo(size.value)
            if (width !in 1..8192 || height !in 1..8192) throw WinError("frame size", Mf.MF_E_INVALIDMEDIATYPE)
            val s = IntByReference()
            stride = when {
                Com.call(t.value, Mf.ATTR_GET_UINT32, Com.guid(Mf.MT_DEFAULT_STRIDE), s) >= 0 -> s.value
                plat.MFGetStrideForBitmapInfoHeader(Mf.D3DFMT_X8R8G8B8, width, s) >= 0 -> s.value
                else -> 4 * width
            }
        } finally {
            Com.release(t.value)
        }
        label = "$label ${width}x$height"
    }

    /** One ReadSample; null for a gap (stream tick, no sample). */
    private fun readOnce(): BufferedImage? {
        val rd = reader ?: return null
        val actual = IntByReference()
        val flags = IntByReference()
        val time = LongByReference()
        val sample = PointerByReference()
        Com.check(Com.call(rd, Mf.READER_READ_SAMPLE, Mf.FIRST_VIDEO_STREAM, 0, actual, flags, time, sample), "ReadSample")
        val s = sample.value
        try {
            val f = flags.value
            if (f and Mf.READERF_ERROR != 0) throw IOException("camera stream error")
            if (f and Mf.READERF_ENDOFSTREAM != 0) throw IOException("camera stream ended")
            if (f and Mf.READERF_CURRENTMEDIATYPECHANGED != 0) readType(rd)
            return if (s != null) image(s) else null
        } finally {
            Com.release(s)
        }
    }

    private fun image(sample: Pointer): BufferedImage? {
        val ref = PointerByReference()
        Com.check(Com.call(sample, Mf.SAMPLE_CONVERT_TO_CONTIGUOUS_BUFFER, ref), "ConvertToContiguousBuffer")
        val buf = ref.value
        try {
            val two = Com.queryInterface(buf, Mf.IID_IMF2DBUFFER)
            if (two != null) {
                try {
                    val scan0 = PointerByReference()
                    val pitch = IntByReference()
                    if (Com.call(two, Mf.BUFFER2D_LOCK2D, scan0, pitch) >= 0) {
                        try {
                            val (start, len) = Rgb32.span(pitch.value, width, height) ?: return null
                            val bytes = scan0.value.getByteArray(start, len)
                            return Rgb32.toImage(bytes, (-start).toInt(), pitch.value, width, height)
                        } finally {
                            Com.call(two, Mf.BUFFER2D_UNLOCK2D)
                        }
                    }
                } finally {
                    Com.release(two)
                }
            }
            val p = PointerByReference()
            val max = IntByReference()
            val cur = IntByReference()
            Com.check(Com.call(buf, Mf.BUFFER_LOCK, p, max, cur), "IMFMediaBuffer.Lock")
            try {
                if (cur.value <= 0) return null
                val bytes = p.value.getByteArray(0, cur.value)
                val (top, pitch) = Rgb32.contiguous(stride, height)
                return Rgb32.toImage(bytes, top, pitch, width, height)
            } finally {
                Com.call(buf, Mf.BUFFER_UNLOCK)
            }
        } finally {
            Com.release(buf)
        }
    }

    private fun release() {
        try {
            reader?.let { Com.release(it) }
        } catch (e: Throwable) {}
        reader = null
        try {
            source?.let { Com.call(it, Mf.SOURCE_SHUTDOWN); Com.release(it) }
        } catch (e: Throwable) {}
        source = null
        try { if (mfStarted) plat.MFShutdown() } catch (e: Throwable) {}
        mfStarted = false
        try { if (coInit) Ole32Com.INSTANCE.CoUninitialize() } catch (e: Throwable) {}
        coInit = false
        lease.release()
    }

    // ------------------------------------------------------- any thread

    override fun frame(): BufferedImage? {
        if (closed.get()) { Thread.sleep(WAIT_MS); return null }
        first?.let { first = null; return it }
        val f = synchronized(this) {
            pending ?: try {
                thread.submit(Callable { readOnce() })
            } catch (e: RejectedExecutionException) {
                return null
            }.also { pending = it }
        }
        return try {
            f.get(WAIT_MS, TimeUnit.MILLISECONDS).also { synchronized(this) { pending = null } }
        } catch (e: TimeoutException) {
            null
        } catch (e: ExecutionException) {
            synchronized(this) { pending = null }
            if (closed.get()) return null
            val c = e.cause
            throw if (c is WinError) IOException(Mf.reason(c.code)) else (c as? Exception ?: IOException("camera failed"))
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val done = try { thread.submit { release() } } catch (e: RejectedExecutionException) { null }
        thread.shutdown()
        if (done == null) { lease.release(); return }
        try { done.get(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS) } catch (e: Exception) {}
    }

    override fun toString() = label

    private class NoCamera(why: String) : Exception(why)

    companion object {
        const val WIDTH = 640
        const val HEIGHT = 480
        const val WAIT_MS = 200L
        const val OPEN_TIMEOUT_MS = 15_000L
        const val FIRST_FRAME_MS = 5_000L
        const val CLOSE_WAIT_MS = 3_000L
        private const val MAX_TYPES = 500
        private const val TRIES = 4

        /** The first camera, or null (Cameras.lastProblem says why). Never throws. */
        fun open(): Camera? {
            val lease = Cameras.lease() ?: return Cameras.none("the previous camera did not close")
            val cam = MfCamera(lease)
            return try {
                cam.thread.submit(Callable { cam.start() }).get(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                Cameras.opened()
                cam
            } catch (e: Throwable) {
                cam.close()
                if (e is InterruptedException) Thread.currentThread().interrupt()
                val c = (e as? ExecutionException)?.cause ?: e
                Cameras.none(when (c) {
                    is NoCamera -> c.message ?: "no camera"
                    is WinError -> Mf.reason(c.code).let { r -> if (r.startsWith("Media Foundation error")) "${c.message}" else r }
                    is UnsatisfiedLinkError -> "Media Foundation is missing (Windows N: install the Media Feature Pack)"
                    is TimeoutException -> "the camera did not start"
                    else -> c.javaClass.simpleName
                })
            }
        }
    }
}
