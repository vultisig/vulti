// A copied password or code on Linux: the text, and beside it the mark KDE's
// Klipper and other clipboard managers look for ("x-kde-passwordManagerHint"
// = "secret"), so they neither keep it in their history nor show it. A
// manager that does not know the mark still keeps it: Linux has no way to
// forbid that.
// Not run on Linux yet (desktop/PLATFORM-TESTING.md); the tests check what is offered.
package com.vulti.desktop.platform.linux

import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.SystemFlavorMap
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.ByteArrayInputStream

internal class SecretText(private val text: String) : Transferable {
    override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.stringFlavor, hint)
    override fun isDataFlavorSupported(f: DataFlavor) = f == DataFlavor.stringFlavor || f == hint
    override fun getTransferData(f: DataFlavor): Any = when (f) {
        DataFlavor.stringFlavor -> text
        hint -> ByteArrayInputStream("secret".toByteArray(Charsets.US_ASCII))
        else -> throw UnsupportedFlavorException(f)
    }
    override fun toString() = "SecretText"

    companion object {
        const val HINT = "x-kde-passwordManagerHint"
        /** AWT names clipboard types by flavor; the map gives this one the name the managers look for. */
        val hint: DataFlavor by lazy {
            DataFlavor("application/x-vulti-secret;class=java.io.InputStream").also {
                (SystemFlavorMap.getDefaultFlavorMap() as? SystemFlavorMap)?.setNativesForFlavor(it, arrayOf(HINT))
            }
        }
    }
}
