// The camera on Linux: Video4Linux2 through libc (JNA), no libv4l.
//
// openCamera looks at /dev/video0, /dev/video1, ... in order and takes the
// first device that is a streaming video-capture device (device_caps, so a
// uvcvideo camera's metadata node is skipped) and accepts YUYV, else MJPEG,
// at about 640x480 (the driver picks the nearest size; S_FMT says which).
// Four mmap buffers; frame() waits for one with poll() (at most POLL_MS, so
// a stop request is never held up longer than that), copies it out, queues
// it again, and converts outside the lock: YUYV to RGB (BT.601), MJPEG
// through ImageIO after adding the standard Huffman tables that UVC MJPEG
// frames leave out. Other formats (GREY of an IR camera, H.264, multi-planar
// devices) are skipped.
//
// No device, no permission (the account not in the `video` group, or a
// sandbox), a camera busy in another app: openCamera returns null with a
// one-line reason (Cameras.lastProblem) and the UI falls back to a picture
// or the clipboard. frame() throws only when the camera is gone (unplugged:
// ENODEV), which ends the app's camera thread. close() is idempotent and may
// be called from any thread: it takes the same lock as frame(), so it waits
// for at most one poll.
//
// The layouts and request numbers (V4l2 below) are those of linux/videodev2.h
// on LP64. They are the same on x86_64 and aarch64: both use
// asm-generic/ioctl.h's encoding, 8-byte longs and pointers, and a 16-byte
// struct timeval (two longs) in struct v4l2_buffer. They were computed by
// compiling videodev2.h with clang for x86_64-linux and aarch64-linux
// (offsetof / sizeof / the VIDIOC_* macros); V4l2CameraTest checks them.
//
// Written on a Mac: none of the native calls here have run on Linux yet
// (desktop/PLATFORM-TESTING.md, L9).
package com.vulti.desktop.platform.linux

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import com.vulti.desktop.platform.Camera
import com.vulti.desktop.platform.common.Cameras
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import javax.imageio.ImageIO
import javax.imageio.plugins.jpeg.JPEGHuffmanTable

/** linux/videodev2.h on LP64 (x86_64, aarch64): request numbers, struct sizes and field offsets. */
internal object V4l2 {
    // asm-generic/ioctl.h: nr bits 0-7, type 8-15, size 16-29, direction 30-31.
    const val IOC_WRITE = 1
    const val IOC_READ = 2

    fun ioc(dir: Int, type: Char, nr: Int, size: Int): Long {
        require(size in 0 until (1 shl 14)) { "ioctl size" }
        return (dir.toLong() shl 30) or (size.toLong() shl 16) or (type.code.toLong() shl 8) or nr.toLong()
    }

    // struct sizes
    const val CAPABILITY_SIZE = 104 // driver[16] card[32] bus_info[32] version capabilities device_caps reserved[3]
    const val FORMAT_SIZE = 208 // u32 type, 4 bytes padding, union fmt (200, 8-aligned: struct v4l2_window holds pointers)
    const val REQUESTBUFFERS_SIZE = 20 // count type memory capabilities flags reserved[3]
    const val BUFFER_SIZE = 88 // see BUF_* below; 84 rounded up to 8

    val QUERYCAP = ioc(IOC_READ, 'V', 0, CAPABILITY_SIZE) // 0x80685600
    val S_FMT = ioc(IOC_READ or IOC_WRITE, 'V', 5, FORMAT_SIZE) // 0xc0d05605
    val REQBUFS = ioc(IOC_READ or IOC_WRITE, 'V', 8, REQUESTBUFFERS_SIZE) // 0xc0145608
    val QUERYBUF = ioc(IOC_READ or IOC_WRITE, 'V', 9, BUFFER_SIZE) // 0xc0585609
    val QBUF = ioc(IOC_READ or IOC_WRITE, 'V', 15, BUFFER_SIZE) // 0xc058560f
    val DQBUF = ioc(IOC_READ or IOC_WRITE, 'V', 17, BUFFER_SIZE) // 0xc0585611
    val STREAMON = ioc(IOC_WRITE, 'V', 18, 4) // 0x40045612 (int)
    val STREAMOFF = ioc(IOC_WRITE, 'V', 19, 4) // 0x40045613

