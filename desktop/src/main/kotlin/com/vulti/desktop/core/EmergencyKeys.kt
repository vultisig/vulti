// The emergency key of a two-device vault on this computer (docs/SPEC.md
// 6.21; APP-PROTOCOL.md "Setup with two devices"): the "key not checked"
// flag, reading a saved key back from an image file, the picture a key is
// hidden in (SPEC.md 6.18, "The hidden picture key"), and the PNG the key
// picture is saved as. The desktop shows a key after a two-device setup
// (from the key's share that setup left in memory), after Export emergency
// key, which it hosts or joins, and reads one back to open the vault with it.
package com.vulti.desktop.core

import com.vulti.engine.Emergency
import com.vulti.engine.NoKeyInPictureException
import com.vulti.engine.NotThisVaultKeyException
import com.vulti.engine.Slot
import com.vulti.engine.VaultState
import uniffi.vulti_ffi.EmergencyKey
import uniffi.vulti_ffi.KeyShare
import uniffi.vulti_ffi.VultiException
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import javax.imageio.ImageIO

/**
 * "Key not checked" (SPEC.md 6.21): kept in the vault's own state
 * (`VaultState.keyUnchecked`, in its slot) as the share's epoch when it was
 * set, so it says nothing outside the vault and goes with it. It holds while
 * the share is still at that epoch: an export or Add device moves the epoch
 * on (and their reshare drops it). The decoy slot never has it, and the
 * banner is never shown for the decoy vault.
 */
object KeyFlag {
    /** The flag holds for [state]. */
    fun pending(state: VaultState?): Boolean = state?.keyNotChecked() == true

    /**
     * The check (APP-PROTOCOL.md "Setup with two devices"): [key] must open
     * the vault with this computer's share in [slot]. Passes, clearing the
     * flag; [NotThisVaultKeyException] otherwise.
     */
    fun check(slot: Slot, key: EmergencyKey) {
        val state = slot.state ?: throw NotThisVaultKeyException()
        val own = KeyShare.fromBytes(state.share)
        try {
            key.shareFor(own).destroy()
        } catch (e: VultiException) {
            throw NotThisVaultKeyException()
        } finally {
            own.destroy()
        }
        if (state.keyUnchecked != null) slot.save(state.with(keyUnchecked = null))
    }

    /** "Saved on my other device": the flag goes, as a passed check clears it. */
    fun clear(slot: Slot) {
        val state = slot.state ?: return
        if (state.keyUnchecked != null) slot.save(state.with(keyUnchecked = null))
    }
}

/** What reading a saved key back said (APP-PROTOCOL.md "Setup with two devices", the check). */
sealed class KeyRead {
    /** A picture with the key in it: no passphrase. */
    class Picture(val key: EmergencyKey) : KeyRead()
    /** An image of the key's QR: its passphrase is asked for next. */
    class Qr(val text: String) : KeyRead()
}

object EmergencyImages {
    /** The longest side an image is read at (APP-PROTOCOL.md "The picture", Reading). */
    const val MAX_SIDE = 4096

    /**
     * Any image file the system can decode, upright, drawn over white, at
     * most [MAX_SIDE] on its long side: the key picture first, else a QR
     * code holding an emergency key. [NoKeyInPictureException] otherwise
     * (also for a file that is not an image). Nothing of the file is kept.
     */
    fun read(file: Path): KeyRead {
        val img = try { Files.newInputStream(file).use { ImageIO.read(it) } } catch (e: Exception) { null }
            ?: throw NoKeyInPictureException()
        return read(img)
    }

    fun read(img: BufferedImage): KeyRead {
        val flat = flatten(img)
        val rgba = rgba(flat)
        try { return KeyRead.Picture(Emergency.openPicture(rgba, flat.width, flat.height)) } catch (_: NoKeyInPictureException) {}
        val text = QrCodes.decode(flat)?.trim()
        if (text != null && Emergency.isKey(text)) return KeyRead.Qr(text)
        throw NoKeyInPictureException()
    }

