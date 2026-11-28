package com.vulti.desktop.platform.windows

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MfCameraTest {
    /** Method order of each interface as in mfobjects.h / mfidl.h / mfreadwrite.h (the vtable is this order). */
    private val unknown = listOf("QueryInterface", "AddRef", "Release")
    private val attributes = unknown + listOf("GetItem", "GetItemType", "CompareItem", "Compare", "GetUINT32", "GetUINT64", "GetDouble",
        "GetGUID", "GetStringLength", "GetString", "GetAllocatedString", "GetBlobSize", "GetBlob", "GetAllocatedBlob", "GetUnknown",
        "SetItem", "DeleteItem", "DeleteAllItems", "SetUINT32", "SetUINT64", "SetDouble", "SetGUID", "SetString", "SetBlob",
        "SetUnknown", "LockStore", "UnlockStore", "GetCount", "GetItemByIndex", "CopyAllItems")
    private val activate = attributes + listOf("ActivateObject", "ShutdownObject", "DetachObject")
    private val mediaSource = unknown + listOf("GetEvent", "BeginGetEvent", "EndGetEvent", "QueueEvent",
        "GetCharacteristics", "CreatePresentationDescriptor", "Start", "Stop", "Pause", "Shutdown")
    private val sourceReader = unknown + listOf("GetStreamSelection", "SetStreamSelection", "GetNativeMediaType", "GetCurrentMediaType",
        "SetCurrentMediaType", "SetCurrentPosition", "ReadSample", "Flush", "GetServiceForStream", "GetPresentationAttribute")
    private val sample = attributes + listOf("GetSampleFlags", "SetSampleFlags", "GetSampleTime", "SetSampleTime", "GetSampleDuration",
        "SetSampleDuration", "GetBufferCount", "GetBufferByIndex", "ConvertToContiguousBuffer", "AddBuffer", "RemoveBufferByIndex",
        "RemoveAllBuffers", "GetTotalLength", "CopyToBuffer")
    private val mediaBuffer = unknown + listOf("Lock", "Unlock", "GetCurrentLength", "SetCurrentLength", "GetMaxLength")
    private val buffer2d = unknown + listOf("Lock2D", "Unlock2D", "GetScanline0AndPitch", "IsContiguousFormat", "GetContiguousLength",
        "ContiguousCopyTo", "ContiguousCopyFrom")

    /**
     * Each index is offsetof(<I>Vtbl, <method>) / sizeof(void*) from the
     * mingw-w64 headers compiled for x86_64-windows (the numbers in the
     * comments), and agrees with the method lists above.
     */
    @Test fun vtableIndices() {
        val want = listOf(
            Mf.ATTR_GET_UINT32 to (attributes.indexOf("GetUINT32") to 7),
            Mf.ATTR_GET_UINT64 to (attributes.indexOf("GetUINT64") to 8),
            Mf.ATTR_GET_ALLOCATED_STRING to (attributes.indexOf("GetAllocatedString") to 13),
            Mf.ATTR_SET_UINT32 to (attributes.indexOf("SetUINT32") to 21),
            Mf.ATTR_SET_GUID to (attributes.indexOf("SetGUID") to 24),
            Mf.ACTIVATE_ACTIVATE_OBJECT to (activate.indexOf("ActivateObject") to 33),
            Mf.SOURCE_SHUTDOWN to (mediaSource.indexOf("Shutdown") to 12),
            Mf.READER_SET_STREAM_SELECTION to (sourceReader.indexOf("SetStreamSelection") to 4),
            Mf.READER_GET_NATIVE_MEDIA_TYPE to (sourceReader.indexOf("GetNativeMediaType") to 5),
            Mf.READER_GET_CURRENT_MEDIA_TYPE to (sourceReader.indexOf("GetCurrentMediaType") to 6),
            Mf.READER_SET_CURRENT_MEDIA_TYPE to (sourceReader.indexOf("SetCurrentMediaType") to 7),
            Mf.READER_READ_SAMPLE to (sourceReader.indexOf("ReadSample") to 9),
            Mf.SAMPLE_CONVERT_TO_CONTIGUOUS_BUFFER to (sample.indexOf("ConvertToContiguousBuffer") to 41),
            Mf.BUFFER_LOCK to (mediaBuffer.indexOf("Lock") to 3),
            Mf.BUFFER_UNLOCK to (mediaBuffer.indexOf("Unlock") to 4),
            Mf.BUFFER2D_LOCK2D to (buffer2d.indexOf("Lock2D") to 3),
            Mf.BUFFER2D_UNLOCK2D to (buffer2d.indexOf("Unlock2D") to 4),
        )
        for ((got, pair) in want) {
            val (fromList, fromHeader) = pair
            assertEquals(fromHeader, fromList)
            assertEquals(fromHeader, got)
        }
        // Whole vtable sizes from the headers.
        assertEquals(33, attributes.size)
        assertEquals(36, activate.size)
        assertEquals(47, sample.size)
        assertEquals(13, mediaSource.size)
        assertEquals(13, sourceReader.size)
        assertEquals(8, mediaBuffer.size)
        assertEquals(10, buffer2d.size)
    }

    @Test fun constantsAndGuids() {
        assertEquals(131184, Mf.MF_VERSION)
        assertEquals(-4, Mf.FIRST_VIDEO_STREAM)
        assertEquals(-2, Mf.ALL_STREAMS)
        assertEquals(listOf(1, 2, 0x20, 0x100), listOf(Mf.READERF_ERROR, Mf.READERF_ENDOFSTREAM, Mf.READERF_CURRENTMEDIATYPECHANGED, Mf.READERF_STREAMTICK))
        assertEquals(listOf(3222091449L, 3222093445L, 3222091524L, 3222093474L, 3222091444L, 2147942405L),
            listOf(Mf.MF_E_NO_MORE_TYPES, Mf.MF_E_SHUTDOWN, Mf.MF_E_HW_MFT_FAILED_START_STREAMING,
                Mf.MF_E_VIDEO_RECORDING_DEVICE_INVALIDATED, Mf.MF_E_INVALIDMEDIATYPE, Mf.E_ACCESSDENIED).map { it.toLong() and 0xffffffffL })
        // Media subtypes are FOURCC / D3DFORMAT GUIDs: Data1 the code, then the fixed base.
        fun base(data1: Long) = UUID((data1 shl 32) or 0x00000010L, 0x800000aa00389b71uL.toLong())
        assertEquals(base(0x73646976), Mf.MEDIATYPE_VIDEO) // 'vids'
        assertEquals(base(Mf.D3DFMT_X8R8G8B8.toLong()), Mf.VIDEOFORMAT_RGB32)
        val layout = WinRtGuid.memoryLayout(Mf.VIDEOFORMAT_RGB32)
        assertEquals(listOf(22, 0, 0, 0, 0, 0, 0x10, 0), layout.take(8).map { it.toInt() and 0xff })
    }

    @Test fun framePackings() {
        val v = (1280L shl 32) or 720L
        assertEquals(1280, MfModes.hi(v))
        assertEquals(720, MfModes.lo(v))
        val rate = (30000L shl 32) or 1001L
        assertEquals(30000L, MfModes.unsigned(MfModes.hi(rate)))
        assertEquals(1001L, MfModes.unsigned(MfModes.lo(rate)))
    }

    @Test fun modeChoice() {
        val modes = listOf(
            MfMode(0, 1920, 1080, 30.0),
            MfMode(1, 1280, 720, 30.0),
            MfMode(2, 640, 480, 5.0),
            MfMode(3, 640, 480, 30.0),
            MfMode(4, 320, 240, 30.0),
            MfMode(5, 0, 0, 30.0),
            MfMode(6, 640, 480, 30.0),
        )
        assertEquals(listOf(3, 6, 1, 0, 4, 2), MfModes.rank(modes, 640, 480).map { it.index })
        // Only small modes: the largest of them.
        assertEquals(listOf(1, 0), MfModes.rank(listOf(MfMode(0, 160, 120, 30.0), MfMode(1, 352, 288, 30.0)), 640, 480).map { it.index })
    }

    private fun pixelBytes(rgb: List<Int>): ByteArray = ByteArray(rgb.size * 4).also { b ->
        rgb.forEachIndexed { i, c -> b[4 * i] = c.toByte(); b[4 * i + 1] = (c shr 8).toByte(); b[4 * i + 2] = (c shr 16).toByte(); b[4 * i + 3] = 0x7f }
    }

    @Test fun rgb32TopDownWithPadding() {
        // 2x2, pitch 12 (4 bytes of padding per row).
        val row0 = pixelBytes(listOf(0xff0000, 0x00ff00))
        val row1 = pixelBytes(listOf(0x0000ff, 0x123456))
        val data = row0 + ByteArray(4) + row1 + ByteArray(4)
        val img = Rgb32.toImage(data, 0, 12, 2, 2)!!
        assertEquals(listOf(0xff0000, 0x00ff00, 0x0000ff, 0x123456), listOf(img.getRGB(0, 0), img.getRGB(1, 0), img.getRGB(0, 1), img.getRGB(1, 1)).map { it and 0xffffff })
        assertEquals(0L to 20, Rgb32.span(12, 2, 2))
    }

    @Test fun rgb32BottomUp() {
        // In memory: the bottom row first. Negative pitch: the top row is the last one.
        val bottom = pixelBytes(listOf(0x0000ff, 0x123456))
        val top = pixelBytes(listOf(0xff0000, 0x00ff00))
        val data = bottom + top
        // Lock2D: scanline 0 points at `top` (offset 8), pitch -8.
        val (start, len) = Rgb32.span(-8, 2, 2)!!
        assertEquals(-8L to 16, start to len)
        val img = Rgb32.toImage(data, (-start).toInt(), -8, 2, 2)!!
        assertEquals(0xff0000, img.getRGB(0, 0) and 0xffffff)
        assertEquals(0x123456, img.getRGB(1, 1) and 0xffffff)
        // Lock with a negative default stride: the same.
        val (t, p) = Rgb32.contiguous(-8, 2)
        assertEquals(8 to -8, t to p)
        val img2 = Rgb32.toImage(data, t, p, 2, 2)!!
        assertEquals(0xff0000, img2.getRGB(0, 0) and 0xffffff)
        assertEquals(0 to 8, Rgb32.contiguous(8, 2))
    }

    @Test fun rgb32Refuses() {
        val data = ByteArray(16)
        assertNull(Rgb32.toImage(data, 0, 4, 2, 2), "pitch below a row")
        assertNull(Rgb32.toImage(data, 0, 12, 2, 2), "buffer too short")
        assertNull(Rgb32.toImage(data, 0, -8, 2, 2), "bottom-up rows before the buffer")
        assertNull(Rgb32.span(4, 2, 2))
        assertNull(Rgb32.span(8, 0, 2))
    }

    @Test fun reasons() {
        assertEquals("the camera is in use by another app", Mf.reason(Mf.MF_E_HW_MFT_FAILED_START_STREAMING))
        assertEquals("Media Foundation error 0x80004005", Mf.reason(0x80004005.toInt()))
    }
}