    // struct v4l2_capability
    const val CAP_CARD = 16
    const val CAP_CARD_LEN = 32
    const val CAP_CAPABILITIES = 84
    const val CAP_DEVICE_CAPS_FIELD = 88

    // struct v4l2_format: type @0, fmt.pix (struct v4l2_pix_format) @8
    const val FMT_TYPE = 0
    const val PIX_WIDTH = 8
    const val PIX_HEIGHT = 12
    const val PIX_PIXELFORMAT = 16
    const val PIX_FIELD = 20
    const val PIX_BYTESPERLINE = 24
    const val PIX_SIZEIMAGE = 28

    // struct v4l2_requestbuffers
    const val RB_COUNT = 0
    const val RB_TYPE = 4
    const val RB_MEMORY = 8

    // struct v4l2_buffer: index type bytesused flags field, (pad), timestamp (timeval, 16) @24,
    // timecode (16) @40, sequence @56, memory @60, m (union, 8) @64, length @72, reserved2 @76, request_fd @80
    const val BUF_INDEX = 0
    const val BUF_TYPE = 4
    const val BUF_BYTESUSED = 8
    const val BUF_FLAGS = 12
    const val BUF_TIMESTAMP = 24
    const val BUF_MEMORY = 60
    const val BUF_OFFSET = 64
    const val BUF_LENGTH = 72

    const val CAP_VIDEO_CAPTURE = 0x00000001
    const val CAP_STREAMING = 0x04000000
    const val CAP_DEVICE_CAPS = 0x80000000.toInt()
    const val BUF_TYPE_VIDEO_CAPTURE = 1
    const val MEMORY_MMAP = 1
    const val FIELD_ANY = 0
    const val BUF_FLAG_ERROR = 0x40

    fun fourcc(s: String): Int = s[0].code or (s[1].code shl 8) or (s[2].code shl 16) or (s[3].code shl 24)
    val PIX_FMT_YUYV = fourcc("YUYV") // 0x56595559
    val PIX_FMT_MJPEG = fourcc("MJPG") // 0x47504a4d
    val PIX_FMT_JPEG = fourcc("JPEG") // 0x4745504a

    fun fourccName(v: Int): String = String(CharArray(4) { ((v ushr (8 * it)) and 0xff).toChar() })

    /** The capabilities that describe this node: device_caps when the driver fills it, else capabilities. */
    fun nodeCaps(capabilities: Int, deviceCaps: Int): Int =
        if (capabilities and CAP_DEVICE_CAPS != 0) deviceCaps else capabilities

    fun usable(caps: Int): Boolean = caps and CAP_VIDEO_CAPTURE != 0 && caps and CAP_STREAMING != 0

    /** /dev/videoN names in numeric order. */
    fun deviceOrder(names: List<String>): List<String> =
        names.mapNotNull { n -> Regex("video(\\d{1,3})").matchEntire(n)?.let { it.groupValues[1].toInt() to n } }
            .sortedBy { it.first }.map { it.second }
}

/** libc as the camera uses it. ioctl and open are variadic, so they are declared so (JNA passes the fixed-argument count). */
@Suppress("FunctionName")
internal interface V4l2LibC : Library {
    fun open(path: String, flags: Int, vararg mode: Any?): Int
    fun close(fd: Int): Int
    fun ioctl(fd: Int, request: NativeLong, vararg arg: Any?): Int
    fun poll(fds: Pointer, nfds: NativeLong, timeout: Int): Int
    fun mmap(addr: Pointer?, length: NativeLong, prot: Int, flags: Int, fd: Int, offset: NativeLong): Pointer?
    fun munmap(addr: Pointer, length: NativeLong): Int

    companion object {
        // Kernel UAPI values; x86_64 and asm-generic (aarch64) agree on all of them.
        const val O_RDWR = 2
        const val O_NONBLOCK = 0x800
        const val O_CLOEXEC = 0x80000
        const val PROT_READ = 1
        const val PROT_WRITE = 2
        const val MAP_SHARED = 1
        const val POLLIN: Short = 1
        const val POLLERR = 8
        const val POLLHUP = 16
        const val POLLNVAL = 32
        const val EPERM = 1
        const val ENOENT = 2
        const val EINTR = 4
        const val EAGAIN = 11
        const val EACCES = 13
        const val EBUSY = 16
        const val ENODEV = 19
    }
}

