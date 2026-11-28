package com.vulti.desktop.platform.linux

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class V4l2CameraTest {
    /**
     * The values clang gives for linux/videodev2.h, poll.h, fcntl.h and
     * sys/mman.h, identical for --target=x86_64-linux and aarch64-linux
     * (printed from sizeof / offsetof / the VIDIOC_* macros).
     */
    @Test fun requestNumbersMatchTheHeaders() {
        assertEquals(0x80685600L, V4l2.QUERYCAP)
        assertEquals(0xc0d05605L, V4l2.S_FMT)
        assertEquals(0xc0145608L, V4l2.REQBUFS)
        assertEquals(0xc0585609L, V4l2.QUERYBUF)
        assertEquals(0xc058560fL, V4l2.QBUF)
        assertEquals(0xc0585611L, V4l2.DQBUF)
        assertEquals(0x40045612L, V4l2.STREAMON)
        assertEquals(0x40045613L, V4l2.STREAMOFF)
    }

    @Test fun structLayoutsMatchTheHeaders() {
        assertEquals(104, V4l2.CAPABILITY_SIZE)
        assertEquals(84, V4l2.CAP_CAPABILITIES)
        assertEquals(88, V4l2.CAP_DEVICE_CAPS_FIELD)
        assertEquals(208, V4l2.FORMAT_SIZE)
        assertEquals(listOf(8, 12, 16, 20, 24, 28),
            listOf(V4l2.PIX_WIDTH, V4l2.PIX_HEIGHT, V4l2.PIX_PIXELFORMAT, V4l2.PIX_FIELD, V4l2.PIX_BYTESPERLINE, V4l2.PIX_SIZEIMAGE))
        assertEquals(20, V4l2.REQUESTBUFFERS_SIZE)
        assertEquals(listOf(0, 4, 8), listOf(V4l2.RB_COUNT, V4l2.RB_TYPE, V4l2.RB_MEMORY))
        // struct v4l2_buffer: the 16-byte timeval at 24 pushes memory to 60 and m to 64.
        assertEquals(88, V4l2.BUFFER_SIZE)
        assertEquals(listOf(0, 4, 8, 12, 24, 60, 64, 72),
            listOf(V4l2.BUF_INDEX, V4l2.BUF_TYPE, V4l2.BUF_BYTESUSED, V4l2.BUF_FLAGS, V4l2.BUF_TIMESTAMP, V4l2.BUF_MEMORY, V4l2.BUF_OFFSET, V4l2.BUF_LENGTH))
    }

    @Test fun constantsMatchTheHeaders() {
        assertEquals(0x56595559, V4l2.PIX_FMT_YUYV)
        assertEquals(0x47504a4d, V4l2.PIX_FMT_MJPEG)
        assertEquals(0x4745504a, V4l2.PIX_FMT_JPEG)
        assertEquals("YUYV", V4l2.fourccName(V4l2.PIX_FMT_YUYV))
        assertEquals(1, V4l2.CAP_VIDEO_CAPTURE)
        assertEquals(0x04000000, V4l2.CAP_STREAMING)
        assertEquals(0x80000000.toInt(), V4l2.CAP_DEVICE_CAPS)
        assertEquals(0x40, V4l2.BUF_FLAG_ERROR)
        assertEquals(listOf(2, 0x800, 0x80000), listOf(V4l2LibC.O_RDWR, V4l2LibC.O_NONBLOCK, V4l2LibC.O_CLOEXEC))
        assertEquals(listOf(1, 2, 1), listOf(V4l2LibC.PROT_READ, V4l2LibC.PROT_WRITE, V4l2LibC.MAP_SHARED))
        assertEquals(listOf(1, 8, 16, 32), listOf(V4l2LibC.POLLIN.toInt(), V4l2LibC.POLLERR, V4l2LibC.POLLHUP, V4l2LibC.POLLNVAL))
        assertEquals(listOf(1, 2, 4, 11, 13, 16, 19),
            listOf(V4l2LibC.EPERM, V4l2LibC.ENOENT, V4l2LibC.EINTR, V4l2LibC.EAGAIN, V4l2LibC.EACCES, V4l2LibC.EBUSY, V4l2LibC.ENODEV))
    }

    @Test fun capabilitiesAndDeviceOrder() {
        val capture = V4l2.CAP_VIDEO_CAPTURE or V4l2.CAP_STREAMING
        // uvcvideo: the card can capture, this node is the metadata one.
        val meta = 0x00800000 or V4l2.CAP_STREAMING
        assertFalse(V4l2.usable(V4l2.nodeCaps(capture or meta or V4l2.CAP_DEVICE_CAPS, meta)))
        assertTrue(V4l2.usable(V4l2.nodeCaps(capture or meta or V4l2.CAP_DEVICE_CAPS, capture)))
        assertTrue(V4l2.usable(V4l2.nodeCaps(capture, 0)))
        assertFalse(V4l2.usable(V4l2.CAP_VIDEO_CAPTURE)) // read() only
        assertEquals(listOf("video0", "video2", "video10"), V4l2.deviceOrder(listOf("video10", "tty0", "video2", "videox", "video0", "video-foo")))
    }

    @Test fun yuyvPixels() {
        assertEquals(0xffffff, Yuyv.rgb(235, 128, 128))
        assertEquals(0x000000, Yuyv.rgb(16, 128, 128))
        assertEquals(0xff0000, Yuyv.rgb(81, 90, 240)) // BT.601 red
        val green = Yuyv.rgb(145, 54, 34) // BT.601 green: (0, 255, 1) in integer arithmetic
        assertEquals(0x00ff01, green)
        val blue = Yuyv.rgb(41, 240, 110)
        assertTrue((blue and 0xff) > 250 && (blue shr 16) < 5, "%06x".format(blue))
    }

    @Test fun yuyvFrameWithPaddedRows() {
        // 4x2, rows padded to 12 bytes: row 0 white then black, row 1 red twice.
        val stride = 12
        val data = ByteArray(stride * 2)
        fun put(o: Int, vararg b: Int) = b.forEachIndexed { i, v -> data[o + i] = v.toByte() }
        put(0, 235, 128, 235, 128, 16, 128, 16, 128)
        put(stride, 81, 90, 81, 240, 81, 90, 81, 240)
        val img = Yuyv.toImage(data, 4, 2, stride)!!
        assertEquals(BufferedImage.TYPE_INT_RGB, img.type)
        assertEquals(listOf(0xffffff, 0xffffff, 0, 0), (0 until 4).map { img.getRGB(it, 0) and 0xffffff })
        assertEquals(List(4) { 0xff0000 }, (0 until 4).map { img.getRGB(it, 1) and 0xffffff })
        assertNull(Yuyv.toImage(data.copyOf(stride + 7), 4, 2, stride), "short frame")
        assertNull(Yuyv.toImage(data, 4, 2, 6), "stride below a row")
    }

    @Test fun yuyvOddWidth() {
        val data = ByteArray(8) { if (it % 2 == 0) 235.toByte() else 128.toByte() }
        val img = Yuyv.toImage(data, 3, 1, 8)!!
        assertEquals(3, img.width)
        assertEquals(0xffffff, img.getRGB(2, 0) and 0xffffff)
    }

    private fun jpeg(): ByteArray {
        val img = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        img.createGraphics().apply { color = Color(200, 40, 40); fillRect(0, 0, 32, 48); color = Color(20, 60, 220); fillRect(32, 0, 32, 48); dispose() }
        return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
    }

    /** The stream without its DHT segments, as a UVC camera sends it. */
    private fun stripDht(j: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(j, 0, 2)
        var i = 2
        while (true) {
            val m = j[i + 1].toInt() and 0xff
            if (m == 0xda) { out.write(j, i, j.size - i); return out.toByteArray() }
            val len = ((j[i + 2].toInt() and 0xff) shl 8) or (j[i + 3].toInt() and 0xff)
            if (m != 0xc4) out.write(j, i, 2 + len)
            i += 2 + len
        }
    }

    @Test fun standardHuffmanTables() {
        val dht = Mjpeg.standardDht
        assertEquals(420, dht.size)
        assertContentEquals(byteArrayOf(0xff.toByte(), 0xc4.toByte(), 0x01, 0xa2.toByte()), dht.copyOfRange(0, 4))
    }

    @Test fun mjpegWithoutTablesDecodes() {
        val full = jpeg()
        val bare = stripDht(full)
        assertTrue(bare.size < full.size, "the encoder wrote DHT segments")
        val fixed = Mjpeg.withHuffmanTables(bare)
        assertEquals(bare.size + 420, fixed.size)
        val a = ImageIO.read(full.inputStream())
        val b = assertNotNull(Mjpeg.decode(bare))
        for (y in 0 until 48 step 7) for (x in 0 until 64 step 5) assertEquals(a.getRGB(x, y), b.getRGB(x, y), "pixel $x,$y")
        assertSame(full, Mjpeg.withHuffmanTables(full), "a stream with tables is left alone")
        val junk = byteArrayOf(1, 2, 3, 4, 5)
        assertSame(junk, Mjpeg.withHuffmanTables(junk))
        assertNull(Mjpeg.decode(junk))
    }
}