    /** Over white (no alpha left), scaled down to [MAX_SIDE] if larger. */
    private fun flatten(img: BufferedImage): BufferedImage {
        val long = maxOf(img.width, img.height)
        val scale = if (long > MAX_SIDE) MAX_SIDE.toDouble() / long else 1.0
        val w = maxOf(1, (img.width * scale).toInt())
        val h = maxOf(1, (img.height * scale).toInt())
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, w, h)
            if (scale != 1.0) g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(img, 0, 0, w, h, null)
        } finally {
            g.dispose()
        }
        return out
    }

    private fun rgba(img: BufferedImage): ByteArray {
        val px = img.getRGB(0, 0, img.width, img.height, null, 0, img.width)
        val out = ByteArray(px.size * 4)
        for (i in px.indices) {
            val p = px[i]
            out[i * 4] = (p shr 16).toByte()
            out[i * 4 + 1] = (p shr 8).toByte()
            out[i * 4 + 2] = p.toByte()
            out[i * 4 + 3] = 0xff.toByte()
        }
        return out
    }

    /** Opaque RGBA, [width] x [height] (a `MarkedPicture`, a gallery picture), as an image. */
    fun image(rgba: ByteArray, width: Int, height: Int = width): BufferedImage {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val px = IntArray(width * height) { i ->
            ((rgba[i * 4].toInt() and 0xff) shl 16) or ((rgba[i * 4 + 1].toInt() and 0xff) shl 8) or (rgba[i * 4 + 2].toInt() and 0xff)
        }
        img.setRGB(0, 0, width, height, px, 0, width)
        return img
    }

    /** A picture to hide a key in, as RGBA: upright, over white, at most [MAX_SIDE] on its long side. */
    class Pixels(val rgba: ByteArray, val width: Int, val height: Int)

    /** An image file the user chose for the picture key; null if it is not an image. */
    fun pixels(file: Path): Pixels? {
        val img = try { Files.newInputStream(file).use { ImageIO.read(it) } } catch (e: Exception) { null } ?: return null
        val flat = flatten(img)
        return Pixels(rgba(flat), flat.width, flat.height)
    }

    /** An image file's bytes (a key picture another device sent), read as [pixels] reads a file; null if it is not an image. */
    fun pixels(file: ByteArray): Pixels? {
        val img = try { ImageIO.read(ByteArrayInputStream(file)) } catch (e: Exception) { null } ?: return null
        val flat = flatten(img)
        return Pixels(rgba(flat), flat.width, flat.height)
    }

    /** Chunks a saved key may carry: the image and its colour, nothing else (no text, time or software tag). */
    private val KEEP = setOf("IHDR", "PLTE", "IDAT", "IEND", "sRGB", "iCCP", "gAMA", "cHRM")

    /**
     * What a picture made here is sent to the other devices as
     * (APP-PROTOCOL.md "The picture on every device"): a JPEG at quality 90,
     * a fifth of the PNG or less, which holds the key as well.
     */
    fun jpeg(img: BufferedImage): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val params = writer.defaultWriteParam.apply {
            compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
            compressionQuality = 0.9f
        }
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use { ios ->
            writer.output = ios
            writer.write(null, javax.imageio.IIOImage(img, null, null), params)
        }
        writer.dispose()
        return out.toByteArray()
    }

    /** [bytes] begin as a PNG file does. */
    fun isPng(bytes: ByteArray): Boolean =
        bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4e.toByte() && bytes[3] == 0x47.toByte()

    /** [img] as a PNG holding only [KEEP] chunks. */
    fun png(img: BufferedImage): ByteArray {
        val raw = ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
        return strip(raw)
    }

    /** Drops every chunk not in [KEEP]; each kept one is copied as it was (its CRC checked). */
    fun strip(png: ByteArray): ByteArray {
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        require(png.size > 8 && png.copyOf(8).contentEquals(sig)) { "not a PNG" }
        val input = DataInputStream(ByteArrayInputStream(png, 8, png.size - 8))
        val out = ByteArrayOutputStream()
        out.write(sig)
        val data = DataOutputStream(out)
        while (input.available() > 0) {
            val len = input.readInt()
            val type = ByteArray(4).also { input.readFully(it) }
            val body = ByteArray(len).also { input.readFully(it) }
            val crc = input.readInt()
            val name = String(type, Charsets.US_ASCII)
            val check = CRC32().apply { update(type); update(body) }.value.toInt()
            require(check == crc) { "bad PNG chunk" }
            if (name in KEEP) { data.writeInt(len); data.write(type); data.write(body); data.writeInt(crc) }
            if (name == "IEND") break
        }
        return out.toByteArray()
    }

    /** The chunk types of [png], in order (tests). */
    internal fun chunks(png: ByteArray): List<String> {
        val input = DataInputStream(ByteArrayInputStream(png, 8, png.size - 8))
        val names = mutableListOf<String>()
        while (input.available() > 0) {
            val len = input.readInt()
            val type = ByteArray(4).also { input.readFully(it) }
            input.skipNBytes(len.toLong() + 4)
            names += String(type, Charsets.US_ASCII)
        }
        return names
    }
}