/** YUYV (YUY2: Y0 U Y1 V for each two pixels) to RGB, BT.601 limited range. Pure; tested in V4l2CameraTest. */
internal object Yuyv {
    /** [stride] is bytesperline. Null when [data] is too short for a whole frame. */
    fun toImage(data: ByteArray, width: Int, height: Int, stride: Int): BufferedImage? {
        if (width <= 0 || height <= 0 || stride < 2 * width) return null
        val pairs = (width + 1) / 2
        if (data.size.toLong() < stride.toLong() * (height - 1) + 4L * pairs) return null
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val px = (img.raster.dataBuffer as DataBufferInt).data
        for (y in 0 until height) {
            var i = y * stride
            var o = y * width
            for (p in 0 until pairs) {
                val y0 = data[i].toInt() and 0xff
                val u = data[i + 1].toInt() and 0xff
                val y1 = data[i + 2].toInt() and 0xff
                val v = data[i + 3].toInt() and 0xff
                px[o] = rgb(y0, u, v)
                if (2 * p + 1 < width) px[o + 1] = rgb(y1, u, v)
                i += 4
                o += 2
            }
        }
        return img
    }

    /** One pixel, as 0xRRGGBB. */
    fun rgb(y: Int, u: Int, v: Int): Int {
        val c = 298 * (y - 16)
        val d = u - 128
        val e = v - 128
        val r = clamp((c + 409 * e + 128) shr 8)
        val g = clamp((c - 100 * d - 208 * e + 128) shr 8)
        val b = clamp((c + 516 * d + 128) shr 8)
        return (r shl 16) or (g shl 8) or b
    }

    private fun clamp(x: Int) = if (x < 0) 0 else if (x > 255) 255 else x
}

/**
 * Motion-JPEG frames. UVC cameras send JPEGs without a DHT segment
 * (the standard tables of ITU T.81 K.3 are implied); ImageIO needs them in
 * the stream, so they are put in before the first SOS. Pure; tested in V4l2CameraTest.
 */
internal object Mjpeg {
    /** The DHT segment holding the four standard tables (420 bytes). */
    val standardDht: ByteArray by lazy {
        val tables = listOf(
            0x00 to JPEGHuffmanTable.StdDCLuminance, 0x10 to JPEGHuffmanTable.StdACLuminance,
            0x01 to JPEGHuffmanTable.StdDCChrominance, 0x11 to JPEGHuffmanTable.StdACChrominance,
        )
        val body = ByteArrayOutputStream()
        for ((classId, t) in tables) {
            body.write(classId)
            t.lengths.forEach { body.write(it.toInt()) }
            t.values.forEach { body.write(it.toInt()) }
        }
        val b = body.toByteArray()
        val len = b.size + 2
        byteArrayOf(0xff.toByte(), 0xc4.toByte(), (len shr 8).toByte(), len.toByte()) + b
    }

    /** [jpeg] with the standard Huffman tables added when it has none; unchanged otherwise (or when it does not parse). */
    fun withHuffmanTables(jpeg: ByteArray): ByteArray {
        val n = jpeg.size
        if (n < 4 || jpeg[0] != 0xff.toByte() || jpeg[1] != 0xd8.toByte()) return jpeg
        var i = 2
        while (i + 1 < n) {
            if (jpeg[i] != 0xff.toByte()) return jpeg
            val m = jpeg[i + 1].toInt() and 0xff
            when {
                m == 0xff -> i++ // fill byte
                m == 0x01 || m in 0xd0..0xd8 -> i += 2 // no length
                m == 0xc4 -> return jpeg // has its own tables
                m == 0xda -> return jpeg.copyOfRange(0, i) + standardDht + jpeg.copyOfRange(i, n)
                m == 0xd9 -> return jpeg
                else -> {
                    if (i + 3 >= n) return jpeg
                    val len = ((jpeg[i + 2].toInt() and 0xff) shl 8) or (jpeg[i + 3].toInt() and 0xff)
                    if (len < 2) return jpeg
                    i += 2 + len
                }
            }
        }
        return jpeg
    }

