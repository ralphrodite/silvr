package app.silvr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.silvr.capture.Developer
import app.silvr.film.Border
import app.silvr.film.BorderAssets
import app.silvr.film.BorderTexture
import app.silvr.settings.Aspect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// The editor's photo canvas: the framed, cropped and straightened photo, and tilt estimation.

internal fun estimateTilt(bitmap: android.graphics.Bitmap): Float {
    val w = bitmap.width
    val h = bitmap.height
    if (w < 8 || h < 8) return 0f
    val pixels = IntArray(w * h)
    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
    return app.silvr.film.estimateHorizonTilt(pixels, w, h)
}

@Composable
internal fun FramedPhoto(
    image: ImageBitmap,
    aspect: Aspect,
    border: Border,
    filmId: String = "kodak_portra_400",
    straighten: Float = 0f,
    zoomCrop: Float = 1f,
    onTapPhoto: ((Float, Float) -> Unit)? = null,
) {
    val context = LocalContext.current
    val portrait = image.height >= image.width
    val ratio = if (portrait) min(aspect.portrait, 1f / aspect.portrait) else max(aspect.portrait, 1f / aspect.portrait)
    val layout35 = remember(border, aspect, portrait) {
        if (border == Border.Film35) BorderAssets.film35Layout(aspect, portrait) else null
    }
    val borderTexture by produceState<BorderTexture?>(null, border, aspect, filmId, portrait) {
        value = if (border == Border.Film || border == Border.Film35) {
            withContext(Dispatchers.IO) { BorderAssets.load(context, border, aspect, filmId, portrait) }
        } else {
            null
        }
    }
    val zoom = zoomCrop * if (straighten == 0f) 1f else {
        val current = image.width.toFloat() / image.height
        val (w, h) = if (ratio < current) ratio / current to 1f else 1f to current / ratio
        1f / Developer.straightenScale(image.width, image.height, w, h, straighten)
    }

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val available = maxWidth.value / maxHeight.value
        val longSide = if (ratio < available) maxHeight.value else maxWidth.value

        if (border == Border.Film35 && layout35 != null) {
            BoxWithConstraints(
                Modifier
                    .aspectRatio(layout35.canvasRatio, matchHeightConstraintsFirst = layout35.canvasRatio < available)
                    .background(Color.Black),
            ) {
                val gate = layout35.gate
                Box(
                    Modifier
                        .offset {
                            IntOffset(
                                (constraints.maxWidth * gate.x).roundToInt(),
                                (constraints.maxHeight * gate.y).roundToInt(),
                            )
                        }
                        .size(width = maxWidth * gate.width, height = maxHeight * gate.height)
                        .clipToBounds()
                        .then(
                            if (onTapPhoto != null) {
                                Modifier.pointerInput(onTapPhoto) {
                                    detectTapGestures { pos ->
                                        if (size.width > 0 && size.height > 0) {
                                            onTapPhoto(pos.x / size.width, pos.y / size.height)
                                        }
                                    }
                                }
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    Image(
                        image,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { rotationZ = straighten; scaleX = zoom; scaleY = zoom },
                    )
                }
                borderTexture?.let { tex ->
                    Canvas(Modifier.fillMaxSize()) {
                        val dw = size.width.roundToInt()
                        val dh = size.height.roundToInt()
                        if (dw > 0 && dh > 0) {
                            drawImage(
                                image = tex.image,
                                dstSize = IntSize(dw, dh),
                            )
                        }
                    }
                }
            }
        } else {
            val mat = when (border) {
                Border.None, Border.Film -> Space.Zero
                Border.White, Border.Keyline, Border.Film35 -> (longSide * 0.03f).dp
            }
            val bg = when (border) {
                Border.None -> Color.Transparent
                Border.Film -> Color.Black
                Border.White, Border.Keyline, Border.Film35 -> Color.White
            }
            Box(
                Modifier
                    .aspectRatio(ratio, matchHeightConstraintsFirst = ratio < available)
                    .background(bg)
                    .padding(mat),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .clipToBounds()
                        .then(
                            if (onTapPhoto != null) {
                                Modifier.pointerInput(onTapPhoto) {
                                    detectTapGestures { pos ->
                                        if (size.width > 0 && size.height > 0) {
                                            onTapPhoto(pos.x / size.width, pos.y / size.height)
                                        }
                                    }
                                }
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    Image(
                        image,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { rotationZ = straighten; scaleX = zoom; scaleY = zoom },
                    )
                    if (border == Border.Keyline) {
                        Box(Modifier.fillMaxSize().border(Space.StateStroke, Color.Black))
                    }
                }
                if (border == Border.Film) {
                    borderTexture?.let { tex ->
                        Canvas(Modifier.fillMaxSize()) {
                            val dw = size.width.roundToInt()
                            val dh = size.height.roundToInt()
                            val tw = tex.image.width
                            val th = tex.image.height
                            if (dw > 4 && dh > 4 && tw > 4 && th > 4) {
                                val (dx, sx) = BorderAssets.ninePatchAxisSplits(dw, min(dw, dh), tw, min(tw, th))
                                val (dy, sy) = BorderAssets.ninePatchAxisSplits(dh, min(dw, dh), th, min(tw, th))
                                for (row in 0 until 3) {
                                    val sh = sy[row + 1] - sy[row]
                                    val sliceH = dy[row + 1] - dy[row]
                                    if (sh <= 0 || sliceH <= 0) continue
                                    for (col in 0 until 3) {
                                        val sw = sx[col + 1] - sx[col]
                                        val sliceW = dx[col + 1] - dx[col]
                                        if (sw <= 0 || sliceW <= 0) continue
                                        drawImage(
                                            image = tex.image,
                                            srcOffset = IntOffset(sx[col], sy[row]),
                                            srcSize = IntSize(sw, sh),
                                            dstOffset = IntOffset(dx[col], dy[row]),
                                            dstSize = IntSize(sliceW, sliceH),
                                        )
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
