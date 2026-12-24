// Over the camera: pick a picture and read the QR code in it (a screenshot
// of a setup code, say), as on the iPhone. The system photo picker needs no
// storage permission; only the chosen picture reaches Vulti.
package com.vulti.app.ui

import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.vulti.engine.tr

/** Choose image: [onCode] gets the QR text in the picked picture. */
@Composable
fun GalleryButton(modifier: Modifier = Modifier, onCode: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val code = withContext(Dispatchers.Default) { readQr(context, uri) }
            if (code != null) onCode(code) else Toast.makeText(context, tr("No code in that image"), Toast.LENGTH_SHORT).show()
        }
    }
    GalleryIcon(modifier) { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
}

/** The gallery square over the camera, beside Cancel: Choose image. */
@Composable
fun GalleryIcon(modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier.size(56.dp).background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center) {
        IconButton(onClick = onClick) {
            Icon(Icons.Gallery, contentDescription = tr("Choose image"), tint = Color.White, modifier = Modifier.size(28.dp))
        }
    }
}

/** The first QR code in the picture at [uri], or null. */
fun readQr(context: Context, uri: Uri): String? = try {
    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(info.size.width, info.size.height)
        if (longest > 2000) {
            val k = 2000f / longest
            d.setTargetSize((info.size.width * k).toInt(), (info.size.height * k).toInt())
        }
    }
    val w = bitmap.width
    val h = bitmap.height
    val pixels = IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
    val source = RGBLuminanceSource(w, h, pixels)
    val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true))
    }
    try {
        reader.decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (e: Exception) {
        reader.decode(BinaryBitmap(GlobalHistogramBinarizer(source))).text
    }
} catch (e: Exception) {
    null
}