    fun decode(jpeg: ByteArray): BufferedImage? = try {
        ImageIO.read(ByteArrayInputStream(withHuffmanTables(jpeg)))
    } catch (e: Exception) {
        null // a damaged frame: skip it
    }
}

internal class V4l2Camera private constructor(
    private val c: V4l2LibC,
    private val fd: Int,
    private val device: String,
    private val card: String,
    private val format: Int,
    private val width: Int,
    private val height: Int,
    private val stride: Int,
    private val sizeImage: Int,
    private val maps: List<Pair<Pointer, Long>>,
    private val lease: Cameras.Lease,
) : Camera {
    private val lock = Any()
    @Volatile private var closed = false
    private var released = false // guarded by lock
    private val buf = Memory(V4l2.BUFFER_SIZE.toLong())
    private val pfd = Memory(8)

    override fun frame(): BufferedImage? {
        if (closed) { Thread.sleep(POLL_MS.toLong()); return null }
        val data: ByteArray = synchronized(lock) {
            if (released) return null
            pfd.clear()
            pfd.setInt(0, fd)
            pfd.setShort(4, V4l2LibC.POLLIN)
            val r = c.poll(pfd, NativeLong(1), POLL_MS)
            if (r < 0) {
                val e = Native.getLastError()
                if (e == V4l2LibC.EINTR) return null
                throw IOException("poll failed: errno $e")
            }
            if (r == 0) return null
            val revents = pfd.getShort(6).toInt()
            if (revents and V4l2LibC.POLLIN.toInt() == 0 && revents and (V4l2LibC.POLLERR or V4l2LibC.POLLHUP or V4l2LibC.POLLNVAL) != 0) {
                throw IOException("camera gone (poll 0x%x)".format(revents))
            }
            buf.clear()
            buf.setInt(V4l2.BUF_TYPE.toLong(), V4l2.BUF_TYPE_VIDEO_CAPTURE)
            buf.setInt(V4l2.BUF_MEMORY.toLong(), V4l2.MEMORY_MMAP)
            if (c.ioctl(fd, NativeLong(V4l2.DQBUF), buf) < 0) {
                val e = Native.getLastError()
                if (e == V4l2LibC.EAGAIN || e == V4l2LibC.EINTR) return null
                throw IOException("VIDIOC_DQBUF failed: errno $e")
            }
            val index = buf.getInt(V4l2.BUF_INDEX.toLong())
            val used = buf.getInt(V4l2.BUF_BYTESUSED.toLong()).toLong() and 0xffffffffL
            val flags = buf.getInt(V4l2.BUF_FLAGS.toLong())
            val copy = if (index in maps.indices && flags and V4l2.BUF_FLAG_ERROR == 0) {
                val (p, len) = maps[index]
                // A driver that leaves bytesused at 0 for raw frames means "the whole image".
                val n = if (used == 0L && format == V4l2.PIX_FMT_YUYV) sizeImage.toLong() else used
                if (n in 1..len) p.getByteArray(0, n.toInt()) else null
            } else null
            // Back to the driver, the same struct as it came out.
            if (c.ioctl(fd, NativeLong(V4l2.QBUF), buf) < 0) throw IOException("VIDIOC_QBUF failed: errno ${Native.getLastError()}")
            copy ?: return null
        }
        return if (format == V4l2.PIX_FMT_YUYV) Yuyv.toImage(data, width, height, stride) else Mjpeg.decode(data)
    }

    override fun close() {
        if (closed) return
        closed = true
        synchronized(lock) {
            if (released) return
            released = true
            try {
                val type = Memory(4).apply { setInt(0, V4l2.BUF_TYPE_VIDEO_CAPTURE) }
                c.ioctl(fd, NativeLong(V4l2.STREAMOFF), type)
                for ((p, len) in maps) c.munmap(p, NativeLong(len))
                c.close(fd)
            } catch (e: Throwable) {
            } finally {
                lease.release()
            }
        }
    }

    override fun toString() = "V4L2 $device \"$card\" ${width}x$height ${V4l2.fourccName(format)}"

    companion object {
        const val POLL_MS = 200
        const val WIDTH = 640
        const val HEIGHT = 480
        const val BUFFERS = 4

        private val libc: V4l2LibC? by lazy { try { Native.load("c", V4l2LibC::class.java) } catch (e: Throwable) { null } }

        /** The first usable camera, or null (Cameras.lastProblem says why). Never throws. */
        fun open(): Camera? {
            val c = libc ?: return Cameras.none("libc not loadable")
            val names = try { Files.list(Paths.get("/dev")).use { s -> s.map { it.fileName.toString() }.toList() } } catch (e: Exception) { emptyList() }
            val devices = V4l2.deviceOrder(names)
            if (devices.isEmpty()) return Cameras.none("no camera (/dev/video*)")
            val lease = Cameras.lease() ?: return Cameras.none("the previous camera did not close")
            var problem = "no camera that gives YUYV or MJPEG"
            for (name in devices) {
                val path = "/dev/$name"
                when (val r = try { openDevice(c, path, lease) } catch (e: Throwable) { Result.Skip("$path: ${e.javaClass.simpleName}") }) {
                    is Result.Ok -> { Cameras.opened(); return r.camera }
                    is Result.Skip -> if (r.important) problem = r.why
                }
            }
            lease.release()
            return Cameras.none(problem)
        }

        private sealed class Result {
            class Ok(val camera: V4l2Camera) : Result()
            /** [important]: worth reporting over "not a camera" (permission, busy). */
            class Skip(val why: String, val important: Boolean = false) : Result()
        }

        private fun openDevice(c: V4l2LibC, path: String, lease: Cameras.Lease): Result {
            val fd = c.open(path, V4l2LibC.O_RDWR or V4l2LibC.O_NONBLOCK or V4l2LibC.O_CLOEXEC)
            if (fd < 0) {
                return when (val e = Native.getLastError()) {
                    V4l2LibC.EACCES, V4l2LibC.EPERM -> Result.Skip("permission denied on $path (is the account in the video group?)", true)
                    V4l2LibC.EBUSY -> Result.Skip("$path is in use by another app", true)
                    else -> Result.Skip("$path: open errno $e")
                }
            }
            val maps = mutableListOf<Pair<Pointer, Long>>()
            var ok = false
            try {
                val cap = Memory(V4l2.CAPABILITY_SIZE.toLong()).apply { clear() }
                if (c.ioctl(fd, NativeLong(V4l2.QUERYCAP), cap) < 0) return Result.Skip("$path: not a V4L2 device")
                val caps = V4l2.nodeCaps(cap.getInt(V4l2.CAP_CAPABILITIES.toLong()), cap.getInt(V4l2.CAP_DEVICE_CAPS_FIELD.toLong()))
                if (!V4l2.usable(caps)) return Result.Skip("$path: not a streaming capture device")
                val card = String(cap.getByteArray(V4l2.CAP_CARD.toLong(), V4l2.CAP_CARD_LEN), Charsets.UTF_8).substringBefore('\u0000')

                val fmt = Memory(V4l2.FORMAT_SIZE.toLong())
                var chosen = 0
                for (want in listOf(V4l2.PIX_FMT_YUYV, V4l2.PIX_FMT_MJPEG)) {
                    fmt.clear()
                    fmt.setInt(V4l2.FMT_TYPE.toLong(), V4l2.BUF_TYPE_VIDEO_CAPTURE)
                    fmt.setInt(V4l2.PIX_WIDTH.toLong(), WIDTH)
                    fmt.setInt(V4l2.PIX_HEIGHT.toLong(), HEIGHT)
                    fmt.setInt(V4l2.PIX_PIXELFORMAT.toLong(), want)
                    fmt.setInt(V4l2.PIX_FIELD.toLong(), V4l2.FIELD_ANY)
                    if (c.ioctl(fd, NativeLong(V4l2.S_FMT), fmt) < 0) {
                        val e = Native.getLastError()
                        if (e == V4l2LibC.EBUSY) return Result.Skip("$path is in use by another app", true)
                        continue
                    }
                    val got = fmt.getInt(V4l2.PIX_PIXELFORMAT.toLong())
                    if (got == V4l2.PIX_FMT_YUYV || got == V4l2.PIX_FMT_MJPEG || got == V4l2.PIX_FMT_JPEG) { chosen = got; break }
                }
                if (chosen == 0) return Result.Skip("$path: no YUYV or MJPEG")
                val width = fmt.getInt(V4l2.PIX_WIDTH.toLong())
                val height = fmt.getInt(V4l2.PIX_HEIGHT.toLong())
                val stride = fmt.getInt(V4l2.PIX_BYTESPERLINE.toLong()).let { if (chosen == V4l2.PIX_FMT_YUYV && it < 2 * width) 2 * width else it }
                val sizeImage = fmt.getInt(V4l2.PIX_SIZEIMAGE.toLong())
                if (width !in 16..8192 || height !in 16..8192) return Result.Skip("$path: odd frame size ${width}x$height")

                val req = Memory(V4l2.REQUESTBUFFERS_SIZE.toLong()).apply {
                    clear()
                    setInt(V4l2.RB_COUNT.toLong(), BUFFERS)
                    setInt(V4l2.RB_TYPE.toLong(), V4l2.BUF_TYPE_VIDEO_CAPTURE)
                    setInt(V4l2.RB_MEMORY.toLong(), V4l2.MEMORY_MMAP)
                }
                if (c.ioctl(fd, NativeLong(V4l2.REQBUFS), req) < 0) {
                    val e = Native.getLastError()
                    return Result.Skip(if (e == V4l2LibC.EBUSY) "$path is in use by another app" else "$path: VIDIOC_REQBUFS errno $e", e == V4l2LibC.EBUSY)
                }
                val count = req.getInt(V4l2.RB_COUNT.toLong())
                if (count < 2) return Result.Skip("$path: only $count buffers")

                val b = Memory(V4l2.BUFFER_SIZE.toLong())
                for (i in 0 until count) {
                    b.clear()
                    b.setInt(V4l2.BUF_INDEX.toLong(), i)
                    b.setInt(V4l2.BUF_TYPE.toLong(), V4l2.BUF_TYPE_VIDEO_CAPTURE)
                    b.setInt(V4l2.BUF_MEMORY.toLong(), V4l2.MEMORY_MMAP)
                    if (c.ioctl(fd, NativeLong(V4l2.QUERYBUF), b) < 0) return Result.Skip("$path: VIDIOC_QUERYBUF errno ${Native.getLastError()}")
                    val offset = b.getInt(V4l2.BUF_OFFSET.toLong()).toLong() and 0xffffffffL
                    val length = b.getInt(V4l2.BUF_LENGTH.toLong()).toLong() and 0xffffffffL
                    val p = c.mmap(null, NativeLong(length), V4l2LibC.PROT_READ or V4l2LibC.PROT_WRITE, V4l2LibC.MAP_SHARED, fd, NativeLong(offset))
                    if (p == null || Pointer.nativeValue(p) == -1L) return Result.Skip("$path: mmap errno ${Native.getLastError()}")
                    maps += p to length
                    if (c.ioctl(fd, NativeLong(V4l2.QBUF), b) < 0) return Result.Skip("$path: VIDIOC_QBUF errno ${Native.getLastError()}")
                }
                val type = Memory(4).apply { setInt(0, V4l2.BUF_TYPE_VIDEO_CAPTURE) }
                if (c.ioctl(fd, NativeLong(V4l2.STREAMON), type) < 0) {
                    val e = Native.getLastError()
                    return Result.Skip(if (e == V4l2LibC.EBUSY) "$path is in use by another app" else "$path: VIDIOC_STREAMON errno $e", e == V4l2LibC.EBUSY)
                }
                ok = true
                return Result.Ok(V4l2Camera(c, fd, path, card, chosen, width, height, stride, sizeImage, maps.toList(), lease))
            } finally {
                if (!ok) {
                    for ((p, len) in maps) try { c.munmap(p, NativeLong(len)) } catch (e: Throwable) {}
                    c.close(fd)
                }
            }
        }
    }
}
